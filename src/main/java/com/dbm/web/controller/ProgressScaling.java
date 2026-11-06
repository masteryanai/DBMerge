package com.dbm.web.controller;

import com.dbm.service.ProgressSink;

/**
 * 把子步骤的进度映射到父任务的百分比区间。
 *
 * <p>例如先用 0–45% 读取旧库结构、45–90% 读取新库结构、90–100% 计算差异，
 * 这样任务中心只看到一条连续的进度条。</p>
 */
public final class ProgressScaling implements ProgressSink {

    private final ProgressSink delegate;
    private final int base;
    private final int span;
    private final int outerTotal;

    public ProgressScaling(ProgressSink delegate, int base, int span) {
        this(delegate, base, span, 100);
    }

    public ProgressScaling(ProgressSink delegate, int base, int span, int outerTotal) {
        this.delegate = delegate;
        this.base = base;
        this.span = Math.max(0, span);
        this.outerTotal = outerTotal > 0 ? outerTotal : 100;
    }

    @Override
    public void progress(int current, int total, String message) {
        int inner = total > 0 ? (int) Math.round(current * (double) span / total) : 0;
        int value = Math.max(base, Math.min(outerTotal, base + inner));
        delegate.progress(value, outerTotal, message);
    }

    @Override
    public void log(String message) {
        delegate.log(message);
    }

    @Override
    public boolean isCancelled() {
        return delegate.isCancelled();
    }

    @Override
    public void checkCancelled() {
        delegate.checkCancelled();
    }
}
