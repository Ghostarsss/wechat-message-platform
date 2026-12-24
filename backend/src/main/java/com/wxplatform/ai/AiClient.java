package com.wxplatform.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** OpenAI-compatible chat completion client. */
@Component
public class AiClient {

    private final Db db;
    private final SecretVault vault;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public AiClient(Db db, SecretVault vault) {
        this.db = db;
        this.vault = vault;
    }

    /** Blocking call; must run outside database transactions. */
    public String complete(AiSettings settings, String system, String prompt, Duration timeout) {
        if (!settings.hasKey()) {
            throw ApiException.badRequest("请先填写 AI Key");
        }
        List<Map<String, Object>> messages = new ArrayList<>();
        if (system != null) {
            messages.add(Db.map("role", "system", "content", system));
        }
        messages.add(Db.map("role", "user", "content", prompt));
        HttpRequest request = HttpRequest.newBuilder(URI.create(settings.baseUrl() + "/chat/completions"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + vault.decrypt(settings.encryptedKey()))
                .timeout(timeout)
                .POST(HttpRequest.BodyPublishers.ofString(
                        db.json(Db.map("model", settings.chatModel(), "messages", messages)),
                        StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw failure("无法连接 AI 服务或等待超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw failure("AI 请求被中断");
        }
        if (response.statusCode() / 100 != 2) {
            throw failure("AI 服务返回 HTTP " + response.statusCode());
        }
        JsonNode content = db.parse(response.body()).at("/choices/0/message/content");
        if (!content.isTextual() || content.asText().isBlank()) {
            throw failure("AI 服务没有返回有效内容");
        }
        return content.asText().trim();
    }

    private static ApiException failure(String message) {
        return new ApiException(502, "AI_FAILED", message);
    }
}
