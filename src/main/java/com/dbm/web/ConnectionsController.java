package com.dbm.web;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseBody;

import com.dbm.domain.DbType;
import com.dbm.domain.Profile;
import com.dbm.domain.Role;
import com.dbm.jdbc.ConnectionFactory;
import com.dbm.metadata.SchemaCaptureService;
import com.dbm.safety.AuditService;
import com.dbm.safety.DatabaseGuard;
import com.dbm.store.ProfileRepository;

/**
 * 连接管理页面与其 REST 接口。
 *
 * <p>安全要求：</p>
 * <ul>
 *   <li>明文密码只允许从浏览器<b>写入</b>，任何接口都不会回显密码；</li>
 *   <li>编辑时密码留空表示保留原密码（由 ProfileRepository 处理）；</li>
 *   <li>角色为 OLD（旧库 / 源库）的连接始终被强制只读，界面开关也会被锁定；</li>
 *   <li>测试连接与数据库列表只走只读连接，不会对任何库产生写操作。</li>
 * </ul>
 */
@Controller
public class ConnectionsController {

    private final ProfileRepository profiles;
    private final ConnectionFactory connections;
    private final SchemaCaptureService schema;
    private final DatabaseGuard guard;
    private final AuditService audit;

    public ConnectionsController(ProfileRepository profiles, ConnectionFactory connections,
                                 SchemaCaptureService schema, DatabaseGuard guard, AuditService audit) {
        this.profiles = profiles;
        this.connections = connections;
        this.schema = schema;
        this.guard = guard;
        this.audit = audit;
    }

    // ------------------------------------------------------------------- pages

    @GetMapping("/connections")
    public String page(Model model) {
        List<Profile> all = profiles.findAll();
        model.addAttribute("pageTitle", "连接管理");
        model.addAttribute("breadcrumb", "数据库");
        model.addAttribute("profiles", ProfileViews.views(all, guard));
        model.addAttribute("profileNames", profileNames(all));
        model.addAttribute("roles", roleOptions());
        model.addAttribute("dbTypes", dbTypeOptions());
        return "connections";
    }

    // -------------------------------------------------------------------- REST

    /** 连接配置列表（不含任何密码字段）。 */
    @GetMapping("/api/connections")
    @ResponseBody
    public List<Map<String, Object>> list() {
        return ProfileViews.views(profiles.findAll(), guard);
    }

    /** 新建或更新连接配置。密码为空表示保留原密码（仅编辑时允许）。 */
    @PostMapping("/api/connections")
    @ResponseBody
    public Map<String, Object> save(@RequestBody ProfileForm form) {
        boolean creating = form == null || form.id == null || form.id.isBlank();
        Profile incoming = buildProfile(form, creating);
        String plainPassword = form == null || form.password == null || form.password.isBlank()
                ? null : form.password;
        Profile saved = profiles.save(incoming, plainPassword);
        audit.info(creating ? "CREATE_CONNECTION" : "UPDATE_CONNECTION", saved.displayName(),
                "角色=" + saved.getRole() + "，只读=" + saved.isReadOnly()
                        + "，目标库=" + WebText.none(guard.resolveDatabaseName(saved)));
        Map<String, Object> payload = ok(creating ? "连接配置已创建" : "连接配置已保存");
        payload.put("profile", ProfileViews.view(saved, guard));
        return payload;
    }

    /** 异步测试连接（只读探测，不写入数据库）。 */
    @PostMapping("/api/connections/{id}/test")
    @ResponseBody
    public Map<String, Object> test(@PathVariable String id) {
        Profile profile = profiles.findRequired(id);
        ConnectionFactory.TestResult result = connections.test(profile);
        profiles.markChecked(id, result.healthy(), result.message());
        if (result.healthy()) {
            audit.allowed("TEST_CONNECTION", profile.displayName(),
                    result.message() + "，耗时 " + result.millis() + " ms，数据库=" + result.database());
        } else {
            audit.error("TEST_CONNECTION", profile.displayName(), result.message());
        }
        Profile updated = profiles.findRequired(id);
        Map<String, Object> payload = testPayload(result);
        payload.put("profile", ProfileViews.view(updated, guard));
        return payload;
    }

    /**
     * 用「当前表单值」测试连接：不保存配置、不更新最近检测状态，仅做一次只读探测。
     *
     * <p>密码留空且带了已保存连接的 id 时，沿用该连接已保存的密码；否则使用表单里的明文密码。</p>
     */
    @PostMapping("/api/connections/test-draft")
    @ResponseBody
    public Map<String, Object> testDraft(@RequestBody ProfileForm form) {
        boolean creating = form == null || form.id == null || form.id.isBlank();
        Profile draft = buildProfile(form, creating);
        String plainPassword = form == null || form.password == null || form.password.isBlank()
                ? null : form.password;
        if (plainPassword != null) {
            draft.setPasswordEnc(profiles.encryptPassword(plainPassword));
        } else if (!creating) {
            draft.setPasswordEnc(profiles.findRequired(form.id.trim()).getPasswordEnc());
        }
        ConnectionFactory.TestResult result = connections.test(draft);
        if (result.healthy()) {
            audit.allowed("TEST_CONNECTION_DRAFT", draft.displayName(),
                    result.message() + "，耗时 " + result.millis() + " ms，数据库=" + result.database());
        } else {
            audit.error("TEST_CONNECTION_DRAFT", draft.displayName(), result.message());
        }
        return testPayload(result);
    }

    /** 测试连接的统一返回体（不包含任何密码字段）。 */
    private static Map<String, Object> testPayload(ConnectionFactory.TestResult result) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", true);
        payload.put("healthy", result.healthy());
        payload.put("serverVersion", result.serverVersion());
        payload.put("database", result.database());
        payload.put("message", result.message());
        payload.put("millis", result.millis());
        payload.put("durationText", WebText.duration(result.millis()));
        return payload;
    }

    /** 删除连接配置（只删本地元数据，绝不触碰任何业务库）。 */
    @PostMapping("/api/connections/{id}/delete")
    @ResponseBody
    public Map<String, Object> delete(@PathVariable String id) {
        Profile profile = profiles.findRequired(id);
        profiles.delete(id);
        audit.info("DELETE_CONNECTION", profile.displayName(),
                "连接配置已从本地元数据中删除，业务数据库未发生任何变化");
        return ok("连接配置已删除：" + profile.displayName());
    }

    /** 服务器上的数据库列表（只读元数据查询）。 */
    @GetMapping("/api/connections/{id}/databases")
    @ResponseBody
    public Map<String, Object> databases(@PathVariable String id) throws SQLException {
        Profile profile = profiles.findRequired(id);
        List<String> databases = schema.listDatabases(profile);
        Map<String, Object> payload = ok("共发现 " + databases.size() + " 个数据库");
        payload.put("databases", databases);
        payload.put("count", databases.size());
        return payload;
    }

    // ------------------------------------------------------------------ helpers

    private Profile buildProfile(ProfileForm form, boolean creating) {
        if (form == null) {
            throw new IllegalArgumentException("缺少连接配置参数。");
        }
        String name = requireText(form.name, "连接名称", 80);
        Role role = parseRole(form.role);
        DbType dbType = parseDbType(form.dbType);
        String jdbcUrl = optionalText(form.jdbcUrl, 2000);
        String host = optionalText(form.host, 255);
        String database = optionalText(form.database, 128);
        String username = optionalText(form.username, 128);
        if (jdbcUrl == null) {
            if (host == null) {
                throw new IllegalArgumentException("未填写主机地址时必须填写自定义 JDBC URL。");
            }
            if (database == null) {
                throw new IllegalArgumentException("未填写数据库名时必须填写自定义 JDBC URL。");
            }
        }
        if (username == null) {
            throw new IllegalArgumentException("数据库用户名不能为空。");
        }
        Integer port = form.port;
        if (port != null && (port < 1 || port > 65535)) {
            throw new IllegalArgumentException("端口必须在 1~65535 之间。");
        }
        if (port == null) {
            port = dbType.getDefaultPort();
        }
        if (creating) {
            if (form.password == null || form.password.isBlank()) {
                throw new IllegalArgumentException("新建连接必须填写密码。");
            }
        } else if (form.password != null && form.password.length() > 1024) {
            throw new IllegalArgumentException("密码长度不能超过 1024 个字符。");
        }

        Profile existing = null;
        if (!creating) {
            existing = profiles.findRequired(form.id.trim());
        }

        Profile profile = new Profile();
        profile.setId(creating ? null : form.id.trim());
        profile.setName(name);
        profile.setRole(role);
        profile.setDbType(dbType);
        profile.setHost(host);
        profile.setPort(port);
        profile.setDatabase(database);
        profile.setUsername(username);
        // 旧数据库永远只读：无论前端传什么，这里都强制打开只读开关
        profile.setReadOnly(Boolean.TRUE.equals(form.readOnly) || role == Role.OLD);
        // 「旧库副本」必须绑定来源正式旧库：导出正式脚本时据此自动带出正式执行目标
        if (role == Role.REPLICA) {
            String parentId = optionalText(form.parentProfileId, 64);
            if (parentId == null) {
                throw new IllegalArgumentException("「旧库副本」必须选择它的来源（正式旧库连接）。");
            }
            Profile parent = profiles.find(parentId).orElseThrow(() ->
                    new IllegalArgumentException("来源正式旧库连接不存在：" + parentId));
            profile.setParentProfileId(parent.getId());
            profile.setCopiedDatabase(optionalText(form.copiedDatabase, 128));
            profile.setBackupFilePath(optionalText(form.backupFilePath, 500));
            profile.setCopiedAt(existing != null && existing.getCopiedAt() != null
                    ? existing.getCopiedAt() : Instant.now());
        } else {
            profile.setParentProfileId(null);
            profile.setCopiedDatabase(null);
            profile.setBackupFilePath(null);
            profile.setCopiedAt(null);
        }
        profile.setJdbcUrl(jdbcUrl);
        profile.setOracleSid(Boolean.TRUE.equals(form.oracleSid));
        profile.setRemark(optionalText(form.remark, 500));
        Map<String, String> properties = sanitizeProperties(form.properties);
        if (properties == null) {
            properties = existing != null && existing.getProperties() != null
                    ? new LinkedHashMap<>(existing.getProperties()) : new LinkedHashMap<>();
        }
        profile.setProperties(properties);
        return profile;
    }

    private static Map<String, String> sanitizeProperties(Map<String, String> properties) {
        if (properties == null) {
            return null;
        }
        if (properties.size() > 50) {
            throw new IllegalArgumentException("连接属性最多允许 50 项。");
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : properties.entrySet()) {
            String key = entry.getKey() == null ? null : entry.getKey().trim();
            String value = entry.getValue() == null ? null : entry.getValue().trim();
            if (key == null || key.isEmpty() || value == null) {
                continue;
            }
            if (key.length() > 80 || value.length() > 255) {
                throw new IllegalArgumentException("连接属性的名称或值过长。");
            }
            out.put(key, value);
        }
        return out;
    }

    private static Role parseRole(String value) {
        String text = requireText(value, "连接角色", 20).toUpperCase(Locale.ROOT);
        for (Role role : Role.values()) {
            if (role.name().equals(text)) {
                return role;
            }
        }
        throw new IllegalArgumentException("未知的连接角色：" + value);
    }

    private static DbType parseDbType(String value) {
        try {
            return DbType.fromCode(requireText(value, "数据库类型", 30));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("未知的数据库类型：" + value);
        }
    }

    private static String requireText(String value, String label, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + "不能为空。");
        }
        String text = value.strip();
        if (text.length() > maxLength) {
            throw new IllegalArgumentException(label + "长度不能超过 " + maxLength + " 个字符。");
        }
        return text;
    }

    private static String optionalText(String value, int maxLength) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String text = value.strip();
        if (text.length() > maxLength) {
            throw new IllegalArgumentException("输入内容过长（上限 " + maxLength + " 个字符）。");
        }
        return text;
    }

    private static Map<String, String> profileNames(List<Profile> all) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Profile profile : all) {
            out.put(profile.getId(), profile.getName());
        }
        return out;
    }

    private static List<Map<String, Object>> roleOptions() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Role role : Role.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("value", role.name());
            m.put("label", role.getDisplayName());
            m.put("source", role.isSource());
            out.add(m);
        }
        return out;
    }

    private static List<Map<String, Object>> dbTypeOptions() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (DbType type : DbType.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("value", type.name());
            m.put("code", type.getCode());
            m.put("label", type.getDisplayName());
            m.put("defaultPort", type.getDefaultPort());
            out.add(m);
        }
        return out;
    }

    private static Map<String, Object> ok(String message) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", true);
        payload.put("message", message);
        return payload;
    }

    /** 新建 / 编辑连接的表单载体（密码只进不出）。 */
    public static class ProfileForm {
        public String id;
        public String name;
        public String role;
        public String dbType;
        public String host;
        public Integer port;
        public String database;
        public String username;
        /** 明文密码：只用于写入，编辑时留空表示保留原密码。 */
        public String password;
        public Boolean readOnly;
        public String jdbcUrl;
        public Map<String, String> properties;
        public Boolean oracleSid;
        public String remark;
        /** 「旧库副本」专用：来源正式旧库连接 id、副本对应源库名、备份文件路径。 */
        public String parentProfileId;
        public String copiedDatabase;
        public String backupFilePath;
    }
}
