package com.argus.execution;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.LongSupplier;

/**
 * 每分钟滑窗限流：60 秒内最多放行 {@code limit} 次，超限时**阻塞等待**而不是拒绝。
 *
 * <p>语义对齐 Python 侧 {@code SlidingWindowRateLimiter}（窗口 60s、{@code limit = max(1, n)}、
 * 等待最早一次调用滑出窗口）。选择阻塞而非丢弃的原因：执行项已经领了租约、消费了尝试次数，
 * 直接拒绝会把限流转成失败证据。
 *
 * <p>**边界（与 Python 的差异，必须知悉）**：Python 是"跨进程 DB permit + executor 内滑窗"
 * 双层限流，多副本部署时全局有效；这里是**单 JVM** 的进程内滑窗，多副本部署时每个副本各自
 * 计数（总上限 = 副本数 × limit）。要做到跨副本一致，需要把计数放到数据库或在 Bridge 统一排队，
 * 属于待评估项，不能在文档里宣称等价。
 *
 * <p>时钟与休眠可注入，便于用假时钟测试窗口推进，不必真等 60 秒。
 */
final class MinuteRateLimiter {

    private static final long WINDOW_MILLIS = 60_000L;

    private final int limit;
    private final LongSupplier clock;
    private final AgentInvoker.Sleeper sleeper;
    private final Deque<Long> events = new ArrayDeque<>();

    MinuteRateLimiter(int limitPerMinute, LongSupplier clock, AgentInvoker.Sleeper sleeper) {
        this.limit = Math.max(1, limitPerMinute);
        this.clock = clock;
        this.sleeper = sleeper;
    }

    /**
     * 取得一次调用许可；必要时阻塞到窗口有空位。
     *
     * <p>休眠在锁外进行，避免一个等待者把其它调用方全堵在锁上。
     */
    void acquire() {
        while (true) {
            long waitMillis;
            synchronized (this) {
                long now = clock.getAsLong();
                while (!events.isEmpty() && now - events.peekFirst() >= WINDOW_MILLIS) {
                    events.pollFirst();
                }
                if (events.size() < limit) {
                    events.addLast(now);
                    return;
                }
                waitMillis = Math.max(10L, WINDOW_MILLIS - (now - events.peekFirst()));
            }
            try {
                sleeper.sleep(waitMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                // 中断意味着上层要停下（取消/关停），不再发请求；由调用方按网络错误处理。
                throw new IllegalStateException("等待限流许可时被中断", e);
            }
        }
    }
}
