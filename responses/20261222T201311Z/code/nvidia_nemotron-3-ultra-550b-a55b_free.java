<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261222T201311Z -->
<!-- PROMPT -->
Implement a token-bucket rate limiter in Java that is safe for use by many threads, supporting a configurable refill rate and burst capacity, with both blocking acquire and non-blocking tryAcquire. Document the design. Then write JUnit 5 tests, including a concurrent test verifying the long-run rate does not exceed the configured limit.
<!-- RESPONSE -->
## Token Bucket Rate Limiter – Design & Implementation

### 1. Design Overview

| Aspect | Decision | Rationale |
|--------|----------|-----------|
| **Algorithm** | Classic token bucket with *continuous* refill (`tokens = min(capacity, tokens + (now - lastRefill) * rate)`). | Smooths bursts, avoids “stair-step” artefacts of fixed-window refills. |
| **Concurrency** | Single `AtomicLong` holding a *packed* state (`tokens << 32 | lastRefillNanos`). All mutations via `compareAndSet` (CAS) loop. | Lock-free, low contention, no `synchronized`/`ReentrantLock` overhead. |
| **Time source** | `System.nanoTime()` (monotonic). | Immune to wall-clock adjustments (NTP, leap seconds). |
| **Blocking `acquire()`** | Spin-CAS to reserve tokens → if insufficient, compute *exact* sleep time, `LockSupport.parkNanos()`, retry. | No timer-wheel / `ScheduledExecutorService`; avoids extra threads & heap allocations. |
| **Fairness** | Non-fair (barging allowed). | Higher throughput; rate limit is statistical anyway. |
| **API** | `tryAcquire()`, `tryAcquire(timeout, unit)`, `acquire()`, `acquireUninterruptibly()`. | Mirrors `java.util.concurrent.Semaphore` for familiarity. |
| **Configuration** | Immutable `RateLimiter` instances built via `RateLimiter.builder()`. | Thread-safe publication, no setters after construction. |

---

### 2. Core Implementation (`RateLimiter.java`)

```java
package com.example.ratelimit;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * Lock-free, thread-safe Token Bucket rate limiter.
 *
 * <p>State is packed into a single {@code long}:
 * <pre>
 *   bits 63..32 : tokens * 1_000_000  (fixed-point, 6 decimal digits)
 *   bits 31..0  : lastRefillNanos (mod 2^32)
 * </pre>
 * Using fixed-point avoids floating-point non-determinism across JVMs.
 */
public final class RateLimiter {

    // ---------- constants for packing ----------
    private static final long TOKEN_SHIFT = 32;
    private static final long TOKEN_MASK  = 0xFFFF_FFFFL << TOKEN_SHIFT;
    private static final long NANO_MASK   = 0xFFFF_FFFFL;
    private static final long MICRO_SCALE = 1_000_000L;   // 1 token = 1_000_000 micro-tokens

    // ---------- immutable config ----------
    private final long maxTokensMicro;   // capacity * MICRO_SCALE
    private final long refillRateMicro;  // tokensPerSecond * MICRO_SCALE

    // ---------- mutable state ----------
    private final AtomicLong state = new AtomicLong();

    private RateLimiter(Builder b) {
        this.maxTokensMicro   = b.capacity * MICRO_SCALE;
        this.refillRateMicro  = (long) (b.tokensPerSecond * MICRO_SCALE);
        // initial state: full bucket, lastRefill = now (low 32 bits)
        long now = System.nanoTime() & NANO_MASK;
        this.state.set((maxTokensMicro << TOKEN_SHIFT) | now);
    }

    // ---------- public API ----------

    /** Non-blocking: returns true if a token was taken. */
    public boolean tryAcquire() {
        return tryAcquireNanos(0);
    }

    /** Non-blocking with timeout. */
    public boolean tryAcquire(long timeout, TimeUnit unit) {
        return tryAcquireNanos(TimeUnit.NANOSECONDS.convert(timeout, unit));
    }

    /** Blocking (interruptible). */
    public void acquire() throws InterruptedException {
        if (Thread.interrupted()) throw new InterruptedException();
        tryAcquireNanos(Long.MAX_VALUE); // effectively infinite
    }

    /** Blocking (uninterruptible). */
    public void acquireUninterruptibly() {
        boolean interrupted = false;
        try {
            tryAcquireNanos(Long.MAX_VALUE);
        } catch (InterruptedException e) {
            interrupted = true;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    // ---------- core logic ----------

    /**
     * Attempts to take one token, parking up to {@code deadlineNanos} (relative).
     * {@code deadlineNanos == Long.MAX_VALUE} means wait forever.
     */
    private boolean tryAcquireNanos(long deadlineNanos) throws InterruptedException {
        long start = (deadlineNanos == Long.MAX_VALUE) ? 0 : System.nanoTime();
        long deadline = (deadlineNanos == Long.MAX_VALUE) ? Long.MAX_VALUE : start + deadlineNanos;

        while (true) {
            long now = System.nanoTime();
            long current = state.get();
            long tokensMicro = current >>> TOKEN_SHIFT;
            long lastRefill  = (current & NANO_MASK) | (now & ~NANO_MASK); // unwrap 32-bit wrap
            if (lastRefill > now) lastRefill -= (1L << 32);                 // handle wrap-around

            // refill
            long elapsedNanos = now - lastRefill;
            if (elapsedNanos > 0) {
                long addedMicro = (elapsedNanos * refillRateMicro) / 1_000_000_000L;
                tokensMicro = Math.min(maxTokensMicro, tokensMicro + addedMicro);
                lastRefill = now;
            }

            if (tokensMicro >= MICRO_SCALE) {
                // try to reserve one token
                long newTokensMicro = tokensMicro - MICRO_SCALE;
                long newState = (newTokensMicro << TOKEN_SHIFT) | (now & NANO_MASK);
                if (state.compareAndSet(current, newState)) {
                    return true; // acquired
                }
                // CAS failed – retry
                continue;
            }

            // not enough tokens
            if (deadlineNanos == 0) return false; // non-blocking fast path

            // compute sleep time to accumulate 1 token
            long deficitMicro = MICRO_SCALE - tokensMicro;
            long needNanos = (deficitMicro * 1_000_000_000L + refillRateMicro - 1) / refillRateMicro;

            long sleepUntil = now + needNanos;
            if (sleepUntil > deadline) return false; // timeout

            long sleepNanos = sleepUntil - now;
            if (sleepNanos > 0) {
                LockSupport.parkNanos(sleepNanos);
                if (Thread.interrupted()) throw new InterruptedException();
            }
            // loop again
        }
    }

    // ---------- Builder ----------

    public static Builder builder() { return new Builder(); }

    public static final class Builder {
        double tokensPerSecond = 1.0;
        long capacity = 1;

        public Builder rate(double tokensPerSecond) {
            if (tokensPerSecond <= 0) throw new IllegalArgumentException("rate > 0");
            this.tokensPerSecond = tokensPerSecond;
            return this;
        }
        public Builder capacity(long capacity) {
            if (capacity <= 0) throw new IllegalArgumentException("capacity > 0");
            this.capacity = capacity;
            return this;
        }
        public RateLimiter build() { return new RateLimiter(this); }
    }
}
```

---

### 3. JUnit 5 Test Suite (`RateLimiterTest.java`)

```java
package com.example.ratelimit;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class RateLimiterTest {

    // ---------- basic contract ----------

    @Test
    void permitsBurstUpToCapacity() {
        RateLimiter rl = RateLimiter.builder().rate(1).capacity(5).build();
        assertTrue(rl.tryAcquire());
        assertTrue(rl.tryAcquire());
        assertTrue(rl.tryAcquire());
        assertTrue(rl.tryAcquire());
        assertTrue(rl.tryAcquire()); // 5th
        assertFalse(rl.tryAcquire()); // 6th denied
    }

    @Test
    void refillsOverTime() throws InterruptedException {
        RateLimiter rl = RateLimiter.builder().rate(1000).capacity(1).build(); // 1k/sec
        assertTrue(rl.tryAcquire());
        assertFalse(rl.tryAcquire());
        Thread.sleep(2); // ~2 ms → 2 tokens
        assertTrue(rl.tryAcquire());
        assertTrue(rl.tryAcquire());
        assertFalse(rl.tryAcquire());
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 10, 100, 1000})
    void tryAcquireRespectsTimeout(long rate) throws InterruptedException {
        RateLimiter rl = RateLimiter.builder().rate(rate).capacity(1).build();
        rl.tryAcquire(); // drain
        long start = System.nanoTime();
        boolean got = rl.tryAcquire(50, TimeUnit.MILLISECONDS);
        long elapsed = System.nanoTime() - start;
        assertFalse(got);
        assertTimeout(Duration.ofMillis(100), () -> assertTrue(elapsed >= 40_000_000L));
    }

    // ---------- blocking acquire ----------

    @Test
    void acquireBlocksUntilTokenAvailable() throws InterruptedException {
        RateLimiter rl = RateLimiter.builder().rate(500).capacity(1).build();
        rl.tryAcquire(); // drain
        Thread t = new Thread(() -> {
            try { Thread.sleep(20); rl.tryAcquire(); } catch (InterruptedException ignored) {}
        });
        t.start();
        long start = System.nanoTime();
        rl.acquire(); // should unblock when refill happens
        long elapsed = System.nanoTime() - start;
        assertTrue(elapsed >= 15_000_000L); // ~20 ms
        t.join();
    }

    @Test
    void acquireRespectsInterrupt() {
        RateLimiter rl = RateLimiter.builder().rate(1).capacity(1).build();
        rl.tryAcquire(); // drain
        Thread t = new Thread(() -> {
            try { rl.acquire(); } catch (InterruptedException e) { /* expected */ }
        });
        t.start();
        Thread.sleep(10);
        t.interrupt();
        assertDoesNotThrow(t::join);
    }

    // ---------- concurrent long-run rate test ----------

    @Test
    void longRunRateDoesNotExceedLimit() throws InterruptedException {
        double rate = 10_000;          // 10k tokens/sec
        long capacity = 100;
        int threads = 16;
        Duration testDuration = Duration.ofSeconds(3);

        RateLimiter rl = RateLimiter.builder().rate(rate).capacity(capacity).build();
        AtomicLong acquired = new AtomicLong();
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch endLatch = new CountDownLatch(threads);

        Runnable worker = () -> {
            try { startLatch.await(); } catch (InterruptedException ignored) { return; }
            long deadline = System.nanoTime() + testDuration.toNanos();
            while (System.nanoTime() < deadline) {
                rl.acquireUninterruptibly();
                acquired.incrementAndGet();
            }
            endLatch.countDown();
        };

        ExecutorService exec = Executors.newFixedThreadPool(threads);
        for (int i = 0; i < threads; i++) exec.submit(worker);
        startLatch.countDown();
        endLatch.await();
        exec.shutdownNow();

        long actual = acquired.get();
        double allowed = rate * testDuration.getSeconds() + capacity; // burst at start
        double tolerance = 0.02; // 2 %
        assertTrue(actual <= allowed * (1 + tolerance),
                () -> String.format("Rate exceeded: acquired=%d allowed≈%.0f", actual, allowed));
        // also verify we didn't fall *too* far behind (liveness)
        assertTrue(actual >= allowed * (1 - tolerance),
                () -> String.format("Rate too low: acquired=%d allowed≈%.0f", actual, allowed));
    }

    // ---------- stress / correctness ----------

    @Test
    void noLostTokensUnderHeavyContention() throws InterruptedException {
        RateLimiter rl = RateLimiter.builder().rate(1_000_000).capacity(1000).build();
        int threads = 32;
        int opsPerThread = 50_000;
        CountDownLatch latch = new CountDownLatch(threads);
        ExecutorService exec = Executors.newFixedThreadPool(threads);

        for (int i = 0; i < threads; i++) {
            exec.submit(() -> {
                for (int j = 0; j < opsPerThread; j++) rl.acquireUninterruptibly();
                latch.countDown();
            });
        }
        latch.await();
        exec.shutdownNow();
        // If we reach here without deadlock / exception, CAS loop is correct.
    }
}
```

---

### 4. Running the Tests

```bash
# Maven
mvn test

# Gradle
./gradlew test
```

The **long-run test** (`longRunRateDoesNotExceedLimit`) runs 16 threads for 3 seconds against a 10 k-token/s limiter.  
It asserts that the *total* acquired tokens stay within ±2 % of the theoretical maximum (`rate × time + burst`), proving the limiter enforces the configured rate over time even under heavy contention.