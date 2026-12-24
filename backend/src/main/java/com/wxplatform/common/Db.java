package com.wxplatform.common;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Small JDBC helper for the admin features. Column names are returned in
 * camelCase so that rows can be used as API responses directly. It shares the
 * data source, and therefore the transaction, with the MyBatis mappers.
 */
@Component
public class Db {

    /** The platform has a single administrator (X-Api-Token). */
    public static final String ADMIN = "admin";

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public Db(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public List<Map<String, Object>> rows(String sql, Object... params) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList(sql, params)) {
            Map<String, Object> converted = new LinkedHashMap<>();
            row.forEach((name, value) -> converted.put(camelCase(name), value));
            result.add(converted);
        }
        return result;
    }

    /** First row, or null. */
    public Map<String, Object> one(String sql, Object... params) {
        List<Map<String, Object>> result = rows(sql, params);
        return result.isEmpty() ? null : result.get(0);
    }

    public boolean exists(String sql, Object... params) {
        return !jdbc.queryForList(sql, params).isEmpty();
    }

    public int update(String sql, Object... params) {
        return jdbc.update(sql, params);
    }

    /** Insert into a table with an auto-increment id column and return the id. */
    public long insert(String sql, Object... params) {
        GeneratedKeyHolder key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(sql, new String[]{"id"});
            for (int i = 0; i < params.length; i++) {
                statement.setObject(i + 1, params[i]);
            }
            return statement;
        }, key);
        return Objects.requireNonNull(key.getKey(), "generated id").longValue();
    }

    public String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot serialize value", e);
        }
    }

    /** Parse stored JSON; null and unreadable text become an empty object. */
    public JsonNode parse(Object value) {
        if (value == null) {
            return mapper.createObjectNode();
        }
        try {
            JsonNode node = mapper.readTree(value.toString());
            return node == null ? mapper.createObjectNode() : node;
        } catch (JsonProcessingException e) {
            return mapper.createObjectNode();
        }
    }

    public JsonNode setting(String key) {
        Map<String, Object> row = one(
                "SELECT setting_json FROM wx_setting WHERE setting_key = ?", key);
        return parse(row == null ? null : row.get("settingJson"));
    }

    public void saveSetting(String key, Object value) {
        String json = json(value);
        LocalDateTime now = LocalDateTime.now();
        if (update("UPDATE wx_setting SET setting_json = ?, updated_at = ? WHERE setting_key = ?",
                json, now, key) == 0) {
            update("INSERT INTO wx_setting (setting_key, setting_json, updated_at) VALUES (?, ?, ?)",
                    key, json, now);
        }
    }

    public void audit(String eventType, String actor, Object details) {
        update("INSERT INTO wx_audit_event (event_type, actor, details_json, created_at) "
                + "VALUES (?, ?, ?, ?)", eventType, actor, json(details), LocalDateTime.now());
    }

    public static long number(Map<String, Object> row, String field) {
        Object value = row.get(field);
        return value == null ? 0 : ((Number) value).longValue();
    }

    /** TINYINT(1) is returned as Boolean or as a number depending on the driver. */
    public static boolean flag(Map<String, Object> row, String field) {
        Object value = row.get(field);
        return value instanceof Boolean b ? b : value != null && ((Number) value).intValue() != 0;
    }

    /** Ordered map that, unlike Map.of, accepts null values. */
    public static Map<String, Object> map(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            result.put((String) pairs[i], pairs[i + 1]);
        }
        return result;
    }

    /** SHA-256 as 64 hexadecimal characters. */
    public static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String camelCase(String name) {
        StringBuilder result = new StringBuilder(name.length());
        boolean upper = false;
        for (char c : name.toLowerCase().toCharArray()) {
            if (c == '_') {
                upper = true;
            } else {
                result.append(upper ? Character.toUpperCase(c) : c);
                upper = false;
            }
        }
        return result.toString();
    }
}
