package com.wxplatform.history;

import com.wxplatform.collector.WercApiException;
import com.wxplatform.collector.WercClient;
import com.wxplatform.common.Actor;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import com.wxplatform.config.WercProperties;
import com.wxplatform.group.GroupService;
import com.wxplatform.message.MessagePersistenceService;
import com.wxplatform.message.MessageTime;
import com.wxplatform.message.RecoveredMessage;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 自动加载历史聊天数据：手动触发后异步分页拉取采集端自动补读
 * （GET /api/v1/messages/recovered），只入库已注册群，静默存档，
 * 不触发回复、提醒或订阅。个人聊天和未注册群在入库前过滤、不保存。
 *
 * <p>游标是补读批 position，持久化在 history_recovery_state（与原生
 * 消息游标分开）。全部已注册群模式从断点续拉并推进游标；指定群模式
 * 从头全量扫描、只入该群、不推进共享游标，避免把其他群的行跳过。
 * 新注册的群要补旧数据，用指定群加载或勾选从头重新扫描（去重合并）。
 * 覆盖范围只限采集端本机已保存的记录，historical_complete 恒为 false。
 */
@Service
public class HistoryRecoveryService {

    private static final Logger log = LoggerFactory.getLogger(HistoryRecoveryService.class);
    /** 每请求拉几批（采集端上限 10 批）；批内行数由采集端决定。 */
    static final int PAGE_BATCHES = 5;
    /** RUNNING 任务超过这个时间没更新且本进程没在跑，视为中断。 */
    private static final Duration STALE_AFTER = Duration.ofMinutes(2);

    private final Db db;
    private final WercClient client;
    private final WercProperties properties;
    private final GroupService groups;
    private final MessagePersistenceService persistence;
    private final TransactionTemplate transaction;
    private final AtomicBoolean running = new AtomicBoolean();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "history-recovery");
        thread.setDaemon(true);
        return thread;
    });

    public HistoryRecoveryService(Db db, WercClient client, WercProperties properties,
                                  GroupService groups, MessagePersistenceService persistence,
                                  TransactionTemplate transaction) {
        this.db = db;
        this.client = client;
        this.properties = properties;
        this.groups = groups;
        this.persistence = persistence;
        this.transaction = transaction;
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
    }

    /** 当前游标、最近一次任务和是否正在加载；页面轮询这个接口看进度。 */
    public Map<String, Object> status() {
        expireStale();
        Map<String, Object> job = db.one(
                "SELECT * FROM history_recovery_job ORDER BY id DESC LIMIT 1");
        return Db.map(
                "configured", properties.isConfigured(),
                "running", running.get() || (job != null && "RUNNING".equals(job.get("status"))),
                "cursor", cursor(properties.getAccountId()),
                "job", job == null ? null : view(job));
    }

    /**
     * 启动一次加载。groupId 为 null 表示全部已注册群（断点续拉，
     * restart 时从头扫）；指定群时从头全量扫描只入该群、不动共享游标。
     */
    public synchronized Map<String, Object> start(Long groupId, boolean restart) {
        Inputs.check(properties.isConfigured(),
                "采集端未配置（werc.base-url / account-id / token），无法加载历史数据");
        expireStale();
        if (running.get() || db.exists(
                "SELECT id FROM history_recovery_job WHERE status = 'RUNNING'")) {
            throw ApiException.conflict("正在加载历史数据，请等本次完成");
        }
        String accountId = properties.getAccountId();
        String conversationId = null;
        if (groupId != null) {
            Map<String, Object> group = groups.require(groupId);
            Inputs.check(accountId.equals(group.get("accountId")),
                    "这个群属于另一个采集账号，当前采集端拉不到它的历史");
            conversationId = (String) group.get("conversationId");
        }
        long from = groupId != null || restart ? 0 : cursor(accountId);
        LocalDateTime now = LocalDateTime.now();
        long jobId = db.insert("INSERT INTO history_recovery_job (account_id, group_id, "
                        + "conversation_id, restart, status, cursor_before, cursor_after, "
                        + "created_by, created_at, updated_at) VALUES (?, ?, ?, ?, 'RUNNING', ?, ?, ?, ?, ?)",
                accountId, groupId, conversationId, restart, from, from, Actor.name(), now, now);
        db.audit("history_recovery_started", Actor.name(),
                Db.map("jobId", jobId, "groupId", groupId, "restart", restart, "cursor", from));
        running.set(true);
        final String finalConversationId = conversationId;
        executor.submit(() -> {
            try {
                run(jobId, accountId, finalConversationId, from);
            } finally {
                running.set(false);
            }
        });
        return status();
    }

    private long cursor(String accountId) {
        Map<String, Object> row = db.one(
                "SELECT cursor_position FROM history_recovery_state WHERE account_id = ?", accountId);
        return row == null ? 0 : Db.number(row, "cursorPosition");
    }

    /** 服务重启后遗留的 RUNNING 任务标为失败，断点保留、重新触发即可续拉。 */
    private void expireStale() {
        if (running.get()) {
            return;
        }
        db.update("UPDATE history_recovery_job SET status = 'FAILED', "
                        + "error_message = '任务中断（服务可能已重启），重新点击加载将从断点继续', "
                        + "finished_at = ?, updated_at = ? "
                        + "WHERE status = 'RUNNING' AND updated_at < ?",
                LocalDateTime.now(), LocalDateTime.now(), LocalDateTime.now().minus(STALE_AFTER));
    }

    private Map<String, Object> view(Map<String, Object> job) {
        job.put("restart", Db.flag(job, "restart"));
        job.put("historicalComplete",
                job.get("historicalComplete") == null ? null : Db.flag(job, "historicalComplete"));
        return job;
    }

    /** 一次加载的累计统计，随每页进度一起落库。 */
    private static final class Counts {
        long fetched;
        long inserted;
        long restored;
        long duplicates;
        long failed;
        long skippedUnregistered;
        long skippedPersonal;
        long skippedOther;
    }

    private void run(long jobId, String accountId, String onlyConversation, long from) {
        Counts counts = new Counts();
        long after = from;
        boolean staleResetDone = false;
        try {
            JsonNode collector = client.recoveredStatus().block(Duration.ofSeconds(70));
            saveProgress(jobId, accountId, onlyConversation, after, counts, collector);
            while (true) {
                JsonNode page;
                try {
                    page = client.recoveredPage(after, PAGE_BATCHES).block(Duration.ofMinutes(3));
                } catch (RuntimeException e) {
                    // 采集端重装/清库后批数变少，旧游标超出范围：从头扫，去重合并。
                    if (!staleResetDone && after > 0 && isCursorStale(e)) {
                        log.warn("history recovery cursor {} stale, restarting from 0", after);
                        staleResetDone = true;
                        after = 0;
                        continue;
                    }
                    throw e;
                }
                if (page == null) {
                    throw new IllegalStateException("采集端没有返回补读数据");
                }
                Map<String, Map<String, Object>> registered = registeredGroups(accountId);
                for (JsonNode batch : page.path("data")) {
                    for (JsonNode row : batch.path("rows")) {
                        accept(accountId, onlyConversation, registered, row, counts);
                    }
                }
                long next = page.path("next").asLong(after);
                if (next < after) {
                    throw new IllegalStateException("采集端返回的补读游标倒退");
                }
                boolean progressed = next > after;
                after = next;
                saveProgress(jobId, accountId, onlyConversation, after, counts, page.path("status"));
                if (!page.path("has_more").asBoolean(false) || !progressed) {
                    break;
                }
            }
            finish(jobId, "DONE", null);
            log.info("history recovery job {} done fetched={} inserted={} restored={} duplicates={} failed={} "
                            + "skippedUnregistered={} skippedPersonal={} skippedOther={} cursor={}",
                    jobId, counts.fetched, counts.inserted, counts.restored, counts.duplicates, counts.failed,
                    counts.skippedUnregistered, counts.skippedPersonal, counts.skippedOther, after);
        } catch (RuntimeException e) {
            // 断点已随每页落库，重新触发从 after 续拉，不重复入库。
            log.warn("history recovery job {} failed at cursor {}", jobId, after, e);
            finish(jobId, "FAILED", Inputs.cut(describe(e), 500));
        }
    }

    private static boolean isCursorStale(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof WercApiException api && "CURSOR_STALE".equals(api.getCode())) {
                return true;
            }
        }
        return false;
    }

    private static String describe(RuntimeException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof WercApiException api) {
                return "采集端请求失败：" + api.getMessage()
                        + "（确认采集端在线、令牌有 messages:read 权限且已授权该账号）";
            }
        }
        return e.getMessage() == null ? "加载失败，详情见服务日志" : e.getMessage();
    }

    /** 已注册群：会话 ID → 群行。每页重读，加载期间新注册/清理的群即时生效。 */
    private Map<String, Map<String, Object>> registeredGroups(String accountId) {
        Map<String, Map<String, Object>> result = new HashMap<>();
        for (Map<String, Object> group : db.rows(
                "SELECT * FROM wx_group WHERE account_id = ?", accountId)) {
            result.put((String) group.get("conversationId"), group);
        }
        return result;
    }

    /** 处理一行：先按会话过滤（私聊/未注册不保存、不解析正文），再去重入库。 */
    private void accept(String accountId, String onlyConversation,
                        Map<String, Map<String, Object>> registered, JsonNode node, Counts counts) {
        counts.fetched++;
        String conversation = node.path("username").asString("");
        if (!conversation.endsWith("@chatroom")) {
            counts.skippedPersonal++;
            return;
        }
        if (onlyConversation != null && !onlyConversation.equals(conversation)) {
            counts.skippedOther++;
            return;
        }
        Map<String, Object> group = registered.get(conversation);
        if (group == null) {
            counts.skippedUnregistered++;
            return;
        }
        try {
            RecoveredMessage row = RecoveredMessage.parse(node);
            if (excluded(group, row)) {
                counts.skippedOther++;
                return;
            }
            switch (persistence.saveRecovered(accountId, row).outcome()) {
                case STORED -> counts.inserted++;
                case RESTORED -> counts.restored++;
                case DUPLICATE -> counts.duplicates++;
                default -> counts.skippedOther++;
            }
        } catch (RuntimeException e) {
            // 单行失败不阻塞整批；游标照常推进，失败条数在结果里可见。
            counts.failed++;
            log.warn("history recovery row failed conversation={}: {}", conversation, e.getMessage());
        }
    }

    /** 与历史导入同一口径：已清理区间和超过保留天数的消息不再入库。 */
    private static boolean excluded(Map<String, Object> group, RecoveredMessage row) {
        LocalDateTime at = row.occurred().utc();
        Object purged = group.get("purgeBeforeUtc");
        LocalDateTime purgeBefore = purged instanceof Timestamp ts ? ts.toLocalDateTime()
                : (LocalDateTime) purged;
        if (purgeBefore != null && !at.isAfter(purgeBefore)) {
            return true;
        }
        return group.get("retentionDays") != null && at.isBefore(MessageTime.toUtc(
                LocalDateTime.now().minusDays(Db.number(group, "retentionDays"))));
    }

    /** 每页后落进度；全部群模式同时推进共享游标，同一事务避免进度与游标不一致。 */
    private void saveProgress(long jobId, String accountId, String onlyConversation,
                              long after, Counts counts, JsonNode collector) {
        transaction.executeWithoutResult(state -> {
            db.update("UPDATE history_recovery_job SET cursor_after = ?, fetched = ?, inserted = ?, "
                            + "restored = ?, duplicates = ?, failed = ?, skipped_unregistered = ?, "
                            + "skipped_personal = ?, skipped_other = ?, collector_pages = ?, "
                            + "collector_rows = ?, pending_sources = ?, observed_through = ?, "
                            + "historical_complete = ?, updated_at = ? WHERE id = ?",
                    after, counts.fetched, counts.inserted, counts.restored, counts.duplicates, counts.failed,
                    counts.skippedUnregistered, counts.skippedPersonal, counts.skippedOther,
                    numberOrNull(collector, "pages"), numberOrNull(collector, "rows"),
                    numberOrNull(collector, "pending_sources"),
                    numberOrNull(collector, "observed_through"),
                    collector != null && collector.has("historical_complete")
                            ? collector.path("historical_complete").asBoolean(false) : null,
                    LocalDateTime.now(), jobId);
            if (onlyConversation == null) {
                db.update("INSERT INTO history_recovery_state (account_id, cursor_position, updated_at) "
                                + "VALUES (?, ?, ?) AS fresh ON DUPLICATE KEY UPDATE "
                                + "cursor_position = fresh.cursor_position, updated_at = fresh.updated_at",
                        accountId, after, LocalDateTime.now());
            }
        });
    }

    private static Long numberOrNull(JsonNode node, String field) {
        return node != null && node.path(field).isIntegralNumber()
                ? node.path(field).asLong() : null;
    }

    private void finish(long jobId, String status, String error) {
        db.update("UPDATE history_recovery_job SET status = ?, error_message = ?, "
                        + "finished_at = ?, updated_at = ? WHERE id = ?",
                status, error, LocalDateTime.now(), LocalDateTime.now(), jobId);
    }
}
