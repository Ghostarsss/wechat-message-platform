package com.wxplatform.retrieval;

import com.wxplatform.common.Db;
import com.wxplatform.retrieval.SearchIndex.Entry;
import com.wxplatform.retrieval.SearchIndex.Scope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 检索入口：查找候选、合并排名、按当前权限回查原文；并把数据变化同步到检索目录。 */
@Service
public class RetrievalService {

    private static final Logger log = LoggerFactory.getLogger(RetrievalService.class);
    private static final int CANDIDATES = 40;
    private static final int BATCH = 300;
    /** 倒数排名融合的常数。 */
    private static final int RANK_CONSTANT = 60;

    private final Db db;
    private final SearchIndex index;
    private final SourceReader sources;

    public RetrievalService(Db db, SearchIndex index, SourceReader sources) {
        this.db = db;
        this.index = index;
        this.sources = sources;
    }

    /** @param excluded 不需要返回的来源，例如已经放进上下文的消息 */
    public List<Evidence> search(String query, Scope scope, int limit, Set<String> excluded) {
        List<List<String>> channels = new ArrayList<>();
        try {
            channels.add(index.keyword(scope, query, CANDIDATES));
            // 已确认的结论单独占一路，避免被大量旧原话挤掉。
            if (scope.types().isEmpty()) {
                channels.add(index.keyword(new Scope(scope.everything(), scope.groupId(), Set.of("CLAIM"),
                        scope.fromMillis(), scope.untilMillis()), query, 5));
            }
        } catch (IOException e) {
            log.error("search failed", e);
            return List.of();
        }
        List<Evidence> result = new ArrayList<>();
        Set<String> texts = new LinkedHashSet<>();
        for (String id : fuse(channels)) {
            if (excluded.contains(id)) {
                continue;
            }
            Evidence evidence = read(id, scope.groupId());
            // 相同内容的不同副本只占一个名额。
            if (evidence != null && texts.add(evidence.text().strip())) {
                result.add(evidence);
                if (result.size() == limit) {
                    break;
                }
            }
        }
        return result;
    }

    public Evidence read(String key, Long groupId) {
        int colon = key.indexOf(':');
        return sources.read(key.substring(0, colon), Long.parseLong(key.substring(colon + 1)), groupId);
    }

    /** 各通道只用排名合并，不直接比较关键词分数和向量距离。 */
    static List<String> fuse(List<List<String>> channels) {
        Map<String, Double> scores = new HashMap<>();
        for (List<String> channel : channels) {
            for (int rank = 1; rank <= channel.size(); rank++) {
                scores.merge(channel.get(rank - 1), 1.0 / (RANK_CONSTANT + rank), Double::sum);
            }
        }
        List<String> ids = new ArrayList<>(scores.keySet());
        ids.sort((a, b) -> {
            int order = Double.compare(scores.get(b), scores.get(a));
            return order != 0 ? order : a.compareTo(b);
        });
        return ids;
    }

    // ---- 同步 ----

    public Map<String, Object> status() {
        return Db.map("documents", index.size(),
                "pending", Db.number(db.one("SELECT COUNT(*) AS total FROM search_change"), "total"));
    }

    @EventListener(ApplicationReadyEvent.class)
    public void fillWhenEmpty() {
        if (index.size() == 0) {
            queueEverything();
        }
    }

    /** 清空后从数据库重建。重建期间检索结果不完整，不影响收消息。 */
    public void rebuild() {
        try {
            index.clear();
        } catch (IOException e) {
            throw new IllegalStateException("无法清空检索目录", e);
        }
        queueEverything();
    }

    private void queueEverything() {
        db.update("INSERT INTO search_change (object_type, object_id) "
                + "SELECT 'MESSAGE', id FROM wx_message WHERE deleted_at IS NULL AND content_text IS NOT NULL ORDER BY id");
        db.update("INSERT INTO search_change (object_type, object_id) "
                + "SELECT 'VERSION', id FROM kb_version WHERE deleted_at IS NULL AND parse_status = 'PARSED' ORDER BY id");
        db.update("INSERT INTO search_change (object_type, object_id) "
                + "SELECT 'CLAIM', id FROM wiki_claim WHERE status = 'CONFIRMED' ORDER BY id");
        db.update("INSERT INTO search_change (object_type, object_id) SELECT 'LINE', id FROM transcript_line ORDER BY id");
        db.update("INSERT INTO search_change (object_type, object_id) SELECT 'MAIL', id FROM mail_message ORDER BY id");
    }

    @Scheduled(initialDelayString = "${app.worker-initial-delay-ms:5000}", fixedDelay = 1000)
    public void sync() {
        while (syncBatch() == BATCH) {
            // 继续处理积压。
        }
    }

    /** 先写盘再删除登记；中途停止时下次重做，同一对象重复写入不会产生重复结果。 */
    private int syncBatch() {
        List<Map<String, Object>> changes = db.rows("SELECT id, object_type, object_id FROM search_change "
                + "ORDER BY id LIMIT " + BATCH);
        if (changes.isEmpty()) {
            return 0;
        }
        try {
            Set<String> done = new LinkedHashSet<>();
            for (Map<String, Object> change : changes) {
                if (done.add(change.get("objectType") + ":" + change.get("objectId"))) {
                    update((String) change.get("objectType"), Db.number(change, "objectId"));
                }
            }
            index.commit();
        } catch (IOException e) {
            log.error("search index update failed", e);
            return 0;
        }
        db.update("DELETE FROM search_change WHERE id IN ("
                        + String.join(",", Collections.nCopies(changes.size(), "?")) + ")",
                changes.stream().map(change -> change.get("id")).toArray());
        return changes.size();
    }

    private void update(String type, long id) throws IOException {
        if (type.equals("VERSION")) {
            version(id);
            return;
        }
        if (type.equals("LINE") || type.equals("MAIL")) {
            Evidence item = sources.read(type, id, null);
            if (item == null) {
                index.delete(type + ":" + id);
            } else {
                index.put(new Entry(item.key(), type, List.of(), item.title(), item.text(),
                        SourceReader.millis(item.at()), null));
            }
            return;
        }
        if (type.equals("CLAIM")) {
            Map<String, Object> row = db.one("SELECT c.fact, c.project_id, c.confirmed_at, p.name FROM wiki_claim c "
                    + "JOIN wx_project p ON p.id = c.project_id WHERE c.id = ? AND c.status = 'CONFIRMED'", id);
            if (row == null) {
                index.delete("CLAIM:" + id);
                return;
            }
            List<Long> groups = db.rows("SELECT g.group_id FROM wx_group_project g WHERE g.project_id = ?",
                    row.get("projectId")).stream().map(group -> Db.number(group, "groupId")).toList();
            index.put(new Entry("CLAIM:" + id, "CLAIM", groups, (String) row.get("name"), (String) row.get("fact"),
                    SourceReader.millis(SourceReader.time(row.get("confirmedAt"))), null));
            return;
        }
        if (type.equals("MESSAGE")) {
            Map<String, Object> row = db.one("SELECT m.content_text, m.occurred_at_utc, g.id AS group_id "
                    + "FROM wx_message m JOIN wx_group g ON g.account_id = m.account_id "
                    + "AND g.conversation_id = m.conversation_id WHERE m.id = ? AND m.deleted_at IS NULL "
                    + "AND m.content_text IS NOT NULL", id);
            if (row == null) {
                index.delete("MESSAGE:" + id);
                return;
            }
            index.put(new Entry("MESSAGE:" + id, "MESSAGE", List.of(Db.number(row, "groupId")), "",
                    (String) row.get("contentText"), SourceReader.millis(com.wxplatform.message.MessageTime.toLocal(
                            SourceReader.time(row.get("occurredAtUtc")))), null));
        }
    }

    /** 版本状态、有效期和可用群随时会变，检索目录只做初筛，返回前再按数据库核对。 */
    private void version(long id) throws IOException {
        String parent = "VERSION:" + id;
        index.deleteChildren(parent);
        Map<String, Object> version = db.one("SELECT v.id, v.document_id, v.created_at, d.title, d.group_id, d.audience "
                + "FROM kb_version v JOIN kb_document d ON d.id = v.document_id WHERE v.id = ? "
                + "AND v.deleted_at IS NULL AND (v.message_id IS NULL OR EXISTS (SELECT 1 FROM wx_message m "
                + "WHERE m.id = v.message_id AND m.deleted_at IS NULL)) "
                + "AND v.status NOT IN ('WITHDRAWN', 'SUPERSEDED')", id);
        if (version == null) {
            return;
        }
        List<Long> groups = new ArrayList<>();
        if (version.get("groupId") != null) {
            groups.add(Db.number(version, "groupId"));
        } else if ("GROUPS".equals(version.get("audience"))) {
            db.rows("SELECT group_id FROM kb_document_group WHERE document_id = ?", version.get("documentId"))
                    .forEach(row -> groups.add(Db.number(row, "groupId")));
        }
        for (Map<String, Object> block : db.rows("SELECT id, heading, business_key, body FROM kb_block "
                + "WHERE version_id = ? ORDER BY seq", id)) {
            String title = version.get("title") + " " + (block.get("heading") == null ? "" : block.get("heading"))
                    + " " + (block.get("businessKey") == null ? "" : block.get("businessKey"));
            index.put(new Entry("BLOCK:" + block.get("id"), "BLOCK", groups, title, (String) block.get("body"),
                    SourceReader.millis(SourceReader.time(version.get("createdAt"))), parent));
        }
    }
}
