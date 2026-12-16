package com.wxplatform.collector;

/** WeRC HTTP error. Body snippets are truncated and never contain the token. */
public class WercApiException extends RuntimeException {

    private final int status;
    private final boolean retryable;

    public WercApiException(int status, String message, boolean retryable) {
        super(message);
        this.status = status;
        this.retryable = retryable;
    }

    public int getStatus() { return status; }
    public boolean isRetryable() { return retryable; }
}
