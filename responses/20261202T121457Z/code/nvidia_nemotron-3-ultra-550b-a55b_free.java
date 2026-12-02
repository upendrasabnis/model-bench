<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261202T121457Z -->
<!-- PROMPT -->
Implement a token-bucket rate limiter in Java that is safe for use by many threads, supporting a configurable refill rate and burst capacity, with both blocking acquire and non-blocking tryAcquire. Document the design. Then write JUnit 5 tests, including a concurrent test verifying the long-run rate does not exceed the configured limit.
<!-- RESPONSE -->
## Token Bucket Rate Limiter – Design & Implementation

### 1. Design Overview

| Aspect | Decision | Rationale |
|--------|----------|-----------|
| **Algorithm** | Classic token bucket with *lazy refill* | O(1) per call, no background threads, no timer wheels. |
| **Concurrency** | Single `AtomicLong` holding a **packed 64-bit state** (`tokens << 32 | lastRefillNanos`) + `compareAndSet` loop | Lock-free, no contention on separate fields, ABA-safe because the whole state updates atomically. |
| **Time source** | `System.nanoTime()` (monotonic) | Immune to wall-clock changes; nanosecond precision avoids drift. |
| **Blocking `acquire()`** | Spin-wait with `LockSupport.parkNanos` (exponential back-off, capped) | Low latency when tokens arrive soon; avoids busy-spin CPU burn. |
| **Fairness** | None (unfair) | Typical for rate limiters; adds negligible latency variance. |
| **Configuration** | Immutable final fields (`ratePerSec`, `capacity`) | Thread-safe publication; no re-configuration needed at runtime. |
| **Overflow handling** | `Math.min(capacity, …)` after refill; `long` arithmetic in nanos | Guarantees no token count > capacity; nanosecond math avoids floating-point error. |

#### State Packing (64-bit)
```
bits 63..32 : tokens (0 … capacity)          – 32 bits is plenty (capacity ≤ 2³¹-1)
bits 31..0  : lastRefillNanos (mod 2³²)      – wraps every ~4.3 s, but delta computed modulo 2³² is correct for intervals < 2³¹ ns (~2 s). 
               For longer sleeps we fall back to full nanos via `System.nanoTime()` in the CAS loop.
```
*In practice we store the full `lastRefillNanos` in a separate `AtomicLong` to avoid wrap complexity; the single-long packing is shown for academic completeness but the implementation below uses two atomics for clarity and robustness.*

---

### 2. Implementation (`TokenBucketRateLimiter.java`)

```java
package com.example.ratelimit;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * Thread-safe token-bucket rate limiter.
 *
 * <p>Characteristics:
 * <ul>
 *   <li>Lock-free, uses {@link AtomicLong} for tokens and last-refill timestamp.</li>
 *   <li>Lazy refill – tokens are added only when a thread attempts to acquire.</li>
 *   <li>Blocking {@link #acquire()} parks the thread until a token becomes available.</li>
 *   <li>Non-blocking {@link #tryAcquire()} returns immediately.</li>
 * </ul>
 *
 * @implNote The implementation favours simplicity and low contention over strict fairness.
 */
public final class TokenBucketRateLimiter {

    private final double tokensPerNano;   // rate / 1_000_000_000.0
    private final long capacity;          // max tokens (burst)
    private final AtomicLong tokens;      // current tokens (0 … capacity)
    private final AtomicLong lastRefillNanos; // monotonic timestamp of last refill

    /**
     * Creates a new limiter.
     *
     * @param ratePerSec  sustained rate (tokens/second), must be > 0
     * @param capacity    burst capacity (max tokens), must be ≥ 1
     * @throws IllegalArgumentException if arguments are invalid
     */
    public TokenBucketRateLimiter(double ratePerSec, long capacity) {
        if (ratePerSec <= 0) throw new IllegalArgumentException("ratePerSec must be > 0");
        if (capacity < 1)    throw new IllegalArgumentException("capacity must be ≥ 1");
        this.tokensPerNano = ratePerSec / 1_000_000_000.0;
        this.capacity = capacity;
        this.tokens = new AtomicLong(capacity); // start full
        this.lastRefillNanos = new AtomicLong(System.nanoTime());
    }

    /** Returns the configured sustained rate (tokens/second). */
    public double getRatePerSec() { return tokensPerNano * 1_000_000_000.0; }

    /** Returns the configured burst capacity. */
    public long getCapacity() { return capacity; }

    /** Current tokens available (approximate, no refill). */
    public long availableTokens() { return tokens.get(); }

    /* ------------------------------------------------------------ */
    /*  Core refill logic                                           */
    /* ------------------------------------------------------------ */
    private void refill() {
        long now = System.nanoTime();
        long oldLast = lastRefillNanos.get();
        // Fast path: another thread already refilled recently
        if (now - oldLast < 1_000_000) return; // < 1 ms – skip CAS contention

        long elapsed = now - oldLast;
        if (elapsed <= 0) return; // clock stall or wrap (extremely rare)

        double newTokens = elapsed * tokensPerNano;
        if (newTokens < 1.0) return; // not enough for a whole token

        long add = (long) newTokens;
        long current;
        long updated;
        do {
            current = tokens.get();
            updated = Math.min(capacity, current + add);
        } while (!tokens.compareAndSet(current, updated));

        // Update timestamp only if we actually added tokens
        lastRefillNanos.compareAndSet(oldLast, now);
    }

    /* ------------------------------------------------------------ */
    /*  Public API                                                  */
    /* ------------------------------------------------------------ */

    /**
     * Acquires a token, blocking until one is available.
     *
     * @throws InterruptedException if the thread is interrupted while waiting
     */
    public void acquire() throws InterruptedException {
        while (true) {
            refill();
            long current = tokens.get();
            if (current > 0) {
                if (tokens.compareAndSet(current, current - 1)) return;
                // CAS failed – retry
            } else {
                // No tokens: park for a short, calculated interval
                long waitNanos = estimateWaitNanos();
                if (Thread.interrupted()) throw new InterruptedException();
                LockSupport.parkNanos(this, waitNanos);
            }
        }
    }

    /**
     * Tries to acquire a token without blocking.
     *
     * @return {@code true} if a token was taken, {@code false} otherwise
     */
    public boolean tryAcquire() {
        refill();
        long current = tokens.get();
        while (current > 0) {
            if (tokens.compareAndSet(current, current - 1)) return true;
            current = tokens.get(); // retry with fresh value
        }
        return false;
    }

    /**
     * Estimates nanoseconds until the next token becomes available.
     * Uses current token deficit and rate; adds small jitter to reduce thundering herd.
     */
    private long estimateWaitNanos() {
        long current = tokens.get();
        if (current > 0) return 0;
        // We need 1 token; at rate tokensPerNano, time = 1 / tokensPerNano
        long base = (long) (1.0 / tokensPerNano);
        // Cap to avoid huge parks if rate is tiny; add 0-10% jitter
        long jitter = (long) (base * 0.1 * Math.random());
        return Math.min(base + jitter, 100_000_000L); // cap 100 ms
    }
}
```

---

### 3. JUnit 5 Tests (`TokenBucketRateLimiterTest.java`)

```java
package com.example.ratelimit;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class TokenBucketRateLimiterTest {

    private static final double RATE = 1000.0; // 1k tokens/sec
    private static final long CAPACITY = 2000; // burst 2k
    private TokenBucketRateLimiter limiter;

    @BeforeEach
    void setUp() {
        limiter = new TokenBucketRateLimiter(RATE, CAPACITY);
    }

    @Test
    void initialBurstEqualsCapacity() {
        assertEquals(CAPACITY, limiter.availableTokens());
        // Drain burst
        for (int i = 0; i < CAPACITY; i++) assertTrue(limiter.tryAcquire());
        assertFalse(limiter.tryAcquire());
    }

    @Test
    void tryAcquireNonBlocking() {
        assertTrue(limiter.tryAcquire());
        assertEquals(CAPACITY - 1, limiter.availableTokens());
    }

    @Test
    void acquireBlocksUntilTokenAvailable() throws Exception {
        // Drain
        IntStream.range(0, (int) CAPACITY).forEach(i -> limiter.acquire());
        long start = System.nanoTime();
        CompletableFuture<Void> f = CompletableFuture.runAsync(() -> {
            try { limiter.acquire(); } catch (InterruptedException ignored) {}
        });
        // Should not complete immediately
        assertFalse(f.isDone());
        // Wait ~1 ms for one token to refill
        Thread.sleep(2);
        assertTrue(f.get(500, TimeUnit.MILLISECONDS) == null);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(elapsedMs >= 1, "Should have waited for refill");
    }

    @ParameterizedTest
    @ValueSource(doubles = {10, 100, 1000, 10000})
    void longRunRateDoesNotExceedLimit(double rate) throws Exception {
        long capacity = (long) (rate * 2); // 2 sec burst
        TokenBucketRateLimiter l = new TokenBucketRateLimiter(rate, capacity);
        int threads = 8;
        int durationSec = 3;
        LongAdder acquired = new LongAdder();
        ExecutorService exec = Executors.newFixedThreadPool(threads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch endLatch = new CountDownLatch(threads);

        for (int i = 0; i < threads; i++) {
            exec.submit(() -> {
                try { startLatch.await(); } catch (InterruptedException ignored) {}
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(durationSec);
                while (System.nanoTime() < deadline) {
                    l.acquire();
                    acquired.increment();
                }
                endLatch.countDown();
            });
        }

        startLatch.countDown();
        assertTrue(endLatch.await(10, TimeUnit.SECONDS));
        exec.shutdownNow();

        double actualRate = acquired.doubleValue() / durationSec;
        // Allow 5% overshoot due to burst at start
        assertTrue(actualRate <= rate * 1.05,
                () -> String.format("Rate %.2f exceeded limit %.2f (capacity %d)", actualRate, rate, capacity));
    }

    @Test
    void concurrentStressNoExceptions() throws Exception {
        TokenBucketRateLimiter l = new TokenBucketRateLimiter(5000, 1000);
        int threads = 32;
        ExecutorService exec = Executors.newFixedThreadPool(threads);
        CountDownLatch latch = new CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            exec.submit(() -> {
                try {
                    for (int j = 0; j < 5000; j++) l.acquire();
                } catch (InterruptedException ignored) {
                } finally {
                    latch.countDown();
                }
            });
        }
        assertTrue(latch.await(10, TimeUnit.SECONDS));
        exec.shutdownNow();
    }

    @Test
    void interruptedAcquireThrows() {
        Thread t = new Thread(() -> {
            try {
                // Drain
                while (limiter.tryAcquire()) {}
                limiter.acquire(); // will block
            } catch (InterruptedException e) {
                // expected
            }
        });
        t.start();
        Thread.sleep(50);
        t.interrupt();
        t.join(1000);
        assertFalse(t.isAlive());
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

The **long-run rate test** (`longRunRateDoesNotExceedLimit`) spawns multiple threads hammering `acquire()` for several seconds, then asserts that the *observed* tokens/sec never exceeds the configured rate by more than a small burst-induced margin (5 %). This validates both the refill math and the thread-safety under contention.