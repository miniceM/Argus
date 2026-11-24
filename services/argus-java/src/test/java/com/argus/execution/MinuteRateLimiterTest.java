package com.argus.execution;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 限流窗口语义：用假时钟推进，避免真等 60 秒。 */
class MinuteRateLimiterTest {

    private final AtomicLong now = new AtomicLong(0);
    private final List<Long> sleeps = new ArrayList<>();

    private MinuteRateLimiter limiter(int limit) {
        // 休眠直接推进假时钟，模拟"等待结束、时间前进"。
        return new MinuteRateLimiter(limit, now::get, millis -> {
            sleeps.add(millis);
            now.addAndGet(millis);
        });
    }

    @Test
    @DisplayName("未超限不等待")
    void allowsUpToLimitWithoutWaiting() {
        MinuteRateLimiter limiter = limiter(2);
        limiter.acquire();
        now.set(1_000);
        limiter.acquire();

        assertThat(sleeps).isEmpty();
    }

    @Test
    @DisplayName("超限时等到最早一次调用滑出 60 秒窗口")
    void waitsForWindowToSlide() {
        MinuteRateLimiter limiter = limiter(2);
        limiter.acquire();          // t=0
        now.set(1_000);
        limiter.acquire();          // t=1s
        now.set(2_000);
        limiter.acquire();          // 第 3 次：需等 t=0 那次滑出窗口

        assertThat(sleeps).containsExactly(58_000L);
        assertThat(now.get()).isEqualTo(60_000L);
    }

    @Test
    @DisplayName("窗口整体滑过后放行，不再等待")
    void releasesAfterWindowSlides() {
        MinuteRateLimiter limiter = limiter(1);
        limiter.acquire();          // t=0
        now.set(61_000);
        limiter.acquire();          // 窗口已空

        assertThat(sleeps).isEmpty();
    }

    @Test
    @DisplayName("limit 小于 1 时按 1 处理，避免永久阻塞")
    void treatsNonPositiveLimitAsOne() {
        MinuteRateLimiter limiter = limiter(0);
        limiter.acquire();
        now.set(500);
        limiter.acquire();

        assertThat(sleeps).containsExactly(59_500L);
    }
}
