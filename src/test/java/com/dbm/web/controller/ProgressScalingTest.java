package com.dbm.web.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.dbm.service.ProgressSink;

/** 进度区间映射的单元测试：保证两次全库读取能拼成一条连续进度条。 */
class ProgressScalingTest {

    /** 记录进度调用的假实现。 */
    private static final class RecordingSink implements ProgressSink {
        final List<int[]> calls = new ArrayList<>();
        final List<String> messages = new ArrayList<>();
        final List<String> logs = new ArrayList<>();
        boolean cancelled;
        int checkCount;

        @Override
        public void progress(int current, int total, String message) {
            calls.add(new int[] {current, total});
            messages.add(message);
        }

        @Override
        public void log(String message) {
            logs.add(message);
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public void checkCancelled() {
            checkCount++;
            if (cancelled) {
                throw new IllegalStateException("cancelled");
            }
        }
    }

    @Test
    void mapsInnerRangeOntoOuterWindow() {
        RecordingSink delegate = new RecordingSink();
        ProgressScaling scaling = new ProgressScaling(delegate, 0, 45);

        scaling.progress(0, 100, "开始读取");
        scaling.progress(50, 100, "读到一半");
        scaling.progress(100, 100, "读完");

        assertThat(delegate.calls).containsExactly(
                new int[] {0, 100}, new int[] {23, 100}, new int[] {45, 100});
        assertThat(delegate.messages).containsExactly("开始读取", "读到一半", "读完");
    }

    @Test
    void secondWindowStartsAtItsBase() {
        RecordingSink delegate = new RecordingSink();
        ProgressScaling scaling = new ProgressScaling(delegate, 45, 45);

        scaling.progress(0, 10, "新库结构");
        scaling.progress(10, 10, "新库结构完成");

        assertThat(delegate.calls).containsExactly(new int[] {45, 100}, new int[] {90, 100});
    }

    @Test
    void clampsToOuterTotalAndRespectsCustomTotal() {
        RecordingSink delegate = new RecordingSink();
        ProgressScaling scaling = new ProgressScaling(delegate, 90, 50, 95);
        scaling.progress(1, 1, "完成");
        assertThat(delegate.calls).containsExactly(new int[] {95, 95});

        RecordingSink other = new RecordingSink();
        new ProgressScaling(other, 30, 0, 60).progress(5, 5, "固定");
        assertThat(other.calls).containsExactly(new int[] {30, 60});
    }

    @Test
    void handlesZeroTotalAsBaseOnly() {
        RecordingSink delegate = new RecordingSink();
        ProgressScaling scaling = new ProgressScaling(delegate, 10, 20);
        scaling.progress(7, 0, "未知总量");
        assertThat(delegate.calls).containsExactly(new int[] {10, 100});
    }

    @Test
    void forwardsLogsAndCancellation() {
        RecordingSink delegate = new RecordingSink();
        ProgressScaling scaling = new ProgressScaling(delegate, 0, 100);

        scaling.log("写日志");
        assertThat(delegate.logs).containsExactly("写日志");
        assertThat(scaling.isCancelled()).isFalse();

        delegate.cancelled = true;
        assertThat(scaling.isCancelled()).isTrue();
        assertThatThrownBy(scaling::checkCancelled)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cancelled");
        assertThat(delegate.checkCount).isEqualTo(1);
    }
}
