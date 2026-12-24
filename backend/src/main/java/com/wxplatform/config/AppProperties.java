package com.wxplatform.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public class AppProperties {

    /** Attachment body directory (relative paths resolve from the working dir). */
    private String storageDir = "./data/attachments";
    /** Optional X-Api-Token for query endpoints. Empty = no auth (localhost only!). */
    private String apiToken = "";
    /** X-Ingest-Key for collector pushes. Empty = ingest endpoints disabled. */
    private String ingestKey = "";
    /** Base64 of 32 bytes that encrypts the stored AI key. Empty = use secretFile. */
    private String secretKey = "";
    /** Created on first use when secretKey is empty. Back it up with the database. */
    private String secretFile = "./data/secret/ai-config.key";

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
