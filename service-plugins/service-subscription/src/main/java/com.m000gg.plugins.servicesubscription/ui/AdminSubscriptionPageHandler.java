package com.m000gg.plugins.servicesubscription.ui;

import com.m000gg.plugin.api.query.fx.ExchangeRate;
import com.m000gg.plugin.api.query.fx.ExchangeRateDirectory;
import com.m000gg.plugin.api.ui.PluginPageHandler;
import com.m000gg.plugin.api.ui.PluginPageRequest;
import com.m000gg.plugin.api.ui.PluginPageResponse;
import com.m000gg.plugins.servicesubscription.application.SubscriptionService;
import com.m000gg.plugins.servicesubscription.domain.PluginId;
import com.m000gg.plugins.servicesubscription.domain.Service;
import com.m000gg.plugins.servicesubscription.domain.ServiceStatus;
import com.m000gg.plugins.servicesubscription.domain.Subscription;
import com.m000gg.plugins.servicesubscription.domain.SubscriptionStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.m000gg.plugins.servicesubscription.ui.HtmlSupport.formatInstant;
import static com.m000gg.plugins.servicesubscription.ui.HtmlSupport.formatMoney;
import static com.m000gg.plugins.servicesubscription.ui.HtmlSupport.formatRate;
import static com.m000gg.plugins.servicesubscription.ui.HtmlSupport.parseUuid;
import static com.m000gg.plugins.servicesubscription.ui.HtmlSupport.putBannerVars;
import static com.m000gg.plugins.servicesubscription.ui.HtmlSupport.resolveBaseCurrency;
import static com.m000gg.plugins.servicesubscription.ui.HtmlSupport.safeFindRate;

public final class AdminSubscriptionPageHandler implements PluginPageHandler {

    private static final String BASE_PATH = "/admin/plugins/" + PluginId.VALUE;
    private static final List<String> FX_PREVIEW_CURRENCIES = List.of("USD", "EUR", "UAH", "GBP", "PLN");
    private static final Map<String, String> SUCCESS_BANNERS = Map.of(
            "created", "{{i18n:admin.msg.created}}",
            "updated", "{{i18n:admin.msg.updated}}",
            "deleted", "{{i18n:admin.msg.deleted}}",
            "sub_canceled", "{{i18n:admin.msg.subCanceled}}"
    );
    private static final Map<String, String> ERROR_BANNERS = Map.of(
            "invalid_input", "{{i18n:msg.invalidInput}}"
    );

    private final SubscriptionService subscriptionService;
    private final ExchangeRateDirectory exchangeRates;

    public AdminSubscriptionPageHandler(SubscriptionService subscriptionService) {
        this(subscriptionService, null);
    }

    public AdminSubscriptionPageHandler(
            SubscriptionService subscriptionService,
            ExchangeRateDirectory exchangeRates
    ) {
        this.subscriptionService = Objects.requireNonNull(subscriptionService, "subscriptionService");
        this.exchangeRates = exchangeRates;
    }

    @Override
    public PluginPageResponse handle(PluginPageRequest request) {
        Objects.requireNonNull(request, "request");

        if ("GET".equalsIgnoreCase(request.method())) {
            return switch (request.path()) {
                case "/" -> renderCatalog(request);
                case "/services/edit" -> renderEditPage(request);
                default -> PluginPageResponse.notFound();
            };
        }

        if ("POST".equalsIgnoreCase(request.method())) {
            return switch (request.path()) {
                case "/services/create" -> handleCreate(request);
                case "/services/update" -> handleUpdate(request);
                case "/services/delete" -> handleDelete(request);
                case "/subscriptions/cancel" -> handleAdminCancelSubscription(request);
                default -> PluginPageResponse.notFound();
            };
        }

        return PluginPageResponse.notFound();
    }

    private PluginPageResponse renderCatalog(PluginPageRequest request) {
        List<Service> services = subscriptionService.listAllServices();
        List<Subscription> subscriptions = subscriptionService.listAllSubscriptions();

        Map<UUID, Service> servicesById = new HashMap<>();
        for (Service service : services) {
            servicesById.put(service.id(), service);
        }

        Set<UUID> subscriberIds = subscriptions.stream()
                .map(Subscription::subscriberId)
                .collect(Collectors.toSet());
        Map<UUID, String> emailsById = subscriptionService.findSubscriberEmails(subscriberIds);

        String baseCurrency = resolveBaseCurrency(exchangeRates);
        List<Map<String, Object>> serviceRows = services.stream()
                .map(service -> Map.<String, Object>of(
                        "id", service.id().toString(),
                        "name", service.name(),
                        "description", service.description(),
                        "price", formatMoney(service.price(), baseCurrency),
                        "minPeriods", service.minPeriods(),
                        "active", service.serviceStatus() == ServiceStatus.ACTIVE
                ))
                .toList();

        List<Map<String, Object>> subscriptionRows = subscriptions.stream()
                .map(sub -> toSubscriptionRow(sub, servicesById, emailsById))
                .toList();

        Map<String, Object> model = new HashMap<>();
        model.put("basePath", BASE_PATH);
        model.put("csrfParam", request.csrfParameterName());
        model.put("csrfToken", request.csrfToken());
        model.put("baseCurrency", baseCurrency != null ? baseCurrency : "");
        model.put("baseCurrencyLabel", baseCurrency != null ? baseCurrency : "—");
        model.put("baseCurrencySuffix", baseCurrency != null ? " (" + baseCurrency + ")" : "");
        putFxPreviewVars(model, baseCurrency);
        model.put("services", serviceRows);
        model.put("subscriptions", subscriptionRows);
        putBannerVars(model, request.parameter("status").orElse(null), SUCCESS_BANNERS, ERROR_BANNERS);

        return PluginPageResponse.html(
                "{{i18n:admin.title}}",
                HtmlTemplates.render("admin/catalog.html", model),
                List.of(request.assetsBasePath() + "/admin.css"),
                List.of()
        );
    }

    private void putFxPreviewVars(Map<String, Object> model, String baseCurrency) {
        Map<String, ExchangeRate> quotes = new LinkedHashMap<>();
        if (baseCurrency != null && exchangeRates != null) {
            for (String target : FX_PREVIEW_CURRENCIES) {
                if (target.equals(baseCurrency)) {
                    continue;
                }
                Optional<ExchangeRate> quote = safeFindRate(exchangeRates, baseCurrency, target);
                quote.ifPresent(rate -> quotes.put(target, rate));
            }
        }

        if (quotes.isEmpty()) {
            model.put("fxSource", "");
            model.put("fxUpdated", "");
            model.put("fxQuotes", List.of());
            return;
        }

        ExchangeRate sample = quotes.values().iterator().next();
        model.put("fxSource", sample.source() != null ? sample.source() : "");
        model.put("fxUpdated", sample.fetchedAt() != null ? formatInstant(sample.fetchedAt()) : "");

        List<Map<String, Object>> fxQuoteRows = new ArrayList<>(quotes.size());
        for (Map.Entry<String, ExchangeRate> entry : quotes.entrySet()) {
            fxQuoteRows.add(Map.of(
                    "currency", entry.getKey(),
                    "rate", formatRate(entry.getValue().rate())
            ));
        }
        model.put("fxQuotes", fxQuoteRows);
    }

    private static Map<String, Object> toSubscriptionRow(
            Subscription sub,
            Map<UUID, Service> servicesById,
            Map<UUID, String> emailsById
    ) {
        String shortId = sub.id().toString().substring(0, 8) + "…";
        String email = emailsById.get(sub.subscriberId());
        String subscriberLabel = email != null
                ? email
                : sub.subscriberId().toString().substring(0, 8) + "…";
        Service svc = servicesById.get(sub.serviceId());
        String serviceName = svc != null ? svc.name() : sub.serviceId().toString();

        Instant nextOrEnds = (sub.cancelAtPeriodEnd() || sub.status() == SubscriptionStatus.CANCELED)
                ? sub.endsAt()
                : sub.nextBillingAt();

        boolean canceling = sub.status() == SubscriptionStatus.ACTIVE && sub.cancelAtPeriodEnd();
        boolean canCancel = (sub.status() == SubscriptionStatus.ACTIVE && !sub.cancelAtPeriodEnd())
                || sub.status() == SubscriptionStatus.SUSPENDED;

        return Map.ofEntries(
                Map.entry("id", sub.id().toString()),
                Map.entry("shortId", shortId),
                Map.entry("subscriberId", sub.subscriberId().toString()),
                Map.entry("subscriberLabel", subscriberLabel),
                Map.entry("serviceName", serviceName),
                Map.entry("isCanceled", sub.status() == SubscriptionStatus.CANCELED),
                Map.entry("statusBadgeClass", subscriptionBadgeClass(sub.status())),
                Map.entry("statusI18n", subscriptionStatusI18n(sub.status())),
                Map.entry("canceling", canceling),
                Map.entry("startedAt", formatInstant(sub.startedAt())),
                Map.entry("nextOrEnds", formatInstant(nextOrEnds)),
                Map.entry("minTermEndsAt", formatInstant(sub.minTermEndsAt())),
                Map.entry("nextPeriodNo", sub.nextPeriodNo()),
                Map.entry("canCancel", canCancel)
        );
    }

    private PluginPageResponse renderEditPage(PluginPageRequest request) {
        UUID serviceId;
        try {
            serviceId = parseUuid(request.parameter("id").orElse(null));
        } catch (IllegalArgumentException e) {
            return PluginPageResponse.notFound();
        }

        Service service = subscriptionService.findService(serviceId).orElse(null);
        if (service == null || service.serviceStatus() == ServiceStatus.DELETED) {
            return PluginPageResponse.notFound();
        }

        String baseCurrency = resolveBaseCurrency(exchangeRates);
        Map<String, Object> model = new HashMap<>();
        model.put("basePath", BASE_PATH);
        model.put("csrfParam", request.csrfParameterName());
        model.put("csrfToken", request.csrfToken());
        model.put("baseCurrencySuffix", baseCurrency != null ? " (" + baseCurrency + ")" : "");
        model.put("serviceId", service.id().toString());
        model.put("serviceName", service.name());
        model.put("serviceDescription", service.description());
        model.put("servicePrice", formatMoney(service.price(), baseCurrency));
        model.put("minPeriods", service.minPeriods());
        putBannerVars(model, request.parameter("status").orElse(null), SUCCESS_BANNERS, ERROR_BANNERS);

        return PluginPageResponse.html(
                "{{i18n:admin.edit.heading}}",
                HtmlTemplates.render("admin/edit.html", model),
                List.of(request.assetsBasePath() + "/admin.css"),
                List.of()
        );
    }

    private PluginPageResponse handleCreate(PluginPageRequest request) {
        try {
            String name = request.parameter("name").orElse("");
            String description = request.parameter("description").orElse("");
            BigDecimal price = new BigDecimal(request.parameter("price").orElse("").trim());
            int minPeriods = Integer.parseInt(request.parameter("minPeriods").orElse("0").trim());

            subscriptionService.createService(name, description, price, minPeriods, Instant.now());
            return PluginPageResponse.redirect("/?status=created");
        } catch (IllegalArgumentException e) {
            return PluginPageResponse.redirect("/?status=invalid_input");
        }
    }

    private PluginPageResponse handleUpdate(PluginPageRequest request) {
        UUID serviceId = null;
        try {
            serviceId = parseUuid(request.parameter("id").orElse(null));
            String name = request.parameter("name").orElse("");
            String description = request.parameter("description").orElse("");
            int minPeriods = Integer.parseInt(request.parameter("minPeriods").orElse("0").trim());

            subscriptionService.updateService(serviceId, name, description, minPeriods, Instant.now());
            return PluginPageResponse.redirect("/?status=updated");
        } catch (IllegalArgumentException | IllegalStateException e) {
            if (serviceId != null) {
                return PluginPageResponse.redirect("/services/edit?id=" + serviceId + "&status=invalid_input");
            }
            return PluginPageResponse.redirect("/?status=invalid_input");
        }
    }

    private PluginPageResponse handleDelete(PluginPageRequest request) {
        try {
            UUID serviceId = parseUuid(request.parameter("id").orElse(null));
            subscriptionService.deleteService(serviceId, Instant.now());
            return PluginPageResponse.redirect("/?status=deleted");
        } catch (IllegalArgumentException | IllegalStateException e) {
            return PluginPageResponse.redirect("/?status=invalid_input");
        }
    }

    private PluginPageResponse handleAdminCancelSubscription(PluginPageRequest request) {
        try {
            UUID subscriptionId = parseUuid(request.parameter("subscriptionId").orElse(null));
            subscriptionService.cancelSubscription(subscriptionId, Instant.now());
            return PluginPageResponse.redirect("/?status=sub_canceled");
        } catch (IllegalArgumentException | IllegalStateException e) {
            return PluginPageResponse.redirect("/?status=invalid_input");
        }
    }

    private static String subscriptionBadgeClass(SubscriptionStatus status) {
        return switch (status) {
            case ACTIVE -> "status-active";
            case SUSPENDED -> "status-suspended";
            case CANCELED -> "status-inactive";
        };
    }

    private static String subscriptionStatusI18n(SubscriptionStatus status) {
        return switch (status) {
            case ACTIVE -> "{{i18n:status.sub.active}}";
            case SUSPENDED -> "{{i18n:status.sub.suspended}}";
            case CANCELED -> "{{i18n:status.sub.canceled}}";
        };
    }
}
