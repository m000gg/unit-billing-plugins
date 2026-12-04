package com.m000gg.plugins.servicesubscription.ui;

import com.m000gg.plugin.api.ui.PluginPageHandler;
import com.m000gg.plugin.api.ui.PluginPageRequest;
import com.m000gg.plugin.api.ui.PluginPageResponse;
import com.m000gg.plugins.servicesubscription.application.SubscriptionService;
import com.m000gg.plugins.servicesubscription.domain.PluginId;
import com.m000gg.plugins.servicesubscription.domain.Service;
import com.m000gg.plugins.servicesubscription.domain.Subscription;
import com.m000gg.plugins.servicesubscription.domain.SubscriptionCharge;
import com.m000gg.plugins.servicesubscription.domain.SubscriptionChargeStatus;
import com.m000gg.plugins.servicesubscription.domain.SubscriptionStatus;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static com.m000gg.plugins.servicesubscription.ui.HtmlSupport.formatInstant;
import static com.m000gg.plugins.servicesubscription.ui.HtmlSupport.formatPrice;
import static com.m000gg.plugins.servicesubscription.ui.HtmlSupport.parseUuid;
import static com.m000gg.plugins.servicesubscription.ui.HtmlSupport.putBannerVars;

public final class ClientSubscriptionPageHandler implements PluginPageHandler {

    private static final String BASE_PATH = "/client/plugins/" + PluginId.VALUE;
    private static final Map<String, String> SUCCESS_BANNERS = Map.of(
            "activated", "{{i18n:client.msg.activated}}",
            "canceled", "{{i18n:client.msg.canceled}}"
    );
    private static final Map<String, String> ERROR_BANNERS = Map.of(
            "insufficient_funds", "{{i18n:client.msg.insufficientFunds}}",
            "terms_required", "{{i18n:client.msg.termsRequired}}",
            "error", "{{i18n:msg.invalidInput}}"
    );

    private final SubscriptionService subscriptionService;

    public ClientSubscriptionPageHandler(SubscriptionService subscriptionService) {
        this.subscriptionService = Objects.requireNonNull(subscriptionService, "subscriptionService");
    }

    @Override
    public PluginPageResponse handle(PluginPageRequest request) {
        Objects.requireNonNull(request, "request");

        if ("GET".equalsIgnoreCase(request.method())) {
            return switch (request.path()) {
                case "/" -> renderHome(request);
                case "/charges" -> renderCharges(request);
                default -> PluginPageResponse.notFound();
            };
        }

        if ("POST".equalsIgnoreCase(request.method())) {
            return switch (request.path()) {
                case "/subscribe" -> handleSubscribe(request);
                case "/cancel" -> handleCancel(request);
                default -> PluginPageResponse.notFound();
            };
        }

        return PluginPageResponse.notFound();
    }

    private PluginPageResponse renderHome(PluginPageRequest request) {
        UUID subscriberId = request.userId();
        List<Service> allServices = subscriptionService.listAllServices();
        List<Service> activeServices = subscriptionService.listActiveServices();
        List<Subscription> subscriptions = subscriptionService.findSubscriptionsBySubscriber(subscriberId);

        Map<UUID, Service> servicesById = new HashMap<>();
        for (Service service : allServices) {
            servicesById.put(service.id(), service);
        }

        Map<UUID, Subscription> liveByServiceId = new HashMap<>();
        for (Subscription subscription : subscriptions) {
            if (subscription.status() != SubscriptionStatus.CANCELED) {
                liveByServiceId.put(subscription.serviceId(), subscription);
            }
        }

        List<Map<String, Object>> subscriptionCards = subscriptions.stream()
                .map(sub -> toSubscriptionCard(sub, servicesById.get(sub.serviceId())))
                .toList();

        List<Map<String, Object>> catalogCards = activeServices.stream()
                .map(service -> toCatalogCard(service, liveByServiceId.get(service.id())))
                .toList();

        Map<String, Object> model = new HashMap<>();
        model.put("basePath", BASE_PATH);
        model.put("csrfParam", request.csrfParameterName());
        model.put("csrfToken", request.csrfToken());
        model.put("subscriptions", subscriptionCards);
        model.put("catalog", catalogCards);
        putBannerVars(model, request.parameter("status").orElse(null), SUCCESS_BANNERS, ERROR_BANNERS);

        return PluginPageResponse.html(
                "{{i18n:client.title}}",
                HtmlTemplates.render("client/home.html", model),
                List.of(request.assetsBasePath() + "/client.css"),
                List.of()
        );
    }

    private static Map<String, Object> toSubscriptionCard(Subscription sub, Service svc) {
        String serviceName = svc != null ? svc.name() : sub.serviceId().toString();
        String priceText = svc != null ? formatPrice(svc.price()) : "—";
        int svcMinPeriods = svc != null ? svc.minPeriods() : 0;

        boolean isActive = sub.status() == SubscriptionStatus.ACTIVE;
        boolean isSuspended = sub.status() == SubscriptionStatus.SUSPENDED;
        boolean hasMinTerm = sub.minTermEndsAt() != null
                && sub.startedAt() != null
                && sub.minTermEndsAt().isAfter(sub.startedAt());
        Instant metaDate = sub.cancelAtPeriodEnd() ? sub.endsAt() : sub.nextBillingAt();

        return Map.ofEntries(
                Map.entry("id", sub.id().toString()),
                Map.entry("serviceId", sub.serviceId().toString()),
                Map.entry("serviceName", serviceName),
                Map.entry("priceText", priceText),
                Map.entry("badgeClass", statusBadgeClass(sub.status())),
                Map.entry("statusI18n", statusI18n(sub.status())),
                Map.entry("isActive", isActive),
                Map.entry("cancelAtPeriodEnd", sub.cancelAtPeriodEnd()),
                Map.entry("metaDate", formatInstant(metaDate)),
                Map.entry("hasMinTerm", hasMinTerm),
                Map.entry("minTermEndsAt", formatInstant(sub.minTermEndsAt())),
                Map.entry("isSuspended", isSuspended),
                Map.entry("endedAt", formatInstant(sub.endsAt())),
                Map.entry("canCancel", isActive && !sub.cancelAtPeriodEnd()),
                Map.entry("svcHasMinTerm", svcMinPeriods > 0),
                Map.entry("svcMinPeriods", svcMinPeriods)
        );
    }

    private static Map<String, Object> toCatalogCard(Service service, Subscription existingLive) {
        return Map.of(
                "id", service.id().toString(),
                "name", service.name(),
                "description", service.description(),
                "price", formatPrice(service.price()),
                "hasMinTerm", service.minPeriods() > 0,
                "minPeriods", service.minPeriods(),
                "alreadyActive", existingLive != null && existingLive.status() == SubscriptionStatus.ACTIVE,
                "isRetry", existingLive != null
        );
    }

    private PluginPageResponse renderCharges(PluginPageRequest request) {
        UUID subscriptionId;
        try {
            subscriptionId = parseUuid(request.parameter("subscriptionId").orElse(null));
        } catch (IllegalArgumentException e) {
            return PluginPageResponse.notFound();
        }

        Subscription subscription = subscriptionService.findSubscription(subscriptionId).orElse(null);
        if (subscription == null) {
            return PluginPageResponse.notFound();
        }
        if (!subscription.subscriberId().equals(request.userId())) {
            return PluginPageResponse.forbidden();
        }

        String serviceName = subscriptionService.findService(subscription.serviceId())
                .map(Service::name)
                .orElse(subscription.serviceId().toString());
        List<SubscriptionCharge> charges = subscriptionService.findChargesBySubscription(subscriptionId);

        List<Map<String, Object>> chargeRows = charges.stream()
                .map(charge -> Map.<String, Object>of(
                        "periodNo", charge.periodNo(),
                        "amount", formatPrice(charge.amount()),
                        "success", charge.status() == SubscriptionChargeStatus.SUCCESS,
                        "attemptedAt", formatInstant(charge.attemptedAt())
                ))
                .toList();

        String body = HtmlTemplates.render("client/charges.html", Map.of(
                "serviceName", serviceName,
                "basePath", BASE_PATH,
                "charges", chargeRows
        ));

        return PluginPageResponse.html(
                "{{i18n:client.charges.heading}}",
                body,
                List.of(request.assetsBasePath() + "/client.css"),
                List.of()
        );
    }

    private PluginPageResponse handleSubscribe(PluginPageRequest request) {
        if (!"true".equals(request.parameter("termsAccepted").orElse(""))) {
            return PluginPageResponse.redirect("/?status=terms_required");
        }

        try {
            UUID serviceId = parseUuid(request.parameter("serviceId").orElse(null));
            Subscription subscription = subscriptionService.subscribeAndActivate(
                    request.userId(),
                    serviceId,
                    Instant.now()
            );
            if (subscription.status() == SubscriptionStatus.ACTIVE) {
                return PluginPageResponse.redirect("/?status=activated");
            }
            return PluginPageResponse.redirect("/?status=insufficient_funds");
        } catch (IllegalArgumentException | IllegalStateException e) {
            return PluginPageResponse.redirect("/?status=error");
        }
    }

    private PluginPageResponse handleCancel(PluginPageRequest request) {
        try {
            UUID subscriptionId = parseUuid(request.parameter("subscriptionId").orElse(null));
            Subscription subscription = subscriptionService.findSubscription(subscriptionId).orElse(null);
            if (subscription == null) {
                return PluginPageResponse.notFound();
            }
            if (!subscription.subscriberId().equals(request.userId())) {
                return PluginPageResponse.forbidden();
            }
            subscriptionService.cancelSubscription(subscriptionId, Instant.now());
            return PluginPageResponse.redirect("/?status=canceled");
        } catch (IllegalArgumentException | IllegalStateException e) {
            return PluginPageResponse.redirect("/?status=error");
        }
    }

    private static String statusBadgeClass(SubscriptionStatus status) {
        return switch (status) {
            case ACTIVE -> "sub-client__badge--active";
            case SUSPENDED -> "sub-client__badge--suspended";
            case CANCELED -> "sub-client__badge--canceled";
        };
    }

    private static String statusI18n(SubscriptionStatus status) {
        return switch (status) {
            case ACTIVE -> "{{i18n:status.sub.active}}";
            case SUSPENDED -> "{{i18n:status.sub.suspended}}";
            case CANCELED -> "{{i18n:status.sub.canceled}}";
        };
    }
}
