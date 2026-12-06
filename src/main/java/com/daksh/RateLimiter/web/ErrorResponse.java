package com.daksh.RateLimiter.web;

import com.fasterxml.jackson.annotation.JsonInclude;

/** JSON body for 401 and 429 responses. Null fields are omitted. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ErrorResponse(
        int status,
        String error,
        String message,
        String limitType,
        Long retryAfterSeconds,
        String path,
        String method,
        String timestamp) {
}
