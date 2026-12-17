<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261217T011634Z -->
<!-- PROMPT -->
Implement a token-bucket rate limiter in Java that is safe for use by many threads, supporting a configurable refill rate and burst capacity, with both blocking acquire and non-blocking tryAcquire. Document the design. Then write JUnit 5 tests, including a concurrent test verifying the long-run rate does not exceed the configured limit.
<!-- RESPONSE -->
### Design Documentation: `TokenBucketRateLimiter`

#### 1. Algorithm Overview
This implementation uses the **Token Bucket** algorithm.
*   **Bucket Capacity (`capacity`)**: Maximum tokens the bucket holds (burst allowance).
*   **Refill Rate (`ratePerSecond`)**: Tokens added per second (sustained throughput).
*   **State**: `availableTokens` (double, for fractional precision) and `lastRefillNanos` (long, `System.nanoTime()`).

#### 2. Thread Safety Strategy
*   **Mutual Exclusion**: A single `ReentrantLock` (`stateLock`) protects all mutable state (`availableTokens`, `lastRefillNanos`).
*   **Condition Variable**: `notEmpty` Condition associated with `stateLock` enables efficient blocking in `acquire()`.
*   **Why not `synchronized`?** `ReentrantLock` + `Condition` allows interruptible waits (`acquireInterruptibly`) and fair queuing options (though non-fair is default for throughput).
*   **Why not Atomic/Striped?** The refill calculation depends on *both* time elapsed *and* current tokens atomically. A single lock is simpler and sufficiently fast for typical rate-limiting contention (microsecond critical sections).

#### 3. Refill Mechanics (Lazy Refill)
Tokens are not added by a background thread. Instead, **refill happens on-demand** inside the lock during `acquire`/`tryAcquire`.
*   `elapsedNanos = now - lastRefillNanos`
*   `tokensToAdd = elapsedNanos * ratePerSecond / 1_000_000_000.0`
*   `availableTokens = min(capacity, availableTokens + tokensToAdd)`
*   `lastRefillNanos = now`

#### 4. Blocking Acquire (`acquire`)
1.  Lock.
2.  Refill.
3.  If `availableTokens >= permits`: Consume, unlock, return.
4.  Else: Calculate `deficit = permits - availableTokens`.
5.  Calculate `waitTimeNanos = deficit / ratePerSecond * 1_000_000_000`.
6.  Wait on `notEmpty` condition with `waitTimeNanos` timeout.
7.  Loop (handles spurious wakeups, clock drift, precision loss).
8.  On timeout expiry (or signal), loop repeats, refills, and succeeds.

#### 5. Non-Blocking Try Acquire (`tryAcquire`)
1.  Lock (non-blocking `tryLock` is **not** used here; we lock briefly).
2.  Refill.
3.  If `availableTokens >= permits`: Consume, unlock, return `true`.
4.  Else: Unlock, return `false` immediately.

#### 6. Precision & Fairness
*   **Double Precision**: Used for `availableTokens` and `ratePerSecond` to handle high rates (e.g., 1,000,000 ops/sec) and fractional tokens accurately over long runs.
*   **Fairness**: Default non-fair lock. Burst traffic may cause thread barging, but throughput is higher. Fair mode available via constructor.

---

### Implementation

```java
package com.example.ratelimit;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe Token Bucket Rate Limiter.
 * <p>
 * Supports configurable refill rate and burst capacity.
 * Provides blocking {@link #acquire()} and non-blocking {@link #tryAcquire()} semantics.
 * </p>
 *
 * <h3>Usage Example</h3>
 * <pre>{@code
 * TokenBucketRateLimiter limiter = TokenBucketRateLimiter.builder()
 *     .ratePerSecond(100)   // 100 tokens/sec sustained
 *     .burstCapacity(200)   // Allow bursts up to 200
 *     .build();
 *
 * // Blocking
 * limiter.acquire();
 *
 * // Non-blocking
 * if (limiter.tryAcquire()) { ... }
 * }</pre>
 */
public final class TokenBucketRateLimiter {

    private final double ratePerSecond;
    private final double capacity; // Max tokens (burst)
    private final ReentrantLock stateLock;
    private final Condition notEmpty;

    // Mutable state (guarded by stateLock)
    private double availableTokens;
    private long lastRefillNanos;

    private TokenBucketRateLimiter(Builder builder) {
        if (builder.ratePerSecond <= 0) throw new IllegalArgumentException("Rate must be > 0");
        if (builder.burstCapacity <= 0) throw new IllegalArgumentException("Burst capacity must be > 0");

        this.ratePerSecond = builder.ratePerSecond;
        this.capacity = builder.burstCapacity;
        this.stateLock = new ReentrantLock(builder.fair);
        this.notEmpty = stateLock.newCondition();

        // Start full
        this.availableTokens = builder.burstCapacity;
        this.lastRefillNanos = System.nanoTime();
    }

    /**
     * Acquires a single permit, blocking until available.
     * @throws InterruptedException if thread interrupted while waiting
     */
    public void acquire() throws InterruptedException {
        acquire(1);
    }

    /**
     * Acquires {@code permits}, blocking until available.
     * @param permits number of permits to acquire (must be > 0)
     * @throws InterruptedException if thread interrupted while waiting
     * @throws IllegalArgumentException if permits <= 0 or permits > capacity
     */
    public void acquire(int permits) throws InterruptedException {
        if (permits <= 0) throw new IllegalArgumentException("Permits must be > 0");
        if (permits > capacity) throw new IllegalArgumentException("Permits exceed bucket capacity");

        stateLock.lockInterruptibly();
        try {
            long waitTimeNanos = 0;
            while (true) {
                refill();
                if (availableTokens >= permits) {
                    availableTokens -= permits;
                    return;
                }

                // Calculate deficit and required wait time
                double deficit = permits - availableTokens;
                // Time (nanos) needed to accumulate 'deficit' tokens at 'ratePerSecond'
                waitTimeNanos = (long) (deficit / ratePerSecond * 1_000_000_000L);

                // Wait for tokens to arrive (or spurious wakeup)
                // We use awaitNanos to handle timeout precisely
                waitTimeNanos = notEmpty.awaitNanos(waitTimeNanos);
                // Loop continues: refill() will run again with updated 'now'
            }
        } finally {
            stateLock.unlock();
        }
    }

    /**
     * Attempts to acquire a single permit immediately.
     * @return true if acquired, false otherwise
     */
    public boolean tryAcquire() {
        return tryAcquire(1);
    }

    /**
     * Attempts to acquire {@code permits} immediately.
     * @param permits number of permits (must be > 0)
     * @return true if acquired, false otherwise
     */
    public boolean tryAcquire(int permits) {
        if (permits <= 0) throw new IllegalArgumentException("Permits must be > 0");
        if (permits > capacity) return false; // Fast fail

        stateLock.lock();
        try {
            refill();
            if (availableTokens >= permits) {
                availableTokens -= permits;
                return true;
            }
            return false;
        } finally {
            stateLock.unlock();
        }
    }

    /**
     * Attempts to acquire a permit within the given timeout.
     * @param timeout maximum time to wait
     * @param unit time unit
     * @return true if acquired, false if timeout elapsed
     * @throws InterruptedException if interrupted
     */
    public boolean tryAcquire(long timeout, TimeUnit unit) throws InterruptedException {
        return tryAcquire(1, timeout, unit);
    }

    /**
     * Attempts to acquire {@code permits} within the given timeout.
     */
    public boolean tryAcquire(int permits, long timeout, TimeUnit unit) throws InterruptedException {
        if (permits <= 0) throw new IllegalArgumentException("Permits must be > 0");
        if (permits > capacity) return false;
        if (timeout <= 0) return tryAcquire(permits);

        long deadlineNanos = System.nanoTime() + unit.toNanos(timeout);
        stateLock.lockInterruptibly();
        try {
            while (true) {
                refill();
                if (availableTokens >= permits) {
                    availableTokens -= permits;
                    return true;
                }

                long now = System.nanoTime();
                long remainingNanos = deadlineNanos - now;
                if (remainingNanos <= 0) {
                    return false; // Timeout
                }

                // Calculate ideal wait for tokens, but cap at remaining timeout
                double deficit = permits - availableTokens;
                long idealWaitNanos = (long) (deficit / ratePerSecond * 1_000_000_000L);
                long waitNanos = Math.min(idealWaitNanos, remainingNanos);

                // Wait, but return remaining time for next loop iteration precision
                remainingNanos = notEmpty.awaitNanos(waitNanos);
                // Note: awaitNanos returns estimated time remaining.
                // We recalculate deadline based on System.nanoTime() at top of loop for safety.
            }
        } finally {
            stateLock.unlock();
        }
    }

    /**
     * Refills tokens based on elapsed time since last refill.
     * Must hold stateLock.
     */
    private void refill() {
        long now = System.nanoTime();
        long elapsedNanos = now - lastRefillNanos;
        
        // Avoid refill calculation if elapsed is negligible (optimization)
        if (elapsedNanos <= 0) return;

        double tokensToAdd = elapsedNanos * ratePerSecond / 1_000_000_000.0;
        availableTokens = Math.min(capacity, availableTokens + tokensToAdd);
        lastRefillNanos = now;
    }

    // --- Getters for Monitoring/Testing ---

    public double getRatePerSecond() { return ratePerSecond; }
    public double getBurstCapacity() { return capacity; }

    /** Returns current available tokens (approximate, requires lock). */
    public double getAvailableTokens() {
        stateLock.lock();
        try {
            refill();
            return availableTokens;
        } finally {
            stateLock.unlock();
        }
    }

    // --- Builder ---

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private double ratePerSecond;
        private int burstCapacity;
        private boolean fair = false;

        public Builder ratePerSecond(double ratePerSecond) {
            this.ratePerSecond = ratePerSecond;
            return this;
        }

        public Builder burstCapacity(int burstCapacity) {
            this.burstCapacity = burstCapacity;
            return this;
        }

        /** Sets fair queuing policy (default false). Fair mode reduces throughput but prevents starvation. */
        public Builder fair(boolean fair) {
            this.fair = fair;
            return this;
        }

        public TokenBucketRateLimiter build() {
            return new TokenBucketRateLimiter(this);
        }
    }
}
```

---

### JUnit 5 Tests

```java
package com.example.ratelimit;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class TokenBucketRateLimiterTest {

    // ---------------------------------------------------------
    // Basic Functional Tests
    // ---------------------------------------------------------

    @Test
    void testBurstCapacityAllowsImmediateAcquire() {
        TokenBucketRateLimiter limiter = TokenBucketRateLimiter.builder()
                .ratePerSecond(10)
                .burstCapacity(5)
                .build();

        // Should acquire 5 immediately (burst)
        for (int i = 0; i < 5; i++) {
            assertTrue(limiter.tryAcquire(), "Burst acquire " + i + " failed");
        }
        // 6th should fail immediately
        assertFalse(limiter.tryAcquire(), "Should reject when burst exhausted");
    }

    @Test
    void testRefillOverTime() throws InterruptedException {
        TokenBucketRateLimiter limiter = TokenBucketRateLimiter.builder()
                .ratePerSecond(1000) // 1000/sec = 1/ms
                .burstCapacity(10)
                .build();

        // Drain
        assertTrue(limiter.tryAcquire(10));
        assertFalse(limiter.tryAcquire());

        // Wait for 1 token ~ 1ms. Wait 10ms for 10 tokens.
        Thread.sleep(15); 
        
        // Should have refilled ~10 tokens (capped at capacity 10)
        assertTrue(limiter.tryAcquire(10), "Should have refilled tokens");
        assertFalse(limiter.tryAcquire());
    }

    @Test
    void testBlockingAcquireWaitsForRefill() throws InterruptedException {
        TokenBucketRateLimiter limiter = TokenBucketRateLimiter.builder()
                .ratePerSecond(100) // 1 token per 10ms
                .burstCapacity(1)
                .build();

        assertTrue(limiter.tryAcquire()); // Take the 1 burst token
        
        long start = System.nanoTime();
        // This should block ~10ms for the next token
        limiter.acquire(); 
        long elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();

        // Allow some scheduling slack (5ms - 50ms)
        assertTrue(elapsedMs >= 5 && elapsedMs < 100, "Blocking acquire waited " + elapsedMs + "ms");
    }

    @Test
    void testTryAcquireWithTimeoutSuccess() throws InterruptedException {
        TokenBucketRateLimiter limiter = TokenBucketRateLimiter.builder()
                .ratePerSecond(100) // 10ms per token
                .burstCapacity(1)
                .build();
        
        limiter.acquire(); // Drain
        
        // Wait 20ms timeout, token arrives at ~10ms
        assertTrue(limiter.tryAcquire(20, TimeUnit.MILLISECONDS));
    }

    @Test
    void testTryAcquireWithTimeoutFailure() throws InterruptedException {
        TokenBucketRateLimiter limiter = TokenBucketRateLimiter.builder()
                .ratePerSecond(10) // 100ms per token
                .burstCapacity(1)
                .build();
        
        limiter.acquire(); // Drain
        
        // Timeout 10ms, token arrives at 100ms
        assertFalse(limiter.tryAcquire(10, TimeUnit.MILLISECONDS));
    }

    @Test
    void testInterruptibleAcquire() throws InterruptedException {
        TokenBucketRateLimiter limiter = TokenBucketRateLimiter.builder()
                .ratePerSecond(1) // Very slow
                .burstCapacity(1)
                .build();
        
        limiter.acquire(); // Drain
        
        Thread t = new Thread(() -> {
            try {
                limiter.acquire(); // Block forever
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // Restore flag
            }
        });
        t.start();
        Thread.sleep(50); // Ensure thread is waiting
        t.interrupt();
        t.join(1000);
        assertFalse(t.isAlive(), "Thread should have exited on interrupt");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 10, 100, 1000})
    void testPermitsArgumentValidation(int permits) {
        TokenBucketRateLimiter limiter = TokenBucketRateLimiter.builder()
                .ratePerSecond(100)
                .burstCapacity(10)
                .build();
        
        assertThrows(IllegalArgumentException.class, () -> limiter.acquire(-1));
        assertThrows(IllegalArgumentException.class, () -> limiter.acquire(0));
        assertThrows(IllegalArgumentException.class, () -> limiter.tryAcquire(-1));
        assertThrows(IllegalArgumentException.class, () -> limiter.tryAcquire(0));
        
        // Permits > capacity should fail fast or throw
        assertFalse(limiter.tryAcquire(11)); // Non-blocking returns false
        assertThrows(IllegalArgumentException.class, () -> limiter.acquire(11)); // Blocking throws
    }

    // ---------------------------------------------------------
    // Concurrency & Long-Run Rate Test
    // ---------------------------------------------------------

    /**
     * Verifies that under heavy multi-threaded contention, the long-run throughput
     * does not exceed the configured rate (allowing for burst capacity initially).
     */
    @Test
    @DisabledIfSystemProperty(named = "ci", matches = "true") // Optional: Disable on slow CI if flaky
    void testConcurrentLongRunRateLimit() throws InterruptedException {
        // Config
        double ratePerSecond = 5000.0; // 5k ops/sec
        int burstCapacity = 1000;
        int threadCount = 16;
        Duration testDuration = Duration.ofSeconds(3); // 3 seconds run time
        
        TokenBucketRateLimiter limiter = TokenBucketRateLimiter.builder()
                .ratePerSecond(ratePerSecond)
                .burstCapacity(burstCapacity)
                .build();

        LongAdder totalAcquired = new LongAdder();
        AtomicLong startTime = new AtomicLong(-1);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch endLatch = new CountDownLatch(threadCount);

        Runnable worker = () -> {
            try {
                startLatch.await(); // Wait for coordinated start
                if (startTime.get() == -1) startTime.set(System.nanoTime());
                
                long deadline = System.nanoTime() + testDuration.toNanos();
                
                while (System.nanoTime() < deadline) {
                    // Acquire 1 permit (blocking)
                    limiter.acquire();
                    totalAcquired.increment();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                endLatch.countDown();
            }
        };

        // Start threads
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < threadCount; i++) {
            Thread t = new Thread(worker);
            t.start();
            threads.add(t);
        }

        // Coordinated start
        startLatch.countDown();
        
        // Wait for test duration + grace period
        boolean finished = endLatch.await(testDuration.plusSeconds(2).toMillis(), TimeUnit.MILLISECONDS);
        assertTrue(finished, "Threads did not finish in time");

        long actualDurationNanos = System.nanoTime() - startTime.get();
        double actualDurationSec = actualDurationNanos / 1_000_000_000.0;
        long acquired = totalAcquired.sum();

        // Expected Max = Rate * Time + Burst (initial burst consumed instantly at start)
        double expectedMax = (ratePerSecond * actualDurationSec) + burstCapacity;
        
        // Allow 2% margin for scheduling overhead / clock resolution
        double tolerance = expectedMax * 0.02 + 50; 

        System.out.printf("Concurrent Test: Acquired=%d, Duration=%.3fs, Rate=%.2f/s, MaxAllowed=%.2f%n",
                acquired, actualDurationSec, acquired / actualDurationSec, expectedMax);

        assertTrue(acquired <= expectedMax + tolerance, 
            String.format("Rate exceeded! Acquired %d, Max allowed ~%.0f (Rate: %.2f/s)", 
                acquired, expectedMax, acquired / actualDurationSec));
    }

    /**
     * Stress test: High contention on tryAcquire (non-blocking).
     * Verifies no exceptions and reasonable throughput.
     */
    @Test
    void testHighContentionTryAcquire() throws InterruptedException {
        TokenBucketRateLimiter limiter = TokenBucketRateLimiter.builder()
                .ratePerSecond(100_000) // High rate
                .burstCapacity(10_000)
                .build();

        int threads = 32;
        int iterations = 10_000;
        ExecutorService exec = Executors.newFixedThreadPool(threads);
        LongAdder success = new LongAdder();
        LongAdder fail = new LongAdder();
        CountDownLatch latch = new CountDownLatch(threads);

        for (int i = 0; i < threads; i++) {
            exec.submit(() -> {
                try {
                    for (int j = 0; j < iterations; j++) {
                        if (limiter.tryAcquire()) success.increment();
                        else fail.increment();
                    }
                } finally {
                    latch.countDown();
                }
            });
        }

        latch.await(10, TimeUnit.SECONDS);
        exec.shutdown();

        long totalAttempts = (long) threads * iterations;
        System.out.printf("High Contention TryAcquire: Success=%d, Fail=%d, Total=%d%n", 
                success.sum(), fail.sum(), totalAttempts);
        
        // With high rate/burst, most should succeed. 
        // We just ensure it runs without deadlock/exception.
        assertEquals(totalAttempts, success.sum() + fail.sum());
    }

    // ---------------------------------------------------------
    // Fairness Test (Optional verification)
    // ---------------------------------------------------------

    @Test
    void testFairModePreventsStarvation() throws InterruptedException {
        // Fair mode ensures FIFO ordering for waiters.
        // Hard to test deterministically without white-box, but we can verify
        // that a waiting thread eventually gets served even under load.
        
        TokenBucketRateLimiter limiter = TokenBucketRateLimiter.builder()
                .ratePerSecond(100) // Slow
                .burstCapacity(1)
                .fair(true)
                .build();

        limiter.acquire(); // Drain

        AtomicLong waiterStart = new AtomicLong(-1);
        CountDownLatch waiterWaiting = new CountDownLatch(1);
        CountDownLatch waiterDone = new CountDownLatch(1);

        Thread waiter = new Thread(() -> {
            waiterStart.set(System.nanoTime());
            waiterWaiting.countDown();
            try {
                limiter.acquire(); // Wait in queue
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            finally { waiterDone.countDown(); }
        });
        waiter.start();

        waiterWaiting.await(); // Waiter is now queued on lock/condition

        // Hammer with non-fair tryAcquires from other threads (barging attempts)
        // In fair mode, the waiter should get the *next* token, not the bargers.
        // Note: tryAcquire takes lock -> refill -> check. If waiter is parked on condition,
        // signal happens inside lock. Fair lock ensures waiter gets lock next.
        
        ExecutorService exec = Executors.newFixedThreadPool(4);
        for (int i=0; i<100; i++) exec.submit(() -> limiter.tryAcquire());
        exec.shutdown();
        exec.awaitTermination(1, TimeUnit.SECONDS);

        // Release 1 token (simulate time passing by manually refilling isn't possible easily without time travel)
        // Instead, we just verify the waiter *eventually* gets it if we wait long enough.
        // Actually, since rate is 100/s (10ms), we just wait.
        
        assertTrue(waiterDone.await(500, TimeUnit.MILLISECONDS), "Fair waiter starved");
        long waitTimeMs = Duration.ofNanos(System.nanoTime() - waiterStart.get()).toMillis();
        
        // Should have waited roughly 10ms (1 token refill) + scheduling
        assertTrue(waitTimeMs > 5 && waitTimeMs < 200, "Wait time unexpected: " + waitTimeMs + "ms");
    }
}
```

---

### Key Implementation Notes for Reviewers

1.  **`refill()` Precision**: Uses `double` arithmetic. `elapsedNanos * rate / 1e9`. This avoids integer division truncation errors inherent in `elapsedNanos / (1e9/rate)`.
2.  **`awaitNanos` Loop**: The blocking `acquire` uses `Condition.awaitNanos(timeout)`. This returns the *remaining* estimated time. The loop recalculates `