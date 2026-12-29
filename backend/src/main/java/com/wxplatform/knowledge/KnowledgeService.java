package com.wxplatform.knowledge;

import com.wxplatform.common.Actor;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import com.wxplatform.media.AttachmentService;
import com.wxplatform.retrieval.SearchQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 资料和版本。上传后是草稿，管理员发布才生效；群里收到的文件单独归类，不等于公司制度。 */
@Service
public class KnowledgeService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeService.class);
    private static final Set<String> CATEGORIES = Set.of("POLICY", "PROJECT", "OTHER");
    private static final int MAX_ATTEMPTS = 3;

    private final Db db;
    private final AttachmentService storage;
    private final SearchQueue search;
    private final TransactionTemplate transaction;

    public KnowledgeService(Db db, AttachmentService storage, SearchQueue search, TransactionTemplate transaction) {
        this.db = db;
        this.storage = storage;
        this.search = search;
        this.transaction = transaction;
    }

    // ---- 查询 ----

    public List<Map<String, Object>> list() {
        List<Map<String, Object>> documents = db.rows("SELECT d.*, p.name AS project_name, g.display_name AS group_name "
                + "FROM kb_document d LEFT JOIN wx_project p ON p.id = d.project_id "
                + "LEFT JOIN wx_group g ON g.id = d.group_id WHERE d.category <> 'GROUP_FILE' "
                + "OR EXISTS (SELECT 1 FROM kb_version v WHERE v.document_id = d.id AND v.deleted_at IS NULL) "
                + "ORDER BY d.id DESC LIMIT 300");
        for (Map<String, Object> document : documents) {
            document.put("groupIds", db.rows("SELECT group_id FROM kb_document_group WHERE document_id = ?",
                    document.get("id")).stream().map(row -> row.get("groupId")).toList());
            document.put("versions", db.rows("SELECT v.id, v.version_no, v.status, v.file_name, v.size_bytes, "
                    + "v.message_id, v.valid_from, v.valid_until, v.published_by, v.published_at, v.parse_status, "
                    + "v.parse_error, v.created_by, v.created_at, (SELECT COUNT(*) FROM kb_block b "
                    + "WHERE b.version_id = v.id) AS block_count FROM kb_version v WHERE v.document_id = ? "
                    + "AND v.deleted_at IS NULL "
                    + "ORDER BY v.version_no DESC LIMIT 20", document.get("id")));
        }
        return documents;
    }

    public Map<String, Object> compare(long beforeId, long afterId, String keyColumn) {
        Inputs.check(beforeId != afterId, "请选择两个不同的版本");
        return VersionDiff.compare(db, rows(beforeId), rows(afterId), keyColumn);
    }

    private List<Map<String, Object>> rows(long versionId) {
        if (!db.exists("SELECT id FROM kb_version WHERE id = ? AND deleted_at IS NULL AND parse_status = 'PARSED'", versionId)) {
            throw ApiException.badRequest("文件还没有解析完成");
        }
        return db.rows("SELECT location, data_json FROM kb_block WHERE version_id = ? ORDER BY seq", versionId);
    }

    public Map<String, Object> version(long id) {
        Map<String, Object> version = db.one("SELECT * FROM kb_version WHERE id = ? AND deleted_at IS NULL", id);
        if (version == null) {
            throw ApiException.notFound("资料版本不存在");
        }
        return version;
    }

    // ---- 上传与发布 ----

    /** @param documentId null 时新建资料，否则为已有资料增加一版 */
    @Transactional
    public Map<String, Object> upload(Long documentId, JsonNode info, MultipartFile file) throws IOException {
        String name = file.getOriginalFilename() == null ? "" : file.getOriginalFilename().replace('\\', '/');
        name = Inputs.cut(name.substring(name.lastIndexOf('/') + 1).trim(), 255);
        String extension = extension(name);
        Inputs.check(DocumentParser.SUPPORTED.contains(extension), "支持 xlsx、xls、csv、docx、pptx、pdf、md、txt 文件");
        Inputs.check(!file.isEmpty(), "文件是空的");
        LocalDateTime now = LocalDateTime.now();
        long id;
        if (documentId == null) {
            String category = Inputs.text(info, "category", "资料类别", 16);
            Inputs.check(CATEGORIES.contains(category), "资料类别无效");
            Long project = info.hasNonNull("projectId") ? Inputs.id(info.get("projectId"), "项目") : null;
            id = db.insert("INSERT INTO kb_document (title, category, project_id, audience, created_by, created_at) "
                    + "VALUES (?, ?, ?, 'INTERNAL', ?, ?)", Inputs.text(info, "title", "资料名称", 255), category,
                    project, Actor.name(), now);
        } else {
            id = documentId;
            Map<String, Object> document = db.one("SELECT category FROM kb_document WHERE id = ? FOR UPDATE", id);
            if (document == null) {
                throw ApiException.notFound("资料不存在");
            }
            Inputs.check(!"GROUP_FILE".equals(document.get("category")), "群文件的版本来自群消息，不能手工上传");
        }
        String relative = "knowledge/" + now.getYear() + "/" + UUID.randomUUID() + "." + extension;
        Path target = storage.resolveStoredPath(relative);
        Files.createDirectories(target.getParent());
        String sha256;
        try (InputStream in = file.getInputStream(); DigestOutputStream out = new DigestOutputStream(
                Files.newOutputStream(target), MessageDigest.getInstance("SHA-256"))) {
            in.transferTo(out);
            sha256 = HexFormat.of().formatHex(out.getMessageDigest().digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        long version = db.insert("INSERT INTO kb_version (document_id, version_no, status, file_name, storage_path, "
                        + "sha256, size_bytes, created_by, created_at) SELECT ?, COALESCE(MAX(version_no), 0) + 1, "
                        + "'DRAFT', ?, ?, ?, ?, ?, ? FROM kb_version WHERE document_id = ?",
                id, name, relative, sha256, file.getSize(), Actor.name(), now, id);
        db.audit("knowledge_uploaded", Actor.name(), Db.map("documentId", id, "versionId", version));
        return Db.map("documentId", id, "versionId", version);
    }

    /** 设置资料可以用于哪些群的回复。空列表表示只供后台查看。 */
    @Transactional
    public void audience(long documentId, List<Long> groupIds) {
        Map<String, Object> document = db.one("SELECT category FROM kb_document WHERE id = ? FOR UPDATE", documentId);
        if (document == null) {
            throw ApiException.notFound("资料不存在");
        }
        Inputs.check(!"GROUP_FILE".equals(document.get("category")), "群文件只能用于它所在的群");
        db.update("DELETE FROM kb_document_group WHERE document_id = ?", documentId);
        for (Long group : groupIds) {
            Inputs.check(db.exists("SELECT id FROM wx_group WHERE id = ?", group), "群不存在");
            db.update("INSERT INTO kb_document_group (document_id, group_id) VALUES (?, ?)", documentId, group);
        }
        db.update("UPDATE kb_document SET audience = ? WHERE id = ?",
                groupIds.isEmpty() ? "INTERNAL" : "GROUPS", documentId);
        reindex(documentId);
        db.audit("knowledge_audience_changed", Actor.name(), Db.map("documentId", documentId, "groupIds", groupIds));
    }

    /** 发布一版并替代之前的版本。 */
    @Transactional
    public void publish(long versionId, LocalDateTime from, LocalDateTime until) {
        Map<String, Object> version = version(versionId);
        db.one("SELECT id FROM kb_document WHERE id = ? FOR UPDATE", version.get("documentId"));
        Inputs.check("DRAFT".equals(version.get("status")), "只有草稿可以发布");
        Inputs.check("PARSED".equals(version.get("parseStatus")), "文件还没有解析成功，不能发布");
        Inputs.check(until == null || until.isAfter(from == null ? LocalDateTime.now() : from), "失效时间必须晚于生效时间");
        LocalDateTime now = LocalDateTime.now();
        // DATETIME 按秒四舍五入，先截断才能立即生效。
        LocalDateTime start = from == null ? now.truncatedTo(ChronoUnit.SECONDS) : from;
        if (start.isAfter(now)) {
            // 新版生效前旧版继续有效，到时自动失效，不会出现两份同时有效。
            db.update("UPDATE kb_version SET valid_until = ? WHERE document_id = ? AND status = 'PUBLISHED' "
                    + "AND (valid_until IS NULL OR valid_until > ?)", start, version.get("documentId"), start);
        } else {
            db.update("UPDATE kb_version SET status = 'SUPERSEDED' WHERE document_id = ? AND status = 'PUBLISHED'",
                    version.get("documentId"));
        }
        db.update("UPDATE kb_version SET status = 'PUBLISHED', valid_from = ?, valid_until = ?, published_by = ?, "
                + "published_at = ? WHERE id = ?", start, until, Actor.name(), now, versionId);
        reindex(Db.number(version, "documentId"));
        db.audit("knowledge_published", Actor.name(), Db.map("versionId", versionId));
    }

    @Transactional
    public void withdraw(long versionId) {
        Map<String, Object> version = version(versionId);
        Inputs.check(!"RECEIVED".equals(version.get("status")), "群文件随群消息保留，不能单独撤回");
        db.update("UPDATE kb_version SET status = 'WITHDRAWN' WHERE id = ?", versionId);
        reindex(Db.number(version, "documentId"));
        db.audit("knowledge_withdrawn", Actor.name(), Db.map("versionId", versionId));
    }

    @Transactional
    public void reparse(long versionId) {
        version(versionId);
        db.update("UPDATE kb_version SET parse_status = 'PENDING', parse_attempts = 0, parse_error = NULL WHERE id = ?",
                versionId);
    }

    private void reindex(long documentId) {
        db.rows("SELECT id FROM kb_version WHERE document_id = ? AND deleted_at IS NULL", documentId)
                .forEach(row -> search.version(Db.number(row, "id")));
    }

    static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase();
    }

    // ---- 后台任务 ----

    @Scheduled(initialDelayString = "${app.worker-initial-delay-ms:5000}", fixedDelay = 5000)
    public void work() {
        collectGroupFiles();
        for (Map<String, Object> version : db.rows("SELECT id, storage_path, file_name, parse_attempts FROM kb_version "
                + "WHERE deleted_at IS NULL AND parse_status = 'PENDING' ORDER BY id LIMIT 20")) {
            parse(version);
        }
        // 只删没有任何版本行的群文件资料；软删除的版本行还在，不会被这里物理删除。
        db.update("DELETE FROM kb_document WHERE category = 'GROUP_FILE' "
                + "AND NOT EXISTS (SELECT 1 FROM kb_version v WHERE v.document_id = kb_document.id)");
    }

    /** 已下载的群文件登记为资料。同群同名视为同一份文件的新版本，内容完全相同的不重复登记。 */
    private void collectGroupFiles() {
        for (Map<String, Object> file : db.rows("SELECT a.id, a.message_id, a.original_name, a.storage_path, a.sha256, "
                + "a.size_bytes, g.id AS group_id FROM wx_attachment a JOIN wx_message m ON m.id = a.message_id "
                + "JOIN wx_group g ON g.account_id = m.account_id AND g.conversation_id = m.conversation_id "
                + "LEFT JOIN kb_version v ON v.attachment_id = a.id WHERE a.deleted_at IS NULL AND m.deleted_at IS NULL "
                + "AND a.media_kind = 'FILE' AND a.status = 'SUCCESS' "
                + "AND v.id IS NULL AND LOWER(SUBSTRING_INDEX(a.original_name, '.', -1)) "
                + "IN ('xlsx', 'xls', 'csv', 'docx', 'pptx', 'pdf', 'md', 'txt') "
                + "ORDER BY m.occurred_at_utc, a.id LIMIT 100")) {
            try {
                transaction.executeWithoutResult(status -> collect(file));
            } catch (RuntimeException e) {
                log.warn("group file {} not registered: {}", file.get("id"), e.toString());
            }
        }
    }

    private void collect(Map<String, Object> file) {
        String name = Inputs.cut((String) file.get("originalName"), 255);
        LocalDateTime now = LocalDateTime.now();
        // “报价(1).xlsx”是重复下载时自动加的编号，与原名视为同一份。
        String key = name.toLowerCase().replaceAll("\\s*[(（]\\d{1,2}[)）](?=\\.[^.]+$)", "");
        db.update("INSERT IGNORE INTO kb_document (title, category, group_id, name_key, audience, created_by, created_at) "
                + "VALUES (?, 'GROUP_FILE', ?, ?, 'GROUPS', '群文件', ?)", name, file.get("groupId"), key, now);
        long document = Db.number(db.one("SELECT id FROM kb_document WHERE group_id = ? AND name_key = ? FOR UPDATE",
                file.get("groupId"), key), "id");
        db.insert("INSERT INTO kb_version (document_id, version_no, status, file_name, storage_path, sha256, size_bytes, "
                        + "message_id, attachment_id, created_by, created_at) SELECT ?, COALESCE(MAX(version_no), 0) + 1, "
                        + "'RECEIVED', ?, ?, ?, ?, ?, ?, '群文件', ? FROM kb_version WHERE document_id = ?",
                document, name, file.get("storagePath"), file.get("sha256"), file.get("sizeBytes"),
                file.get("messageId"), file.get("id"), now, document);
    }

    private void parse(Map<String, Object> version) {
        long id = Db.number(version, "id");
        int attempt = (int) Db.number(version, "parseAttempts") + 1;
        db.update("UPDATE kb_version SET parse_attempts = ? WHERE id = ?", attempt, id);
        try {
            Path file = storage.resolveStoredPath((String) version.get("storagePath"));
            if (file == null || !Files.isRegularFile(file)) {
                throw new IOException("文件不存在");
            }
            DocumentParser.Result result = DocumentParser.parse(file, extension((String) version.get("fileName")));
            transaction.executeWithoutResult(status -> {
                if (db.one("SELECT id FROM kb_version WHERE id = ? AND deleted_at IS NULL FOR UPDATE", id) == null) {
                    return;
                }
                db.update("DELETE FROM kb_block WHERE version_id = ?", id);
                int seq = 0;
                for (DocumentParser.Block block : result.blocks()) {
                    db.update("INSERT INTO kb_block (version_id, seq, heading, location, business_key, body, data_json) "
                                    + "VALUES (?, ?, ?, ?, ?, ?, ?)", id, ++seq, Inputs.cut(block.heading(), 500),
                            Inputs.cut(block.location(), 255), block.businessKey(), block.body(),
                            block.columns() == null ? null : db.json(block.columns()));
                }
                db.update("UPDATE kb_version SET parse_status = ?, parse_error = ? WHERE id = ?",
                        result.blocks().isEmpty() ? "NEEDS_OCR" : "PARSED",
                        result.blocks().isEmpty() ? "没有读到文字，可能是扫描件、图片或空文件" : result.note(), id);
                search.version(id);
            });
        } catch (IOException | RuntimeException | LinkageError e) {
            log.warn("document version {} parse attempt {} failed: {}", id, attempt, e.toString());
            db.update("UPDATE kb_version SET parse_status = ?, parse_error = ? WHERE id = ?",
                    attempt >= MAX_ATTEMPTS ? "FAILED" : "PENDING",
                    Inputs.cut("解析失败，文件可能已损坏、加密或过大：" + e.getMessage(), 500), id);
        }
    }
}
