package com.wxplatform.identity;

import com.wxplatform.common.Actor;
import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 登录账号：首个管理员、密码校验、停用。 */
@Service
public class UserService {

    private static final int MAX_FAILURES = 5;
    private static final Duration LOCK_TIME = Duration.ofMinutes(5);
    private static final int MAX_TRACKED = 10_000;

    private final Db db;
    private final PasswordEncoder encoder;
    /** 账号不存在时也做一次同样耗时的校验，避免从响应时间判断账号是否存在。 */
    private final String dummyHash;
    private final Map<String, Failures> failures = new ConcurrentHashMap<>();

    private record Failures(int count, Instant until) {
    }

    public UserService(Db db, PasswordEncoder encoder) {
        this.db = db;
        this.encoder = encoder;
        this.dummyHash = encoder.encode("not-a-real-password");
    }

    public boolean hasUsers() {
        return db.exists("SELECT id FROM sys_user LIMIT 1");
    }

    public List<Map<String, Object>> list() {
        List<Map<String, Object>> users = db.rows("SELECT id, username, display_name, role, enabled, "
                + "created_at FROM sys_user ORDER BY id");
        users.forEach(user -> user.put("enabled", Db.flag(user, "enabled")));
        return users;
    }

    /** 只在还没有任何账号时可用。 */
    @Transactional
    public synchronized long createFirst(String username, String displayName, String password) {
        if (hasUsers()) {
            throw ApiException.conflict("已经创建过管理员，请直接登录");
        }
        return create(username, displayName, password, "ADMIN");
    }

    @Transactional
    public long create(String username, String displayName, String password, String role) {
        Inputs.check(username.matches("[A-Za-z0-9_.@-]{2,64}"), "登录名只能用字母、数字和 _ . @ -，长度 2 到 64");
        Inputs.check(role.equals("ADMIN") || role.equals("MEMBER"), "角色无效");
        checkPassword(password);
        if (db.exists("SELECT id FROM sys_user WHERE username = ?", username)) {
            throw ApiException.conflict("登录名已存在");
        }
        LocalDateTime now = LocalDateTime.now();
        long id = db.insert("INSERT INTO sys_user (username, display_name, password_hash, role, "
                        + "created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
                username, displayName, encoder.encode(password), role, now, now);
        db.audit("user_created", Actor.name(), Db.map("userId", id, "username", username, "role", role));
        return id;
    }

    /** 校验登录。连续失败会按“登录名+来源地址”暂时锁定，不影响其他地址的正常登录。 */
    public PlatformUser login(String username, String password, String address) {
        String key = username.toLowerCase() + "|" + address;
        Failures failed = failures.get(key);
        if (failed != null && failed.count() >= MAX_FAILURES && Instant.now().isBefore(failed.until())) {
            throw new ApiException(429, "TOO_MANY_ATTEMPTS", "登录失败次数过多，请 5 分钟后再试");
        }
        Map<String, Object> row = db.one("SELECT * FROM sys_user WHERE username = ?", username);
        boolean valid = encoder.matches(password,
                row == null ? dummyHash : (String) row.get("passwordHash"));
        if (!valid || row == null || !Db.flag(row, "enabled")) {
            if (failures.size() > MAX_TRACKED) {
                failures.values().removeIf(entry -> Instant.now().isAfter(entry.until()));
            }
            failures.merge(key, new Failures(1, Instant.now().plus(LOCK_TIME)), (old, fresh) ->
                    Instant.now().isAfter(old.until()) ? fresh : new Failures(old.count() + 1, fresh.until()));
            throw new ApiException(401, "LOGIN_FAILED", "登录名或密码不正确");
        }
        failures.remove(key);
        return toUser(row);
    }

    /** 会话中的用户仍然有效时返回 true。 */
    public boolean isCurrent(PlatformUser user) {
        return db.exists("SELECT id FROM sys_user WHERE id = ? AND enabled = ? AND password_version = ?",
                user.id(), true, user.version());
    }

    @Transactional
    public PlatformUser changePassword(PlatformUser user, String current, String next) {
        Map<String, Object> row = db.one("SELECT * FROM sys_user WHERE id = ? FOR UPDATE", user.id());
        Inputs.check(row != null && encoder.matches(current, (String) row.get("passwordHash")), "当前密码不正确");
        setPassword(user.id(), next);
        return toUser(db.one("SELECT * FROM sys_user WHERE id = ?", user.id()));
    }

    @Transactional
    public void setPassword(long id, String password) {
        checkPassword(password);
        if (db.update("UPDATE sys_user SET password_hash = ?, password_version = password_version + 1, "
                + "updated_at = ? WHERE id = ?", encoder.encode(password), LocalDateTime.now(), id) == 0) {
            throw ApiException.notFound("账号不存在");
        }
        db.audit("user_password_changed", Actor.name(), Db.map("userId", id));
    }

    @Transactional
    public void setEnabled(long id, boolean enabled) {
        // 锁住全部管理员，避免两个人同时互相停用后没有可用管理员。
        List<Map<String, Object>> admins = db.rows("SELECT id FROM sys_user WHERE role = 'ADMIN' "
                + "AND enabled = ? FOR UPDATE", true);
        Inputs.check(enabled || admins.stream().anyMatch(admin -> Db.number(admin, "id") != id),
                "至少保留一个可用的管理员");
        if (db.update("UPDATE sys_user SET enabled = ?, password_version = password_version + 1, "
                + "updated_at = ? WHERE id = ?", enabled, LocalDateTime.now(), id) == 0) {
            throw ApiException.notFound("账号不存在");
        }
        db.audit("user_enabled_changed", Actor.name(), Db.map("userId", id, "enabled", enabled));
    }

    private static PlatformUser toUser(Map<String, Object> row) {
        return new PlatformUser(Db.number(row, "id"), (String) row.get("username"),
                (String) row.get("displayName"), (String) row.get("role"),
                (int) Db.number(row, "passwordVersion"));
    }

    private static void checkPassword(String password) {
        Inputs.check(password != null && password.length() >= 10, "密码至少 10 个字符");
        // bcrypt 只使用前 72 字节，更长的部分不会参与校验。
        Inputs.check(password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 72,
                "密码过长，最多 72 字节");
    }
}
