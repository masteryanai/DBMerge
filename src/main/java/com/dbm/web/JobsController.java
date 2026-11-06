package com.dbm.web;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import com.dbm.domain.Job;
import com.dbm.safety.AuditService;
import com.dbm.service.JobManager;

/**
 * 任务中心页面与任务 REST 接口。
 *
 * <p>任务在后端线程池中执行，Web 层不持有事件流，页面通过轮询
 * {@code /api/jobs} 获取进度（任务页 2 秒一次、离开页面即停止）。</p>
 */
@Controller
public class JobsController {

    private final JobManager jobManager;
    private final AuditService audit;

    public JobsController(JobManager jobManager, AuditService audit) {
        this.jobManager = jobManager;
        this.audit = audit;
    }

    // ------------------------------------------------------------------- pages

    @GetMapping("/jobs")
    public String page(Model model) {
        List<Map<String, Object>> jobs = JobViews.toMaps(jobManager.list(), false);
        model.addAttribute("pageTitle", "任务中心");
        model.addAttribute("breadcrumb", "系统");
        model.addAttribute("jobs", jobs);
        model.addAttribute("jobStats", jobStats());
        return "jobs";
    }

    // -------------------------------------------------------------------- REST

    /** 最近任务列表（按创建时间倒序，最多 200 条，不含日志正文）。 */
    @GetMapping("/api/jobs")
    @ResponseBody
    public List<Map<String, Object>> list() {
        return JobViews.toMaps(jobManager.list(), false);
    }

    /** 任务详情：含进度、属性与日志。 */
    @GetMapping("/api/jobs/{id}")
    @ResponseBody
    public Map<String, Object> detail(@PathVariable String id) {
        return JobViews.toMap(requireJob(id), true);
    }

    /** 请求取消任务（执行中的任务会在下一个检查点退出）。 */
    @PostMapping("/api/jobs/{id}/cancel")
    @ResponseBody
    public Map<String, Object> cancel(@PathVariable String id) {
        Job job = requireJob(id);
        boolean cancelled = jobManager.cancel(id);
        if (cancelled) {
            audit.info("CANCEL_JOB", job.getId(), "用户请求取消任务：" + WebText.none(job.getTitle()));
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", true);
        payload.put("cancelled", cancelled);
        payload.put("message", cancelled ? "已发送取消请求，任务会在下一个检查点停止。"
                : "任务已结束，无法取消。");
        payload.put("job", JobViews.toMap(job, false));
        return payload;
    }

    // ------------------------------------------------------------------ helpers

    private Job requireJob(String id) {
        Job job = jobManager.get(id);
        if (job == null) {
            throw new IllegalArgumentException("任务不存在或已被清理：" + id);
        }
        return job;
    }

    private Map<String, Object> jobStats() {
        List<Job> jobs = jobManager.list();
        int running = 0;
        int success = 0;
        int failed = 0;
        int cancelled = 0;
        for (Job job : jobs) {
            if (job.getStatus() == null) {
                continue;
            }
            switch (job.getStatus()) {
                case RUNNING, QUEUED -> running++;
                case SUCCESS -> success++;
                case FAILED -> failed++;
                case CANCELLED -> cancelled++;
                default -> {
                }
            }
        }
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("total", jobs.size());
        stats.put("running", running);
        stats.put("success", success);
        stats.put("failed", failed);
        stats.put("cancelled", cancelled);
        return stats;
    }
}
