package com.example.tomato.ratelimit;

import com.example.tomato.auth.AuthenticatedUser;
import com.example.tomato.common.ErrorResponse;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Enforces Redis-backed API rate limits inside Spring Security's filter chain
 * after JWT authentication so per-user limits work accurately even behind shared NAT/IPs.
 */
public class ApiRateLimitFilter extends OncePerRequestFilter {

    private static final Pattern RIDER_OFFERS_PATH = Pattern.compile("^/api/riders/[^/]+/offers$");
    private static final Pattern RIDER_LOCATION_PATH = Pattern.compile("^/api/riders/[^/]+/location$");

    private final RateLimitService rateLimitService;
    private final ObjectMapper objectMapper;

    public ApiRateLimitFilter(RateLimitService rateLimitService, ObjectMapper objectMapper) {
        this.rateLimitService = rateLimitService;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        if (!rateLimitService.isEnabled()) {
            filterChain.doFilter(request, response);
            return;
        }

        RuleMatch rule = matchRule(request);
        if (rule == null) {
            filterChain.doFilter(request, response);
            return;
        }

        RateLimitService.RateLimitDecision decision =
                rateLimitService.checkLimit(rule.bucket(), rule.subjectKey(), rule.limit());
        if (!decision.allowed()) {
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setHeader("Retry-After", String.valueOf(decision.retryAfterSeconds()));
            response.setHeader("X-RateLimit-Remaining", "0");
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            ErrorResponse body = ErrorResponse.of(
                    "RATE_LIMIT_EXCEEDED",
                    "Too many requests. Please retry later.",
                    Map.of("retry_after_seconds", decision.retryAfterSeconds())
            );
            response.getWriter().write(objectMapper.writeValueAsString(body));
            return;
        }

        response.setHeader("X-RateLimit-Remaining", String.valueOf(decision.remaining()));
        filterChain.doFilter(request, response);
    }

    private RuleMatch matchRule(HttpServletRequest request) {
        String method = request.getMethod();
        String path = request.getRequestURI();

        if ("POST".equalsIgnoreCase(method)) {
            if ("/api/auth/login".equals(path) || "/api/auth/register".equals(path)) {
                return new RuleMatch("auth", "ip:" + rateLimitService.resolveClientIp(request),
                        rateLimitService.getAuthLimit());
            }
            if ("/api/eval/actors".equals(path)) {
                return new RuleMatch("eval", "ip:" + rateLimitService.resolveClientIp(request),
                        rateLimitService.getEvalLimit());
            }
            if ("/api/orders".equals(path)) {
                String subject = resolveAuthenticatedSubjectOrNull();
                return subject != null
                        ? new RuleMatch("orders", subject, rateLimitService.getOrdersLimit())
                        : null;
            }
            if ("/api/support/ask".equals(path)) {
                String subject = resolveAuthenticatedSubjectOrNull();
                return subject != null
                        ? new RuleMatch("support", subject, rateLimitService.getSupportLimit())
                        : null;
            }
            if (RIDER_LOCATION_PATH.matcher(path).matches()) {
                String subject = resolveAuthenticatedSubjectOrNull();
                return subject != null
                        ? new RuleMatch("rider_location", subject, rateLimitService.getRiderLocationLimit())
                        : null;
            }
        } else if ("GET".equalsIgnoreCase(method) && RIDER_OFFERS_PATH.matcher(path).matches()) {
            String subject = resolveAuthenticatedSubjectOrNull();
            return subject != null
                    ? new RuleMatch("rider_offers", subject, rateLimitService.getRiderOffersLimit())
                    : null;
        }
        return null;
    }

    private String resolveAuthenticatedSubjectOrNull() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof AuthenticatedUser user) {
            return "user:" + user.userId();
        }
        return null;
    }

    private record RuleMatch(String bucket, String subjectKey, int limit) {
    }
}
