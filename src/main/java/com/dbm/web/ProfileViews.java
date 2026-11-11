package com.dbm.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.dbm.domain.Profile;
import com.dbm.domain.Role;
import com.dbm.safety.DatabaseGuard;

/**
 * 连接配置的展示视图。
 *
 * <p>密码（{@code passwordEnc}）永远不会出现在这里：本类只组装页面需要的字段，
 * 并且把「是否可写」「是否受保护库」「角色徽章样式」等前端逻辑提前算好。</p>
 */
public final class ProfileViews {

    private ProfileViews() {
    }

    public static List<Map<String, Object>> views(List<Profile> profiles, DatabaseGuard guard) {
        if (profiles == null || profiles.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>(profiles.size());
        for (Profile profile : profiles) {
            out.add(view(profile, guard));
        }
        return out;
    }

    public static Map<String, Object> view(Profile profile, DatabaseGuard guard) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (profile == null) {
            return m;
        }
        Role role = profile.getRole();
        String roleName = role == null ? null : role.name();
        m.put("id", profile.getId());
        m.put("name", profile.getName());
        m.put("displayName", profile.displayName());
        m.put("shortName", stripTrailingBracket(profile.displayName()));
        m.put("role", roleName);
        m.put("roleLabel", role == null ? "未设置" : role.getDisplayName());
        // 徽标短文案：正式旧库 / 新库基准 / 旧库副本 / 其他连接（与 app.js 的 DBM.roleTag 语义一致）
        m.put("roleShortLabel", roleShortLabel(role));
        m.put("roleClass", roleClass(roleName));
        m.put("roleIsOld", role == Role.OLD);
        m.put("roleIsReplica", role == Role.REPLICA);
        m.put("mergeTargetCandidate", role == Role.REPLICA);
        m.put("dbType", profile.getDbType() == null ? null : profile.getDbType().name());
        m.put("dbTypeLabel", profile.getDbType() == null ? "" : profile.getDbType().getDisplayName());
        m.put("host", profile.getHost());
        m.put("port", profile.getPort());
        m.put("database", profile.getDatabase());
        m.put("username", profile.getUsername());
        m.put("readOnly", profile.isReadOnly());
        m.put("oracleSid", profile.isOracleSid());
        m.put("jdbcUrl", profile.getJdbcUrl());
        m.put("safeUrl", profile.safeUrl());
        m.put("properties", profile.getProperties() == null ? Map.of() : profile.getProperties());
        m.put("remark", profile.getRemark());
        m.put("createdAt", profile.getCreatedAt());
        m.put("updatedAt", profile.getUpdatedAt());
        m.put("createdAtText", WebText.time(profile.getCreatedAt()));
        m.put("updatedAtText", WebText.time(profile.getUpdatedAt()));
        m.put("lastCheckedAt", profile.getLastCheckedAt());
        m.put("lastCheckedAtText", WebText.time(profile.getLastCheckedAt()));
        m.put("lastCheckMessage", profile.getLastCheckMessage());
        m.put("lastCheckOk", isCheckOk(profile.getLastCheckMessage()));

        String databaseName = null;
        boolean protectedDatabase = false;
        if (guard != null) {
            try {
                databaseName = guard.resolveDatabaseName(profile);
                protectedDatabase = guard.isProtected(databaseName);
            } catch (RuntimeException ignored) {
                // 解析失败不影响列表展示，按「未知」处理
            }
        }
        m.put("resolvedDatabase", databaseName);
        m.put("protectedDatabase", protectedDatabase);
        m.put("writable", role != Role.OLD && !profile.isReadOnly() && !protectedDatabase);
        // 副本关系（仅「旧库副本」有意义）：来源正式旧库、备份文件、创建时间
        m.put("parentProfileId", profile.getParentProfileId());
        m.put("copiedDatabase", profile.getCopiedDatabase());
        m.put("backupFilePath", profile.getBackupFilePath());
        m.put("copiedAt", profile.getCopiedAt());
        m.put("copiedAtText", WebText.time(profile.getCopiedAt()));
        // 只有「旧库副本」允许作为界面合并目标（正式旧库 / 新库 / 其他连接都不允许）
        m.put("mergeTarget", role == Role.REPLICA && !profile.isReadOnly() && !protectedDatabase);

        // 统一标签（与 app.js 的 DBM.profileLabel 规则一致）：
        // label       = 名称 · 数据类型 [· 库名]（名称里已含库名时不重复追加）
        // profileLabel = [旧] 名称 · 数据类型 [· 库名]
        String shortName = profile.displayName() == null ? "" : profile.displayName();
        String dbTypeLabel = profile.getDbType() == null ? "" : profile.getDbType().getDisplayName();
        String databaseText = profile.getDatabase() == null ? "" : profile.getDatabase();
        List<String> parts = new ArrayList<>(3);
        if (!shortName.isBlank()) {
            parts.add(shortName);
        }
        if (!dbTypeLabel.isBlank()) {
            parts.add(dbTypeLabel);
        }
        if (!databaseText.isBlank()
                && shortName.toLowerCase(Locale.ROOT).indexOf(databaseText.toLowerCase(Locale.ROOT)) < 0) {
            parts.add(databaseText);
        }
        String label = String.join(" · ", parts);
        m.put("label", label.isBlank() ? (shortName.isBlank() ? "-" : shortName) : label);
        m.put("profileLabel", "[" + roleTag(role) + "] " + m.get("label"));
        return m;
    }

    /** 角色短徽标文案：正式旧库 / 新库基准 / 旧库副本 / 其他连接。 */
    public static String roleShortLabel(Role role) {
        return role == null ? "其他连接" : role.getShortLabel();
    }

    /** 角色单字前缀：旧 / 新 / 副本 / 其它（用于 [旧] 名称 这类标签）。 */
    public static String roleTag(Role role) {
        return role == null ? "其它" : role.getTag();
    }

    /** 角色徽章样式：badge--role-old / badge--role-new / badge--role-other。 */
    public static String roleClass(String roleName) {
        if (roleName == null || roleName.isBlank()) {
            return "badge--muted";
        }
        return "badge--role-" + roleName.toLowerCase(Locale.ROOT);
    }

    /**
     * 去掉名称末尾的括号补充（例如「scc（旧库 · 待升级）」→「scc」），
     * 仅用于列表/标题展示；角色信息由徽标承担。
     */
    public static String stripTrailingBracket(String name) {
        if (name == null) {
            return null;
        }
        String trimmed = name.strip();
        return trimmed.replaceFirst("[（(][^（）()]*[）)]\\s*$", "").strip();
    }

    /** 最近一次连通性检测是否成功（失败文案以「连接失败」开头）。 */
    private static boolean isCheckOk(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        return !message.startsWith("连接失败");
    }
}
