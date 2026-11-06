package com.dbm.web.controller;

import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseBody;

import com.dbm.service.DataCleanupService;
import com.dbm.store.JsonStore;

/**
 * 数据清理页面与接口：统计工具本地数据并支持按分类/按条目删除。
 */
@Controller
public class CleanupController {

    private final DataCleanupService cleanupService;
    private final JsonStore store;

    public CleanupController(DataCleanupService cleanupService, JsonStore store) {
        this.cleanupService = cleanupService;
        this.store = store;
    }

    @GetMapping("/cleanup")
    public String page(Model model) {
        model.addAttribute("pageTitle", "数据清理");
        model.addAttribute("breadcrumb", "数据清理");
        model.addAttribute("activeNav", "cleanup");
        model.addAttribute("showSafetyBanner", Boolean.TRUE);
        model.addAttribute("dataDir", store.root().toString());
        return "cleanup";
    }

    @GetMapping("/api/cleanup/summary")
    @ResponseBody
    public Map<String, Object> summary() {
        return cleanupService.summary();
    }

    @PostMapping("/api/cleanup/delete")
    @ResponseBody
    public Map<String, Object> delete(@RequestBody Map<String, Object> body) {
        String category = WebSupport.str(body, "category");
        List<String> ids = WebSupport.strList(body, "ids");
        boolean all = WebSupport.bool(body, "all", false);
        if (all && (category == null || category.isBlank())) {
            throw new IllegalArgumentException("请先选择要清理的数据分类。");
        }
        return cleanupService.delete(category, ids, all);
    }

    @PostMapping("/api/cleanup/purge")
    @ResponseBody
    public Map<String, Object> purge(@RequestBody(required = false) Map<String, Object> body) {
        boolean includeAudit = body != null && WebSupport.bool(body, "includeAudit", false);
        return cleanupService.purge(includeAudit);
    }
}
