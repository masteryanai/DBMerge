package com.dbm.service;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import org.springframework.stereotype.Service;

import com.dbm.domain.Job;
import com.dbm.store.JsonStore;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

/**
 * Runs long operations on a small thread pool and exposes their progress to the
 * polling endpoints of the UI.
 *
 * <p>Only a handful of jobs run concurrently so that one database is never
 * hammered by parallel scans; the pool size is deliberately small.</p>
 */
@Slf4j
@Service
public class JobManager {

    private static final int MAX_HISTORY = 200;

    private final ExecutorService pool;
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final Map<String, Future<?>> futures = new ConcurrentHashMap<>();
    private final Map<String, Boolean> cancelFlags = new ConcurrentHashMap<>();
    private final JsonStore store;

    public JobManager(JsonStore store) {
        this.store = store;
        this.pool = Executors.newFixedThreadPool(3, r -> {
            Thread t = new Thread(r, "dbm-job-" + r.hashCode());
            t.setDaemon(true);
            return t;
        });
    }

    /** Unit of work executed inside a job. */
    @FunctionalInterface
    public interface JobTask {
        void run(JobContext ctx) throws Exception;
    }

    /** Handle passed to a running job. */
    public final class JobContext implements ProgressSink {
        private final Job job;

        JobContext(Job job) {
            this.job = job;
        }

        public Job job() {
            return job;
        }

        public String id() {
            return job.getId();
        }

        @Override
        public void progress(int current, int total, String message) {
            job.setProgress(current);
            if (total > 0) {
                job.setTotal(total);
            }
            if (message != null) {
                job.setMessage(message);
            }
        }

        @Override
        public void log(String message) {
            if (message == null) {
                return;
            }
            synchronized (job) {
                List<String> lines = job.getLog();
                if (lines == null) {
                    lines = new java.util.ArrayList<>();
                    job.setLog(lines);
                }
                lines.add(message);
                while (lines.size() > 500) {
                    lines.remove(0);
                }
            }
        }

        @Override
        public boolean isCancelled() {
            return Boolean.TRUE.equals(cancelFlags.get(job.getId()));
        }

        @Override
        public void checkCancelled() {
            if (isCancelled()) {
                throw new CancellationException("操作已被用户取消");
            }
        }

        public void attribute(String key, Object value) {
            if (job.getAttributes() == null) {
                job.setAttributes(new java.util.LinkedHashMap<>());
            }
            job.getAttributes().put(key, value);
        }

        public void result(String resultId) {
            job.setResultId(resultId);
        }
    }

    /** Submits a job and returns immediately. */
    public Job submit(String type, String title, JobTask task) {
        Job job = Job.builder()
                .id("j" + UUID.randomUUID().toString().replace("-", "").substring(0, 12))
                .type(type)
                .title(title)
                .status(Job.Status.QUEUED)
                .createdAt(Instant.now())
                .build();
        jobs.put(job.getId(), job);
        trimHistory();
        Future<?> f = pool.submit(() -> execute(job, task));
        futures.put(job.getId(), f);
        return job;
    }

    private void execute(Job job, JobTask task) {
        JobContext ctx = new JobContext(job);
        job.setStatus(Job.Status.RUNNING);
        job.setStartedAt(Instant.now());
        try {
            task.run(ctx);
            if (ctx.isCancelled()) {
                job.setStatus(Job.Status.CANCELLED);
                job.setMessage("操作已取消");
            } else {
                job.setStatus(Job.Status.SUCCESS);
                if (job.getMessage() == null || job.getMessage().isBlank()) {
                    job.setMessage("完成");
                }
                job.setProgress(job.getTotal());
            }
        } catch (CancellationException e) {
            job.setStatus(Job.Status.CANCELLED);
            job.setMessage("操作已取消");
        } catch (Exception e) {
            log.error("任务 {} 失败: {}", job.getTitle(), e.getMessage(), e);
            job.setStatus(Job.Status.FAILED);
            job.setMessage(rootMessage(e));
            ctx.log("失败: " + rootMessage(e));
        } finally {
            job.setFinishedAt(Instant.now());
            if (job.getStartedAt() != null) {
                job.setDurationMs(job.getFinishedAt().toEpochMilli()
                        - job.getStartedAt().toEpochMilli());
            }
            futures.remove(job.getId());
            cancelFlags.remove(job.getId());
            persistHistory(job);
        }
    }

    private void persistHistory(Job job) {
        try {
            store.appendLine("history.jsonl", job);
        } catch (RuntimeException e) {
            log.debug("写入历史记录失败: {}", e.getMessage());
        }
    }

    private void trimHistory() {
        if (jobs.size() <= MAX_HISTORY) {
            return;
        }
        List<Job> finished = jobs.values().stream()
                .filter(Job::isFinished)
                .sorted(Comparator.comparing(Job::getCreatedAt,
                        Comparator.nullsFirst(Comparator.naturalOrder())))
                .toList();
        int toRemove = jobs.size() - MAX_HISTORY;
        for (int i = 0; i < Math.min(toRemove, finished.size()); i++) {
            jobs.remove(finished.get(i).getId());
        }
    }

    public Job get(String id) {
        return id == null ? null : jobs.get(id);
    }

    public List<Job> list() {
        return jobs.values().stream()
                .sorted(Comparator.comparing(Job::getCreatedAt,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }

    public List<Job> active() {
        return list().stream().filter(Job::isRunning).toList();
    }

    public boolean cancel(String id) {
        Job job = jobs.get(id);
        if (job == null || job.isFinished()) {
            return false;
        }
        cancelFlags.put(id, true);
        Future<?> f = futures.get(id);
        if (f != null) {
            f.cancel(true);
        }
        return true;
    }

    @PreDestroy
    void shutdown() {
        pool.shutdownNow();
    }

    /**
     * 清空已完成任务的内存记录与历史文件（运行中的任务保留）。
     *
     * @return 被清理的任务条数
     */
    public int clearFinishedHistory() {
        List<String> finished = jobs.values().stream()
                .filter(Job::isFinished)
                .map(Job::getId)
                .toList();
        finished.forEach(jobs::remove);
        store.delete("history.jsonl");
        return finished.size();
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        StringBuilder b = new StringBuilder();
        while (t != null) {
            String m = t.getMessage();
            if (m != null && !m.isBlank()) {
                b.append(m.strip());
                break;
            }
            t = t.getCause();
        }
        return b.length() == 0 ? e.getClass().getSimpleName() : b.toString();
    }
}
