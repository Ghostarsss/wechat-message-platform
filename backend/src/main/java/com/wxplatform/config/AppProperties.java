package com.wxplatform.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public class AppProperties {

    /** Attachment body directory (relative paths resolve from the working dir). */
    private String storageDir = "./data/attachments";
    /** 检索目录，删除后会从数据库重建。 */
    private String indexDir = "./data/index";
    /** 创建首个管理员和脚本调用使用。为空时只能用账号登录。 */
    private String apiToken = "";
    /** X-Ingest-Key for collector pushes. Empty = ingest endpoints disabled. */
    private String ingestKey = "";
    /** 发言与收到相差不超过该秒数才算实时消息，才可能触发回复。 */
    private long liveWindowSeconds = 180;
    /** Base64 of 32 bytes that encrypts the stored AI key. Empty = use secretFile. */
    private String secretKey = "";
    /** Created on first use when secretKey is empty. Back it up with the database. */
    private String secretFile = "./data/secret/ai-config.key";

    public long getLiveWindowSeconds() { return liveWindowSeconds; }
    public void setLiveWindowSeconds(long liveWindowSeconds) { this.liveWindowSeconds = liveWindowSeconds; }
    public String getIndexDir() { return indexDir; }
    public void setIndexDir(String indexDir) { this.indexDir = indexDir; }
    public String getStorageDir() { return storageDir; }
    public void setStorageDir(String storageDir) { this.storageDir = storageDir; }
    public String getApiToken() { return apiToken; }
    public void setApiToken(String apiToken) { this.apiToken = apiToken; }
    public String getSecretKey() { return secretKey; }
    public void setSecretKey(String secretKey) { this.secretKey = secretKey; }
    public String getSecretFile() { return secretFile; }
    public void setSecretFile(String secretFile) { this.secretFile = secretFile; }
    public String getIngestKey() { return ingestKey; }
    public void setIngestKey(String ingestKey) { this.ingestKey = ingestKey; }
}
