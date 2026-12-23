package com.m000gg.plugins.servicesubscription.application;

import com.m000gg.plugin.api.command.balance.BalanceCharger;
import com.m000gg.plugin.api.command.balance.ChargeRequest;
import com.m000gg.plugin.api.command.balance.ChargeResult;
import com.m000gg.plugin.api.command.balance.ChargeStatus;
import com.m000gg.plugin.api.db.PluginDatabase;
import com.m000gg.plugin.api.query.user.UserContact;
import com.m000gg.plugin.api.query.user.UserDirectory;
import com.m000gg.plugins.servicesubscription.domain.*;
import com.m000gg.plugins.servicesubscription.infrastructure.ServiceRepository;
import com.m000gg.plugins.servicesubscription.infrastructure.SubscriptionChargeRepository;
import com.m000gg.plugins.servicesubscription.infrastructure.SubscriptionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Coordinates plugin-owned persistence via {@link PluginDatabase} with core
 * subscriber validation ({@link UserDirectory}) and charging ({@link BalanceCharger}).
 */
public final class SubscriptionService {

    private final PluginDatabase db;
    private final ServiceRepository serviceRepository;
    private final SubscriptionRepository subscriptionRepository;
    private final SubscriptionChargeRepository chargeRepository;
    private final UserDirectory users;
    private final BalanceCharger balanceCharger;
    private final Clock leaseClock;
    private final Map<UUID, Set<InFlightBillingAttempt>> inFlightBillingBySubscriber = new HashMap<>();

    private static final Logger log = LoggerFactory.getLogger(SubscriptionService.class);
    private static final Duration CHARGE_CLAIM_LEASE = Duration.ofSeconds(30);

    public SubscriptionService(
            PluginDatabase db,
            ServiceRepository serviceRepository,
            SubscriptionRepository subscriptionRepository,
            SubscriptionChargeRepository chargeRepository,
            UserDirectory users,
            BalanceCharger balanceCharger
    ) {
        this(db, serviceRepository, subscriptionRepository, chargeRepository, users, balanceCharger, Clock.systemUTC());
    }

    public SubscriptionService(
            PluginDatabase db,
            ServiceRepository serviceRepository,
            SubscriptionRepository subscriptionRepository,
            SubscriptionChargeRepository chargeRepository,
            UserDirectory users,
            BalanceCharger balanceCharger,
            Clock leaseClock
    ) {
        this.db = Objects.requireNonNull(db, "db");
        this.serviceRepository = Objects.requireNonNull(serviceRepository, "serviceRepository");
        this.subscriptionRepository = Objects.requireNonNull(subscriptionRepository, "subscriptionRepository");
        this.chargeRepository = Objects.requireNonNull(chargeRepository, "chargeRepository");
        this.users = Objects.requireNonNull(users, "users");
        this.balanceCharger = Objects.requireNonNull(balanceCharger, "balanceCharger");
        this.leaseClock = Objects.requireNonNull(leaseClock, "leaseClock");
    }

    public Service createService(String name, String description, BigDecimal price, int minPeriods, Instant now) {
        Service service = Service.create(UUID.randomUUID(), name, description, price, minPeriods);
        db.inTransaction(() -> serviceRepository.insert(service, now));
        return service;
    }

    public List<Service> listActiveServices() {
        return serviceRepository.findAllActive();
    }

    public List<Service> listAllServices() {
        return serviceRepository.findAll();
    }

    public Optional<Service> findService(UUID serviceId) {
        return serviceRepository.findById(serviceId);
    }

    // subscribe to a service adn activate if enough money
    public Subscription subscribeAndActivate(UUID subscriberId, UUID serviceId, Instant now) {
        Objects.requireNonNull(subscriberId, "subscriberId");
        Objects.requireNonNull(serviceId, "serviceId");
        Objects.requireNonNull(now, "now");

        users.findContact(subscriberId)
                .orElseThrow(() -> new IllegalArgumentException("Subscriber not found: " + subscriberId));

        Service service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new IllegalArgumentException("Service not found: " + serviceId));

        Subscription subscription = db.inTransaction(() -> {
            Instant leaseNow = leaseClock.instant();
            Instant claimUntil = leaseNow.plus(CHARGE_CLAIM_LEASE);
            Optional<Subscription> existing = subscriptionRepository
                    .findLiveBySubscriberAndService(subscriberId, serviceId);
            if (existing.isPresent()) {
                Subscription current = existing.get();
                if (current.status() == SubscriptionStatus.ACTIVE) {
                    throw new IllegalStateException("Subscriber already has an active subscription for this service");
                }
                if (closeIfCancellationExpired(current, now)) {
                    return current;
                }
                if (current.neverPaid() && !service.isAvailableForSubscription()) {
                    throw new IllegalArgumentException("Active service not found: " + serviceId);
                }
                if (!subscriptionRepository.tryAcquireChargeClaim(
                        current.id(), current.version(), leaseNow, claimUntil, now)) {
                    throw new IllegalStateException("Concurrent update or charge in progress on subscription " + current.id());
                }
                return subscriptionRepository.findById(current.id()).orElse(current);
            }
            if (!service.isAvailableForSubscription()) {
                throw new IllegalArgumentException("Active service not found: " + serviceId);
            }
            Subscription created = Subscription.createNew(UUID.randomUUID(), subscriberId, serviceId);
            subscriptionRepository.insertWithChargeClaim(created, now, claimUntil);
            return created;
        });

        if (subscription.status() == SubscriptionStatus.CANCELED) {
            return subscription;
        }

        return executeChargeAndFinalize(
                subscription,
                service,
                subscription.nextPeriodNo(),
                now,
                false,
                now
        );
    }

    public Service updateService(UUID serviceId,String name, String description, int minPeriods, Instant now) {
        Objects.requireNonNull(serviceId, "serviceId");
        Objects.requireNonNull(now, "now");

        return db.inTransaction(() -> {
            Service service = serviceRepository.findById(serviceId)
                    .orElseThrow(() -> new IllegalArgumentException("Service not found: " + serviceId));

            service.update(name, description, minPeriods);

            if (!serviceRepository.update(service, now)) {
                throw new IllegalStateException("Service disappeared during update: " + serviceId);
            }
            return service;
        });
    }

    public void deleteService(UUID serviceId, Instant now) {
        Objects.requireNonNull(serviceId, "serviceId");
        Objects.requireNonNull(now, "now");

        db.inTransaction(() -> {
            Service service = serviceRepository.findById(serviceId)
                    .orElseThrow(() -> new IllegalArgumentException("Service not found: " + serviceId));

            service.delete();

            if (!serviceRepository.update(service, now)) {
                throw new IllegalStateException("Service disappeared during delete: " + serviceId);
            }
        });
    }

    public Subscription cancelSubscription(UUID subscriptionId, Instant now) {
        Objects.requireNonNull(subscriptionId, "subscriptionId");
        Objects.requireNonNull(now, "now");

        return db.inTransaction(() -> {
            Subscription subscription = subscriptionRepository.findById(subscriptionId)
                    .orElseThrow(() -> new IllegalArgumentException("Subscription not found: " + subscriptionId));

            subscription.cancel(now);

            if (!subscriptionRepository.update(subscription, leaseClock.instant(), now)) {
                throw new IllegalStateException("Concurrent update on subscription " + subscriptionId);
            }
            return subscription;
        });
    }

    // Process subscriptios where next_billing_at <= now
    public int processDueSubscriptions(Instant now, int batchSize) {
        Objects.requireNonNull(now, "now");
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be >= 1");
        }

        List<Subscription> dueSubscriptions = subscriptionRepository.findDue(now, batchSize);
        int processed = 0;

        for (Subscription candidate : dueSubscriptions) {
            try {
                if (processSingleDue(candidate.id(), now)) {
                    processed++;
                }
            } catch (RuntimeException e) {
                log.error("Failed to process due subscription {}", candidate.id(), e);
            }
        }
        return processed;
    }

    // process ONE subscription: close, continue OR suspend
    private boolean processSingleDue(UUID subscriptionId, Instant now) {
        Subscription subscription = db.inTransaction(() -> {
            Instant leaseNow = leaseClock.instant();
            Instant claimUntil = leaseNow.plus(CHARGE_CLAIM_LEASE);
            Subscription current = subscriptionRepository.findById(subscriptionId).orElse(null);
            if (current == null || !current.isDue(now)) {
                return null;
            }
            if (current.shouldClose()) {
                current.close();
                if (!subscriptionRepository.update(current, leaseNow, now)) {
                    throw new IllegalStateException("Concurrent update on subscription " + current.id());
                }
                return null;
            }
            if (!subscriptionRepository.tryAcquireChargeClaim(
                    current.id(), current.version(), leaseNow, claimUntil, now)) {
                return null;
            }
            return subscriptionRepository.findById(current.id()).orElse(current);
        });

        if (subscription == null) {
            return false;
        }

        Service service;
        try {
            service = serviceRepository.findById(subscription.serviceId())
                    .orElseThrow(() -> new IllegalStateException("Service not found: " + subscription.serviceId()));
        } catch (RuntimeException e) {
            releaseChargeClaimQuietly(subscription.id(), subscription.version(), now, e);
            throw e;
        }

        InFlightBillingAttempt attempt = registerInFlightBilling(subscription.subscriberId());
        Subscription result;
        try {
            result = executeChargeAndFinalize(
                    subscription,
                    service,
                    subscription.nextPeriodNo(),
                    subscription.nextBillingAt(),
                    true,
                    now
            );
        } finally {
            unregisterInFlightBilling(subscription.subscriberId(), attempt);
        }

        Instant missedTopUpAt = attempt.topUpTime();
        if (missedTopUpAt != null && result.status() == SubscriptionStatus.SUSPENDED) {
            try {
                retrySuspended(subscription.id(), missedTopUpAt);
            } catch (RuntimeException e) {
                log.error("Failed to retry subscription {} after concurrent balance top-up", subscription.id(), e);
            }
        }

        return true;
    }

    // trying to "unsuspend" every suspended funcrion
    public int onBalanceToppedUp(UUID subscriberId, Instant now) {
        Objects.requireNonNull(subscriberId, "subscriberId");
        Objects.requireNonNull(now, "now");

        markInFlightBillingTopUp(subscriberId, now);
        List<Subscription> suspended = subscriptionRepository.findSuspendedBySubscriberId(subscriberId);
        int reactivated = 0;

        for (Subscription candidate : suspended) {
            try {
                if (retrySuspended(candidate.id(), now)) {
                    reactivated++;
                }
            } catch (RuntimeException e) {
                log.error("Failed to reactivate suspended subscription {}", candidate.id(), e);
            }
        }
        return reactivated;
    }

    // process 1 SUSPENDED Subscription (try to pay for it)
    private boolean retrySuspended(UUID subscriptionId, Instant now) {
        record ClaimedRetry(Subscription subscription, Service service) {}

        ClaimedRetry claimed = db.inTransaction(() -> {
            Instant leaseNow = leaseClock.instant();
            Instant claimUntil = leaseNow.plus(CHARGE_CLAIM_LEASE);
            Subscription current = subscriptionRepository.findById(subscriptionId).orElse(null);
            if (current == null || current.status() != SubscriptionStatus.SUSPENDED) {
                return null;
            }
            if (closeIfCancellationExpired(current, now)) {
                return null;
            }
            Service service = serviceRepository.findById(current.serviceId())
                    .orElseThrow(() -> new IllegalStateException("Service not found: " + current.serviceId()));
            if (current.neverPaid() && !service.isAvailableForSubscription()) {
                return null;
            }
            if (!subscriptionRepository.tryAcquireChargeClaim(
                    current.id(), current.version(), leaseNow, claimUntil, now)) {
                return null;
            }
            Subscription refreshed = subscriptionRepository.findById(current.id()).orElse(current);
            return new ClaimedRetry(refreshed, service);
        });

        if (claimed == null) {
            return false;
        }

        Subscription updated = executeChargeAndFinalize(
                claimed.subscription(),
                claimed.service(),
                claimed.subscription().nextPeriodNo(),
                now,
                false,
                now
        );
        return updated.status() == SubscriptionStatus.ACTIVE;
    }

    public Optional<Subscription> findSubscription(UUID subscriptionId) {
        Objects.requireNonNull(subscriptionId, "subscriptionId");
        return subscriptionRepository.findById(subscriptionId);
    }

    public List<Subscription> findSubscriptionsBySubscriber(UUID subscriberId) {
        Objects.requireNonNull(subscriberId, "subscriberId");
        return subscriptionRepository.findBySubscriberId(subscriberId);
    }

    public List<Subscription> listAllSubscriptions() {
        return subscriptionRepository.findAll();
    }

    public Map<UUID, String> findSubscriberEmails(Collection<UUID> subscriberIds) {
        Objects.requireNonNull(subscriberIds, "subscriberIds");
        Map<UUID, String> emails = new HashMap<>();
        for (UUID subscriberId : subscriberIds) {
            if (subscriberId != null && !emails.containsKey(subscriberId)) {
                users.findContact(subscriberId)
                        .map(UserContact::email)
                        .ifPresent(email -> emails.put(subscriberId, email));
            }
        }
        return emails;
    }

    public List<SubscriptionCharge> findChargesBySubscription(UUID subscriptionId) {
        Objects.requireNonNull(subscriptionId, "subscriptionId");
        return chargeRepository.findBySubscriptionId(subscriptionId);
    }

    private Subscription executeChargeAndFinalize(
            Subscription claimed,
            Service service,
            int periodNo,
            Instant periodStart,
            boolean suspendOnFailure,
            Instant now
    ) {
        ChargeResult chargeResult;
        try {
            chargeResult = balanceCharger.charge(new ChargeRequest(
                    claimed.subscriberId(),
                    service.price(),
                    IdempotencyKeys.charge(claimed.id(), periodNo),
                    "Subscription: " + service.name()
            ));
        } catch (RuntimeException e) {
            releaseChargeClaimQuietly(claimed.id(), claimed.version(), now, e);
            throw e;
        }

        try {
            return db.inTransaction(() -> finalizeChargeInTransaction(
                    claimed, service, periodNo, periodStart, chargeResult, suspendOnFailure, now));
        } catch (RuntimeException finalEx) {
            if (chargeResult.status() == ChargeStatus.SUCCESS) {
                return reconcileSuccessfulDebit(
                        claimed, service, periodNo, periodStart, chargeResult, suspendOnFailure, now, finalEx);
            }
            releaseChargeClaimQuietly(claimed.id(), claimed.version(), now, finalEx);
            throw finalEx;
        }
    }

    private Subscription finalizeChargeInTransaction(
            Subscription claimed,
            Service service,
            int periodNo,
            Instant periodStart,
            ChargeResult chargeResult,
            boolean suspendOnFailure,
            Instant now
    ) {
        recordChargeAttemptIfAbsent(claimed, periodNo, periodStart, service.price(), chargeResult, now);

        applyChargeOutcome(claimed, service, periodNo, chargeResult, suspendOnFailure, now);
        if (subscriptionRepository.completeChargeUpdate(claimed, now)) {
            return claimed;
        }

        Subscription fresh = subscriptionRepository.findById(claimed.id()).orElse(null);
        if (fresh == null || fresh.status() == SubscriptionStatus.CANCELED) {
            if (chargeResult.status() == ChargeStatus.SUCCESS) {
                log.error(
                        "Successful debit (ledgerEntryId={}, subscriptionId={}, periodNo={}) completed after subscription cancellation; debit recorded for reconciliation",
                        chargeResult.ledgerEntryId(),
                        claimed.id(),
                        periodNo
                );
            }
            return fresh != null ? fresh : claimed;
        }
        if (fresh.nextPeriodNo() != periodNo) {
            return fresh;
        }

        if (chargeResult.status() == ChargeStatus.SUCCESS && fresh.hasExpiredCancellation(now)) {
            fresh.closeExpiredCancellation(now);
            log.error(
                    "Successful debit (ledgerEntryId={}, subscriptionId={}, periodNo={}) completed after cancellation deadline; subscription closed as CANCELED and debit recorded",
                    chargeResult.ledgerEntryId(),
                    claimed.id(),
                    periodNo
            );
        } else {
            applyChargeOutcome(fresh, service, periodNo, chargeResult, suspendOnFailure, now);
        }

        if (!subscriptionRepository.completeChargeUpdate(fresh, now)) {
            throw new IllegalStateException("Concurrent update during reconciliation on subscription " + claimed.id());
        }
        return fresh;
    }

    private Subscription reconcileSuccessfulDebit(
            Subscription claimed,
            Service service,
            int periodNo,
            Instant periodStart,
            ChargeResult chargeResult,
            boolean suspendOnFailure,
            Instant now,
            RuntimeException originalEx
    ) {
        try {
            return db.inTransaction(() -> {
                recordChargeAttemptIfAbsent(claimed, periodNo, periodStart, service.price(), chargeResult, now);
                Subscription fresh = subscriptionRepository.findById(claimed.id()).orElse(null);
                if (fresh == null || fresh.status() == SubscriptionStatus.CANCELED) {
                    log.error(
                            "Reconciled successful debit (ledgerEntryId={}, subscriptionId={}, periodNo={}) after cancellation",
                            chargeResult.ledgerEntryId(),
                            claimed.id(),
                            periodNo
                    );
                    return fresh != null ? fresh : claimed;
                }
                if (fresh.nextPeriodNo() != periodNo) {
                    return fresh;
                }
                if (fresh.hasExpiredCancellation(now)) {
                    fresh.closeExpiredCancellation(now);
                } else {
                    applyChargeOutcome(fresh, service, periodNo, chargeResult, suspendOnFailure, now);
                }
                if (!subscriptionRepository.completeChargeUpdate(fresh, now)) {
                    subscriptionRepository.releaseChargeClaim(fresh.id(), fresh.version(), now);
                    log.error(
                            "Recorded successful debit (ledgerEntryId={}, subscriptionId={}, periodNo={}), but could not update subscription state after concurrent write",
                            chargeResult.ledgerEntryId(),
                            claimed.id(),
                            periodNo
                    );
                }
                return fresh;
            });
        } catch (RuntimeException reconcileEx) {
            log.error(
                    "Failed to reconcile successful debit (ledgerEntryId={}, subscriptionId={}, periodNo={})",
                    chargeResult.ledgerEntryId(),
                    claimed.id(),
                    periodNo,
                    reconcileEx
            );
            originalEx.addSuppressed(reconcileEx);
            throw originalEx;
        }
    }

    private static void applyChargeOutcome(
            Subscription subscription,
            Service service,
            int chargedPeriodNo,
            ChargeResult chargeResult,
            boolean suspendOnFailure,
            Instant now
    ) {
        if (subscription.nextPeriodNo() != chargedPeriodNo) {
            return;
        }
        if (chargeResult.status() == ChargeStatus.SUCCESS) {
            if (subscription.status() == SubscriptionStatus.ACTIVE) {
                subscription.recordPayment();
            } else if (subscription.neverPaid()) {
                subscription.activate(now, service.minPeriods());
            } else {
                subscription.resume(now);
            }
        } else if (suspendOnFailure && subscription.status() == SubscriptionStatus.ACTIVE) {
            subscription.suspend();
        }
    }

    private void releaseChargeClaimQuietly(
            UUID subscriptionId,
            long expectedVersion,
            Instant now,
            RuntimeException cause
    ) {
        try {
            db.inTransaction(() -> subscriptionRepository.releaseChargeClaim(subscriptionId, expectedVersion, now));
        } catch (RuntimeException releaseEx) {
            log.warn("Failed to release charge claim on subscription {}", subscriptionId, releaseEx);
            cause.addSuppressed(releaseEx);
        }
    }

    private void recordChargeAttemptIfAbsent(
            Subscription subscription,
            int periodNo,
            Instant periodStart,
            BigDecimal baseAmount,
            ChargeResult chargeResult,
            Instant attemptedAt
    ) {
        if (chargeResult.status() == ChargeStatus.SUCCESS
                && chargeRepository.hasSuccessfulCharge(subscription.id(), periodNo)) {
            return;
        }
        recordChargeAttempt(subscription, periodNo, periodStart, baseAmount, chargeResult, attemptedAt);
    }

    private void recordChargeAttempt(
            Subscription subscription,
            int periodNo,
            Instant periodStart,
            BigDecimal baseAmount,
            ChargeResult chargeResult,
            Instant attemptedAt
    ) {
        if (chargeResult.status() == ChargeStatus.SUCCESS) {
            chargeRepository.insert(new SubscriptionCharge(
                    UUID.randomUUID(),
                    subscription.id(),
                    periodNo,
                    periodStart,
                    baseAmount,
                    chargeResult.chargedAmount(),
                    chargeResult.chargedCurrency(),
                    chargeResult.exchangeRate(),
                    SubscriptionChargeStatus.SUCCESS,
                    chargeResult.ledgerEntryId(),
                    attemptedAt
            ));
        } else {
            chargeRepository.insert(new SubscriptionCharge(
                    UUID.randomUUID(),
                    subscription.id(),
                    periodNo,
                    periodStart,
                    baseAmount,
                    null,
                    null,
                    null,
                    SubscriptionChargeStatus.FAILED,
                    null,
                    attemptedAt
            ));
        }
    }

    private boolean closeIfCancellationExpired(Subscription subscription, Instant now) {
        if (!subscription.hasExpiredCancellation(now)) {
            return false;
        }
        subscription.closeExpiredCancellation(now);
        if (!subscriptionRepository.update(subscription, leaseClock.instant(), now)) {
            throw new IllegalStateException("Concurrent update on subscription " + subscription.id());
        }
        return true;
    }

    private InFlightBillingAttempt registerInFlightBilling(UUID subscriberId) {
        InFlightBillingAttempt attempt = new InFlightBillingAttempt();
        synchronized (inFlightBillingBySubscriber) {
            inFlightBillingBySubscriber
                    .computeIfAbsent(subscriberId, ignored -> new HashSet<>())
                    .add(attempt);
        }
        return attempt;
    }

    private void unregisterInFlightBilling(UUID subscriberId, InFlightBillingAttempt attempt) {
        synchronized (inFlightBillingBySubscriber) {
            Set<InFlightBillingAttempt> active = inFlightBillingBySubscriber.get(subscriberId);
            if (active != null) {
                active.remove(attempt);
                if (active.isEmpty()) {
                    inFlightBillingBySubscriber.remove(subscriberId);
                }
            }
        }
    }

    private void markInFlightBillingTopUp(UUID subscriberId, Instant now) {
        List<InFlightBillingAttempt> snapshot;
        synchronized (inFlightBillingBySubscriber) {
            Set<InFlightBillingAttempt> active = inFlightBillingBySubscriber.get(subscriberId);
            if (active == null || active.isEmpty()) {
                return;
            }
            snapshot = List.copyOf(active);
        }
        for (InFlightBillingAttempt attempt : snapshot) {
            attempt.markTopUp(now);
        }
    }

    private static final class InFlightBillingAttempt {
        private Instant topUpTime;

        synchronized void markTopUp(Instant now) {
            if (topUpTime == null || now.isAfter(topUpTime)) {
                topUpTime = now;
            }
        }

        synchronized Instant topUpTime() {
            return topUpTime;
        }
    }
}
