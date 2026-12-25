package com.example.tomato.support;

public class AiProviderException extends RuntimeException {

    private final int statusCode;
    private final Long retryAfterSeconds;
    private final boolean retryable;
    private final boolean timeout;

    public AiProviderException(String message) {
        this(message, null, 0, null, false, false);
    }

    public AiProviderException(String message, Throwable cause) {
        this(message, cause, 0, null, false, false);
    }

    public AiProviderException(
            String message,
            Throwable cause,
            int statusCode,
            Long retryAfterSeconds,
            boolean retryable,
            boolean timeout) {
        super(message, cause);
        this.statusCode = statusCode;
        this.retryAfterSeconds = retryAfterSeconds;
        this.retryable = retryable;
        this.timeout = timeout;
    }

    public int getStatusCode() {
        return statusCode;
    }

    public Long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }

    public boolean isRetryable() {
        return retryable;
    }

    public boolean isTimeout() {
        return timeout;
    }
}
