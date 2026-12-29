package com.wxplatform.collector;

import java.util.Set;

/** WeRC HTTP error. Body snippets are truncated and never contain the token. */
public class WercApiException extends RuntimeException {

    /** Voice backfill codes that heal by retrying later (e.g. after playing in WeChat). */
    private static final Set<String> RETRYABLE_VOICE_CODES = Set.of(
            "VOICE_NOT_FOUND", "VOICE_MEDIA_DB_NOT_FOUND", "VOICE_CONTEXT_CHANGED");

    /** Voice backfill codes that will not heal by retrying the same request. */
    private static final Set<String> PERMANENT_VOICE_CODES = Set.of(
            "VOICE_DB_DECRYPT_FAILED", "VOICE_DB_SCHEMA_UNSUPPORTED",
            "VOICE_ANCHOR_MISMATCH", "VOICE_SILK_INVALID", "VOICE_SOURCE_AMBIGUOUS");

    private final int status;
    private final boolean retryable;
    private final String code;

    public WercApiException(int status, String message, boolean retryable) {
        this(status, message, retryable, null);
    }

    public WercApiException(int status, String message, boolean retryable, String code) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryable = code != null && RETRYABLE_VOICE_CODES.contains(code)
                || code == null && retryable
                || code != null && !PERMANENT_VOICE_CODES.contains(code) && retryable;
    }

    public int getStatus() { return status; }
    public boolean isRetryable() { return retryable; }
    /** Collector error code (e.g. VOICE_NOT_FOUND), or null when absent. */
    public String getCode() { return code; }
}
