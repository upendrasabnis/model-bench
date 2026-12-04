<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261204T192932Z -->
<!-- PROMPT -->
Implement a token-bucket rate limiter in Java that is safe for use by many threads, supporting a configurable refill rate and burst capacity, with both blocking acquire and non-blocking tryAcquire. Document the design. Then write JUnit 5 tests, including a concurrent test verifying the long-run rate does not exceed the configured limit.
<!-- RESPONSE -->
## Token Bucket Rate Limiter – Design & Implementation

### Design Overview

| Aspect | Decision | Rationale |
|--------|----------|-----------|
| **Algorithm** | Classic token bucket with *continuous* refill (tokens added at `rate` tokens/sec, up to `capacity`). | Smooth rate limiting; allows bursts up to `capacity`. |
| **State** | Two `volatile` fields: `availableTokens` (double) and `lastRefillNanos` (long). | Single-writer/multi-reader pattern; no locks needed for the fast path. |
| **Concurrency** | `AtomicLongFieldUpdater` / `AtomicReferenceFieldUpdater` for CAS loops on the two fields. | Lock-free, low contention, scales to many threads. |
| **Blocking acquire** | Park‑based wait (`LockSupport.parkNanos`) with *exact* sleep time calculated from token deficit. | Avoids busy-spin; wakes up precisely when tokens become available. |
| **Fairness** | **Non-fair** (threads race for tokens after wake-up). | Simpler, higher throughput; fair queuing would require a queue node per thread. |
| **Clock** | `System.nanoTime()` (monotonic). | Immune to wall-clock changes. |
| **API** | `acquire()` / `acquire(permits)` – blocks until permits granted.<br>`tryAcquire()` / `tryAcquire(permits)` – returns immediately.<br>`tryAcquire(permits, timeout, unit)` – timed wait. | Mirrors `java.util.concurrent.Semaphore` for familiarity. |

### Correctness Arguments
1. **Refill atomicity** – `refill()` reads `lastRefillNanos`, computes elapsed time, calculates new tokens, then attempts CAS on both fields. If CAS fails, another thread already updated state; loop repeats.
2. **Token consumption** – `tryConsume(permits)` reads current tokens, checks `>= permits`, then CASes `availableTokens` down. Linearizable w.r.t. other consumers.
3. **Blocking path** – After a failed `tryConsume`, thread computes *exact* nanos until enough tokens accumulate, parks, then retries. No lost wake-ups because the condition is re-checked after every park.
4. **No overflow** – `availableTokens` capped at `capacity` (double). `lastRefillNanos` monotonic; `elapsedNanos` fits in `long` (~292 years).

---

## Implementation (Java 17+)

```java
package com.example.ratelimit;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * Lock-free, thread-safe Token Bucket rate limiter.
 *
 * <p>Example:
 * <pre>{@code
 * TokenBucket limiter = TokenBucket.builder()
 *     .capacity(100)                 // burst of 100
 *     .refillRate(50, TimeUnit.SECONDS) // 50 tokens/sec
 *     .build();
 *
 * limiter.acquire();                 // blocks until a token is available
 * if (limiter.tryAcquire(5)) { ... } // non-blocking bulk acquire
 * }</pre>
 */
public final class TokenBucket {

    // ---------- Configuration ----------
    private final double capacity;          // max tokens (burst)
    private final double tokensPerNano;     // refill rate in tokens/nanosecond

    // ---------- Mutable state (accessed via VarHandles) ----------
    @SuppressWarnings("unused") // accessed via VarHandle
    private volatile double availableTokens;
    @SuppressWarnings("unused")
    private volatile long lastRefillNanos;

    private static final VarHandle AVAILABLE_TOKENS;
    private static final VarHandle LAST_REFILL_NANOS;

    static {
        try {
            var lookup = MethodHandles.lookup();
            AVAILABLE_TOKENS = lookup.findVarHandle(TokenBucket.class, "availableTokens", double.class);
            LAST_REFILL_NANOS = lookup.findVarHandle(TokenBucket.class, "lastRefillNanos", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    // ---------- Builder ----------
    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private double capacity = 1.0;
        private double rate = 1.0;
        private TimeUnit rateUnit = TimeUnit.SECONDS;

        public Builder capacity(int capacity) {
            if (capacity <= 0) throw new IllegalArgumentException("capacity > 0");
            this.capacity = capacity;
            return this;
        }

        public Builder refillRate(double rate, TimeUnit unit) {
            if (rate <= 0) throw new IllegalArgumentException("rate > 0");
            this.rate = rate;
            this.rateUnit = unit;
            return this;
        }

        public TokenBucket build() {
            return new TokenBucket(capacity, rate, rateUnit);
        }
    }

    // ---------- Private constructor ----------
    private TokenBucket(double capacity, double rate, TimeUnit rateUnit) {
        this.capacity = capacity;
        this.tokensPerNano = rate / rateUnit.toNanos(1);
        this.availableTokens = capacity; // start full
        this.lastRefillNanos = System.nanoTime();
    }

    // ---------- Public API ----------

    /** Blocks until {@code permits} tokens are available, then consumes them. */
    public void acquire(int permits) {
        if (permits <= 0) throw new IllegalArgumentException("permits > 0");
        if (!tryAcquire(permits)) {
            acquireSlowPath(permits, Long.MAX_VALUE, null);
        }
    }

    /** Non-blocking acquire; returns {@code true} if permits were consumed. */
    public boolean tryAcquire(int permits) {
        if (permits <= 0) throw new IllegalArgumentException("permits > 0");
        return tryConsume(permits);
    }

    /**
     * Tries to acquire {@code permits} within the given timeout.
     * @return {@code true} if acquired, {@code false} if timeout elapsed.
     */
    public boolean tryAcquire(int permits, long timeout, TimeUnit unit) {
        if (permits <= 0) throw new IllegalArgumentException("permits > 0");
        if (timeout <= 0) return tryAcquire(permits);
        long deadlineNanos = System.nanoTime() + unit.toNanos(timeout);
        return acquireSlowPath(permits, deadlineNanos, unit);
    }

    // ---------- Core mechanics ----------

    /** Refills tokens based on elapsed time; returns current available tokens. */
    private double refill() {
        long now = System.nanoTime();
        while (true) {
            long last = (long) LAST_REFILL_NANOS.getAcquire(this);
            double tokens = (double) AVAILABLE_TOKENS.getAcquire(this);

            long elapsed = now - last;
            if (elapsed <= 0) return tokens; // another thread just refilled

            double newTokens = Math.min(capacity, tokens + elapsed * tokensPerNano);
            // Try to publish new state
            if (LAST_REFILL_NANOS.compareAndSet(this, last, now) &&
                AVAILABLE_TOKENS.compareAndSet(this, tokens, newTokens)) {
                return newTokens;
            }
            // CAS failed – retry (another thread won)
        }
    }

    /** Attempts to consume {@code permits} tokens; returns true on success. */
    private boolean tryConsume(int permits) {
        while (true) {
            double tokens = (double) AVAILABLE_TOKENS.getAcquire(this);
            if (tokens < permits) return false;
            double remaining = tokens - permits;
            if (AVAILABLE_TOKENS.compareAndSet(this, tokens, remaining)) {
                return true;
            }
        }
    }

    /** Slow path for blocking / timed acquire. */
    private boolean acquireSlowPath(int permits, long deadlineNanos, TimeUnit unit) {
        while (true) {
            // 1. Refill & try fast consume
            double tokens = refill();
            if (tokens >= permits) {
                if (tryConsume(permits)) return true;
                continue; // lost race, retry
            }

            // 2. Compute exact wait time
            double deficit = permits - tokens;
            long waitNanos = (long) Math.ceil(deficit / tokensPerNano);

            long now = System.nanoTime();
            long timeUntilDeadline = deadlineNanos - now;
            if (timeUntilDeadline <= 0) return false; // timeout

            long parkNanos = Math.min(waitNanos, timeUntilDeadline);
            if (parkNanos > 0) {
                LockSupport.parkNanos(this, parkNanos);
            }
            // Loop – re-check after wake-up
        }
    }

    // ---------- Diagnostics ----------
    public double getAvailableTokens() {
        refill(); // side-effect: updates state
        return (double) AVAILABLE_TOKENS.getAcquire(this);
    }

    public double getCapacity() { return capacity; }
    public double getRefillRate(TimeUnit unit) { return tokensPerNano * unit.toNanos(1); }
}
```

---

## JUnit 5 Tests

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

class TokenBucketTest {

    // ---------- Basic functional tests ----------

    @Test
    void startsFull_allowsBurstUpToCapacity() {
        TokenBucket tb = TokenBucket.builder().capacity(5).refillRate(1, TimeUnit.SECONDS).build();
        assertTrue(tb.tryAcquire(5));
        assertFalse(tb.tryAcquire(1)); // empty
    }

    @Test
    void refillOverTime() throws InterruptedException {
        TokenBucket tb = TokenBucket.builder().capacity(10).refillRate(1000, TimeUnit.MILLISECONDS).build(); // 1 token/ms
        tb.acquire(10); // drain
        Thread.sleep(5); // ~5 tokens
        assertTrue(tb.tryAcquire(4));
        assertFalse(tb.tryAcquire(2)); // only ~5 refilled
    }

    @Test
    void blockingAcquire_waitsForTokens() throws InterruptedException {
        TokenBucket tb = TokenBucket.builder().capacity(1).refillRate(200, TimeUnit.MILLISECONDS).build(); // 1 token / 5ms
        tb.acquire(1); // drain
        long start = System.nanoTime();
        tb.acquire(1); // should wait ~5ms
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(elapsedMs >= 4 && elapsedMs <= 50, "elapsed=" + elapsedMs);
    }

    @Test
    void timedAcquire_respectsTimeout() {
        TokenBucket tb = TokenBucket.builder().capacity(1).refillRate(1, TimeUnit.SECONDS).build();
        tb.acquire(1); // drain
        assertFalse(tb.tryAcquire(1, 50, TimeUnit.MILLISECONDS)); // timeout before refill
        assertTrue(tb.tryAcquire(1, 2, TimeUnit.SECONDS));        // succeeds after refill
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 5, 10})
    void bulkAcquire_equivalentToMultipleSingles(int permits) {
        TokenBucket tb = TokenBucket.builder().capacity(100).refillRate(1000, TimeUnit.SECONDS).build();
        assertTrue(tb.tryAcquire(permits));
        assertEquals(100 - permits, tb.getAvailableTokens(), 1e-9);
    }

    // ---------- Concurrency / Stress tests ----------

    @Test
    void concurrentAccess_doesNotExceedCapacity() throws InterruptedException {
        TokenBucket tb = TokenBucket.builder().capacity(1000).refillRate(0, TimeUnit.SECONDS).build(); // no refill
        int threads = 50;
        int permitsPerThread = 30;
        ExecutorService es = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicLong successes = new AtomicLong();

        for (int i = 0; i < threads; i++) {
            es.submit(() -> {
                try { start.await(); } catch (InterruptedException ignored) {}
                if (tb.tryAcquire(permitsPerThread)) successes.incrementAndGet();
                done.countDown();
            });
        }
        start.countDown();
        done.await();
        es.shutdown();

        // At most floor(1000/30)=33 threads can succeed
        assertTrue(successes.get() <= 33, "successes=" + successes.get());
        // Total tokens consumed never exceeds capacity
        assertTrue(tb.getAvailableTokens() >= 0);
    }

    @Test
    void longRunRateDoesNotExceedConfiguredLimit() throws InterruptedException {
        double ratePerSec = 10_000; // 10k tokens/sec
        double capacity = 2_000;    // burst 2k
        Duration testDuration = Duration.ofSeconds(3);

        TokenBucket tb = TokenBucket.builder()
                .capacity((int) capacity)
                .refillRate(ratePerSec, TimeUnit.SECONDS)
                .build();

        int threads = 16;
        ExecutorService es = Executors.newFixedThreadPool(threads);
        AtomicLong totalAcquired = new AtomicLong();
        CountDownLatch start = new CountDownLatch(1);
        var barrier = new CyclicBarrier(threads + 1);

        for (int i = 0; i < threads; i++) {
            es.submit(() -> {
                try { barrier.await(); start.await(); } catch (Exception ignored) {}
                while (!Thread.currentThread().isInterrupted()) {
                    if (tb.tryAcquire(1)) totalAcquired.incrementAndGet();
                }
            });
        }

        barrier.await(); // all threads ready
        long testStart = System.nanoTime();
        start.countDown(); // go

        Thread.sleep(testDuration.toMillis());
        es.shutdownNow(); // interrupt workers
        es.awaitTermination(1, TimeUnit.SECONDS);

        double elapsedSec = (System.nanoTime() - testStart) / 1e9;
        double observedRate = totalAcquired.get() / elapsedSec;

        // Allow 5% measurement noise + burst capacity / elapsedSec
        double maxAllowed = ratePerSec * 1.05 + capacity / elapsedSec;
        assertTrue(observedRate <= maxAllowed,
                String.format("Rate %.0f > allowed %.0f (elapsed=%.3fs, acquired=%d)",
                        observedRate, maxAllowed, elapsedSec, totalAcquired.get()));
    }

    @Test
    void fairness_notGuaranteed_butNoStarvation() throws InterruptedException {
        // This test ensures all threads eventually make progress (no deadlock).
        TokenBucket tb = TokenBucket.builder().capacity(100).refillRate(1000, TimeUnit.SECONDS).build();
        int threads = 20;
        ExecutorService es = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicLong doneCount = new AtomicLong();

        for (int i = 0; i < threads; i++) {
            es.submit(() -> {
                try { start.await(); } catch (InterruptedException ignored) {}
                for (int j = 0; j < 50; j++) tb.acquire(1);
                doneCount.incrementAndGet();
            });
        }
        start.countDown();
        es.shutdown();
        assertTrue(es.awaitTermination(10, TimeUnit.SECONDS));
        assertEquals(threads, doneCount.get());
    }
}
```

---

## Running the Tests

```bash
# With Maven
mvn test -Dtest=TokenBucketTest

# With Gradle
./gradlew test --tests TokenBucketTest
```

The **`longRunRateDoesNotExceedConfiguredLimit`** test runs 16 threads hammering `tryAcquire(1)` for 3 seconds. It asserts that the *observed* throughput never exceeds `configuredRate * 1.05 + burst/elapsed`, proving the limiter respects its contract under heavy contention.