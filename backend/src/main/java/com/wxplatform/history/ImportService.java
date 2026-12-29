package com.wxplatform.history;

import com.wxplatform.archive.ArchiveService;
import com.wxplatform.common.Actor;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import com.wxplatform.config.AppProperties;
import com.wxplatform.group.GroupService;
import com.wxplatform.message.MessageTime;
import com.wxplatform.retrieval.SearchQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 群聊历史导入：上传、检查、提交、撤销。导入的消息只存档和检索，不触发回复或发送。
 * 检查、入库和撤销由后台任务分小批执行，不影响实时收件，重启后继续。
 */
@Service
public class ImportService {

    private static final Logger log = LoggerFactory.getLogger(ImportService.class);
    private static final long MAX_SIZE = 1024L * 1024 * 1024;
    private static final int MAX_CHUNK = 8 * 1024 * 1024;
    private static final int BATCH = 400;
    private static final int MAX_PROBLEMS = 20;
    private static final int ABANDONED_DAYS = 7;
    private static final String INSTANCE = "import";

    private final Db db;
    private final GroupService groups;
    private final ArchiveService archive;
    private final TransactionTemplate transaction;
    private final SearchQueue search;
    private final Path folder;

    public ImportService(Db db, GroupService groups, ArchiveService archive, TransactionTemplate transaction,
                         AppProperties properties, SearchQueue search) {
        this.db = db;
        this.groups = groups;
        this.archive = archive;
        this.transaction = transaction;
        this.search = search;
        this.folder = Path.of(properties.getStorageDir()).toAbsolutePath().normalize().resolve("imports");
    }

    // ---- 页面操作 ----

    public List<Map<String, Object>> list() {
        return db.rows("SELECT b.*, g.display_name AS group_name FROM import_batch b "
                + "JOIN wx_group g ON g.id = b.group_id ORDER BY b.id DESC LIMIT 50").stream().map(this::view).toList();
    }

    public Map<String, Object> get(long id) {
        Map<String, Object> row = db.one("SELECT b.*, g.display_name AS group_name FROM import_batch b "
                + "JOIN wx_group g ON g.id = b.group_id WHERE b.id = ?", id);
        if (row == null) {
            throw ApiException.notFound("导入批次不存在");
        }
        return view(row);
    }

    private Map<String, Object> view(Map<String, Object> row) {
        row.put("preview", row.get("previewJson") == null ? null : db.parse(row.get("previewJson")));
        row.remove("previewJson");
        row.put("includePurged", Db.flag(row, "includePurged"));
        row.put("rangeFrom", MessageTime.toLocal((LocalDateTime) row.remove("rangeFromUtc")));
        row.put("rangeUntil", MessageTime.toLocal((LocalDateTime) row.remove("rangeUntilUtc")));
        return row;
    }

    @Transactional
    public Map<String, Object> create(JsonNode body) {
        long groupId = Inputs.id(body.path("groupId"), "群");
        groups.require(groupId);
        String name = Inputs.text(body, "fileName", "文件名", 255);
        Inputs.check(name.toLowerCase().endsWith(".jsonl"), "目前只支持 WeRC 导出的 .jsonl 文件");
        long size = Inputs.id(body.path("sizeBytes"), "文件大小");
        Inputs.check(size <= MAX_SIZE, "单个文件不能超过 1 GB，请按月份分开导出");
        LocalDate from = date(body, "from", "开始日期");
        LocalDate until = date(body, "until", "结束日期");
        Inputs.check(from.isBefore(until), "结束日期必须晚于开始日期，且不包含结束当天");
        LocalDateTime now = LocalDateTime.now();
        long id = db.insert("INSERT INTO import_batch (group_id, file_name, size_bytes, provider, range_from_utc, "
                        + "range_until_utc, include_purged, status, created_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, 'UPLOADING', ?, ?, ?)",
                groupId, name, size, Inputs.text(body, "provider", "资料提供者", 128),
                MessageTime.toUtc(from.atStartOfDay()), MessageTime.toUtc(until.atStartOfDay()),
                Inputs.flag(body, "includePurged", false), Actor.name(), now, now);
        db.audit("import_created", Actor.name(), Db.map("batchId", id, "groupId", groupId, "sizeBytes", size));
        return get(id);
    }

    private static LocalDate date(JsonNode body, String field, String label) {
        try {
            return LocalDate.parse(Inputs.text(body, field, label, 10));
        } catch (DateTimeParseException e) {
            throw ApiException.badRequest(label + "格式无效");
        }
    }

    /** 接收一段文件。offset 必须等于已收到的大小；断开后按返回的 receivedBytes 继续。 */
    @Transactional
    public Map<String, Object> append(long id, long offset, InputStream body) throws IOException {
        Map<String, Object> batch = lock(id, "UPLOADING");
        long received = Db.number(batch, "receivedBytes");
        long size = Db.number(batch, "sizeBytes");
        if (offset != received) {
            return Db.map("receivedBytes", received, "complete", false);
        }
        byte[] bytes = body.readNBytes(MAX_CHUNK + 1);
        Inputs.check(bytes.length > 0 && bytes.length <= MAX_CHUNK, "每段最多 8 MB");
        Inputs.check(received + bytes.length <= size, "上传内容超过登记的文件大小");
        Files.createDirectories(folder);
        Path file = file(id);
        try (var channel = java.nio.channels.FileChannel.open(file, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE)) {
            // 上次写入后数据库没有提交时，从记录的位置重新写。
            channel.truncate(received).position(received);
            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
        }
        received += bytes.length;
        boolean complete = received == size;
        db.update("UPDATE import_batch SET received_bytes = ?, sha256 = ?, status = ?, updated_at = ? WHERE id = ?",
                received, complete ? digest(file) : null, complete ? "CHECKING" : "UPLOADING",
                LocalDateTime.now(), id);
        return Db.map("receivedBytes", received, "complete", complete);
    }

    /** 重新检查，例如调整了保留天数之后。 */
    @Transactional
    public void recheck(long id) {
        lock(id, "READY");
        status(id, "CHECKING", null);
    }

    @Transactional
    public void commit(long id, long previewVersion, String sha256) {
        Map<String, Object> batch = lock(id, "READY");
        if (Db.number(batch, "previewVersion") != previewVersion || !String.valueOf(batch.get("sha256")).equals(sha256)) {
            throw ApiException.conflict("检查结果已更新，请刷新后重新确认");
        }
        JsonNode preview = db.parse(batch.get("previewJson"));
        Inputs.check(preview.path("otherConversations").asLong(0) == 0, "文件中混有其他会话的消息，不能导入");
        Inputs.check(preview.path("accepted").asLong(0) > 0, "没有可以导入的消息");
        if (db.exists("SELECT id FROM import_batch WHERE group_id = ? AND sha256 = ? AND id <> ? "
                + "AND range_from_utc = ? AND range_until_utc = ? AND status IN ('COMMITTING', 'COMMITTED')",
                batch.get("groupId"), sha256, id, batch.get("rangeFromUtc"), batch.get("rangeUntilUtc"))) {
            throw ApiException.conflict("这个文件的同一时间范围已经导入过");
        }
        status(id, "COMMITTING", null);
        db.audit("import_committed", Actor.name(), Db.map("batchId", id, "messages", preview.path("accepted").asLong()));
    }

    @Transactional
    public void cancel(long id) {
        lock(id, "UPLOADING", "CHECKING", "READY", "FAILED");
        // 失败可能发生在入库途中，已入库的部分一并撤销。
        status(id, "REVOKING", null);
        db.audit("import_canceled", Actor.name(), Db.map("batchId", id));
    }

    @Transactional
    public void revoke(long id) {
        lock(id, "COMMITTED", "COMMITTING", "FAILED");
        status(id, "REVOKING", null);
        db.audit("import_revoked", Actor.name(), Db.map("batchId", id));
    }

    private Map<String, Object> lock(long id, String... allowed) {
        Map<String, Object> batch = db.one("SELECT * FROM import_batch WHERE id = ? FOR UPDATE", id);
        if (batch == null) {
            throw ApiException.notFound("导入批次不存在");
        }
        if (!List.of(allowed).contains(batch.get("status"))) {
            throw ApiException.conflict("导入状态已变化，请刷新后再操作");
        }
        return batch;
    }

    private void status(long id, String status, String error) {
        db.update("UPDATE import_batch SET status = ?, error_message = ?, updated_at = ? WHERE id = ?",
                status, Inputs.cut(error, 500), LocalDateTime.now(), id);
    }

    private Path file(long id) {
        return folder.resolve(id + ".jsonl");
    }

    private static String digest(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            in.transferTo(new java.security.DigestOutputStream(OutputStream.nullOutputStream(), digest));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- 后台任务 ----

    @Scheduled(initialDelayString = "${app.worker-initial-delay-ms:5000}", fixedDelay = 2000)
    public void work() {
        for (Map<String, Object> batch : db.rows("SELECT id, status FROM import_batch "
                + "WHERE status IN ('CHECKING', 'COMMITTING', 'REVOKING') ORDER BY id")) {
            long id = Db.number(batch, "id");
            try {
                switch ((String) batch.get("status")) {
                    case "CHECKING" -> check(id);
                    case "COMMITTING" -> store(id);
                    default -> undo(id);
                }
            } catch (IOException | IllegalArgumentException e) {
                log.warn("import {} failed: {}", id, e.getMessage());
                db.update("UPDATE import_batch SET status = 'FAILED', error_message = ?, updated_at = ? "
                        + "WHERE id = ? AND status = ?", Inputs.cut(String.valueOf(e.getMessage()), 500),
                        LocalDateTime.now(), id, batch.get("status"));
            } catch (RuntimeException e) {
                // 数据库暂时不可用等情况，下一轮继续。
                log.error("import {} interrupted", id, e);
            }
        }
    }

    @Scheduled(initialDelayString = "${app.worker-initial-delay-ms:5000}", fixedDelay = 3_600_000)
    public void cancelAbandoned() {
        db.update("UPDATE import_batch SET status = 'REVOKING', updated_at = ? "
                        + "WHERE status IN ('UPLOADING', 'READY', 'FAILED') AND updated_at < ?",
                LocalDateTime.now(), LocalDateTime.now().minusDays(ABANDONED_DAYS));
    }

    /** 每一行的处理规则，检查和入库使用同一份。返回 null 表示导入，否则为不导入的原因。 */
    private static String excluded(HistoryRow row, Map<String, Object> batch, Map<String, Object> group) {
        LocalDateTime at = row.time().utc();
        if (!row.conversation().equals(group.get("conversationId"))) {
            return "otherConversations";
        }
        if (at.isBefore((LocalDateTime) batch.get("rangeFromUtc"))
                || !at.isBefore((LocalDateTime) batch.get("rangeUntilUtc"))) {
            return "outOfRange";
        }
        if (group.get("retentionDays") != null && at.isBefore(MessageTime.toUtc(
                LocalDateTime.now().minusDays(Db.number(group, "retentionDays"))))) {
            return "beyondRetention";
        }
        LocalDateTime purged = (LocalDateTime) group.get("purgeBeforeUtc");
        return purged != null && !at.isAfter(purged) && !Db.flag(batch, "includePurged") ? "purged" : null;
    }

    private void check(long id) throws IOException {
        Map<String, Object> batch = db.one("SELECT * FROM import_batch WHERE id = ?", id);
        Map<String, Object> group = groups.require(Db.number(batch, "groupId"));
        Map<String, Long> counts = new HashMap<>();
        Map<String, Long> months = new TreeMap<>();
        List<Map<String, Object>> problems = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        List<String> pending = new ArrayList<>();
        LocalDateTime earliest = null;
        LocalDateTime latest = null;
        try (JsonLines lines = new JsonLines(file(id))) {
            for (String line; (line = lines.next()) != null; ) {
                if (line.isBlank()) {
                    continue;
                }
                counts.merge("total", 1L, Long::sum);
                HistoryRow row;
                try {
                    row = HistoryRow.parse(db.parse(line));
                } catch (IllegalArgumentException e) {
                    counts.merge("invalid", 1L, Long::sum);
                    if (problems.size() < MAX_PROBLEMS) {
                        problems.add(Db.map("line", lines.number(), "reason", e.getMessage()));
                    }
                    continue;
                }
                String reason = excluded(row, batch, group);
                if (reason != null) {
                    counts.merge(reason, 1L, Long::sum);
                    continue;
                }
                counts.merge("accepted", 1L, Long::sum);
                LocalDateTime local = MessageTime.toLocal(row.time().utc());
                months.merge(local.toString().substring(0, 7), 1L, Long::sum);
                earliest = earliest == null || local.isBefore(earliest) ? local : earliest;
                latest = latest == null || local.isAfter(latest) ? local : latest;
                if (!row.original()) {
                    counts.merge("changedLocally", 1L, Long::sum);
                }
                if (row.senderId() == null) {
                    counts.merge("unknownSender", 1L, Long::sum);
                }
                if (row.type() != 1 && row.type() != 49 && row.type() != 10000) {
                    counts.merge("withoutMedia", 1L, Long::sum);
                }
                if (row.nativeKey() == null) {
                    counts.merge("withoutId", 1L, Long::sum);
                } else if (!keys.add(row.nativeKey())) {
                    counts.merge("duplicateInFile", 1L, Long::sum);
                } else {
                    pending.add(row.nativeKey());
                    if (pending.size() == BATCH) {
                        counts.merge("existing", (long) existing(group, pending).size(), Long::sum);
                        pending.clear();
                    }
                }
            }
        }
        counts.merge("existing", (long) existing(group, pending).size(), Long::sum);
        Map<String, Object> preview = Db.map("earliest", earliest, "latest", latest, "months", months,
                "problems", problems, "retentionDays", group.get("retentionDays"));
        for (String name : List.of("total", "accepted", "existing", "duplicateInFile", "withoutId", "outOfRange",
                "beyondRetention", "purged", "otherConversations", "invalid", "changedLocally", "unknownSender",
                "withoutMedia")) {
            preview.put(name, counts.getOrDefault(name, 0L));
        }
        db.update("UPDATE import_batch SET status = 'READY', preview_version = preview_version + 1, "
                        + "preview_json = ?, updated_at = ? WHERE id = ? AND status = 'CHECKING'",
                db.json(preview), LocalDateTime.now(), id);
    }

    /** 群里已经有的消息：统一编号 → 消息 ID。 */
    private Map<String, Long> existing(Map<String, Object> group, List<String> keys) {
        Map<String, Long> found = new HashMap<>();
        if (keys.isEmpty()) {
            return found;
        }
        List<Object> params = new ArrayList<>(List.of(group.get("accountId"), group.get("conversationId")));
        params.addAll(keys);
        // 管理员主动重新导入已清空的内容时按新消息入库；软删除行不算已存在。
        for (Map<String, Object> row : db.rows("SELECT native_key, MIN(id) AS id FROM wx_message WHERE deleted_at IS NULL "
                + "AND account_id = ? AND conversation_id = ? AND native_key IN ("
                + String.join(",", Collections.nCopies(keys.size(), "?")) + ") GROUP BY native_key", params.toArray())) {
            found.put((String) row.get("nativeKey"), Db.number(row, "id"));
        }
        return found;
    }

    private record Line(long number, String raw) {
    }

    private void store(long id) throws IOException {
        Map<String, Object> batch = db.one("SELECT * FROM import_batch WHERE id = ?", id);
        if (!digest(file(id)).equals(batch.get("sha256"))) {
            throw new IOException("文件内容与检查时不一致");
        }
        long next = Db.number(batch, "nextLine");
        try (JsonLines lines = new JsonLines(file(id))) {
            List<Line> chunk = new ArrayList<>();
            while (true) {
                String line = lines.next();
                if (line != null && lines.number() >= next && !line.isBlank()) {
                    chunk.add(new Line(lines.number(), line));
                }
                if (chunk.size() == BATCH || line == null) {
                    List<Line> part = List.copyOf(chunk);
                    Boolean active = transaction.execute(state -> storeChunk(id, part, line == null));
                    chunk.clear();
                    if (line == null || !Boolean.TRUE.equals(active)) {
                        break;
                    }
                }
            }
        }
        if (db.exists("SELECT id FROM import_batch WHERE id = ? AND status = 'COMMITTED'", id)) {
            // 原始行已保存在消息里，不再保留上传的文件。
            Files.deleteIfExists(file(id));
        }
    }

    /** 批次在期间被撤销时返回 false。 */
    private boolean storeChunk(long id, List<Line> lines, boolean last) {
        Map<String, Object> batch = db.one("SELECT * FROM import_batch WHERE id = ? FOR UPDATE", id);
        if (batch == null || !"COMMITTING".equals(batch.get("status"))) {
            return false;
        }
        // 锁住群，避免与清理归档交错；每批重新读取保留天数和清理时间。
        Map<String, Object> group = groups.lock(Db.number(batch, "groupId"));
        Map<Line, HistoryRow> rows = new java.util.LinkedHashMap<>();
        for (Line line : lines) {
            try {
                HistoryRow row = HistoryRow.parse(db.parse(line.raw()));
                if (excluded(row, batch, group) == null) {
                    rows.put(line, row);
                }
            } catch (IllegalArgumentException e) {
                // 检查结果中已列出这一行。
            }
        }
        Map<String, Long> existing = existing(group, rows.values().stream().map(HistoryRow::nativeKey)
                .filter(java.util.Objects::nonNull).distinct().toList());
        long created = 0;
        long linked = 0;
        for (Map.Entry<Line, HistoryRow> entry : rows.entrySet()) {
            HistoryRow row = entry.getValue();
            Long messageId = row.nativeKey() == null ? null : existing.get(row.nativeKey());
            if (messageId == null) {
                messageId = insert(group, row, entry.getKey().raw());
                if (!row.text().isBlank()) {
                    search.message(messageId);
                }
                created++;
                if (row.nativeKey() != null) {
                    existing.put(row.nativeKey(), messageId);
                }
            } else {
                linked++;
            }
            db.update("INSERT INTO import_message (batch_id, line_no, message_id, content_status) VALUES (?, ?, ?, ?)",
                    id, entry.getKey().number(), messageId, row.contentStatus());
        }
        db.update("UPDATE import_batch SET next_line = ?, created_count = created_count + ?, "
                        + "linked_count = linked_count + ?, status = ?, updated_at = ? WHERE id = ?",
                lines.isEmpty() ? batch.get("nextLine") : lines.get(lines.size() - 1).number() + 1,
                created, linked, last ? "COMMITTED" : "COMMITTING", LocalDateTime.now(), id);
        return true;
    }

    private long insert(Map<String, Object> group, HistoryRow row, String raw) {
        return db.insert("INSERT INTO wx_message (account_id, source_instance, native_message_id, native_key, "
                        + "conversation_id, sender_id, sender_source, message_type, app_subtype, content_text, raw_json, "
                        + "message_time, occurred_at_utc, time_quality, event_kind, reply_reason, processing_status, "
                        + "created_at) VALUES (?, ?, ?, ?, ?, ?, 'history_export', ?, ?, ?, ?, ?, ?, 'ORIGINAL', "
                        + "'HISTORY', 'NOT_LIVE', ?, ?)",
                group.get("accountId"), INSTANCE, row.nativeId(), row.nativeKey(), row.conversation(),
                row.senderId(), row.type(), row.subtype(),
                row.text().isBlank() ? null : Inputs.cut(row.text(), 16_000), raw,
                MessageTime.toLocal(row.time().utc()), row.time().utc(),
                row.original() ? "STORED" : "CHANGED_LOCALLY", LocalDateTime.now());
    }

    /** 删除只由本批次提供的消息；实时收到过或其他批次也提供的消息保留。 */
    private void undo(long id) throws IOException {
        while (Boolean.TRUE.equals(transaction.execute(state -> {
            Map<String, Object> batch = db.one("SELECT * FROM import_batch WHERE id = ? FOR UPDATE", id);
            groups.lock(Db.number(batch, "groupId"));
            List<Map<String, Object>> links = db.rows("SELECT line_no, message_id FROM import_message WHERE deleted_at IS NULL "
                    + "AND batch_id = ? ORDER BY line_no LIMIT " + BATCH, id);
            if (links.isEmpty()) {
                return false;
            }
            db.update("DELETE FROM import_message WHERE deleted_at IS NULL AND batch_id = ? AND line_no <= ?",
                    id, links.get(links.size() - 1).get("lineNo"));
            Object[] ids = links.stream().map(link -> link.get("messageId")).distinct().toArray();
            archive.deleteMessages(db.rows("SELECT m.id FROM wx_message m WHERE m.id IN ("
                            + String.join(",", Collections.nCopies(ids.length, "?")) + ") AND m.deleted_at IS NULL "
                            + "AND m.event_kind = 'HISTORY' "
                            + "AND NOT EXISTS (SELECT 1 FROM import_message i WHERE i.message_id = m.id "
                            + "AND i.deleted_at IS NULL)", ids)
                    .stream().map(row -> Db.number(row, "id")).toList());
            return true;
        }))) {
            Thread.onSpinWait();
        }
        Files.deleteIfExists(file(id));
        db.update("UPDATE import_batch SET status = CASE WHEN next_line > 1 THEN 'REVOKED' ELSE 'CANCELED' END, "
                + "updated_at = ? WHERE id = ?", LocalDateTime.now(), id);
    }
}
