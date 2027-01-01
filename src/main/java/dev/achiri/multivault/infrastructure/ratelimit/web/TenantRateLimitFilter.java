package dev.achiri.multivault.infrastructure.ratelimit.web;

import dev.achiri.multivault.infrastructure.ratelimit.config.RateLimitProperties;
import dev.achiri.multivault.infrastructure.ratelimit.handler.JsonErrorWriter;
import dev.achiri.multivault.infrastructure.ratelimit.listener.RateLimitMetricsListener;
import dev.achiri.multivault.infrastructure.ratelimit.model.BucketSpec;
import dev.achiri.multivault.infrastructure.ratelimit.model.RateLimitDecision;
import dev.achiri.multivault.infrastructure.ratelimit.model.RateLimitRule;
import dev.achiri.multivault.infrastructure.ratelimit.model.RateLimitScope;
import dev.achiri.multivault.infrastructure.ratelimit.spi.RateLimiter;
import dev.achiri.multivault.plan.service.TenantPlanLimitService;
import jakarta.servlet.http.HttpServletRequest;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public class TenantRateLimitFilter extends RateLimitFilter {

    static final String PLAN_REQUESTS_RULE_ID = "plan-requests";
    private static final Duration PLAN_REFILL_PERIOD = Duration.ofMinutes(1);
    private static final String PLAN_LIMIT_ATTRIBUTE = TenantRateLimitFilter.class.getName() + ".planLimit";
    private static final int UNLIMITED = -1;

    private final TenantRateLimitKeyResolver keyResolver;
    private final TenantPlanLimitService planLimitService;

    public TenantRateLimitFilter(
            RateLimitRuleMatcher ruleMatcher,
            RateLimiter rateLimiter,
            TenantRateLimitKeyResolver keyResolver,
            TenantPlanLimitService planLimitService,
            RateLimitMetricsListener metrics,
            JsonErrorWriter jsonErrorWriter,
            RateLimitProperties properties) {
        super(ruleMatcher, rateLimiter, keyResolver, metrics, jsonErrorWriter,
                Set.of(RateLimitScope.TENANT, RateLimitScope.API_KEY), properties);
        this.keyResolver = keyResolver;
        this.planLimitService = planLimitService;
    }

    @Override
    protected List<RateLimitRule> additionalRules(HttpServletRequest request) {
        return tenantId(request)
                .map(tenantId -> resolvePlanLimit(request, tenantId))
                .filter(limit -> limit > 0)
                .map(limit -> new RateLimitRule(
                        PLAN_REQUESTS_RULE_ID,
                        ignored -> true,
                        List.of(RateLimitScope.TENANT),
                        new BucketSpec(limit, limit, PLAN_REFILL_PERIOD)))
                .map(List::of)
                .orElse(List.of());
    }

    @Override
    protected Optional<RateLimitDecision> rejectBeforeRules(HttpServletRequest request) {
        return tenantId(request)
                .map(tenantId -> resolvePlanLimit(request, tenantId))
                .filter(limit -> limit == 0)
                .map(limit -> RateLimitDecision.rejected(
                        PLAN_REQUESTS_RULE_ID, RateLimitScope.TENANT, 0,
                        PLAN_REFILL_PERIOD, PLAN_REFILL_PERIOD));
    }

    private Optional<UUID> tenantId(HttpServletRequest request) {
        return keyResolver.resolve(request, RateLimitScope.TENANT).map(UUID::fromString);
    }

    private int resolvePlanLimit(HttpServletRequest request, UUID tenantId) {
        Object cached = request.getAttribute(PLAN_LIMIT_ATTRIBUTE);
        if (cached instanceof Integer limit) {
            return limit;
        }
        Integer configured = planLimitService.findRequestsPerMinute(tenantId);
        int limit = configured == null ? UNLIMITED : configured;
        request.setAttribute(PLAN_LIMIT_ATTRIBUTE, limit);
        return limit;
    }
}
