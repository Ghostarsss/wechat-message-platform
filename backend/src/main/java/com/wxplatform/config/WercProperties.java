package com.wxplatform.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * WeRC connection settings. The token must come from configuration /
 * environment variables only; it is never logged.
 */
@ConfigurationProperties(prefix = "werc")
public class WercProperties {

    /** Direct collection on/off. Off = only receive collector pushes. */
    private boolean enabled = true;
    private String baseUrl = "http://127.0.0.1:5031";
    private String accountId = "";
    private String token = "";
    /** SSE or POLLING. */
    private String mode = "SSE";
    /** Allow this backend to send approved outbox messages through WeRC. */
    private boolean sendEnabled = false;
    /** Used only when no cursor row exists yet. */
    private long initialPosition = 0;
    /** 来源安装实例。重装桌面端且消息位置从头开始时，换一个新名称。 */
    private String sourceInstance = "default";

    private final Reconnect reconnect = new Reconnect();
    private final Polling polling = new Polling();
    private final Media media = new Media();

    public boolean isConfigured() {
        return baseUrl != null && !baseUrl.isBlank()
                && accountId != null && !accountId.isBlank()
                && token != null && !token.isBlank();
    }

    public boolean isPollingMode() {
        return "POLLING".equalsIgnoreCase(mode);
    }

    public String normalizedBaseUrl() {
        String url = baseUrl == null ? "" : baseUrl.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
    public String getAccountId() { return accountId; }
    public void setAccountId(String accountId) { this.accountId = accountId; }
    public String getToken() { return token; }
    public void setToken(String token) { this.token = token; }
    public String getMode() { return mode; }
    public void setMode(String mode) { this.mode = mode; }
    public boolean isSendEnabled() { return sendEnabled; }
    public void setSendEnabled(boolean sendEnabled) { this.sendEnabled = sendEnabled; }
    public long getInitialPosition() { return initialPosition; }
    public void setInitialPosition(long initialPosition) { this.initialPosition = initialPosition; }
    public String getSourceInstance() { return sourceInstance; }
    public void setSourceInstance(String sourceInstance) { this.sourceInstance = sourceInstance; }
    public Reconnect getReconnect() { return reconnect; }
    public Polling getPolling() { return polling; }
    public Media getMedia() { return media; }

    public static class Reconnect {
        private long initialDelaySeconds = 2;
        private long maxDelaySeconds = 60;
        public long getInitialDelaySeconds() { return initialDelaySeconds; }
        public void setInitialDelaySeconds(long v) { this.initialDelaySeconds = v; }
        public long getMaxDelaySeconds() { return maxDelaySeconds; }
        public void setMaxDelaySeconds(long v) { this.maxDelaySeconds = v; }
    }

    public static class Polling {
        private long intervalSeconds = 3;
        private int limit = 100;
        public long getIntervalSeconds() { return intervalSeconds; }
        public void setIntervalSeconds(long v) { this.intervalSeconds = v; }
        public int getLimit() { return limit; }
        public void setLimit(int limit) { this.limit = limit; }
    }

    public static class Media {
        private boolean downloadEnabled = true;
        private long maxFileSizeMb = 32;
        private int maxRetries = 10;
        private long retryScanSeconds = 60;
        public boolean isDownloadEnabled() { return downloadEnabled; }
        public void setDownloadEnabled(boolean v) { this.downloadEnabled = v; }
        public long getMaxFileSizeMb() { return maxFileSizeMb; }
        public void setMaxFileSizeMb(long v) { this.maxFileSizeMb = v; }
        public int getMaxRetries() { return maxRetries; }
        public void setMaxRetries(int v) { this.maxRetries = v; }
        public long getRetryScanSeconds() { return retryScanSeconds; }
        public void setRetryScanSeconds(long v) { this.retryScanSeconds = v; }
    }
}
