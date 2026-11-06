package com.dbm.web;

import java.util.Locale;
import java.util.Set;

import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

import com.dbm.config.DbMergeProperties;
import com.dbm.service.JobManager;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 给所有 Thymeleaf 视图注入公共模型属性（layout.html 依赖这些属性）。
 *
 * <p>负责的四个属性：</p>
 * <ul>
 *   <li>{@code dataDir}：工具自身元数据目录，安全横幅里展示；</li>
 *   <li>{@code appVersion}：顶栏版本号；</li>
 *   <li>{@code activeJobCount}：侧边栏任务徽章与顶栏「N 个任务执行中」；</li>
 *   <li>{@code showSafetyBanner}：只在首页与比对页展示只读保护横幅。</li>
 * </ul>
 */
@ControllerAdvice
public class GlobalModelAdvice {

    /** 应用版本号（展示用，与 pom 保持一致的语义版本）。 */
    public static final String APP_VERSION = "1.0.0";

    /** 需要展示安全横幅的页面路径。 */
    private static final Set<String> SAFETY_BANNER_PAGES = Set.of("/", "/index", "/schema", "/data");

    private final JobManager jobManager;
    private final DbMergeProperties properties;

    public GlobalModelAdvice(JobManager jobManager, DbMergeProperties properties) {
        this.jobManager = jobManager;
        this.properties = properties;
    }

    @ModelAttribute
    public void populateCommonModel(Model model, HttpServletRequest request) {
        model.addAttribute("appVersion", APP_VERSION);
        model.addAttribute("dataDir", properties.getDataDir());
        model.addAttribute("activeJobCount", jobManager.active().size());
        model.addAttribute("showSafetyBanner", isSafetyPage(request));
    }

    /**
     * 是否展示安全横幅：首页、表结构比对、数据比对三个页面。
     *
     * <p>其余页面（连接管理、任务中心、审计、帮助）不重复展示，
     * 避免管理端页面顶部信息过载。</p>
     */
    private boolean isSafetyPage(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        String path = request.getRequestURI();
        String context = request.getContextPath();
        if (context != null && !context.isEmpty() && path.startsWith(context)) {
            path = path.substring(context.length());
        }
        if (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        String normalized = path.toLowerCase(Locale.ROOT);
        return SAFETY_BANNER_PAGES.contains(normalized);
    }
}
