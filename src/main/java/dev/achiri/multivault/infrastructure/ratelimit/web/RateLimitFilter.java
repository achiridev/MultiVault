package dev.achiri.multivault.infrastructure.ratelimit.web;

import dev.achiri.multivault.infrastructure.ratelimit.config.RateLimitProperties;
import dev.achiri.multivault.infrastructure.ratelimit.handler.JsonErrorWriter;
import dev.achiri.multivault.infrastructure.ratelimit.listener.RateLimitMetricsListener;
import dev.achiri.multivault.infrastructure.ratelimit.model.RateLimitDecision;
import dev.achiri.multivault.infrastructure.ratelimit.model.RateLimitRule;
import dev.achiri.multivault.infrastructure.ratelimit.model.RateLimitScope;
import dev.achiri.multivault.infrastructure.ratelimit.spi.RateLimitKeyResolver;
import dev.achiri.multivault.infrastructure.ratelimit.spi.RateLimiter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Slf4j
@RequiredArgsConstructor(access = AccessLevel.PROTECTED)
public class RateLimitFilter extends OncePerRequestFilter {

    static final String LIMIT_HEADER = "RateLimit-Limit";
    static final String REMAINING_HEADER = "RateLimit-Remaining";
    static final String RESET_HEADER = "RateLimit-Reset";
    static final String RETRY_AFTER_HEADER = "Retry-After";

    private final RateLimitRuleMatcher ruleMatcher;
    private final RateLimiter rateLimiter;
    private final RateLimitKeyResolver keyResolver;
    private final RateLimitMetricsListener metrics;
    private final JsonErrorWriter jsonErrorWriter;
    private final Set<RateLimitScope> handledScopes;
    private final RateLimitProperties properties;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !properties.enabled();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {

        Optional<RateLimitDecision> earlyRejection = rejectBeforeRules(request);
        if (earlyRejection.isPresent()) {
            reject(request, response, earlyRejection.get());
            return;
        }
        List<RateLimitRule> matched = new ArrayList<>(ruleMatcher.findAll(request));
        matched.addAll(additionalRules(request));
        List<RateLimitRule> applicable = matched.stream()
                .filter(rule -> rule.scopes().stream().anyMatch(handledScopes::contains))
                .toList();
        List<RateLimitDecision> allowed = new ArrayList<>();
        for (RateLimitRule rule : applicable) {
            Optional<RateLimitDecision> rejection = decide(request, rule, allowed);
            if (rejection.isPresent()) {
                reject(request, response, rejection.get());
                return;
            }
        }
        mostRestrictive(allowed).ifPresent(decision -> writeRateLimitHeaders(response, decision));
        filterChain.doFilter(request, response);
    }

    protected Optional<RateLimitDecision> rejectBeforeRules(HttpServletRequest request) {
        return Optional.empty();
    }

    protected List<RateLimitRule> additionalRules(HttpServletRequest request) {
        return List.of();
    }

    private Optional<RateLimitDecision> decide(
            HttpServletRequest request, RateLimitRule rule, List<RateLimitDecision> allowed) {
        for (RateLimitScope scope : rule.scopes()) {
            Optional<String> key = keyResolver.resolve(request, scope);
            if (key.isEmpty()) {
                continue;
            }
            RateLimitDecision decision = rateLimiter.consume(key.get(), scope, rule.id(), rule.spec());
            if (!decision.allowed()) {
                return Optional.of(decision);
            }
            metrics.recordConsumed(rule.id());
            if (decision.limit() > 0) {
                allowed.add(decision);
            }
        }
        return Optional.empty();
    }

    private Optional<RateLimitDecision> mostRestrictive(List<RateLimitDecision> decisions) {
        RateLimitDecision selected = null;
        for (RateLimitDecision candidate : decisions) {
            if (selected == null || isMoreRestrictive(candidate, selected)) {
                selected = candidate;
            }
        }
        return Optional.ofNullable(selected);
    }

    private boolean isMoreRestrictive(RateLimitDecision candidate, RateLimitDecision current) {
        long candidateRemaining = candidate.remaining() * current.limit();
        long currentRemaining = current.remaining() * candidate.limit();
        if (candidateRemaining != currentRemaining) {
            return candidateRemaining < currentRemaining;
        }
        return candidate.reset().compareTo(current.reset()) > 0;
    }

    private void reject(HttpServletRequest request, HttpServletResponse response, RateLimitDecision decision)
            throws IOException {

        metrics.recordRejected(decision.ruleId());
        writeRateLimitHeaders(response, decision);
        response.setHeader(RETRY_AFTER_HEADER, String.valueOf(decision.retryAfterSeconds()));
        log.warn("Request rechazado por rate limiting rule={} scope={} method={} path={}",
                decision.ruleId(), decision.scope(), request.getMethod(), request.getRequestURI());
        jsonErrorWriter.write(response, HttpStatus.TOO_MANY_REQUESTS.value(),
                "Demasiadas solicitudes. Reintenta más tarde.");
    }

    private void writeRateLimitHeaders(HttpServletResponse response, RateLimitDecision decision) {
        response.setHeader(LIMIT_HEADER, String.valueOf(decision.limit()));
        response.setHeader(REMAINING_HEADER, String.valueOf(decision.remaining()));
        response.setHeader(RESET_HEADER, String.valueOf(decision.resetSeconds()));
    }
}