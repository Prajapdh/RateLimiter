package com.daksh.RateLimiter.web;

import com.daksh.RateLimiter.config.RateLimiterProperties.ApiKey;
import com.daksh.RateLimiter.limiter.BucketStore.LimitType;
import com.daksh.RateLimiter.limiter.RateLimitService;
import com.daksh.RateLimiter.limiter.RateLimitService.Decision;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Instant;
import java.util.Optional;

/**
 * Rate-limiting middleware. Runs after handler mapping, so the matched route pattern (e.g. /api/orders/{id})
 * is known, and before the controller. Returning false stops the request before any application logic runs.
 */
public class RateLimitInterceptor implements HandlerInterceptor {

    public static final String API_KEY_HEADER = "X-API-Key";
    public static final String LIMIT_HEADER = "X-RateLimit-Limit";
    public static final String REMAINING_HEADER = "X-RateLimit-Remaining";
    /** Used when no route matched (e.g. a 404), so random URLs cannot create unlimited buckets. */
    static final String UNMATCHED_ROUTE = "<unmatched>";

    private final RateLimitService service;
    private final JsonMapper jsonMapper;

    public RateLimitInterceptor(RateLimitService service, JsonMapper jsonMapper) {
        this.service = service;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        String apiKey = request.getHeader(API_KEY_HEADER);
        Optional<ApiKey> client = service.resolve(apiKey);
        if (client.isEmpty()) {
            String message = (apiKey == null || apiKey.isBlank()) ? "Missing " + API_KEY_HEADER + " header" : "Invalid API key";
            writeError(response, request, HttpStatus.UNAUTHORIZED, message, null, null);
            return false;
        }

        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        String route = pattern != null ? pattern.toString() : UNMATCHED_ROUTE;

        Decision decision = service.check(client.get(), request.getMethod(), route);
        response.setHeader(LIMIT_HEADER, Long.toString(decision.limit()));
        response.setHeader(REMAINING_HEADER, Long.toString(decision.remaining()));
        if (decision.allowed()) {
            return true;
        }

        response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(decision.retryAfterSeconds()));
        String message = decision.limitedBy() == LimitType.ORG
                ? "Organization rate limit exceeded. Retry after " + decision.retryAfterSeconds() + " second(s)."
                : "Rate limit exceeded for " + request.getMethod() + " " + route + ". Retry after "
                  + decision.retryAfterSeconds() + " second(s).";
        writeError(response, request, HttpStatus.TOO_MANY_REQUESTS, message, decision.limitedBy(),
                decision.retryAfterSeconds());
        return false;
    }

    private void writeError(HttpServletResponse response, HttpServletRequest request, HttpStatus status,
                            String message, LimitType limitType, Long retryAfterSeconds) throws IOException {
        ErrorResponse body = new ErrorResponse(
                status.value(),
                status.getReasonPhrase(),
                message,
                limitType != null ? limitType.name() : null,
                retryAfterSeconds,
                request.getRequestURI(),
                request.getMethod(),
                Instant.now().toString());
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(jsonMapper.writeValueAsString(body));
    }
}
