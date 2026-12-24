package com.wxplatform.ai;

import tools.jackson.databind.JsonNode;
import com.wxplatform.common.Actor;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.util.Map;
import java.util.Set;

/** Reads, validates and stores the AI configuration. */
@Service
public class AiSettingsService {

    private static final String KEY = "ai";

    private final Db db;
    private final SecretVault vault;

    public AiSettingsService(Db db, SecretVault vault) {
        this.db = db;
        this.vault = vault;
    }

    public AiSettings current() {
        JsonNode saved = db.setting(KEY);
        return new AiSettings(
                saved.path("baseUrl").asString("https://api.hturing.icu/v1"),
                saved.path("chatModel").asString("gpt-6-luna"),
                saved.path("imageModel").asString("image-2"),
                saved.path("codeModel").asString(""),
                saved.path("botWechatId").asString(""),
                saved.path("replyEnabled").asBoolean(true),
                saved.path("requireApproval").asBoolean(true),
                saved.path("encryptedKey").asString(""));
    }

    /** Settings for the admin page; never contains the key. */
    public Map<String, Object> view() {
        AiSettings settings = current();
        return Db.map("baseUrl", settings.baseUrl(), "chatModel", settings.chatModel(),
                "imageModel", settings.imageModel(), "codeModel", settings.codeModel(),
                "botWechatId", settings.botWechatId(), "replyEnabled", settings.replyEnabled(),
                "requireApproval", settings.requireApproval(), "hasKey", settings.hasKey());
    }

    @Transactional
    public void save(JsonNode body) {
        AiSettings settings = merge(body);
        db.saveSetting(KEY, settings);
        db.audit("ai_settings_updated", Actor.name(), Db.map("baseUrl", settings.baseUrl(),
                "chatModel", settings.chatModel(), "hasKey", settings.hasKey(),
                "replyEnabled", settings.replyEnabled(), "requireApproval", settings.requireApproval()));
    }

    /** Submitted values on top of the saved ones, without saving. */
    public AiSettings merge(JsonNode body) {
        Inputs.check(body.isObject(), "设置格式无效");
        AiSettings saved = current();
        String key = Inputs.optionalText(body, "apiKey", "AI Key", 4096);
        String encrypted = Inputs.flag(body, "clearApiKey", false) ? "" : saved.encryptedKey();
        String baseUrl = baseUrl(body.path("baseUrl").asString(saved.baseUrl()));
        // A saved key must not be sent to a different server by editing the address.
        if (key == null && !encrypted.isBlank() && !baseUrl.equals(saved.baseUrl())) {
            throw ApiException.badRequest("更换 AI 地址时，请重新填写对应的 AI Key");
        }
        if (key != null) {
            encrypted = vault.encrypt(key);
        }
        String bot = body.has("botWechatId")
                ? Inputs.optionalText(body, "botWechatId", "机器人微信 ID", 191) : saved.botWechatId();
        return new AiSettings(
                baseUrl,
                body.has("chatModel") ? Inputs.text(body, "chatModel", "聊天模型", 160) : saved.chatModel(),
                body.has("imageModel") ? orEmpty(Inputs.optionalText(body, "imageModel", "图片模型", 160))
                        : saved.imageModel(),
                body.has("codeModel") ? orEmpty(Inputs.optionalText(body, "codeModel", "代码模型", 160))
                        : saved.codeModel(),
                bot == null || bot.isBlank() ? "" : Inputs.wechatId(bot),
                Inputs.flag(body, "replyEnabled", saved.replyEnabled()),
                Inputs.flag(body, "requireApproval", saved.requireApproval()),
                encrypted);
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String baseUrl(String value) {
        URI uri;
        try {
            uri = URI.create(value.trim());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("AI 地址格式无效");
        }
        String host = uri.getHost();
        boolean local = host != null && Set.of("127.0.0.1", "localhost", "[::1]").contains(host);
        Inputs.check(host != null && uri.getUserInfo() == null && uri.getQuery() == null
                        && uri.getFragment() == null
                        && ("https".equals(uri.getScheme()) || (local && "http".equals(uri.getScheme()))),
                "AI 地址须使用 HTTPS，只有本机地址可以使用 HTTP");
        return uri.toString().replaceFirst("/+$", "");
    }
}
