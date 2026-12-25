package com.example.tomato;

import com.example.tomato.support.AiProviderException;
import com.example.tomato.support.AiRateLimitCoordinator;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiRateLimitCoordinatorTest {

    @Test
    void enforcesPerMinuteProviderBudgetAndRecoversAfterWindow() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-25T10:00:00Z"));
        AiRateLimitCoordinator coordinator = new AiRateLimitCoordinator(2, 3, 50, 60, clock);

        coordinator.acquireProviderBudgetOrThrow();
        coordinator.acquireProviderBudgetOrThrow();
        coordinator.acquireProviderBudgetOrThrow();

        assertThatThrownBy(coordinator::acquireProviderBudgetOrThrow)
                .isInstanceOf(AiProviderException.class)
                .hasMessageContaining("per-minute budget exhausted");

        clock.advanceSeconds(61);
        coordinator.acquireProviderBudgetOrThrow();
    }

    @Test
    void respectsRetryAfterCooldownAndClearsAfterExpiry() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-25T10:00:00Z"));
        AiRateLimitCoordinator coordinator = new AiRateLimitCoordinator(2, 10, 50, 60, clock);

        coordinator.triggerCooldown(15L);
        assertThat(coordinator.isInCooldown()).isTrue();
        assertThatThrownBy(coordinator::acquireProviderBudgetOrThrow)
                .isInstanceOf(AiProviderException.class)
                .hasMessageContaining("cooldown");

        clock.advanceSeconds(16);
        assertThat(coordinator.isInCooldown()).isFalse();
        coordinator.acquireProviderBudgetOrThrow();
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant initial) {
            this.current = initial;
        }

        void advanceSeconds(long seconds) {
            this.current = this.current.plusSeconds(seconds);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
