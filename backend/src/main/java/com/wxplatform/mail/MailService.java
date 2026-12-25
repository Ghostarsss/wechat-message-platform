package com.wxplatform.mail;

import com.wxplatform.ai.SecretVault;
import com.wxplatform.common.Actor;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import com.wxplatform.retrieval.SearchQueue;
import jakarta.mail.Address;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Store;
import jakarta.mail.UIDFolder;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.search.ComparisonTerm;
import jakarta.mail.search.ReceivedDateTerm;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.StringJoiner;

/** 只读收取邮箱。不发信、不标记已读、不删除，也不下载附件。 */
@Service
public class MailService {

    private static final Logger log = LoggerFactory.getLogger(MailService.class);
    private static final int BATCH = 200;
    private static final int MAX_BYTES = 30 * 1024 * 1024;
    private static final Set<String> LOCAL = Set.of("127.0.0.1", "localhost");

    private final Db db;
    private final SecretVault vault;
    private final SearchQueue search;
    private final TransactionTemplate transaction;

    public MailService(Db db, SecretVault vault, SearchQueue search, TransactionTemplate transaction) {
        this.db = db;
        this.vault = vault;
        this.search = search;
        this.transaction = transaction;
    }

    public List<Map<String, Object>> accounts() {
        List<Map<String, Object>> accounts = db.rows("SELECT a.id, a.name, a.host, a.port, a.username, a.folder, "
                + "a.project_id, a.since, a.enabled, a.last_sync_at, a.last_error, p.name AS project_name, "
                + "(SELECT COUNT(*) FROM mail_message m WHERE m.account_id = a.id) AS message_count FROM mail_account a "
                + "LEFT JOIN wx_project p ON p.id = a.project_id ORDER BY a.id");
        accounts.forEach(account -> account.put("enabled", Db.flag(account, "enabled")));
        return accounts;
    }

    public List<Map<String, Object>> messages(String keyword, int page) {
        String like = keyword == null || keyword.isBlank() ? "%"
                : "%" + keyword.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        List<Map<String, Object>> messages = db.rows("SELECT m.id, m.sender, m.recipients, m.subject, m.sent_at, m.body, "
                        + "m.quoted, m.attachments, a.name AS account_name, p.name AS project_name FROM mail_message m "
                        + "JOIN mail_account a ON a.id = m.account_id LEFT JOIN wx_project p ON p.id = a.project_id "
                        + "WHERE m.subject LIKE ? OR m.sender LIKE ? ORDER BY m.sent_at DESC, m.id DESC LIMIT 50 OFFSET ?",
                like, like, Math.max(0, page) * 50);
        messages.forEach(message -> message.put("attachments", message.get("attachments") == null ? List.of()
                : db.parse(message.get("attachments"))));
        return messages;
    }

    /** 先用填写的内容登录一次，成功后才保存。 */
    public long create(JsonNode body) {
        String host = Inputs.text(body, "host", "IMAP 服务器", 255);
        Inputs.check(host.matches("[A-Za-z0-9.-]+"), "IMAP 服务器格式无效");
        int port = (int) Inputs.id(body.path("port"), "端口");
        Inputs.check(port <= 65535, "端口无效");
        String username = Inputs.text(body, "username", "登录名", 255);
        String password = Inputs.text(body, "password", "专用密码或授权码", 500);
        String folder = Inputs.text(body, "folder", "文件夹", 255);
        LocalDateTime since = Inputs.optionalTime(body, "since", "起始时间");
        Inputs.check(since != null, "请选择起始时间");
        try (Store store = connect(host, port, username, password)) {
            if (!store.getFolder(folder).exists()) {
                throw ApiException.badRequest("邮箱中没有文件夹“" + folder + "”");
            }
        } catch (MessagingException e) {
            throw ApiException.badRequest(reason(e));
        }
        long id = db.insert("INSERT INTO mail_account (name, host, port, username, encrypted_password, folder, project_id, "
                        + "since, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", Inputs.text(body, "name", "名称", 128),
                host, port, username, vault.encrypt(password), folder,
                body.hasNonNull("projectId") ? Inputs.id(body.get("projectId"), "项目") : null, since, LocalDateTime.now());
        db.audit("mail_account_added", Actor.name(), Db.map("accountId", id));
        return id;
    }

    @Transactional
    public void enable(long id, boolean enabled) {
        if (db.update("UPDATE mail_account SET enabled = ?, last_error = NULL WHERE id = ?", enabled, id) == 0) {
            throw ApiException.notFound("邮箱不存在");
        }
        db.audit("mail_account_enabled_changed", Actor.name(), Db.map("accountId", id, "enabled", enabled));
    }

    /** 删除连接和已收取的邮件，邮箱服务器上的邮件不受影响。 */
    @Transactional
    public void delete(long id) {
        db.update("INSERT INTO search_change (object_type, object_id) SELECT 'MAIL', id FROM mail_message "
                + "WHERE account_id = ?", id);
        db.update("DELETE FROM mail_account WHERE id = ?", id);
        db.audit("mail_account_deleted", Actor.name(), Db.map("accountId", id));
    }

    /** 每 2 分钟检查一次。一个邮箱失败不影响其他邮箱。 */
    @Scheduled(initialDelayString = "${app.worker-initial-delay-ms:5000}", fixedDelay = 120_000)
    public void sync() {
        for (Map<String, Object> account : db.rows("SELECT * FROM mail_account WHERE enabled = 1 ORDER BY id")) {
            Object id = account.get("id");
            try {
                sync(account);
                db.update("UPDATE mail_account SET last_sync_at = ?, last_error = NULL WHERE id = ?", LocalDateTime.now(), id);
            } catch (MessagingException e) {
                log.warn("mail account {} sync failed: {}", id, e.toString());
                db.update("UPDATE mail_account SET last_error = ? WHERE id = ?", reason(e), id);
            } catch (RuntimeException e) {
                log.warn("mail account {} sync failed", id, e);
                db.update("UPDATE mail_account SET last_error = ? WHERE id = ?",
                        e instanceof ApiException ? Inputs.cut(e.getMessage(), 500) : "同步异常，详情见服务日志", id);
            }
        }
    }

    private void sync(Map<String, Object> account) throws MessagingException {
        long id = Db.number(account, "id");
        Date since = Date.from(((LocalDateTime) account.get("since")).atZone(ZoneId.systemDefault()).toInstant());
        try (Store store = connect((String) account.get("host"), (int) Db.number(account, "port"),
                (String) account.get("username"), vault.decrypt((String) account.get("encryptedPassword")));
             Folder folder = store.getFolder((String) account.get("folder"))) {
            // 只读打开，不会把邮件标为已读。
            folder.open(Folder.READ_ONLY);
            UIDFolder uids = (UIDFolder) folder;
            long validity = uids.getUIDValidity();
            long last = Db.number(account, "lastUid");
            if (account.get("uidValidity") == null || Db.number(account, "uidValidity") != validity) {
                // UID 已重新编号，从头核对；已入库的邮件靠邮件标识去重。
                last = 0;
                db.update("UPDATE mail_account SET uid_validity = ?, last_uid = 0 WHERE id = ?", validity, id);
            }
            Message[] found = last == 0 ? folder.search(new ReceivedDateTerm(ComparisonTerm.GE, since))
                    : uids.getMessagesByUID(last + 1, UIDFolder.LASTUID);
            List<Map.Entry<Long, Message>> fresh = new ArrayList<>();
            for (Message message : found) {
                // 查询 last+1:* 时，服务器总会返回最后一封。
                long uid = message == null ? 0 : uids.getUID(message);
                if (uid > last) {
                    fresh.add(Map.entry(uid, message));
                }
            }
            fresh.sort(Comparator.comparing(Map.Entry::getKey));
            for (Map.Entry<Long, Message> entry : fresh.subList(0, Math.min(BATCH, fresh.size()))) {
                Map<String, Object> parsed = parse(entry.getValue(), since);
                transaction.executeWithoutResult(status -> {
                    if (parsed != null) {
                        save(id, parsed);
                    }
                    db.update("UPDATE mail_account SET last_uid = ? WHERE id = ?", entry.getKey(), id);
                });
            }
        }
    }

    /** 单封邮件格式损坏时只保留标题等信息，不阻塞后面的邮件。连接中断时抛出异常，下次继续。 */
    private Map<String, Object> parse(Message message, Date since) throws MessagingException {
        Date received = message.getReceivedDate();
        if (received != null && received.before(since)) {
            return null;
        }
        Date sent = message.getSentDate() != null ? message.getSentDate() : received != null ? received : new Date();
        String own = header(message, "Message-ID");
        String sender = addresses(message.getFrom());
        String subject = message.getSubject();
        String key = own != null ? own : sender + "|" + sent.getTime() + "|" + subject + "|" + message.getSize();
        String references = header(message, "References");
        String thread = references != null ? references.trim().split("\\s+")[0]
                : header(message, "In-Reply-To") != null ? header(message, "In-Reply-To").trim() : key;
        String[] text = {"（邮件过大，没有读取正文）", null};
        List<String> attachments = List.of();
        if (message.getSize() <= MAX_BYTES) {
            try {
                MailContent content = MailContent.read(message);
                text = content.split();
                attachments = content.attachments;
            } catch (IOException | RuntimeException e) {
                log.warn("cannot read mail body: {}", e.toString());
                text = new String[]{"（正文无法读取）", null};
            }
        }
        return Db.map("key", Db.hash(key), "thread", Db.hash(thread), "sender", Inputs.cut(sender, 500),
                "recipients", Inputs.cut(addresses(message.getAllRecipients()), 4000), "subject", Inputs.cut(subject, 1000),
                "sentAt", LocalDateTime.ofInstant(sent.toInstant(), ZoneId.systemDefault()), "body", text[0],
                "quoted", text[1], "attachments", attachments.isEmpty() ? null : db.json(attachments));
    }

    private void save(long account, Map<String, Object> mail) {
        if (db.exists("SELECT id FROM mail_message WHERE account_id = ? AND message_key = ?", account, mail.get("key"))) {
            return;
        }
        search.mail(db.insert("INSERT INTO mail_message (account_id, message_key, thread_key, sender, recipients, subject, "
                        + "sent_at, body, quoted, attachments, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                account, mail.get("key"), mail.get("thread"), mail.get("sender"), mail.get("recipients"),
                mail.get("subject"), mail.get("sentAt"), mail.get("body"), mail.get("quoted"), mail.get("attachments"),
                LocalDateTime.now()));
    }

    private static String header(Message message, String name) throws MessagingException {
        String[] values = message.getHeader(name);
        return values == null || values.length == 0 || values[0].isBlank() ? null : values[0].trim();
    }

    private static String addresses(Address[] addresses) {
        StringJoiner result = new StringJoiner("；");
        for (Address address : addresses == null ? new Address[0] : addresses) {
            result.add(address instanceof InternetAddress mail ? mail.toUnicodeString() : address.toString());
        }
        return result.toString();
    }

    /** 除本机测试地址外一律使用加密连接并核对服务器证书。 */
    private static Store connect(String host, int port, String username, String password) throws MessagingException {
        String protocol = LOCAL.contains(host) ? "imap" : "imaps";
        Properties properties = new Properties();
        properties.put("mail." + protocol + ".ssl.checkserveridentity", "true");
        properties.put("mail." + protocol + ".connectiontimeout", "10000");
        properties.put("mail." + protocol + ".timeout", "60000");
        properties.put("mail." + protocol + ".writetimeout", "10000");
        Store store = Session.getInstance(properties).getStore(protocol);
        store.connect(host, port, username, password);
        // 部分国内邮箱要求客户端先表明身份，否则拒绝读取。
        if (store instanceof IMAPStore imap && imap.hasCapability("ID")) {
            imap.id(Map.of("name", "mail-reader", "version", "1.0"));
        }
        return store;
    }

    private static String reason(MessagingException e) {
        return e instanceof AuthenticationFailedException
                ? "登录被拒绝。请确认已开启 IMAP，并使用专用密码或授权码；不支持只允许 OAuth 登录的邮箱"
                : Inputs.cut("无法连接或读取邮箱：" + e.getMessage(), 500);
    }
}
