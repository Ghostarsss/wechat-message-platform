package com.wxplatform.agent;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

/** 本机配置。沿用旧采集端的 collector.properties 键名，升级后不用重新填写。 */
final class Settings {

    private final Path file;
    private final Properties values = new Properties();

    private Settings(Path file) {
        this.file = file;
    }

    static Settings load(Path file) throws IOException {
        Settings settings = new Settings(file.toAbsolutePath());
        if (Files.exists(file)) {
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                settings.values.load(reader);
            }
        }
        return settings;
    }

    void save() throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        try (Writer writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
            values.store(writer, "WeChat collector. Contains credentials, do not share.");
        }
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
    }

    String get(String key, String fallback) {
        String value = values.getProperty(key, "").trim();
        return value.isEmpty() ? fallback : value;
    }

    void set(String key, String value) {
        values.setProperty(key, value == null ? "" : value.trim());
    }

    String wercBase() {
        return stripSlash(get("werc.base-url", "http://127.0.0.1:5031"));
    }

    String accountId() {
        return get("werc.account-id", "");
    }

    String wercToken() {
        return get("werc.token", "");
    }

    String serverBase() {
        return stripSlash(get("server.base-url", ""));
    }

    String serverKey() {
        return get("server.ingest-key", "");
    }

    boolean sendEnabled() {
        return flag("collector.send-enabled", false);
    }

    boolean mediaEnabled() {
        return flag("collector.download-media", true);
    }

    long initialPosition() {
        return Long.parseLong(get("collector.initial-position", "0"));
    }

    boolean flag(String key, boolean fallback) {
        return Boolean.parseBoolean(get(key, Boolean.toString(fallback)));
    }

    /** 位置文件与配置文件放在一起。 */
    Path path(String key, String fallback) {
        return file.resolveSibling(get(key, fallback));
    }

    /** 返回第一个问题，没有问题返回 null。 */
    String problem() {
        if (accountId().isEmpty() || wercToken().isEmpty()) {
            return "请填写 WeRC 账号 ID 和令牌";
        }
        String error = checkWerc(wercBase());
        if (error == null) {
            error = checkServer(serverBase());
        }
        return error != null ? error : serverKey().isEmpty() ? "请填写绑定码完成绑定" : null;
    }

    static String checkWerc(String url) {
        URI uri = parse(url);
        return uri != null && isLoopback(uri.getHost()) ? null : "WeRC 地址必须是本机地址，例如 http://127.0.0.1:5031";
    }

    /** 聊天内容和凭据不能明文传输，只有同一台电脑上的后台可以用 HTTP。 */
    static String checkServer(String url) {
        URI uri = parse(url);
        if (uri == null) {
            return "后台地址无效，应类似 https://bot.example.com";
        }
        return "https".equalsIgnoreCase(uri.getScheme()) || isLoopback(uri.getHost()) ? null
                : "后台地址必须使用 https://";
    }

    private static URI parse(String url) {
        try {
            URI uri = URI.create(url);
            boolean http = "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
            return http && uri.getHost() != null && uri.getUserInfo() == null ? uri : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean isLoopback(String host) {
        return host.equals("127.0.0.1") || host.equalsIgnoreCase("localhost") || host.equals("[::1]");
    }

    static String stripSlash(String url) {
        return url.trim().replaceAll("/+$", "");
    }
}
