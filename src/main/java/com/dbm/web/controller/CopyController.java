package com.dbm.web.controller;

import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import com.dbm.copy.CopyPlan;
import com.dbm.copy.CopyRequest;
import com.dbm.copy.DatabaseCopyService;
import com.dbm.domain.Job;
import com.dbm.domain.Profile;
import com.dbm.domain.Role;
import com.dbm.metadata.SchemaCaptureService;
import com.dbm.safety.AuditService;
import com.dbm.safety.ConfirmationTokenService;
import com.dbm.safety.DatabaseGuard;
import com.dbm.safety.SecretCipher;
import com.dbm.service.JobManager;
import com.dbm.store.ProfileRepository;

import lombok.extern.slf4j.Slf4j;

/**
 * 备份复制库：在目标服务器上新建一个数据库，把旧库结构与数据整库复制过去。
 *
 * <p>这是升级前的安全垫——先在副本上验证，绝不在旧库上直接操作。
 * 源库侧只读连接，目标库名必须通过命名校验且不能是受保护库。</p>
 */
@Slf4j
@Controller
public class CopyController {

    private static final String OPERATION_COPY = "DB_COPY";

    private final ProfileRepository profiles;
    private final DatabaseCopyService copyService;
    private final SchemaCaptureService captureService;
    private final DatabaseGuard guard;
    private final ConfirmationTokenService tokens;
    private final AuditService audit;
    private final JobManager jobs;
    private final SecretCipher cipher;

    public CopyController(ProfileRepository profiles,
                          DatabaseCopyService copyService,
                          SchemaCaptureService captureService,
                          DatabaseGuard guard,
                          ConfirmationTokenService tokens,
                          AuditService audit,
                          JobManager jobs,
                          SecretCipher cipher) {
        this.profiles = profiles;
        this.copyService = copyService;
        this.captureService = captureService;
        this.guard = guard;
        this.tokens = tokens;
        this.audit = audit;
        this.jobs = jobs;
        this.cipher = cipher;
    }

    // ------------------------------------------------------------------ 页面

    @GetMapping("/copy")
    public String page(Model model) {
        model.addAttribute("profiles", profiles.findAll());
        model.addAttribute("profileOptions", WebSupport.profileOptions(profiles.findAll()));
        model.addAttribute("breadcrumb", "备份复制库");
        model.addAttribute("showSafetyBanner", true);
        model.addAttribute("protectedDatabases", guard.protectedDatabases());
        List<Job> recent = new ArrayList<>();
        for (Job job : jobs.list()) {
            if ("DB_COPY".equals(job.getType())) {
                recent.add(job);
                if (recent.size() >= 8) {
                    break;
                }
            }
        }
        model.addAttribute("copyJobs", recent);
        model.addAttribute("copyJobViews", jobViews(recent));
        return "copy";
    }

    /** 把任务的 Instant 时间格式化成字符串，避免模板层依赖 JavaTime 序列化。 */
    private static List<Map<String, Object>> jobViews(List<Job> jobs) {
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
                .withZone(ZoneId.systemDefault());
        List<Map<String, Object>> views = new ArrayList<>();
        for (Job job : jobs) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", job.getId());
            item.put("type", job.getType());
            item.put("title", job.getTitle());
            item.put("status", job.getStatus() == null ? null : job.getStatus().name());
            item.put("message", job.getMessage());
            item.put("created", job.getCreatedAt() == null ? "" : fmt.format(job.getCreatedAt()));
            item.put("durationMs", job.getDurationMs());
            item.put("resultId", job.getResultId());
            item.put("durationText", durationText(job.getDurationMs()));
            item.put("statusLabel", statusLabel(job.getStatus()));
            item.put("statusClass", statusClass(job.getStatus()));
            views.add(item);
        }
        return views;
    }

    private static String durationText(Long ms) {
        if (ms == null || ms <= 0) {
            return "—";
        }
        if (ms < 1000L) {
            return ms + " 毫秒";
        }
        return String.format(java.util.Locale.ROOT, "%.1f 秒", ms / 1000.0d);
    }

    private static String statusLabel(Job.Status status) {
        if (status == null) {
            return "—";
        }
        return switch (status) {
            case QUEUED -> "排队中";
            case RUNNING -> "执行中";
            case SUCCESS -> "成功";
            case FAILED -> "失败";
            case CANCELLED -> "已取消";
        };
    }

    private static String statusClass(Job.Status status) {
        if (status == null) {
            return "badge--muted";
        }
        return switch (status) {
            case SUCCESS -> "badge--soft-ok";
            case FAILED -> "badge--soft-danger";
            case RUNNING -> "badge--brand";
            case QUEUED -> "badge--soft-warn";
            case CANCELLED -> "badge--muted";
        };
    }

    // -------------------------------------------------------------- 预检查

    @PostMapping("/api/copy/preflight")
    @ResponseBody
    public CopyPlan preflight(@RequestBody(required = false) Map<String, Object> body) {
        CopyRequest request = parseRequest(body);
        return copyService.preflight(request);
    }

    // ------------------------------------------------------------ 准备执行

    @PostMapping("/api/copy/prepare")
    @ResponseBody
    public Map<String, Object> prepare(@RequestBody(required = false) Map<String, Object> body) {
        CopyRequest request = parseRequest(body);
        CopyPlan plan = copyService.preflight(request);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("plan", plan);
        if (!plan.isOk()) {
            String message = "预检查未通过，请先处理阻塞问题。";
            if (plan.getBlockingProblems() != null && !plan.getBlockingProblems().isEmpty()) {
                message = "预检查未通过：" + String.join("；", plan.getBlockingProblems());
            }
            result.put("ok", false);
            result.put("message", message);
            return result;
        }
        String fingerprint = fingerprint(request);
        String token = tokens.issue(OPERATION_COPY, request.getTargetProfileId(), fingerprint);
        audit.info("DB_COPY_PREPARE", plan.getNewDatabaseName(),
                "源=" + plan.getSourceDatabase() + " 目标服务器=" + plan.getTargetServer()
                        + " 表=" + plan.getTableCount());

        result.put("ok", true);
        result.put("token", token);
        result.put("ttlSeconds", tokens.ttlSeconds());
        result.put("copyMethod", plan.getCopyMethod());
        result.put("copyMethodLabel", plan.getCopyMethodLabel());
        result.put("sameServer", plan.isSameServer());
        result.put("backupFilePath", plan.getBackupFilePath());
        result.put("newDatabaseName", plan.getNewDatabaseName());
        result.put("sourceProfileName", plan.getSourceProfileName());
        result.put("targetProfileName", plan.getTargetProfileName());
        result.put("targetServer", plan.getTargetServer());
        result.put("tableCount", plan.getTableCount());
        result.put("viewCount", plan.getViewCount());
        result.put("estimatedRows", plan.getEstimatedRows());
        result.put("estimatedBytes", plan.getEstimatedBytes());
        return result;
    }

    // -------------------------------------------------------------- 执行复制

    @PostMapping("/api/copy/execute")
    @ResponseBody
    public Map<String, Object> execute(@RequestBody(required = false) Map<String, Object> body) {
        CopyRequest request = parseRequest(body);
        CopyPlan plan = copyService.preflight(request);
        if (!plan.isOk()) {
            throw new IllegalStateException(
                    "预检查未通过：" + String.join("；", plan.getBlockingProblems()));
        }
        tokens.consume(WebSupport.str(body, "token"), OPERATION_COPY,
                request.getTargetProfileId(), fingerprint(request));

        String newDatabase = request.getNewDatabaseName();
        String title = "备份复制库 → " + newDatabase;
        Job job = jobs.submit("DB_COPY", title, ctx -> {
            ctx.progress(0, 100, "开始复制数据库 " + plan.getSourceDatabase() + " → " + newDatabase);
            ctx.attribute("newDatabaseName", newDatabase);
            ctx.attribute("sourceDatabase", plan.getSourceDatabase());
            ctx.attribute("targetServer", plan.getTargetServer());
            copyService.execute(request, ctx);
            ctx.progress(100, 100, "复制完成：" + newDatabase);
            ctx.result(newDatabase);
        });
        audit.allowed("DB_COPY_EXECUTE", newDatabase,
                "job=" + job.getId() + " 源=" + plan.getSourceDatabase()
                        + " 目标=" + plan.getTargetServer());
        log.info("已提交复制库任务 {}：{} → {}", job.getId(), plan.getSourceDatabase(), newDatabase);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("jobId", job.getId());
        result.put("title", title);
        result.put("newDatabaseName", newDatabase);
        result.put("targetServer", plan.getTargetServer());
        return result;
    }

    // -------------------------------------------------------------- 其它接口

    /** 列出某个连接配置所在服务器上的数据库（只读取目录信息）。 */
    @GetMapping("/api/databases")
    @ResponseBody
    public List<String> listDatabases(@RequestParam String profileId) throws SQLException {
        Profile profile = profiles.findRequired(profileId);
        return captureService.listDatabases(profile);
    }

    /** 备份还原成功后，为新副本直接生成一个「旧库副本」连接（自动绑定来源正式旧库）。 */
    @PostMapping("/api/copy/add-profile")
    @ResponseBody
    public Map<String, Object> addProfile(@RequestBody(required = false) Map<String, Object> body) {
        Profile target = profiles.findRequired(require(body, "targetProfileId"));
        String database = WebSupport.str(body, "newDatabaseName");
        if (database == null) {
            throw new IllegalArgumentException("缺少参数: newDatabaseName");
        }
        guard.assertCreatableDatabaseName(database);
        // 副本必须记录「来源正式旧库」，导出正式脚本时据此自动带出正式执行目标
        String parentProfileId = WebSupport.str(body, "parentProfileId",
                WebSupport.str(body, "sourceProfileId"));
        Profile parent = parentProfileId == null ? null
                : profiles.find(parentProfileId).orElseThrow(() ->
                        new IllegalArgumentException("来源正式旧库连接不存在: " + parentProfileId));
        String name = WebSupport.str(body, "name", database);
        Profile clone = Profile.builder()
                .name(name)
                .role(Role.REPLICA)
                .dbType(target.getDbType())
                .host(target.getHost())
                .port(target.getPort())
                .database(database)
                .username(target.getUsername())
                .readOnly(false)
                .properties(target.getProperties() == null
                        ? new LinkedHashMap<>() : new LinkedHashMap<>(target.getProperties()))
                .oracleSid(target.isOracleSid())
                .remark("由「备份还原副本」创建的旧库副本连接：" + database
                        + (parent == null ? "" : "（来源正式旧库：" + parent.getName() + "）"))
                .parentProfileId(parent == null ? null : parent.getId())
                .copiedDatabase(WebSupport.str(body, "copiedDatabase",
                        WebSupport.str(body, "sourceDatabase")))
                .backupFilePath(WebSupport.str(body, "backupFilePath"))
                .copiedAt(Instant.now())
                .build();
        String plainPassword = null;
        try {
            plainPassword = cipher.decrypt(target.getPasswordEnc());
        } catch (RuntimeException e) {
            log.warn("复制连接配置时无法解密目标密码: {}", e.getMessage());
        }
        Profile saved = profiles.save(clone, plainPassword);
        audit.info("COPY_ADD_REPLICA_PROFILE", database, "profile=" + saved.getId()
                + " 名称=" + saved.getName()
                + " 来源正式旧库=" + (parent == null ? "-" : parent.getId()));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("profile", saved.withoutSecret());
        result.put("hasPassword", saved.getPasswordEnc() != null);
        return result;
    }

    // ---------------------------------------------------------------- 辅助

    private CopyRequest parseRequest(Map<String, Object> body) {
        CopyRequest request = new CopyRequest();
        request.setSourceProfileId(require(body, "sourceProfileId"));
        // 可选：源连接上的具体数据库（不填则用连接配置的默认库）
        request.setSourceDatabase(WebSupport.str(body, "sourceDatabase"));
        request.setTargetProfileId(require(body, "targetProfileId"));
        String newDatabaseName = WebSupport.str(body, "newDatabaseName");
        if (newDatabaseName == null) {
            throw new IllegalArgumentException("请填写副本数据库名称。");
        }
        request.setNewDatabaseName(newDatabaseName);
        // 备份文件路径（服务器视角，留空自动生成在实例默认备份目录）
        request.setBackupFilePath(WebSupport.str(body, "backupFilePath"));
        request.setDeleteBackupFile(WebSupport.bool(body, "deleteBackupFile", false));
        request.setDropIfExists(WebSupport.bool(body, "dropIfExists", false));
        return request;
    }

    /**
     * 与确认令牌绑定的操作指纹：副本名 + 源数据库 + 双方连接 + 危险开关。
     * <p>
     * 备份文件路径不参与指纹：留空时会由服务端在预检查时自动生成带时间戳的路径，
     * 前端会把该路径带回来固定使用，如果纳入指纹会导致「准备」与「执行」的指纹不一致。
     */
    private static String fingerprint(CopyRequest request) {
        return WebSupport.sha256(
                request.getNewDatabaseName(),
                request.getSourceProfileId(),
                request.getSourceDatabase() == null ? "" : request.getSourceDatabase(),
                request.getTargetProfileId(),
                String.valueOf(request.isDeleteBackupFile()),
                String.valueOf(request.isDropIfExists()));
    }

    private static String require(Map<String, Object> body, String key) {
        String value = WebSupport.str(body, key);
        if (value == null) {
            throw new IllegalArgumentException("缺少参数: " + key);
        }
        return value;
    }
}
