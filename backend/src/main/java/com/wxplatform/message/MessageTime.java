package com.wxplatform.message;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * 统一的发言时间。
 *
 * @param utc     UTC 时间
 * @param quality ORIGINAL 原始值带时区；ASSUMED 没有时区，按服务器时区推定；INGEST 只有接收时间
 */
public record MessageTime(LocalDateTime utc, String quality) {

    public static MessageTime of(String observedAt) {
        return of(observedAt, Instant.now());
    }

    /** @param fallback 原始值缺失或无法识别时使用的接收时间 */
    public static MessageTime of(String observedAt, Instant fallback) {
        if (observedAt != null && !observedAt.isBlank()) {
            String value = observedAt.trim().replace(' ', 'T');
            try {
                return at(OffsetDateTime.parse(value).toInstant(), "ORIGINAL");
            } catch (DateTimeException ignored) {
                // 没有时区，按下面的方式处理。
            }
            try {
                return at(LocalDateTime.parse(value).atZone(ZoneId.systemDefault()).toInstant(), "ASSUMED");
            } catch (DateTimeException ignored) {
                // 无法识别的格式只能使用接收时间。
            }
        }
        return at(fallback, "INGEST");
    }

    public static MessageTime at(Instant instant, String quality) {
        return new MessageTime(LocalDateTime.ofInstant(instant, ZoneOffset.UTC).withNano(0), quality);
    }

    public Instant instant() {
        return utc.toInstant(ZoneOffset.UTC);
    }

    /** 服务器业务时区的本地时间转为 UTC，用于筛选条件。 */
    public static LocalDateTime toUtc(LocalDateTime local) {
        return local == null ? null : local.atZone(ZoneId.systemDefault())
                .withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    public static LocalDateTime toLocal(LocalDateTime utc) {
        return utc == null ? null : utc.atOffset(ZoneOffset.UTC)
                .atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
    }
}
