package com.wxplatform.message;

import com.wxplatform.common.Db;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

/**
 * 为升级前的消息补 UTC 发言时间。只根据每条消息自己的原始时间换算，不做整库加减小时；
 * 原始时间没有时区的标为 ASSUMED，message_time 原值保留不变。
 */
@Component
public class TimeBackfill {

    private static final Logger log = LoggerFactory.getLogger(TimeBackfill.class);
    private static final int BATCH = 500;

    private final Db db;
    private boolean finished;

    public TimeBackfill(Db db) {
        this.db = db;
    }

    @Scheduled(initialDelayString = "${app.worker-initial-delay-ms:5000}", fixedDelay = 1000)
    public void run() {
        if (finished) {
            return;
        }
        int updated = batch();
        if (updated > 0) {
            log.info("backfilled UTC time for {} messages", updated);
        }
        finished = updated < BATCH;
    }

    int batch() {
        List<Map<String, Object>> rows = db.rows("SELECT id, message_time, created_at, "
                + "JSON_UNQUOTE(JSON_EXTRACT(raw_json, '$.payload.observed_at')) AS observed_at "
                + "FROM wx_message WHERE deleted_at IS NULL AND occurred_at_utc IS NULL ORDER BY id LIMIT " + BATCH);
        for (Map<String, Object> row : rows) {
            LocalDateTime stored = time(row.get("messageTime"));
            MessageTime time = MessageTime.of((String) row.get("observedAt"),
                    (stored == null ? time(row.get("createdAt")) : stored)
                            .atZone(ZoneId.systemDefault()).toInstant());
            db.update("UPDATE wx_message SET occurred_at_utc = ?, time_quality = ? WHERE id = ? AND deleted_at IS NULL",
                    time.utc(), "INGEST".equals(time.quality()) && stored != null ? "ASSUMED" : time.quality(),
                    row.get("id"));
        }
        return rows.size();
    }

    private static LocalDateTime time(Object value) {
        return value instanceof Timestamp timestamp ? timestamp.toLocalDateTime() : (LocalDateTime) value;
    }
}
