package com.m000gg.plugins.servicesubscription;

import com.m000gg.plugin.api.PluginContext;
import com.m000gg.plugin.api.command.balance.BalanceCharger;
import com.m000gg.plugin.api.command.balance.ChargeRequest;
import com.m000gg.plugin.api.command.balance.ChargeResult;
import com.m000gg.plugin.api.command.balance.ChargeStatus;
import com.m000gg.plugin.api.db.PluginDatabase;
import com.m000gg.plugin.api.db.RowMapper;
import com.m000gg.plugin.api.db.RowView;
import com.m000gg.plugin.api.event.BalanceChanged;
import com.m000gg.plugin.api.query.fx.ExchangeRateDirectory;
import com.m000gg.plugin.api.query.settings.PluginSettings;
import com.m000gg.plugin.api.spi.fx.ExchangeRateProvider;
import com.m000gg.plugin.api.query.user.UserContact;
import com.m000gg.plugin.api.query.user.UserDirectory;
import com.m000gg.plugin.api.ui.ClientDashboardSection;
import com.m000gg.plugin.api.ui.PluginPageHandler;
import com.m000gg.plugin.api.ui.PluginUi;
import com.m000gg.plugins.servicesubscription.application.SubscriptionService;
import com.m000gg.plugins.servicesubscription.domain.PeriodUnit;
import com.m000gg.plugins.servicesubscription.domain.Service;
import com.m000gg.plugins.servicesubscription.domain.ServiceStatus;
import com.m000gg.plugins.servicesubscription.domain.Subscription;
import com.m000gg.plugins.servicesubscription.domain.SubscriptionStatus;
import com.m000gg.plugins.servicesubscription.infrastructure.ServiceRepository;
import com.m000gg.plugins.servicesubscription.infrastructure.SubscriptionChargeRepository;
import com.m000gg.plugins.servicesubscription.infrastructure.SubscriptionRepository;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ServiceSubscriptionPersistenceTest {

    @Test
    void pluginWiresDatabaseAndCoreApisOnEnable() {
        RecordingPluginDatabase db = new RecordingPluginDatabase();
        UserDirectory users = id -> Optional.empty();
        RecordingBalanceCharger charger = new RecordingBalanceCharger(null);

        ServiceSubscriptionPlugin plugin = new ServiceSubscriptionPlugin();
        plugin.onEnable(contextWith(db, users, charger));

        assertThat(plugin.subscriptionService()).isNotNull();

        plugin.onDisable();
        assertThat(plugin.subscriptionService()).isNull();
    }

    @Test
    void subscribeAndActivateUsesPluginDatabaseForOwnTablesAndCoreApiForUserAndBalance() {
        UUID subscriberId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        UUID ledgerEntryId = UUID.randomUUID();
        Instant now = Instant.parse("2026-11-16T22:00:00Z");

        RowView serviceRow = mapBackedRow(Map.of(
                "id", serviceId,
                "name", "VPN Pro",
                "description", "Monthly VPN",
                "price", new BigDecimal("9.99"),
                "status", ServiceStatus.ACTIVE.name(),
                "min_periods", 1,
                "period_unit", PeriodUnit.MONTH.name()
        ));

        RecordingPluginDatabase db = new RecordingPluginDatabase(serviceRow);
        UserDirectory users = id -> Optional.of(new UserContact("user@example.com", "en", "UAH"));
        RecordingBalanceCharger charger = new RecordingBalanceCharger(
                new ChargeResult(
                        ChargeStatus.SUCCESS,
                        ledgerEntryId,
                        new BigDecimal("414.59"),
                        "UAH",
                        new BigDecimal("41.50")
                )
        );

        ServiceSubscriptionPlugin plugin = new ServiceSubscriptionPlugin();
        plugin.onEnable(contextWith(db, users, charger));

        SubscriptionService appService = plugin.subscriptionService();
        Subscription result = appService.subscribeAndActivate(subscriberId, serviceId, now);

        assertThat(result.status()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(result.startedAt()).isEqualTo(now);
        assertThat(db.executedSql).hasSize(3);
        assertThat(db.executedSql).noneMatch(sql -> sql.contains("core.") || sql.contains("public."));
        assertThat(db.executedSql.get(1)).contains("INSERT INTO subscription_charge");
        assertThat(db.executedParams.get(1)).contains(
                new BigDecimal("9.99"),
                new BigDecimal("414.59"),
                "UAH",
                new BigDecimal("41.50")
        );
        assertThat(charger.requests).hasSize(1);
        assertThat(charger.requests.getFirst().subscriberId()).isEqualTo(subscriberId);
        assertThat(charger.requests.getFirst().amount()).isEqualByComparingTo("9.99");
    }

    @Test
    void subscribeThrowsWhenSubscriberDoesNotExistInCoreDirectory() {
        RecordingPluginDatabase db = new RecordingPluginDatabase();
        UserDirectory users = id -> Optional.empty();
        RecordingBalanceCharger charger = new RecordingBalanceCharger(null);

        ServiceSubscriptionPlugin plugin = new ServiceSubscriptionPlugin();
        plugin.onEnable(contextWith(db, users, charger));

        assertThatThrownBy(() -> plugin.subscriptionService()
                .subscribeAndActivate(UUID.randomUUID(), UUID.randomUUID(), Instant.now()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Subscriber not found");

        assertThat(charger.requests).isEmpty();
        assertThat(db.executedSql).isEmpty();
    }

    @Test
    void createServicePersistsInPluginDatabaseInsideTransaction() {
        RecordingPluginDatabase db = new RecordingPluginDatabase();
        ServiceSubscriptionPlugin plugin = new ServiceSubscriptionPlugin();
        plugin.onEnable(contextWith(db, id -> Optional.empty(), new RecordingBalanceCharger(null)));

        Service created = plugin.subscriptionService().createService(
                "Cloud Backup",
                "100 GB storage",
                new BigDecimal("4.50"),
                0,
                Instant.parse("2026-11-16T22:00:00Z")
        );

        assertThat(created.serviceStatus()).isEqualTo(ServiceStatus.ACTIVE);
        assertThat(db.transactions).isEqualTo(1);
        assertThat(db.executedSql).hasSize(1);
        assertThat(db.executedSql.getFirst()).contains("INSERT INTO service");
    }

    @Test
    void subscribeAndActivateAllowsRetryForPaidSuspendedSubscriptionOnDeletedService() {
        UUID subscriberId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        UUID subscriptionId = UUID.randomUUID();
        UUID ledgerEntryId = UUID.randomUUID();
        Instant earlier = Instant.parse("2026-10-16T22:00:00Z");
        Instant now = Instant.parse("2026-11-16T22:00:00Z");

        RowView deletedServiceRow = mapBackedRow(Map.of(
                "id", serviceId,
                "name", "Legacy VPN",
                "description", "Deprecated plan",
                "price", new BigDecimal("9.99"),
                "status", ServiceStatus.DELETED.name(),
                "min_periods", 0,
                "period_unit", PeriodUnit.MONTH.name()
        ));
        RowView suspendedSubscriptionRow = mapBackedRow(Map.ofEntries(
                Map.entry("id", subscriptionId),
                Map.entry("subscriber_id", subscriberId),
                Map.entry("service_id", serviceId),
                Map.entry("status", SubscriptionStatus.SUSPENDED.name()),
                Map.entry("started_at", earlier),
                Map.entry("anchor_at", earlier),
                Map.entry("min_term_ends_at", earlier),
                Map.entry("periods_since_anchor", 1),
                Map.entry("next_period_no", 2),
                Map.entry("next_billing_at", now),
                Map.entry("cancel_at_period_end", false),
                Map.entry("version", 1L)
        ));

        RecordingPluginDatabase db = new RecordingPluginDatabase(deletedServiceRow, suspendedSubscriptionRow);
        UserDirectory users = id -> Optional.of(new UserContact("user@example.com", "en", "USD"));
        RecordingBalanceCharger charger = new RecordingBalanceCharger(
                new ChargeResult(ChargeStatus.SUCCESS, ledgerEntryId, new BigDecimal("9.99"), "USD", BigDecimal.ONE)
        );

        ServiceSubscriptionPlugin plugin = new ServiceSubscriptionPlugin();
        plugin.onEnable(contextWith(db, users, charger));

        Subscription resumed = plugin.subscriptionService().subscribeAndActivate(subscriberId, serviceId, now);

        assertThat(resumed.status()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(resumed.nextPeriodNo()).isEqualTo(3);
        assertThat(charger.requests).hasSize(1);
    }

    @Test
    void subscribeAndActivateRejectsNewSubscriptionOnDeletedService() {
        UUID subscriberId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();

        RowView deletedServiceRow = mapBackedRow(Map.of(
                "id", serviceId,
                "name", "Legacy VPN",
                "description", "Deprecated plan",
                "price", new BigDecimal("9.99"),
                "status", ServiceStatus.DELETED.name(),
                "min_periods", 0,
                "period_unit", PeriodUnit.MONTH.name()
        ));

        RecordingPluginDatabase db = new RecordingPluginDatabase(deletedServiceRow);
        UserDirectory users = id -> Optional.of(new UserContact("user@example.com", "en", "USD"));
        RecordingBalanceCharger charger = new RecordingBalanceCharger(null);

        ServiceSubscriptionPlugin plugin = new ServiceSubscriptionPlugin();
        plugin.onEnable(contextWith(db, users, charger));

        assertThatThrownBy(() -> plugin.subscriptionService()
                .subscribeAndActivate(subscriberId, serviceId, Instant.now()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Active service not found");

        assertThat(charger.requests).isEmpty();
    }

    @Test
    void subscribeAndActivateClosesExpiredPendingCancellationWithoutCharging() {
        UUID subscriberId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        UUID subscriptionId = UUID.randomUUID();
        Instant earlier = Instant.parse("2026-09-16T22:00:00Z");
        Instant endsAt = Instant.parse("2026-11-01T00:00:00Z");
        Instant now = Instant.parse("2026-11-16T22:00:00Z");

        RowView activeServiceRow = mapBackedRow(Map.of(
                "id", serviceId,
                "name", "Cloud Storage",
                "description", "100 GB",
                "price", new BigDecimal("9.99"),
                "status", ServiceStatus.ACTIVE.name(),
                "min_periods", 1,
                "period_unit", PeriodUnit.MONTH.name()
        ));
        RowView expiredSuspendedRow = mapBackedRow(Map.ofEntries(
                Map.entry("id", subscriptionId),
                Map.entry("subscriber_id", subscriberId),
                Map.entry("service_id", serviceId),
                Map.entry("status", SubscriptionStatus.SUSPENDED.name()),
                Map.entry("started_at", earlier),
                Map.entry("anchor_at", earlier),
                Map.entry("min_term_ends_at", endsAt),
                Map.entry("ends_at", endsAt),
                Map.entry("periods_since_anchor", 1),
                Map.entry("next_period_no", 2),
                Map.entry("next_billing_at", earlier),
                Map.entry("cancel_at_period_end", true),
                Map.entry("version", 1L)
        ));

        RecordingPluginDatabase db = new RecordingPluginDatabase(activeServiceRow, expiredSuspendedRow);
        UserDirectory users = id -> Optional.of(new UserContact("user@example.com", "en", "USD"));
        RecordingBalanceCharger charger = new RecordingBalanceCharger(
                new ChargeResult(ChargeStatus.SUCCESS, UUID.randomUUID(), new BigDecimal("9.99"), "USD", BigDecimal.ONE)
        );

        ServiceSubscriptionPlugin plugin = new ServiceSubscriptionPlugin();
        plugin.onEnable(contextWith(db, users, charger));

        Subscription result = plugin.subscriptionService().subscribeAndActivate(subscriberId, serviceId, now);

        assertThat(result.status()).isEqualTo(SubscriptionStatus.CANCELED);
        assertThat(result.endsAt()).isEqualTo(endsAt);
        assertThat(charger.requests).isEmpty();
        assertThat(db.executedSql).anyMatch(sql -> sql.contains("UPDATE subscription"));
    }

    @Test
    void onBalanceToppedUpClosesExpiredPendingCancellationWithoutCharging() {
        UUID subscriberId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        UUID subscriptionId = UUID.randomUUID();
        Instant earlier = Instant.parse("2026-09-16T22:00:00Z");
        Instant endsAt = Instant.parse("2026-11-01T00:00:00Z");
        Instant now = Instant.parse("2026-11-16T22:00:00Z");

        RowView expiredSuspendedRow = mapBackedRow(Map.ofEntries(
                Map.entry("id", subscriptionId),
                Map.entry("subscriber_id", subscriberId),
                Map.entry("service_id", serviceId),
                Map.entry("status", SubscriptionStatus.SUSPENDED.name()),
                Map.entry("started_at", earlier),
                Map.entry("anchor_at", earlier),
                Map.entry("min_term_ends_at", endsAt),
                Map.entry("ends_at", endsAt),
                Map.entry("periods_since_anchor", 1),
                Map.entry("next_period_no", 2),
                Map.entry("next_billing_at", earlier),
                Map.entry("cancel_at_period_end", true),
                Map.entry("version", 1L)
        ));

        RecordingPluginDatabase db = new RecordingPluginDatabase(null, expiredSuspendedRow);
        UserDirectory users = id -> Optional.of(new UserContact("user@example.com", "en", "USD"));
        RecordingBalanceCharger charger = new RecordingBalanceCharger(
                new ChargeResult(ChargeStatus.SUCCESS, UUID.randomUUID(), new BigDecimal("9.99"), "USD", BigDecimal.ONE)
        );

        ServiceSubscriptionPlugin plugin = new ServiceSubscriptionPlugin();
        plugin.onEnable(contextWith(db, users, charger));

        int reactivated = plugin.subscriptionService().onBalanceToppedUp(subscriberId, now);

        assertThat(reactivated).isZero();
        assertThat(charger.requests).isEmpty();
        assertThat(db.executedSql).anyMatch(sql -> sql.contains("UPDATE subscription"));
    }

    @Test
    void activeChargeClaimBlocksConcurrentCancellationUntilChargeCompletes() {
        UUID subscriberId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        UUID subscriptionId = UUID.randomUUID();
        UUID ledgerEntryId = UUID.randomUUID();
        Instant earlier = Instant.parse("2026-10-16T22:00:00Z");
        Instant now = Instant.parse("2026-11-16T22:00:00Z");

        RowView activeServiceRow = mapBackedRow(Map.of(
                "id", serviceId,
                "name", "Cloud Storage",
                "description", "100 GB",
                "price", new BigDecimal("9.99"),
                "status", ServiceStatus.ACTIVE.name(),
                "min_periods", 0,
                "period_unit", PeriodUnit.MONTH.name()
        ));
        Map<String, Object> subState = new HashMap<>(Map.ofEntries(
                Map.entry("id", subscriptionId),
                Map.entry("subscriber_id", subscriberId),
                Map.entry("service_id", serviceId),
                Map.entry("status", SubscriptionStatus.SUSPENDED.name()),
                Map.entry("started_at", earlier),
                Map.entry("anchor_at", earlier),
                Map.entry("min_term_ends_at", earlier),
                Map.entry("periods_since_anchor", 1),
                Map.entry("next_period_no", 2),
                Map.entry("next_billing_at", earlier),
                Map.entry("cancel_at_period_end", false),
                Map.entry("version", 1L)
        ));

        StatefulClaimDatabase db = new StatefulClaimDatabase(activeServiceRow, subState);
        UserDirectory users = id -> Optional.of(new UserContact("user@example.com", "en", "USD"));
        AtomicReference<SubscriptionService> serviceRef = new AtomicReference<>();
        AtomicReference<Throwable> cancelFailureDuringCharge = new AtomicReference<>();

        BalanceCharger racingCharger = request -> {
            assertThat(db.chargeClaimUntil).isAfter(now);
            try {
                serviceRef.get().cancelSubscription(subscriptionId, now);
            } catch (Throwable t) {
                cancelFailureDuringCharge.set(t);
            }
            return new ChargeResult(ChargeStatus.SUCCESS, ledgerEntryId, new BigDecimal("9.99"), "USD", BigDecimal.ONE);
        };

        ServiceSubscriptionPlugin plugin = new ServiceSubscriptionPlugin();
        plugin.onEnable(contextWith(db, users, racingCharger));
        serviceRef.set(plugin.subscriptionService());

        Subscription resumed = plugin.subscriptionService().subscribeAndActivate(subscriberId, serviceId, now);

        assertThat(cancelFailureDuringCharge.get())
                .isInstanceOf(IllegalStateException.class);
        assertThat(resumed.status()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(db.chargeClaimUntil).isNull();
        assertThat(db.recordedChargeIds).containsExactly(ledgerEntryId);

        Subscription canceledAfterCharge = plugin.subscriptionService().cancelSubscription(subscriptionId, now);
        assertThat(canceledAfterCharge.status()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(canceledAfterCharge.cancelAtPeriodEnd()).isTrue();
    }

    @Test
    void concurrentCancellationAfterClaimConflictKeepsRecordedChargeAndPreservesCancellation() {
        UUID subscriberId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        UUID subscriptionId = UUID.randomUUID();
        UUID ledgerEntryId = UUID.randomUUID();
        Instant earlier = Instant.parse("2026-10-16T22:00:00Z");
        Instant now = Instant.parse("2026-11-16T22:00:00Z");

        RowView activeServiceRow = mapBackedRow(Map.of(
                "id", serviceId,
                "name", "Cloud Storage",
                "description", "100 GB",
                "price", new BigDecimal("9.99"),
                "status", ServiceStatus.ACTIVE.name(),
                "min_periods", 3,
                "period_unit", PeriodUnit.MONTH.name()
        ));
        Map<String, Object> subState = new HashMap<>(Map.ofEntries(
                Map.entry("id", subscriptionId),
                Map.entry("subscriber_id", subscriberId),
                Map.entry("service_id", serviceId),
                Map.entry("status", SubscriptionStatus.ACTIVE.name()),
                Map.entry("started_at", earlier),
                Map.entry("anchor_at", earlier),
                Map.entry("min_term_ends_at", Instant.parse("2027-01-16T22:00:00Z")),
                Map.entry("periods_since_anchor", 1),
                Map.entry("next_period_no", 2),
                Map.entry("next_billing_at", now),
                Map.entry("cancel_at_period_end", false),
                Map.entry("version", 1L)
        ));

        StatefulClaimDatabase db = new StatefulClaimDatabase(activeServiceRow, subState);
        UserDirectory users = id -> Optional.of(new UserContact("user@example.com", "en", "USD"));
        AtomicReference<SubscriptionService> serviceRef = new AtomicReference<>();

        BalanceCharger chargerWithExpiredClaimCancel = request -> {
            // Simulate lease expiration before a concurrent cancellation commits during charging.
            db.chargeClaimUntil = now.minusSeconds(1);
            serviceRef.get().cancelSubscription(subscriptionId, now);
            return new ChargeResult(ChargeStatus.SUCCESS, ledgerEntryId, new BigDecimal("9.99"), "USD", BigDecimal.ONE);
        };

        ServiceSubscriptionPlugin plugin = new ServiceSubscriptionPlugin();
        plugin.onEnable(contextWith(db, users, chargerWithExpiredClaimCancel));
        serviceRef.set(plugin.subscriptionService());

        int processed = plugin.subscriptionService().processDueSubscriptions(now, 10);

        assertThat(processed).isEqualTo(1);
        assertThat(db.recordedChargeIds).containsExactly(ledgerEntryId);
        assertThat(db.chargeClaimUntil).isNull();
        assertThat(subState.get("cancel_at_period_end")).isEqualTo(true);
        assertThat(subState.get("next_period_no")).isEqualTo(3);
    }

    @Test
    void failedBalanceChargerCallReleasesChargeClaimForLaterCancellation() {
        UUID subscriberId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        UUID subscriptionId = UUID.randomUUID();
        Instant earlier = Instant.parse("2026-10-16T22:00:00Z");
        Instant now = Instant.parse("2026-11-16T22:00:00Z");

        RowView activeServiceRow = mapBackedRow(Map.of(
                "id", serviceId,
                "name", "Cloud Storage",
                "description", "100 GB",
                "price", new BigDecimal("9.99"),
                "status", ServiceStatus.ACTIVE.name(),
                "min_periods", 0,
                "period_unit", PeriodUnit.MONTH.name()
        ));
        Map<String, Object> subState = new HashMap<>(Map.ofEntries(
                Map.entry("id", subscriptionId),
                Map.entry("subscriber_id", subscriberId),
                Map.entry("service_id", serviceId),
                Map.entry("status", SubscriptionStatus.SUSPENDED.name()),
                Map.entry("started_at", earlier),
                Map.entry("anchor_at", earlier),
                Map.entry("min_term_ends_at", earlier),
                Map.entry("periods_since_anchor", 1),
                Map.entry("next_period_no", 2),
                Map.entry("next_billing_at", earlier),
                Map.entry("cancel_at_period_end", false),
                Map.entry("version", 1L)
        ));

        StatefulClaimDatabase db = new StatefulClaimDatabase(activeServiceRow, subState);
        UserDirectory users = id -> Optional.of(new UserContact("user@example.com", "en", "USD"));
        BalanceCharger failingCharger = request -> {
            throw new IllegalStateException("Exchange rate unavailable");
        };

        ServiceSubscriptionPlugin plugin = new ServiceSubscriptionPlugin();
        plugin.onEnable(contextWith(db, users, failingCharger));

        assertThatThrownBy(() -> plugin.subscriptionService().subscribeAndActivate(subscriberId, serviceId, now))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Exchange rate unavailable");

        assertThat(db.chargeClaimUntil).isNull();
        Subscription canceled = plugin.subscriptionService().cancelSubscription(subscriptionId, now);
        assertThat(canceled.status()).isEqualTo(SubscriptionStatus.CANCELED);
    }

    @Test
    void staleServiceUpdateDoesNotRestoreConcurrentlyDeletedService() {
        UUID serviceId = UUID.randomUUID();
        Instant now = Instant.parse("2026-11-16T22:00:00Z");

        RowView activeServiceRow = mapBackedRow(Map.of(
                "id", serviceId,
                "name", "Cloud Storage",
                "description", "100 GB",
                "price", new BigDecimal("9.99"),
                "status", ServiceStatus.ACTIVE.name(),
                "min_periods", 1,
                "period_unit", PeriodUnit.MONTH.name()
        ));

        PluginDatabase deletedOnUpdateDb = new PluginDatabase() {
            private String currentStatus = ServiceStatus.ACTIVE.name();

            @Override
            public <T> List<T> query(String sql, RowMapper<T> mapper, Object... params) {
                return List.of();
            }

            @Override
            public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... params) {
                if (sql.contains("FROM service")) {
                    // Service is loaded as ACTIVE before another transaction deletes it.
                    Optional<T> result = Optional.ofNullable(mapper.map(activeServiceRow));
                    currentStatus = ServiceStatus.DELETED.name();
                    return result;
                }
                return Optional.empty();
            }

            @Override
            public int execute(String sql, Object... params) {
                if (sql.contains("UPDATE service")) {
                    String expectedStatus = (String) params[6];
                    return currentStatus.equals(expectedStatus) ? 1 : 0;
                }
                return 1;
            }

            @Override
            public <T> T inTransaction(Supplier<T> action) {
                return action.get();
            }

            @Override
            public void inTransaction(Runnable action) {
                action.run();
            }
        };

        ServiceSubscriptionPlugin plugin = new ServiceSubscriptionPlugin();
        plugin.onEnable(contextWith(deletedOnUpdateDb, id -> Optional.empty(), req -> null));

        assertThatThrownBy(() -> plugin.subscriptionService()
                .updateService(serviceId, "Renamed", "New desc", 2, now))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(serviceId.toString());
    }

    @Test
    void concurrentTopUpDuringInFlightSuspensionRetriesSubscriptionAfterSuspendCommits() {
        UUID subscriberId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        UUID subscriptionId = UUID.randomUUID();
        UUID ledgerEntryId = UUID.randomUUID();
        Instant earlier = Instant.parse("2026-10-16T22:00:00Z");
        Instant now = Instant.parse("2026-11-16T22:00:00Z");

        RowView activeServiceRow = mapBackedRow(Map.of(
                "id", serviceId,
                "name", "Cloud Storage",
                "description", "100 GB",
                "price", new BigDecimal("9.99"),
                "status", ServiceStatus.ACTIVE.name(),
                "min_periods", 0,
                "period_unit", PeriodUnit.MONTH.name()
        ));
        Map<String, Object> subState = new HashMap<>(Map.ofEntries(
                Map.entry("id", subscriptionId),
                Map.entry("subscriber_id", subscriberId),
                Map.entry("service_id", serviceId),
                Map.entry("status", SubscriptionStatus.ACTIVE.name()),
                Map.entry("started_at", earlier),
                Map.entry("anchor_at", earlier),
                Map.entry("min_term_ends_at", earlier),
                Map.entry("periods_since_anchor", 1),
                Map.entry("next_period_no", 2),
                Map.entry("next_billing_at", now),
                Map.entry("cancel_at_period_end", false),
                Map.entry("version", 1L)
        ));

        StatefulClaimDatabase db = new StatefulClaimDatabase(activeServiceRow, subState);
        UserDirectory users = id -> Optional.of(new UserContact("user@example.com", "en", "USD"));
        AtomicReference<SubscriptionService> serviceRef = new AtomicReference<>();
        List<ChargeRequest> chargeRequests = new ArrayList<>();

        BalanceCharger racingCharger = request -> {
            chargeRequests.add(request);
            if (chargeRequests.size() == 1) {
                // First billing attempt fails, and top-up event arrives before suspension commits.
                int immediate = serviceRef.get().onBalanceToppedUp(subscriberId, now.plusSeconds(5));
                assertThat(immediate).isZero();
                return new ChargeResult(ChargeStatus.INSUFFICIENT_FUNDS, null, null, null, null);
            }
            return new ChargeResult(ChargeStatus.SUCCESS, ledgerEntryId, new BigDecimal("9.99"), "USD", BigDecimal.ONE);
        };

        ServiceSubscriptionPlugin plugin = new ServiceSubscriptionPlugin();
        plugin.onEnable(contextWith(db, users, racingCharger));
        serviceRef.set(plugin.subscriptionService());

        int processed = plugin.subscriptionService().processDueSubscriptions(now, 10);

        assertThat(processed).isEqualTo(1);
        assertThat(chargeRequests).hasSize(2);
        assertThat(subState.get("status")).isEqualTo(SubscriptionStatus.ACTIVE.name());
        assertThat(subState.get("next_period_no")).isEqualTo(3);
        assertThat(db.recordedChargeIds).containsExactly(ledgerEntryId);
        assertThat(db.chargeClaimUntil).isNull();
    }

    @Test
    void staleWorkerFailureDoesNotReleaseReplacementChargeClaim() {
        UUID subscriberId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        UUID subscriptionId = UUID.randomUUID();
        Instant earlier = Instant.parse("2026-10-16T22:00:00Z");
        Instant now = Instant.parse("2026-11-16T22:00:00Z");
        Instant workerBClaimUntil = now.plusSeconds(90);

        RowView activeServiceRow = mapBackedRow(Map.of(
                "id", serviceId,
                "name", "Cloud Storage",
                "description", "100 GB",
                "price", new BigDecimal("9.99"),
                "status", ServiceStatus.ACTIVE.name(),
                "min_periods", 0,
                "period_unit", PeriodUnit.MONTH.name()
        ));
        Map<String, Object> subState = new HashMap<>(Map.ofEntries(
                Map.entry("id", subscriptionId),
                Map.entry("subscriber_id", subscriberId),
                Map.entry("service_id", serviceId),
                Map.entry("status", SubscriptionStatus.SUSPENDED.name()),
                Map.entry("started_at", earlier),
                Map.entry("anchor_at", earlier),
                Map.entry("min_term_ends_at", earlier),
                Map.entry("periods_since_anchor", 1),
                Map.entry("next_period_no", 2),
                Map.entry("next_billing_at", earlier),
                Map.entry("cancel_at_period_end", false),
                Map.entry("version", 1L)
        ));

        StatefulClaimDatabase db = new StatefulClaimDatabase(activeServiceRow, subState);
        UserDirectory users = id -> Optional.of(new UserContact("user@example.com", "en", "USD"));
        BalanceCharger staleWorkerFailsAfterReplacementClaim = request -> {
            // Worker A's lease expired and Worker B already replaced it (version bumped to 3).
            db.chargeClaimUntil = workerBClaimUntil;
            subState.put("version", 3L);
            throw new IllegalStateException("Worker A timed out");
        };

        ServiceSubscriptionPlugin plugin = new ServiceSubscriptionPlugin();
        plugin.onEnable(contextWith(db, users, staleWorkerFailsAfterReplacementClaim));

        assertThatThrownBy(() -> plugin.subscriptionService().subscribeAndActivate(subscriberId, serviceId, now))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Worker A timed out");

        assertThat(db.chargeClaimUntil).isEqualTo(workerBClaimUntil);
        assertThat(subState.get("version")).isEqualTo(3L);
    }

    @Test
    void staleWorkerReconciliationDoesNotAdvanceAlreadyAppliedPeriodTwice() {
        UUID subscriberId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        UUID subscriptionId = UUID.randomUUID();
        UUID ledgerEntryId = UUID.randomUUID();
        Instant earlier = Instant.parse("2026-10-16T22:00:00Z");
        Instant now = Instant.parse("2026-11-16T22:00:00Z");

        RowView activeServiceRow = mapBackedRow(Map.of(
                "id", serviceId,
                "name", "Cloud Storage",
                "description", "100 GB",
                "price", new BigDecimal("9.99"),
                "status", ServiceStatus.ACTIVE.name(),
                "min_periods", 0,
                "period_unit", PeriodUnit.MONTH.name()
        ));
        Map<String, Object> subState = new HashMap<>(Map.ofEntries(
                Map.entry("id", subscriptionId),
                Map.entry("subscriber_id", subscriberId),
                Map.entry("service_id", serviceId),
                Map.entry("status", SubscriptionStatus.ACTIVE.name()),
                Map.entry("started_at", earlier),
                Map.entry("anchor_at", earlier),
                Map.entry("min_term_ends_at", earlier),
                Map.entry("periods_since_anchor", 1),
                Map.entry("next_period_no", 2),
                Map.entry("next_billing_at", now),
                Map.entry("cancel_at_period_end", false),
                Map.entry("version", 1L)
        ));

        StatefulClaimDatabase db = new StatefulClaimDatabase(activeServiceRow, subState);
        UserDirectory users = id -> Optional.of(new UserContact("user@example.com", "en", "USD"));
        AtomicReference<SubscriptionService> serviceRef = new AtomicReference<>();
        List<ChargeRequest> requests = new ArrayList<>();

        BalanceCharger racingCharger = request -> {
            requests.add(request);
            if (requests.size() == 1) {
                // Worker A's lease expires and Worker B finishes billing period 2 first.
                db.chargeClaimUntil = now.minusSeconds(1);
                int processedByB = serviceRef.get().processDueSubscriptions(now, 10);
                assertThat(processedByB).isEqualTo(1);
            }
            return new ChargeResult(ChargeStatus.SUCCESS, ledgerEntryId, new BigDecimal("9.99"), "USD", BigDecimal.ONE);
        };

        ServiceSubscriptionPlugin plugin = new ServiceSubscriptionPlugin();
        plugin.onEnable(contextWith(db, users, racingCharger));
        serviceRef.set(plugin.subscriptionService());

        int processedByA = plugin.subscriptionService().processDueSubscriptions(now, 10);

        assertThat(processedByA).isEqualTo(1);
        assertThat(subState.get("next_period_no")).isEqualTo(3);
        assertThat(subState.get("periods_since_anchor")).isEqualTo(2);
        assertThat(subState.get("version")).isEqualTo(4L);
        assertThat(db.recordedChargeIds).containsExactly(ledgerEntryId);
    }

    @Test
    void batchBillingAndTopUpRetryUseFreshLeaseTimestampPerItem() {
        UUID subscriberId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        UUID sub1Id = UUID.randomUUID();
        UUID sub2Id = UUID.randomUUID();
        Instant earlier = Instant.parse("2026-10-16T22:00:00Z");
        Instant batchStart = Instant.parse("2026-11-16T22:00:00Z");
        Instant pastEventTime = batchStart.minusSeconds(600);
        AtomicReference<Instant> clockNow = new AtomicReference<>(batchStart);
        Clock mutableClock = new Clock() {
            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return clockNow.get();
            }
        };

        RowView serviceRow = mapBackedRow(Map.of(
                "id", serviceId,
                "name", "Cloud Storage",
                "description", "100 GB",
                "price", new BigDecimal("9.99"),
                "status", ServiceStatus.ACTIVE.name(),
                "min_periods", 0,
                "period_unit", PeriodUnit.MONTH.name()
        ));

        Map<UUID, Map<String, Object>> subscriptionsById = new HashMap<>();
        subscriptionsById.put(sub1Id, new HashMap<>(Map.ofEntries(
                Map.entry("id", sub1Id),
                Map.entry("subscriber_id", subscriberId),
                Map.entry("service_id", serviceId),
                Map.entry("status", SubscriptionStatus.ACTIVE.name()),
                Map.entry("started_at", earlier),
                Map.entry("anchor_at", earlier),
                Map.entry("min_term_ends_at", earlier),
                Map.entry("periods_since_anchor", 1),
                Map.entry("next_period_no", 2),
                Map.entry("next_billing_at", batchStart),
                Map.entry("cancel_at_period_end", false),
                Map.entry("version", 1L)
        )));
        subscriptionsById.put(sub2Id, new HashMap<>(Map.ofEntries(
                Map.entry("id", sub2Id),
                Map.entry("subscriber_id", subscriberId),
                Map.entry("service_id", serviceId),
                Map.entry("status", SubscriptionStatus.ACTIVE.name()),
                Map.entry("started_at", earlier),
                Map.entry("anchor_at", earlier),
                Map.entry("min_term_ends_at", earlier),
                Map.entry("periods_since_anchor", 1),
                Map.entry("next_period_no", 2),
                Map.entry("next_billing_at", batchStart),
                Map.entry("cancel_at_period_end", false),
                Map.entry("version", 1L)
        )));

        Map<UUID, Instant> claimsBySub = new HashMap<>();
        List<Instant> observedLeaseClaims = new ArrayList<>();

        PluginDatabase multiSubDb = new PluginDatabase() {
            @Override
            public <T> List<T> query(String sql, RowMapper<T> mapper, Object... params) {
                if (sql.contains("FROM subscription_charge")) {
                    return List.of();
                }
                if (sql.contains("FROM subscription")) {
                    String statusFilter = sql.contains("next_billing_at <=")
                            ? (String) params[0]
                            : (String) params[1];
                    return subscriptionsById.values().stream()
                            .filter(s -> statusFilter.equals(s.get("status")))
                            .map(ServiceSubscriptionPersistenceTest::mapBackedRow)
                            .map(mapper::map)
                            .toList();
                }
                return List.of();
            }

            @Override
            public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... params) {
                if (sql.contains("FROM service")) {
                    return Optional.ofNullable(mapper.map(serviceRow));
                }
                if (sql.contains("FROM subscription_charge")) {
                    return Optional.empty();
                }
                if (sql.contains("FROM subscription")) {
                    Map<String, Object> row = subscriptionsById.get((UUID) params[0]);
                    return row == null ? Optional.empty() : Optional.ofNullable(mapper.map(mapBackedRow(row)));
                }
                return Optional.empty();
            }

            @Override
            public int execute(String sql, Object... params) {
                if (sql.contains("SET charge_claim_until = ?")) {
                    Instant claimUntil = (Instant) params[0];
                    UUID id = (UUID) params[2];
                    long expectedVersion = (Long) params[3];
                    Instant leaseCheck = (Instant) params[5];
                    Map<String, Object> row = subscriptionsById.get(id);
                    Instant existingClaim = claimsBySub.get(id);
                    if ((Long) row.get("version") != expectedVersion
                            || (existingClaim != null && existingClaim.isAfter(leaseCheck))) {
                        return 0;
                    }
                    claimsBySub.put(id, claimUntil);
                    observedLeaseClaims.add(claimUntil);
                    row.put("version", expectedVersion + 1);
                    return 1;
                }
                if (sql.contains("charge_claim_until = NULL") && sql.contains("SET status = ?")) {
                    UUID id = (UUID) params[10];
                    long expectedVersion = (Long) params[11];
                    Map<String, Object> row = subscriptionsById.get(id);
                    if ((Long) row.get("version") != expectedVersion) {
                        return 0;
                    }
                    row.put("status", params[0]);
                    row.put("next_period_no", params[6]);
                    row.put("next_billing_at", params[7]);
                    row.put("version", expectedVersion + 1);
                    claimsBySub.remove(id);
                    return 1;
                }
                return 1;
            }

            @Override
            public <T> T inTransaction(Supplier<T> action) {
                return action.get();
            }

            @Override
            public void inTransaction(Runnable action) {
                action.run();
            }
        };

        List<ChargeRequest> requests = new ArrayList<>();
        BalanceCharger slowCharger = request -> {
            requests.add(request);
            if (requests.size() == 1) {
                // Item 1 takes 40 seconds (> 30s lease) before item 2 starts.
                clockNow.set(batchStart.plusSeconds(40));
                return new ChargeResult(ChargeStatus.INSUFFICIENT_FUNDS, null, null, null, null);
            }
            if (requests.size() == 2) {
                // Item 2 runs at batchStart + 40s; its lease must extend to batchStart + 70s.
                return new ChargeResult(ChargeStatus.INSUFFICIENT_FUNDS, null, null, null, null);
            }
            return new ChargeResult(ChargeStatus.SUCCESS, UUID.randomUUID(), new BigDecimal("9.99"), "USD", BigDecimal.ONE);
        };

        SubscriptionService service = new SubscriptionService(
                multiSubDb,
                new ServiceRepository(multiSubDb),
                new SubscriptionRepository(multiSubDb),
                new SubscriptionChargeRepository(multiSubDb),
                id -> Optional.of(new UserContact("user@example.com", "en", "USD")),
                slowCharger,
                mutableClock
        );

        int processed = service.processDueSubscriptions(batchStart, 10);
        assertThat(processed).isEqualTo(2);
        assertThat(observedLeaseClaims).containsExactly(
                batchStart.plusSeconds(30),
                batchStart.plusSeconds(70)
        );

        clockNow.set(batchStart.plusSeconds(120));
        int reactivated = service.onBalanceToppedUp(subscriberId, pastEventTime);
        assertThat(reactivated).isEqualTo(2);
        assertThat(observedLeaseClaims.subList(2, 4)).containsExactly(
                batchStart.plusSeconds(150),
                batchStart.plusSeconds(150)
        );
    }

    private static RowView mapBackedRow(Map<String, Object> values) {
        return new RowView() {
            @Override
            public String getString(String column) {
                return (String) values.get(column);
            }

            @Override
            public Integer getInt(String column) {
                return (Integer) values.get(column);
            }

            @Override
            public Long getLong(String column) {
                return (Long) values.get(column);
            }

            @Override
            public Boolean getBoolean(String column) {
                return (Boolean) values.get(column);
            }

            @Override
            public BigDecimal getBigDecimal(String column) {
                return (BigDecimal) values.get(column);
            }

            @Override
            public UUID getUuid(String column) {
                return (UUID) values.get(column);
            }

            @Override
            public Instant getInstant(String column) {
                return (Instant) values.get(column);
            }
        };
    }

    private static PluginContext contextWith(
            PluginDatabase db,
            UserDirectory users,
            BalanceCharger charger
    ) {
        PluginSettings emptySettings = key -> Optional.empty();
        PluginUi noopUi = new PluginUi() {
            @Override
            public void registerAdminPages(PluginPageHandler handler) {
            }

            @Override
            public void registerClientPages(PluginPageHandler handler) {
            }

            @Override
            public void registerAdminNavigation(String title, String icon) {
            }

            @Override
            public void registerClientNavigation(String title) {
            }

            @Override
            public void registerClientDashboardSection(ClientDashboardSection section) {
            }
        };

        return new PluginContext() {
            @Override
            public void onBalanceChanged(Consumer<BalanceChanged> handler) {
            }

            @Override
            public UserDirectory users() {
                return users;
            }

            @Override
            public PluginSettings settings() {
                return emptySettings;
            }

            @Override
            public BalanceCharger balanceCharger() {
                return charger;
            }

            @Override
            public PluginUi ui() {
                return noopUi;
            }

            @Override
            public PluginDatabase database() {
                return db;
            }

            @Override
            public ExchangeRateDirectory exchangeRates() {
                return new ExchangeRateDirectory() {
                    @Override
                    public String baseCurrency() {
                        return "USD";
                    }

                    @Override
                    public Optional<com.m000gg.plugin.api.query.fx.ExchangeRate> findRate(
                            String fromCurrency, String toCurrency) {
                        return Optional.empty();
                    }
                };
            }

            @Override
            public void registerExchangeRateProvider(ExchangeRateProvider provider) {
            }
        };
    }

    private static final class RecordingBalanceCharger implements BalanceCharger {
        private final ChargeResult result;
        private final List<ChargeRequest> requests = new ArrayList<>();

        private RecordingBalanceCharger(ChargeResult result) {
            this.result = result;
        }

        @Override
        public ChargeResult charge(ChargeRequest request) {
            requests.add(request);
            return result;
        }
    }

    private static final class RecordingPluginDatabase implements PluginDatabase {
        private final RowView singleRow;
        private final RowView subscriptionRow;
        private final List<String> executedSql = new ArrayList<>();
        private final List<Object[]> executedParams = new ArrayList<>();
        private int transactions;

        private RecordingPluginDatabase() {
            this(null, null);
        }

        private RecordingPluginDatabase(RowView singleRow) {
            this(singleRow, null);
        }

        private RecordingPluginDatabase(RowView singleRow, RowView subscriptionRow) {
            this.singleRow = singleRow;
            this.subscriptionRow = subscriptionRow;
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper, Object... params) {
            if (sql.contains("FROM subscription_charge")) {
                return List.of();
            }
            if (sql.contains("FROM subscription")) {
                return subscriptionRow == null ? List.of() : List.of(mapper.map(subscriptionRow));
            }
            if (singleRow == null) {
                return List.of();
            }
            return List.of(mapper.map(singleRow));
        }

        @Override
        public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... params) {
            if (sql.contains("FROM service")) {
                return singleRow == null ? Optional.empty() : Optional.ofNullable(mapper.map(singleRow));
            }
            if (sql.contains("FROM subscription_charge")) {
                return Optional.empty();
            }
            if (sql.contains("FROM subscription")) {
                return subscriptionRow == null ? Optional.empty() : Optional.ofNullable(mapper.map(subscriptionRow));
            }
            return Optional.empty();
        }

        @Override
        public int execute(String sql, Object... params) {
            executedSql.add(sql);
            executedParams.add(params);
            return 1;
        }

        @Override
        public <T> T inTransaction(Supplier<T> action) {
            transactions++;
            return action.get();
        }

        @Override
        public void inTransaction(Runnable action) {
            transactions++;
            action.run();
        }
    }

    private static final class StatefulClaimDatabase implements PluginDatabase {
        private final RowView serviceRow;
        private final Map<String, Object> subscriptionState;
        private Instant chargeClaimUntil;
        private final List<UUID> recordedChargeIds = new ArrayList<>();

        private StatefulClaimDatabase(RowView serviceRow, Map<String, Object> subscriptionState) {
            this.serviceRow = serviceRow;
            this.subscriptionState = subscriptionState;
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper, Object... params) {
            if (sql.contains("FROM subscription_charge")) {
                return List.of();
            }
            if (sql.contains("FROM subscription")) {
                return List.of(mapper.map(mapBackedRow(subscriptionState)));
            }
            if (sql.contains("FROM service")) {
                return List.of(mapper.map(serviceRow));
            }
            return List.of();
        }

        @Override
        public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... params) {
            if (sql.contains("FROM service")) {
                return Optional.ofNullable(mapper.map(serviceRow));
            }
            if (sql.contains("FROM subscription_charge")) {
                UUID ledgerEntryId = recordedChargeIds.isEmpty() ? null : recordedChargeIds.getFirst();
                return ledgerEntryId == null
                        ? Optional.empty()
                        : Optional.ofNullable(mapper.map(mapBackedRow(Map.of("id", ledgerEntryId))));
            }
            if (sql.contains("FROM subscription")) {
                return Optional.ofNullable(mapper.map(mapBackedRow(subscriptionState)));
            }
            return Optional.empty();
        }

        @Override
        public int execute(String sql, Object... params) {
            if (sql.contains("INSERT INTO subscription_charge")) {
                UUID ledgerId = (UUID) params[9];
                if (ledgerId != null) {
                    recordedChargeIds.add(ledgerId);
                }
                return 1;
            }
            if (sql.contains("SET charge_claim_until = ?")) {
                Instant claimUntil = (Instant) params[0];
                Instant now = (Instant) params[1];
                long expectedVersion = (Long) params[3];
                String excludedStatus = (String) params[4];
                Instant leaseCheck = (Instant) params[5];
                long currentVersion = (Long) subscriptionState.get("version");
                String currentStatus = (String) subscriptionState.get("status");
                boolean claimFree = chargeClaimUntil == null || !chargeClaimUntil.isAfter(leaseCheck);
                if (currentVersion != expectedVersion || excludedStatus.equals(currentStatus) || !claimFree) {
                    return 0;
                }
                chargeClaimUntil = claimUntil;
                subscriptionState.put("version", currentVersion + 1);
                subscriptionState.put("updated_at", now);
                return 1;
            }
            if (sql.contains("charge_claim_until = NULL")) {
                if (sql.contains("WHERE id = ? AND version = ? AND charge_claim_until IS NOT NULL")) {
                    long expectedVersion = (Long) params[2];
                    long currentVersion = (Long) subscriptionState.get("version");
                    if (chargeClaimUntil == null || currentVersion != expectedVersion) {
                        return 0;
                    }
                    chargeClaimUntil = null;
                    subscriptionState.put("version", currentVersion + 1);
                    return 1;
                }
                long expectedVersion = (Long) params[11];
                long currentVersion = (Long) subscriptionState.get("version");
                if (currentVersion != expectedVersion) {
                    return 0;
                }
                applySubscriptionUpdateParams(params, currentVersion);
                chargeClaimUntil = null;
                return 1;
            }
            if (sql.contains("UPDATE subscription")) {
                long expectedVersion = (Long) params[11];
                Instant nowCheck = (Instant) params[12];
                long currentVersion = (Long) subscriptionState.get("version");
                boolean claimFree = chargeClaimUntil == null || !chargeClaimUntil.isAfter(nowCheck);
                if (currentVersion != expectedVersion || !claimFree) {
                    return 0;
                }
                applySubscriptionUpdateParams(params, currentVersion);
                return 1;
            }
            return 1;
        }

        private void applySubscriptionUpdateParams(Object[] params, long currentVersion) {
            subscriptionState.put("status", params[0]);
            subscriptionState.put("started_at", params[1]);
            subscriptionState.put("min_term_ends_at", params[2]);
            subscriptionState.put("ends_at", params[3]);
            subscriptionState.put("anchor_at", params[4]);
            subscriptionState.put("periods_since_anchor", params[5]);
            subscriptionState.put("next_period_no", params[6]);
            subscriptionState.put("next_billing_at", params[7]);
            subscriptionState.put("cancel_at_period_end", params[8]);
            subscriptionState.put("version", currentVersion + 1);
        }

        @Override
        public <T> T inTransaction(Supplier<T> action) {
            return action.get();
        }

        @Override
        public void inTransaction(Runnable action) {
            action.run();
        }
    }
}
