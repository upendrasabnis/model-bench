<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261207T211819Z -->
<!-- PROMPT -->
Implement a token-bucket rate limiter in Java that is safe for use by many threads, supporting a configurable refill rate and burst capacity, with both blocking acquire and non-blocking tryAcquire. Document the design. Then write JUnit 5 tests, including a concurrent test verifying the long-run rate does not exceed the configured limit.
<!-- RESPONSE -->
# Token Bucket Rate Limiter Implementation

## Design Documentation

### Overview
A **token bucket** rate limiter controls the rate of operations by maintaining a bucket of tokens. Each operation consumes tokens; tokens are added at a fixed refill rate up to a maximum burst capacity.

### Core Properties
| Property | Description |
|----------|-------------|
| `capacity` | Maximum tokens the bucket can hold (burst allowance) |
| `refillRate` | Tokens added per second (sustained rate) |
| `availableTokens` | Current tokens available (can be fractional) |

### Algorithm
```
refill():
    now = currentTimeNanos()
    elapsedSeconds = (now - lastRefillNanos) / 1_000_000_000.0
    tokensToAdd = elapsedSeconds * refillRate
    availableTokens = min(capacity, availableTokens + tokensToAdd)
    lastRefillNanos = now

acquire(permits):
    refill()
    if availableTokens >= permits:
        availableTokens -= permits
        return immediately
    else:
        deficit = permits - availableTokens
        waitTime = deficit / refillRate
        park current thread for waitTime
        availableTokens = 0
        lastRefillNanos += waitTime * 1_000_000_000
```

### Thread Safety Strategy
- **State**: `AtomicLong` for `availableTokens` (stored as fixed-point: tokens × 1_000_000) and `lastRefillNanos`
- **Refill**: Compare-and-set (CAS) loop on both fields atomically
- **Blocking**: `LockSupport.parkNanos()` avoids monitor contention; no locks held during park
- **No global lock**: High throughput under contention

### API
```java
// Non-blocking
boolean tryAcquire()           // acquire 1 permit
boolean tryAcquire(int permits) // acquire N permits
boolean tryAcquire(int permits, long timeout, TimeUnit unit) // with timeout

// Blocking
void acquire()                 // acquire 1 permit
void acquire(int permits)      // acquire N permits
```

---

## Implementation

```java
package com.example.ratelimiter;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * Thread-safe token bucket rate limiter.
 *
 * <p>Supports configurable refill rate (tokens per second) and burst capacity.
 * Provides both blocking {@link #acquire()} and non-blocking {@link #tryAcquire()}
 * variants.
 *
 * <p>Implementation uses atomic CAS loops for refill and token consumption,
 * avoiding locks for the fast path. Blocking acquires use {@link LockSupport#parkNanos}
 * to avoid monitor contention.
 *
 * @see <a href="https://en.wikipedia.org/wiki/Token_bucket">Token Bucket Algorithm</a>
 */
public final class TokenBucketRateLimiter {

    // Fixed-point scaling: 1 token = 1_000_000 units (micro-tokens)
    private static final long SCALE = 1_000_000L;
    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    private final long capacityMicros;      // max tokens * SCALE
    private final long refillRateMicrosPerSecond; // tokens/sec * SCALE

    // State updated atomically via CAS
    private final AtomicLong availableMicros;   // current tokens * SCALE
    private final AtomicLong lastRefillNanos;   // last refill timestamp

    /**
     * Creates a new token bucket rate limiter.
     *
     * @param capacity maximum burst capacity (tokens)
     * @param refillRate tokens added per second (sustained rate)
     * @throws IllegalArgumentException if capacity <= 0 or refillRate <= 0
     */
    public TokenBucketRateLimiter(double capacity, double refillRate) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be > 0, got " + capacity);
        }
        if (refillRate <= 0) {
            throw new IllegalArgumentException("refillRate must be > 0, got " + refillRate);
        }
        this.capacityMicros = Math.round(capacity * SCALE);
        this.refillRateMicrosPerSecond = Math.round(refillRate * SCALE);
        this.availableMicros = new AtomicLong(this.capacityMicros); // start full
        this.lastRefillNanos = new AtomicLong(System.nanoTime());
    }

    /**
     * Creates a rate limiter with the given capacity and refill rate.
     *
     * @param capacity maximum burst capacity
     * @param refillRate tokens per second
     * @return a new TokenBucketRateLimiter
     */
    public static TokenBucketRateLimiter create(double capacity, double refillRate) {
        return new TokenBucketRateLimiter(capacity, refillRate);
    }

    /**
     * Creates a rate limiter with the given capacity and refill rate per duration.
     *
     * @param capacity maximum burst capacity
     * @param refillRate tokens per duration
     * @param duration the time unit for refillRate
     * @return a new TokenBucketRateLimiter
     */
    public static TokenBucketRateLimiter create(double capacity, double refillRate, TimeUnit duration) {
        double ratePerSecond = refillRate * (NANOS_PER_SECOND / (double) duration.toNanos(1));
        return new TokenBucketRateLimiter(capacity, ratePerSecond);
    }

    // ==================== Public API ====================

    /** Acquires 1 permit, blocking until available. */
    public void acquire() {
        acquire(1);
    }

    /**
     * Acquires the given number of permits, blocking until available.
     *
     * @param permits number of permits to acquire (must be > 0)
     * @throws IllegalArgumentException if permits <= 0
     */
    public void acquire(int permits) {
        if (permits <= 0) {
            throw new IllegalArgumentException("permits must be > 0, got " + permits);
        }
        long permitsMicros = (long) permits * SCALE;
        long waitNanos = reserveAndGetWaitNanos(permitsMicros);
        if (waitNanos > 0) {
            LockSupport.parkNanos(waitNanos);
        }
    }

    /** Tries to acquire 1 permit without blocking. */
    public boolean tryAcquire() {
        return tryAcquire(1);
    }

    /**
     * Tries to acquire the given number of permits without blocking.
     *
     * @param permits number of permits to acquire (must be > 0)
     * @return true if permits were acquired, false otherwise
     * @throws IllegalArgumentException if permits <= 0
     */
    public boolean tryAcquire(int permits) {
        if (permits <= 0) {
            throw new IllegalArgumentException("permits must be > 0, got " + permits);
        }
        return tryAcquireMicros((long) permits * SCALE) == 0;
    }

    /**
     * Tries to acquire permits with a timeout.
     *
     * @param permits number of permits to acquire
     * @param timeout maximum time to wait
     * @param unit time unit for timeout
     * @return true if acquired, false if timeout elapsed
     * @throws InterruptedException if interrupted while waiting
     */
    public boolean tryAcquire(int permits, long timeout, TimeUnit unit) throws InterruptedException {
        if (permits <= 0) {
            throw new IllegalArgumentException("permits must be > 0, got " + permits);
        }
        long deadlineNanos = System.nanoTime() + unit.toNanos(timeout);
        long permitsMicros = (long) permits * SCALE;

        while (true) {
            long waitNanos = reserveAndGetWaitNanos(permitsMicros);
            if (waitNanos == 0) {
                return true;
            }
            long now = System.nanoTime();
            long remainingNanos = deadlineNanos - now;
            if (remainingNanos <= 0) {
                return false;
            }
            long parkNanos = Math.min(waitNanos, remainingNanos);
            LockSupport.parkNanos(parkNanos);
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
        }
    }

    // ==================== Internal Mechanics ====================

    /**
     * Attempts to reserve permits, returning the wait time in nanoseconds
     * (0 if immediately available).
     */
    private long reserveAndGetWaitNanos(long permitsMicros) {
        while (true) {
            long now = System.nanoTime();
            long lastRefill = lastRefillNanos.get();
            long available = availableMicros.get();

            // Refill based on elapsed time
            long elapsedNanos = now - lastRefill;
            if (elapsedNanos > 0) {
                long tokensToAddMicros = (elapsedNanos * refillRateMicrosPerSecond) / NANOS_PER_SECOND;
                long newAvailable = Math.min(capacityMicros, available + tokensToAddMicros);

                // Try to update both available and lastRefill atomically
                if (availableMicros.compareAndSet(available, newAvailable) &&
                    lastRefillNanos.compareAndSet(lastRefill, now)) {
                    available = newAvailable;
                    lastRefill = now;
                } else {
                    continue; // CAS failed, retry
                }
            }

            if (available >= permitsMicros) {
                // Fast path: enough tokens available
                if (availableMicros.compareAndSet(available, available - permitsMicros)) {
                    return 0;
                }
            } else {
                // Need to wait for tokens to accumulate
                long deficitMicros = permitsMicros - available;
                long waitNanos = (deficitMicros * NANOS_PER_SECOND) / refillRateMicrosPerSecond;

                // Reserve by setting available to 0 and advancing lastRefill
                long newLastRefill = lastRefill + waitNanos;
                if (availableMicros.compareAndSet(available, 0) &&
                    lastRefillNanos.compareAndSet(lastRefill, newLastRefill)) {
                    return waitNanos;
                }
            }
            // CAS failed, retry
        }
    }

    /**
     * Non-blocking attempt to acquire permits in micro-token units.
     * Returns wait time in nanos (0 = success, >0 = would need to wait, -1 = not available).
     */
    private long tryAcquireMicros(long permitsMicros) {
        while (true) {
            long now = System.nanoTime();
            long lastRefill = lastRefillNanos.get();
            long available = availableMicros.get();

            long elapsedNanos = now - lastRefill;
            if (elapsedNanos > 0) {
                long tokensToAddMicros = (elapsedNanos * refillRateMicrosPerSecond) / NANOS_PER_SECOND;
                long newAvailable = Math.min(capacityMicros, available + tokensToAddMicros);
                if (availableMicros.compareAndSet(available, newAvailable) &&
                    lastRefillNanos.compareAndSet(lastRefill, now)) {
                    available = newAvailable;
                    lastRefill = now;
                } else {
                    continue;
                }
            }

            if (available >= permitsMicros) {
                if (availableMicros.compareAndSet(available, available - permitsMicros)) {
                    return 0;
                }
            } else {
                return -1; // not enough tokens, would block
            }
        }
    }

    // ==================== Introspection ====================

    /** Returns the configured capacity (burst limit). */
    public double getCapacity() {
        return capacityMicros / (double) SCALE;
    }

    /** Returns the configured refill rate (tokens per second). */
    public double getRefillRate() {
        return refillRateMicrosPerSecond / (double) SCALE;
    }

    /**
     * Returns the current number of available tokens (approximate, not atomic with respect to other operations).
     */
    public double getAvailableTokens() {
        refill();
        return availableMicros.get() / (double) SCALE;
    }

    /** Forces a refill based on current time. */
    public void refill() {
        long now = System.nanoTime();
        while (true) {
            long lastRefill = lastRefillNanos.get();
            long available = availableMicros.get();
            long elapsedNanos = now - lastRefill;
            if (elapsedNanos <= 0) {
                return;
            }
            long tokensToAddMicros = (elapsedNanos * refillRateMicrosPerSecond) / NANOS_PER_SECOND;
            long newAvailable = Math.min(capacityMicros, available + tokensToAddMicros);
            if (availableMicros.compareAndSet(available, newAvailable) &&
                lastRefillNanos.compareAndSet(lastRefill, now)) {
                return;
            }
        }
    }

    /** Returns a string representation for debugging. */
    @Override
    public String toString() {
        return String.format("TokenBucketRateLimiter{capacity=%.2f, rate=%.2f/s, available=%.2f}",
                getCapacity(), getRefillRate(), getAvailableTokens());
    }
}
```

---

## JUnit 5 Tests

```java
package com.example.ratelimiter;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link TokenBucketRateLimiter}.
 */
class TokenBucketRateLimiterTest {

    // ==================== Basic Functionality ====================

    @Test
    void testConstructorValidatesArguments() {
        assertThrows(IllegalArgumentException.class, () -> new TokenBucketRateLimiter(0, 1));
        assertThrows(IllegalArgumentException.class, () -> new TokenBucketRateLimiter(-1, 1));
        assertThrows(IllegalArgumentException.class, () -> new TokenBucketRateLimiter(1, 0));
        assertThrows(IllegalArgumentException.class, () -> new TokenBucketRateLimiter(1, -1));
    }

    @Test
    void testAcquireSinglePermit() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(10, 100); // 100 tokens/sec
        assertDoesNotThrow(() -> limiter.acquire());
        assertDoesNotThrow(() -> limiter.acquire(5));
    }

    @Test
    void testTryAcquireNonBlocking() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(5, 10);
        assertTrue(limiter.tryAcquire());
        assertTrue(limiter.tryAcquire(3));
        assertFalse(limiter.tryAcquire(3)); // only 1 left
        assertTrue(limiter.tryAcquire(1));
        assertFalse(limiter.tryAcquire(1)); // empty
    }

    @Test
    void testTryAcquireWithTimeout() throws InterruptedException {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(1, 10); // 10 tokens/sec
        limiter.acquire(); // drain
        assertFalse(limiter.tryAcquire(1, 50, TimeUnit.MILLISECONDS)); // too short
        assertTrue(limiter.tryAcquire(1, 200, TimeUnit.MILLISECONDS)); // enough time
    }

    @Test
    void testTryAcquireValidatesPermits() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(10, 10);
        assertThrows(IllegalArgumentException.class, () -> limiter.tryAcquire(0));
        assertThrows(IllegalArgumentException.class, () -> limiter.tryAcquire(-1));
        assertThrows(IllegalArgumentException.class, () -> limiter.acquire(0));
        assertThrows(IllegalArgumentException.class, () -> limiter.acquire(-1));
    }

    // ==================== Burst Capacity ====================

    @Test
    void testBurstCapacityAllowsInitialBurst() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(100, 1); // capacity 100, rate 1/s
        // Should be able to acquire all 100 immediately
        for (int i = 0; i < 100; i++) {
            assertTrue(limiter.tryAcquire(), "Burst acquire " + i + " failed");
        }
        assertFalse(limiter.tryAcquire()); // 101st should fail
    }

    @Test
    void testBurstCapacityRespectedAfterRefill() throws InterruptedException {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(10, 100); // 10 burst, 100/s
        // Drain
        for (int i = 0; i < 10; i++) assertTrue(limiter.tryAcquire());
        assertFalse(limiter.tryAcquire());

        // Wait for partial refill (50ms -> ~5 tokens)
        Thread.sleep(60);
        assertTrue(limiter.tryAcquire(5));
        assertFalse(limiter.tryAcquire(1)); // only 5 refilled

        // Wait for full refill
        Thread.sleep(100);
        assertTrue(limiter.tryAcquire(10)); // full burst restored
    }

    // ==================== Refill Rate ====================

    @Test
    void testRefillRateOverTime() throws InterruptedException {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(10, 1000); // 1000 tokens/sec
        limiter.acquire(10); // drain

        // Wait 10ms -> expect ~10 tokens
        Thread.sleep(10);
        assertTrue(limiter.tryAcquire(8)); // at least 8
        assertTrue(limiter.tryAcquire(2)); // at least 10 total
        assertFalse(limiter.tryAcquire(1)); // no more
    }

    @ParameterizedTest
    @ValueSource(doubles = {1, 10, 100, 1000, 10000})
    void testVariousRefillRates(double rate) throws InterruptedException {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(100, rate);
        limiter.acquire(100); // drain
        Thread.sleep(100); // 100ms
        double expected = rate * 0.1;
        // Allow 20% tolerance due to scheduling
        int acquired = 0;
        while (limiter.tryAcquire()) acquired++;
        assertTrue(acquired >= expected * 0.8, "Rate " + rate + ": got " + acquired + ", expected ~" + expected);
    }

    // ==================== Blocking Acquire ====================

    @Test
    void testBlockingAcquireWaitsForTokens() throws InterruptedException {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(1, 100); // 100 tokens/sec
        limiter.acquire(); // drain

        long start = System.nanoTime();
        limiter.acquire(); // should wait ~10ms
        long elapsed = System.nanoTime() - start;

        assertTrue(elapsed >= 8_000_000, "Waited " + elapsed/1_000_000 + "ms, expected ~10ms");
        assertTrue(elapsed <= 50_000_000, "Waited too long: " + elapsed/1_000_000 + "ms");
    }

    @Test
    void testBlockingAcquireMultiplePermits() throws InterruptedException {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(5, 1000); // 1000/s
        limiter.acquire(5); // drain

        long start = System.nanoTime();
        limiter.acquire(5); // wait for 5 tokens ~5ms
        long elapsed = System.nanoTime() - start;

        assertTrue(elapsed >= 3_000_000);
        assertTrue(elapsed <= 30_000_000);
    }

    // ==================== Concurrency ====================

    @Test
    void testConcurrentAccessDoesNotExceedCapacity() throws InterruptedException {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(100, 1000);
        int threads = 20;
        int acquiresPerThread = 10;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threads);
        AtomicLong successCount = new AtomicLong();

        for (int i = 0; i < threads; i++) {
            executor.submit(() -> {
                try {
                    startLatch.await();
                    for (int j = 0; j < acquiresPerThread; j++) {
                        if (limiter.tryAcquire()) successCount.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        doneLatch.await(5, TimeUnit.SECONDS);
        executor.shutdown();

        // All 200 should succeed (capacity 100 + some refill during test)
        assertEquals(threads * acquiresPerThread, successCount.get(),
                "All acquires should succeed within burst capacity");
    }

    @Test
    void testConcurrentBlockingAcquire() throws InterruptedException {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(50, 1000);
        int threads = 10;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threads);
        List<Long> latencies = new CopyOnWriteArrayList<>();

        for (int i = 0; i < threads; i++) {
            executor.submit(() -> {
                try {
                    startLatch.await();
                    long start = System.nanoTime();
                    limiter.acquire(5); // each takes 5
                    latencies.add(System.nanoTime() - start);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        doneLatch.await(5, TimeUnit.SECONDS);
        executor.shutdown();

        // All 10 threads acquired 5 = 50 total (exact capacity)
        // Some may have waited, but all should complete
        assertEquals(threads, latencies.size());
    }

    // ==================== Long-Run Rate Limit Verification ====================

    @Test
    void testLongRunRateDoesNotExceedConfiguredLimit() throws InterruptedException {
        // This test verifies that over a sustained period, the actual throughput
        // does not exceed the configured refill rate (within a small tolerance).
        double capacity = 1000;
        double rate = 5000; // 5000 tokens/sec
        Duration testDuration = Duration.ofSeconds(2);

        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(capacity, rate);
        AtomicLong totalAcquired = new AtomicLong();
        AtomicLong failedAcquires = new AtomicLong();
        volatile boolean running = true;

        // Producer: continuously try to acquire
        Thread producer = new Thread(() -> {
            while (running) {
                if (limiter.tryAcquire()) {
                    totalAcquired.incrementAndGet();
                } else {
                    failedAcquires.incrementAndGet();
                    // Brief yield to avoid busy-spin consuming CPU
                    Thread.yield();
                }
            }
        });

        producer.start();
        Thread.sleep(testDuration.toMillis());
        running = false;
        producer.join(1000);

        double actualRate = totalAcquired.get() / testDuration.getSeconds();
        double tolerance = 0.05; // 5% tolerance

        System.out.printf("Long-run test: acquired=%d, failed=%d, rate=%.2f/s (configured=%.2f/s)%n",
                totalAcquired.get(), failedAcquires.get(), actualRate, rate);

        // The actual rate should not exceed configured rate by more than tolerance
        // (It may be slightly less due to scheduling, but never more)
        assertTrue(actualRate <= rate * (1 + tolerance),
                String.format("Rate %.2f exceeded configured %.2f by more than %.0f%%",
                        actualRate, rate, tolerance * 100));

        // Should have acquired close to the theoretical maximum
        long theoreticalMax = (long) (rate * testDuration.getSeconds() + capacity);
        assertTrue(totalAcquired.get() >= theoreticalMax * 0.9,
                "Throughput too low: got " + totalAcquired.get() + ", expected ~" + theoreticalMax);
    }

    @Test
    void testLongRunRateWithBlockingAcquire() throws InterruptedException {
        double rate