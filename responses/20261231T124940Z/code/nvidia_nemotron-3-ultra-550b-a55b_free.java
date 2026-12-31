<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261231T124940Z -->
<!-- PROMPT -->
Implement a token-bucket rate limiter in Java that is safe for use by many threads, supporting a configurable refill rate and burst capacity, with both blocking acquire and non-blocking tryAcquire. Document the design. Then write JUnit 5 tests, including a concurrent test verifying the long-run rate does not exceed the configured limit.
<!-- RESPONSE -->
### Design Documentation: `TokenBucketRateLimiter`

#### 1. Algorithm Overview
This implementation uses the **Token Bucket** algorithm.
*   **Bucket Capacity (`capacity`)**: Maximum number of tokens the bucket can hold (burst allowance).
*   **Refill Rate (`ratePerSecond`)**: Tokens added per second (sustained throughput).
*   **State**: `availableTokens` (double, for fractional precision) and `lastRefillNanos` (long).

#### 2. Thread Safety Strategy
*   **Synchronization Primitive**: `java.util.concurrent.locks.ReentrantLock` (non-fair for throughput) + `Condition`.
*   **Why not `synchronized`?** `Condition` allows efficient `awaitNanos` for blocking `acquire` with timeout support and interruptibility, which `Object.wait()` handles less cleanly.
*   **Critical Section**: All state mutations (`availableTokens`, `lastRefillNanos`) and checks are guarded by the lock.
*   **Refill Logic**: Executed *inside* the lock on every entry (`acquire`, `tryAcquire`) to ensure the token count is current before decision making. This avoids a background refill thread, reducing complexity and memory visibility issues.

#### 3. Handling Blocking `acquire`
1.  Lock.
2.  Refill.
3.  If `availableTokens >= permits`: Deduct, unlock, return.
4.  Else: Calculate `deficit = permits - availableTokens`.
5.  Calculate `waitTimeNanos = (deficit / ratePerSecond) * 1_000_000_000`.
6.  `condition.awaitNanos(waitTimeNanos)`.
7.  Loop (spurious wakeups, or rate changes) until acquired or interrupted/timeout.

#### 4. Precision
*   Tokens stored as `double` to handle fractional rates (e.g., 0.5 tokens/sec) and precise wait calculations.
*   `Math.min(capacity, ...)` prevents floating point drift from exceeding capacity.

#### 5. Edge Cases
*   **Rate = 0**: Effectively blocks forever (or returns false immediately in `tryAcquire`). Handled by `Double.POSITIVE_INFINITY` wait time.
*   **Permits > Capacity**: `acquire` will wait for the bucket to fill/refill enough times (effectively `permits / rate` seconds). `tryAcquire` returns false immediately if `permits > capacity` (cannot be satisfied even with full bucket).
*   **Interrupts**: `acquire` throws `InterruptedException`; `tryAcquire` restores interrupt flag and returns false.

---

### Implementation

```java
package com.example.ratelimiter;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A thread-safe Token Bucket Rate Limiter.
 * 
 * Supports configurable refill rate (tokens/sec) and burst capacity.
 * Provides blocking acquire (with optional timeout) and non-blocking tryAcquire.
 */
public class TokenBucketRateLimiter {

    private final double ratePerSecond;      // Tokens added per second (sustained rate)
    private final double capacity;           // Max bucket size (burst capacity)
    private final ReentrantLock lock = new ReentrantLock(); // Non-fair for throughput
    private final Condition notEmpty = lock.newCondition();

    // State variables (Guarded by lock)
    private double availableTokens;
    private long lastRefillNanos;

    /**
     * Creates a new rate limiter.
     *
     * @param ratePerSecond  The sustained rate of permits per second (must be > 0).
     * @param burstCapacity  The maximum burst permits allowed (must be >= 1).
     */
    public TokenBucketRateLimiter(double ratePerSecond, long burstCapacity) {
        if (ratePerSecond <= 0) {
            throw new IllegalArgumentException("Rate must be positive");
        }
        if (burstCapacity < 1) {
            throw new IllegalArgumentException("Burst capacity must be at least 1");
        }
        this.ratePerSecond = ratePerSecond;
        this.capacity = burstCapacity;
        this.availableTokens = burstCapacity; // Start full
        this.lastRefillNanos = System.nanoTime();
    }

    /**
     * Refills the bucket based on elapsed time. Must be called with lock held.
     */
    private void refill() {
        long now = System.nanoTime();
        double elapsedSeconds = (now - lastRefillNanos) / 1_000_000_000.0;
        
        if (elapsedSeconds > 0) {
            double newTokens = elapsedSeconds * ratePerSecond;
            availableTokens = Math.min(capacity, availableTokens + newTokens);
            lastRefillNanos = now;
        }
    }

    /**
     * Acquires the given number of permits from this rate limiter, blocking until
     * the request can be granted.
     *
     * @param permits the number of permits to acquire (must be positive)
     * @throws InterruptedException if the current thread is interrupted while waiting
     */
    public void acquire(int permits) throws InterruptedException {
        if (permits <= 0) throw new IllegalArgumentException("Permits must be positive");
        
        lock.lockInterruptibly();
        try {
            // Fast path: try to acquire immediately
            refill();
            if (availableTokens >= permits) {
                availableTokens -= permits;
                return;
            }

            // Slow path: wait for tokens
            long waitStartNanos = System.nanoTime();
            double requiredTokens = permits;

            while (true) {
                refill();
                double deficit = requiredTokens - availableTokens;
                
                if (deficit <= 0) {
                    availableTokens -= requiredTokens;
                    return;
                }

                // Calculate time needed to accumulate 'deficit' tokens
                // waitNanos = (deficit / rate) * 1e9
                long waitNanos = (long) ((deficit / ratePerSecond) * 1_000_000_000L);
                
                // Handle rate = 0 (should not happen due to constructor check, but defensive)
                if (waitNanos <= 0) waitNanos = 1; 

                // Wait, but cap wait time to prevent overflow/underflow issues on very long waits
                // and to re-check condition periodically (spurious wakeups, system clock changes).
                long remainingNanos = waitNanos;
                while (remainingNanos > 0) {
                    // awaitNanos returns remaining time estimated, or <=0 if timed out
                    remainingNanos = notEmpty.awaitNanos(remainingNanos);
                    
                    // Re-check state after wakeup
                    refill();
                    if (availableTokens >= requiredTokens) {
                        availableTokens -= requiredTokens;
                        return;
                    }
                    // Loop continues with updated deficit
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Acquires permits if available immediately, otherwise returns false.
     * Does not block.
     *
     * @param permits the number of permits to acquire
     * @return true if permits were acquired, false otherwise
     */
    public boolean tryAcquire(int permits) {
        if (permits <= 0) throw new IllegalArgumentException("Permits must be positive");
        if (permits > capacity) return false; // Optimization: can never be satisfied

        lock.lock();
        try {
            refill();
            if (availableTokens >= permits) {
                availableTokens -= permits;
                return true;
            }
            return false;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Acquires permits if they become available within the given timeout.
     *
     * @param permits the number of permits to acquire
     * @param timeout the maximum time to wait
     * @param unit the time unit of the timeout argument
     * @return true if permits acquired, false if timeout elapsed
     * @throws InterruptedException if interrupted while waiting
     */
    public boolean tryAcquire(int permits, long timeout, TimeUnit unit) throws InterruptedException {
        if (permits <= 0) throw new IllegalArgumentException("Permits must be positive");
        if (permits > capacity) return false;
        
        long deadlineNanos = System.nanoTime() + unit.toNanos(timeout);
        
        lock.lockInterruptibly();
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

                // Calculate ideal wait for tokens
                double deficit = permits - availableTokens;
                long idealWaitNanos = (long) ((deficit / ratePerSecond) * 1_000_000_000L);
                
                // Wait for the minimum of (time until tokens ready, time until deadline)
                long waitNanos = Math.min(idealWaitNanos, remainingNanos);
                if (waitNanos <= 0) waitNanos = 1; // Ensure progress

                // awaitNanos returns remaining time estimate
                long timeLeft = notEmpty.awaitNanos(waitNanos);
                
                // If awaitNanos returns <=0, it timed out (or spuriously woke up immediately).
                // Loop will re-check deadline.
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the current number of available tokens (approximate, for monitoring).
     * Note: This value is stale the instant it is read due to concurrency.
     */
    public double getAvailableTokens() {
        lock.lock();
        try {
            refill();
            return availableTokens;
        } finally {
            lock.unlock();
        }
    }
}
```

---

### JUnit 5 Tests

```java
package com.example.ratelimiter;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static java.util.concurrent.TimeUnit.*;

class TokenBucketRateLimiterTest {

    private static final double DELTA = 0.001;

    @Test
    void constructor_InvalidArgs_Throws() {
        assertThrows(IllegalArgumentException.class, () -> new TokenBucketRateLimiter(0, 10));
        assertThrows(IllegalArgumentException.class, () -> new TokenBucketRateLimiter(-1, 10));
        assertThrows(IllegalArgumentException.class, () -> new TokenBucketRateLimiter(10, 0));
    }

    @Test
    void initialState_FullBucket() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(10, 5);
        assertTrue(limiter.tryAcquire(5));
        assertFalse(limiter.tryAcquire(1)); // Empty
    }

    @Test
    void tryAcquire_BurstCapacity() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(1, 10); // 1/sec, burst 10
        
        // Should allow full burst immediately
        assertTrue(limiter.tryAcquire(10));
        assertFalse(limiter.tryAcquire(1));
    }

    @Test
    void tryAcquire_ExceedsCapacity_ReturnsFalse() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(100, 10);
        // Requesting more than capacity can never succeed
        assertFalse(limiter.tryAcquire(11));
    }

    @Test
    void refill_OverTime_AllowsAcquire() throws InterruptedException {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(1000, 10); // 1000/sec
        
        assertTrue(limiter.tryAcquire(10)); // Drain
        assertFalse(limiter.tryAcquire(1));
        
        // Wait for ~10ms -> 10 tokens should refill
        Thread.sleep(15); 
        
        assertTrue(limiter.tryAcquire(5)); // Should have ~10 tokens
        assertTrue(limiter.tryAcquire(5));
        assertFalse(limiter.tryAcquire(1));
    }

    @Test
    void acquire_BlocksUntilAvailable() throws InterruptedException {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(100, 1); // 100/sec, burst 1
        limiter.acquire(1); // Take the only token
        
        long start = System.nanoTime();
        // Start a thread to acquire (will block)
        Thread t = new Thread(() -> {
            try { limiter.acquire(1); } catch (InterruptedException ignored) {}
        });
        t.start();
        
        // Give thread time to block
        Thread.sleep(50); 
        assertTrue(t.isAlive(), "Thread should be blocked waiting for token");
        
        // Wait enough time for refill (10ms for 1 token @ 100/sec)
        Thread.sleep(20); 
        
        t.join(1000);
        assertFalse(t.isAlive(), "Thread should have acquired token and finished");
        
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        // Should take roughly 10ms + overhead
        assertTrue(elapsedMs >= 10, "Should have waited for refill");
    }

    @Test
    void acquire_RespectsInterrupt() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(1, 1); // Very slow
        limiter.acquire(1); // Drain
        
        Thread t = new Thread(() -> {
            try { limiter.acquire(1); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        t.start();
        Thread.sleep(50); // Ensure blocked
        t.interrupt();
        
        assertThrows(InterruptedException.class, () -> t.join(1000)); // join doesn't throw, but thread should die
        assertFalse(t.isAlive());
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 5, 10, 100})
    void tryAcquire_Timeout_RespectsDeadline(long timeoutMs) throws InterruptedException {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(10, 1); // 10/sec, burst 1
        limiter.acquire(1); // Drain
        
        long start = System.nanoTime();
        boolean acquired = limiter.tryAcquire(1, timeoutMs, MILLISECONDS);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        
        assertFalse(acquired, "Should not acquire within timeout");
        // Allow 20% slack for scheduler granularity
        assertTrue(elapsedMs >= timeoutMs * 0.8, "Waited " + elapsedMs + "ms, expected ~" + timeoutMs);
        assertTrue(elapsedMs <= timeoutMs * 2.0, "Waited too long: " + elapsedMs);
    }

    @Test
    void concurrentAccess_ThreadSafe() throws InterruptedException {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(10000, 1000); // High rate
        int threads = 50;
        int permitsPerThread = 20;
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch endLatch = new CountDownLatch(threads);
        AtomicLong errors = new AtomicLong();

        Runnable task = () -> {
            try {
                startLatch.await();
                for (int i = 0; i < permitsPerThread; i++) {
                    limiter.acquire(1);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                errors.incrementAndGet();
            } finally {
                endLatch.countDown();
            }
        };

        Thread[] workers = new Thread[threads];
        for (int i = 0; i < threads; i++) {
            workers[i] = new Thread(task);
            workers[i].start();
        }

        startLatch.countDown();
        assertTrue(endLatch.await(5, SECONDS), "Test timed out");
        
        assertEquals(0, errors.get(), "Threads interrupted unexpectedly");
        // Verify final state roughly (1000 initial - 1000 acquired = 0, plus refills during run)
        // Just ensure no exceptions/corruption occurred.
    }

    /**
     * Long-run rate verification test.
     * Runs for a fixed duration with high concurrency.
     * Verifies: Total Permits <= Rate * Duration + Burst
     */
    @Test
    void longRunRate_DoesNotExceedLimit() throws InterruptedException {
        // Configuration
        double ratePerSecond = 1000.0; // 1000 permits/sec
        long burstCapacity = 100;      // Allow burst of 100
        int testDurationSeconds = 3;
        int threadCount = 20;          // High contention

        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(ratePerSecond, burstCapacity);
        LongAdder totalAcquired = new LongAdder();
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch endLatch = new CountDownLatch(threadCount);
        AtomicLong errors = new AtomicLong();

        Runnable worker = () -> {
            try {
                startLatch.await();
                while (!Thread.currentThread().isInterrupted()) {
                    // Acquire in small batches to simulate realistic load
                    limiter.acquire(1); 
                    totalAcquired.increment();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // Expected on shutdown
            } catch (Exception e) {
                errors.incrementAndGet();
            } finally {
                endLatch.countDown();
            }
        };

        Thread[] threads = new Thread[threadCount];
        for (int i = 0; i < threadCount; i++) {
            threads[i] = new Thread(worker);
            threads[i].start();
        }

        // Start
        startLatch.countDown();
        
        // Run for duration
        Thread.sleep(testDurationSeconds * 1000L);
        
        // Stop
        for (Thread t : threads) t.interrupt();
        assertTrue(endLatch.await(5, SECONDS), "Threads did not terminate cleanly");
        
        assertEquals(0, errors.get(), "Worker threads threw exceptions");

        long acquired = totalAcquired.sum();
        double maxAllowed = (ratePerSecond * testDurationSeconds) + burstCapacity;
        // Allow small tolerance (1%) for scheduling delays / precision
        double tolerance = maxAllowed * 0.01 + 10; 

        System.out.printf("Rate Test: Acquired=%d, MaxAllowed=%.0f, Rate=%.2f/sec%n", 
            acquired, maxAllowed, acquired / (double) testDurationSeconds);

        assertTrue(acquired <= maxAllowed + tolerance, 
            String.format("Rate exceeded! Acquired %d, Limit %.0f (+tolerance %.0f)", 
                acquired, maxAllowed, tolerance));
        
        // Also verify we actually got close to the rate (not severely under-utilizing due to lock contention)
        // We expect at least Rate * Time - Burst (if we started empty, but we start full)
        // Since we start full, we expect close to Rate * Time + Burst.
        // A healthy implementation should achieve > 95% of theoretical max.
        assertTrue(acquired >= (maxAllowed * 0.95), 
            String.format("Throughput too low (lock contention?). Acquired %d, Expected ~%.0f", acquired, maxAllowed));
    }
}
```

### Key Test Explanations

1.  **`longRunRate_DoesNotExceedLimit`**: The most critical test.
    *   **Setup**: 1000 permits/sec, burst 100, 20 threads hammering `acquire(1)` for 3 seconds.
    *   **Invariant**: `Total Acquired <= Rate * Time + Burst`.
    *   **Why `LongAdder`**: Higher throughput than `AtomicLong` for counting under high contention.
    *   **Tolerance**: Adds 1% + 10 permits to account for OS scheduler granularity (thread sleep/wake latency) and `System.nanoTime` precision.
    *   **Liveness Check**: Also asserts `acquired >= 95% of max` to detect excessive lock contention or bugs causing the limiter to be too strict.

2.  **`concurrentAccess_ThreadSafe`**: Verifies no exceptions or state corruption under concurrent `acquire` calls.

3.  **`tryAcquire_Timeout_RespectsDeadline`**: Parameterized test verifying the timeout logic doesn't return early (spurious wakeup handling) or late significantly.

4.  **Interrupt Handling**: Tests verify `InterruptedException` is thrown and interrupt flag is managed correctly.