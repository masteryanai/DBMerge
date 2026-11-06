package com.dbm.domain;

import java.time.Instant;
import java.util.*;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A long running operation (snapshot capture, schema diff, data diff, schema
 * sync, data sync, database copy) tracked with progress for the UI.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Job {

    public enum Status {
        QUEUED, RUNNING, SUCCESS, FAILED, CANCELLED
    }

    private String id;
    private String type;
    private String title;

    @Builder.Default

    private Status status = Status.QUEUED;
    private int progress;
    private int total;
    private String message;

    private Instant createdAt;
    private Instant startedAt;
    private Instant finishedAt;
    private long durationMs;

    private String oldProfileId;
    private String newProfileId;
    /** Id of the produced artifact (snapshot / diff / script / copy). */
    private String resultId;

    @Builder.Default
    private Map<String, Object> attributes = new LinkedHashMap<>();
    @Builder.Default
    private List<String> log = new ArrayList<>();

    public boolean isFinished() {
        return status == Status.SUCCESS || status == Status.FAILED || status == Status.CANCELLED;
    }

    public boolean isRunning() {
        return status == Status.RUNNING || status == Status.QUEUED;
    }

    public int percent() {
        if (total <= 0) {
            return status == Status.SUCCESS ? 100 : 0;
        }
        return Math.min(100, Math.max(0, (int) (progress * 100L / total)));
    }
}
