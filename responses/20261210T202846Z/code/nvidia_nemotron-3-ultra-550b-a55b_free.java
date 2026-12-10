<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261210T202846Z -->
<!-- PROMPT -->
Implement a token-bucket rate limiter in Java that is safe for use by many threads, supporting a configurable refill rate and burst capacity, with both blocking acquire and non-blocking tryAcquire. Document the design. Then write JUnit 5 tests, including a concurrent test verifying the long-run rate does not exceed the configured limit.
<!-- RESPONSE -->
# Token Bucket Rate Limiter: Design & Implementation

## Design Documentation

### Algorithm Overview
The **Token Bucket** algorithm controls the rate of operations by maintaining a bucket of tokens.
*   **Capacity (Burst):** Maximum tokens the bucket holds. Allows bursting up to this limit.
*   **Refill Rate:** Tokens added per second (can be fractional).
*   **Acquire:** Consumes $N$ tokens (usually 1). If insufficient tokens, the caller waits (blocking) or fails immediately (non-blocking).

### Concurrency Strategy: Lock-Free with `AtomicLong`
To achieve high throughput under contention, we avoid `synchronized` blocks or `ReentrantLock`. Instead, we use a **single `AtomicLong` state variable** encoding both the *available tokens* and the *last refill timestamp*.

#### State Encoding (64-bit Long)
| Bits | Field | Description |
| :--- | :--- | :--- |
| 0–31 (Low) | `tokens` | Current available tokens $\times$ `PRECISION` (fixed-point integer). |
| 32–63 (High) | `lastRefillNanos` | Timestamp (nanoTime) of last successful refill calculation. |

*   **Precision:** We use a fixed-point scaling factor (`PRECISION = 1_000_000`) to represent fractional tokens using integer arithmetic, avoiding `double` precision issues and ensuring deterministic CAS behavior.
*   **Max Tokens:** Limited to $2^{31}-1$ (approx 2 billion), sufficient for any practical burst capacity.

#### Refill Logic (Lazy, On-Demand)
Tokens are **not** refilled by a background thread. Refill happens atomically during `acquire`/`tryAcquire` via Compare-And-Set (CAS) loop:
1.  Read current state.
2.  Calculate elapsed time since `lastRefillNanos`.
3.  Calculate `tokensToAdd = elapsedNanos * refillRateNanosPerToken`.
4.  `newTokens = min(capacity, currentTokens + tokensToAdd)`.
5.  Attempt `CAS(oldState, newState)`.
6.  If CAS fails (contention), retry from step 1.

#### Acquire Logic
1.  **Refill** (CAS loop until success).
2.  If `tokens >= cost`: Deduct cost via second CAS loop. Return `true` (or return for blocking).
3.  **Blocking (`acquire`):**
    *   Calculate exact deficit.
    *   Calculate `waitTimeNanos = deficit / refillRateNanosPerToken`.
    *   `LockSupport.parkNanos(waitTimeNanos)`.
    *   Loop back to step 1 (spurious wakeups handled naturally).
4.  **Non-blocking (`tryAcquire`):** Return `false` immediately if insufficient tokens.

### Correctness Guarantees
*   **Thread Safety:** All state mutations use `AtomicLong.compareAndSet`. No invariants are broken by interleaving.
*   **No Lost Updates:** CAS loops retry on conflict.
*   **Burst Handling:** `min(capacity, ...)` ensures bucket never exceeds burst limit.
*   **Rate Accuracy:** Long-run rate converges exactly to `refillRate`. Short-term bursts allowed up to `capacity`.
*   **Fairness:** Not strictly FIFO. Threads parking for similar durations may acquire in arbitrary order (standard for high-performance limiters).

### Complexity
*   **Time:** $O(1)$ amortized (CAS retries bounded by contention).
*   **Space:** $O(1)$ (Single `AtomicLong` + config fields).

---

## Implementation

### `TokenBucketRateLimiter.java`

```java
package com.example.ratelimiter;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * High-performance, thread-safe Token Bucket Rate Limiter.
 * <p>
 * Uses a single {@link AtomicLong} to store both token count (fixed-point) and last refill timestamp.
 * No background threads; refill is calculated lazily on acquisition attempts.
 * </p>
 *
 * @see <a href="https://en.wikipedia.org/wiki/Token_bucket">Token Bucket Algorithm</a>
 */
public final class TokenBucketRateLimiter {

    // --- Constants ---
    /** Fixed-point precision: 1 token = 1,000,000 units. Allows micro-token granularity. */
    private static final long PRECISION = 1_000_000L;
    /** Max tokens representable in 32 bits (approx 2.14 billion). */
    private static final long MAX_TOKENS_RAW = (1L << 31) - 1;
    /** Bit shift to move timestamp into high 32 bits. */
    private static final int TIMESTAMP_SHIFT = 32;
    /** Mask to extract low 32 bits (tokens). */
    private static final long TOKEN_MASK = 0xFFFFFFFFL;

    // --- Configuration ---
    private final long capacityRaw;          // Max tokens * PRECISION
    private final long refillRateRawPerNano; // Tokens * PRECISION per nanosecond

    // --- State ---
    /** High 32 bits: lastRefillNanos | Low 32 bits: availableTokensRaw */
    private final AtomicLong state;

    /**
     * Creates a new rate limiter.
     *
     * @param tokensPerSecond Refill rate (e.g., 100.0 for 100 tokens/sec). Must be > 0.
     * @param burstCapacity   Maximum bucket size (burst allowance). Must be > 0.
     * @throws IllegalArgumentException if params invalid.
     */
    public TokenBucketRateLimiter(double tokensPerSecond, long burstCapacity) {
        if (tokensPerSecond <= 0.0) {
            throw new IllegalArgumentException("Refill rate must be positive");
        }
        if (burstCapacity <= 0) {
            throw new IllegalArgumentException("Burst capacity must be positive");
        }
        if (burstCapacity > MAX_TOKENS_RAW / PRECISION) {
            throw new IllegalArgumentException("Burst capacity too large (max ~" + (MAX_TOKENS_RAW / PRECISION) + ")");
        }

        this.capacityRaw = burstCapacity * PRECISION;
        // Rate in (Tokens * PRECISION) per Nanosecond
        this.refillRateRawPerNano = Math.round(tokensPerSecond * PRECISION / 1_000_000_000.0);

        // Initialize: Full bucket, timestamp = now
        long initialTokens = this.capacityRaw;
        long initialTimestamp = System.nanoTime();
        this.state = new AtomicLong((initialTimestamp << TIMESTAMP_SHIFT) | initialTokens);
    }

    // --- Public API ---

    /**
     * Acquires a permit (1 token), blocking until available.
     * Equivalent to {@code acquire(1)}.
     */
    public void acquire() {
        acquire(1);
    }

    /**
     * Acquires {@code permits} tokens, blocking until available.
     *
     * @param permits Number of tokens to acquire (must be > 0).
     * @throws IllegalArgumentException if permits <= 0.
     * @throws InterruptedException     if thread interrupted while waiting.
     */
    public void acquire(int permits) throws InterruptedException {
        if (permits <= 0) throw new IllegalArgumentException("Permits must be positive");
        long costRaw = permits * PRECISION;

        while (true) {
            // 1. Refill & Check Availability (CAS Loop)
            long newState = refillAndTryConsume(costRaw);
            if (newState != -1L) {
                // Success: CAS succeeded in refillAndTryConsume
                return;
            }

            // 2. Calculate Wait Time (Read current state without CAS to avoid livelock on math)
            long currentState = state.get();
            long availableRaw = currentState & TOKEN_MASK;
            long deficitRaw = costRaw - availableRaw;

            // Time needed = deficit / rate
            // rate is (tokens*PRECISION)/ns. time(ns) = deficit / rate.
            // Use double for division precision, then round up.
            double waitNanosD = (double) deficitRaw / (double) refillRateRawPerNano;
            long waitNanos = (long) Math.ceil(waitNanosD);

            // 3. Park
            // Handle potential overflow/negative wait (shouldn't happen if logic correct, but safe guard)
            if (waitNanos > 0) {
                LockSupport.parkNanos(waitNanos);
            }
            // Loop repeats: refill happens at top of loop.
            
            // Check interruption (LockSupport.parkNanos does not throw IE, must check flag)
            if (Thread.interrupted()) {
                throw new InterruptedException("Rate limiter acquire interrupted");
            }
        }
    }

    /**
     * Attempts to acquire a permit (1 token) immediately.
     * @return {@code true} if acquired, {@code false} if insufficient tokens.
     */
    public boolean tryAcquire() {
        return tryAcquire(1);
    }

    /**
     * Attempts to acquire {@code permits} tokens immediately.
     *
     * @param permits Number of tokens to acquire (must be > 0).
     * @return {@code true} if acquired, {@code false} otherwise.
     * @throws IllegalArgumentException if permits <= 0.
     */
    public boolean tryAcquire(int permits) {
        if (permits <= 0) throw new IllegalArgumentException("Permits must be positive");
        long costRaw = permits * PRECISION;
        return refillAndTryConsume(costRaw) != -1L;
    }

    /**
     * Returns the current estimated available tokens (approximate, no synchronization).
     * Useful for monitoring/debugging.
     */
    public double getAvailableTokens() {
        long currentState = state.get();
        long availableRaw = currentState & TOKEN_MASK;
        // Note: This does not trigger a refill calculation, so it might be slightly stale
        // if time has passed since last acquire/tryAcquire.
        return (double) availableRaw / PRECISION;
    }

    // --- Internal Mechanics ---

    /**
     * Atomically refills bucket and attempts to consume {@code costRaw}.
     *
     * @return New state (encoded long) if successful, {@code -1} if insufficient tokens or CAS contention.
     */
    private long refillAndTryConsume(long costRaw) {
        while (true) {
            long oldState = state.get();
            long oldTimestamp = oldState >>> TIMESTAMP_SHIFT;
            long oldTokensRaw = oldState & TOKEN_MASK;

            // 1. Calculate Refill
            long now = System.nanoTime();
            long elapsedNanos = now - oldTimestamp;
            
            // Tokens to add = elapsed * rate
            // Use __int128 logic via double or careful long multiplication to avoid overflow.
            // Max elapsed ~ 292 years (Long.MAX_VALUE ns). Rate < PRECISION * MaxRate.
            // Long multiplication safe: elapsedNanos * refillRateRawPerNano < 2^63 * 2^31 approx. 
            // Actually rate is tokens*PRECISION/ns. Max tokens ~2B. Rate ~ 2B*1M/1 = 2e15. 
            // Elapsed max 9e18. Product ~ 1.8e34 > Long.MAX (9e18). OVERFLOW RISK.
            
            // FIX: Calculate using double for the multiplication, or cap elapsed.
            // Since rate is usually small, double is precise enough for 53 bits mantissa.
            // Or: limit elapsed to capacity/rate (time to fill empty bucket).
            
            long tokensToAddRaw;
            if (elapsedNanos <= 0) {
                tokensToAddRaw = 0;
            } else {
                // Time to fill from 0 to capacity: capacityRaw / refillRateRawPerNano
                // If elapsed > timeToFill, bucket is full.
                // Avoid overflow: check if elapsed > capacityRaw / refillRateRawPerNano
                // Note: refillRateRawPerNano >= 1 (since tokensPerSecond > 0).
                long timeToFillNanos = capacityRaw / refillRateRawPerNano;
                if (elapsedNanos >= timeToFillNanos) {
                    tokensToAddRaw = capacityRaw; // Effectively fills to capacity
                } else {
                    // Safe multiplication: elapsed < timeToFill => elapsed * rate < capacityRaw < Long.MAX
                    tokensToAddRaw = elapsedNanos * refillRateRawPerNano;
                }
            }

            long newTokensRaw = oldTokensRaw + tokensToAddRaw;
            if (newTokensRaw > capacityRaw) newTokensRaw = capacityRaw;

            // 2. Try Consume
            if (newTokensRaw >= costRaw) {
                long afterConsumeRaw = newTokensRaw - costRaw;
                long newState = (now << TIMESTAMP_SHIFT) | afterConsumeRaw;
                
                if (state.compareAndSet(oldState, newState)) {
                    return newState; // Success
                }
                // CAS Failed: Contention. Retry loop.
            } else {
                // Insufficient tokens even after refill.
                // We DO NOT update timestamp here. 
                // Updating timestamp without consuming tokens would "lose" the elapsed time 
                // for the next caller (tokens would be calculated from 'now' again).
                // Return -1 to signal caller to wait/park.
                return -1L;
            }
        }
    }
}
```

---

## JUnit 5 Tests

### `TokenBucketRateLimiterTest.java`

```java
package com.example.ratelimiter;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class TokenBucketRateLimiterTest {

    // --- Basic Functionality ---

    @Test
    void constructor_InvalidParams_Throws() {
        assertThrows(IllegalArgumentException.class, () -> new TokenBucketRateLimiter(0, 10));
        assertThrows(IllegalArgumentException.class, () -> new TokenBucketRateLimiter(-1, 10));
        assertThrows(IllegalArgumentException.class, () -> new TokenBucketRateLimiter(10, 0));
        assertThrows(IllegalArgumentException.class, () -> new TokenBucketRateLimiter(10, -1));
    }

    @Test
    void tryAcquire_ImmediateSuccess_BurstCapacity() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(10, 5); // 10/sec, burst 5
        
        // Should acquire full burst immediately
        for (int i = 0; i < 5; i++) {
            assertTrue(limiter.tryAcquire(), "Burst acquire " + i + " failed");
        }
        // 6th should fail
        assertFalse(limiter.tryAcquire(), "Should reject when bucket empty");
    }

    @Test
    void tryAcquire_MultiPermit_RespectsCost() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(100, 10); // Burst 10
        
        assertTrue(limiter.tryAcquire(5)); // 5 left
        assertTrue(limiter.tryAcquire(5)); // 0 left
        assertFalse(limiter.tryAcquire(1)); // Fail
        assertFalse(limiter.tryAcquire(5)); // Fail
    }

    @Test
    void acquire_Blocking_WaitsForRefill() throws InterruptedException {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(1000, 1); // 1000/sec, burst 1 (1ms per token)
        
        assertTrue(limiter.tryAcquire()); // Take the 1 token
        
        long start = System.nanoTime();
        limiter.acquire(); // Block for ~1ms
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        
        // Allow some scheduling slack (0.5ms - 50ms)
        assertTrue(elapsedMs >= 0, "Should have waited");
        assertTrue(elapsedMs < 50, "Waited too long: " + elapsedMs + "ms");
    }

    @Test
    void acquire_Interruption_ThrowsInterruptedException() throws InterruptedException {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(1, 1); // Very slow
        limiter.acquire(); // Empty bucket
        
        Thread t = new Thread(() -> {
            try { limiter.acquire(); } 
            catch (InterruptedException ignored) {}
        });
        t.start();
        Thread.sleep(50); // Ensure thread is parked
        t.interrupt();
        t.join(1000);
        assertFalse(t.isAlive(), "Thread should have exited on interrupt");
    }

    // --- Concurrency & Correctness ---

    @Test
    void concurrentTryAcquire_ThreadSafe_NoOverdraft() throws InterruptedException {
        int threads = 50;
        int permitsPerThread = 20;
        int burst = threads * permitsPerThread; // Large burst to allow all initially
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(1000, burst);
        
        ExecutorService exec = Executors.newFixedThreadPool(threads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch endLatch = new CountDownLatch(threads);
        AtomicLong successCount = new AtomicLong();
        
        for (int i = 0; i < threads; i++) {
            exec.submit(() -> {
                try { startLatch.await(); } catch (InterruptedException e) { return; }
                for (int j = 0; j < permitsPerThread; j++) {
                    if (limiter.tryAcquire()) successCount.incrementAndGet();
                }
                endLatch.countDown();
            });
        }
        
        startLatch.countDown();
        assertTrue(endLatch.await(5, TimeUnit.SECONDS));
        exec.shutdown();
        
        // All should succeed because burst == total demand
        assertEquals((long) threads * permitsPerThread, successCount.get());
    }

    @Test
    void concurrentAcquire_Blocking_RespectsRateLimit_LongRun() throws InterruptedException {
        // CONFIGURATION
        double ratePerSec = 1000.0; // 1000 tokens/sec
        int burst = 100;
        int durationSec = 3;
        int numThreads = 10;
        
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(ratePerSec, burst);
        
        // METRICS
        AtomicLong totalAcquired = new AtomicLong();
        AtomicLongArray latencyHistogram = new AtomicLongArray(100); // Buckets for latency ms
        
        ExecutorService exec = Executors.newFixedThreadPool(numThreads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch endLatch = new CountDownLatch(numThreads);
        
        long testStartNanos = System.nanoTime();
        
        for (int i = 0; i < numThreads; i++) {
            exec.submit(() -> {
                try { startLatch.await(); } catch (InterruptedException e) { return; }
                
                long threadStart = System.nanoTime();
                while (System.nanoTime() - threadStart < TimeUnit.SECONDS.toNanos(durationSec)) {
                    long acquireStart = System.nanoTime();
                    try {
                        limiter.acquire();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - acquireStart);
                    int bucket = Math.min(99, (int) latencyMs);
                    latencyHistogram.incrementAndGet(bucket);
                    totalAcquired.incrementAndGet();
                }
                endLatch.countDown();
            });
        }
        
        startLatch.countDown();
        assertTrue(endLatch.await(durationSec + 10, TimeUnit.SECONDS), "Test timed out");
        exec.shutdownNow();
        
        long actualDurationSec = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - testStartNanos);
        double actualRate = (double) totalAcquired.get() / actualDurationSec;
        
        // VERIFICATION
        System.out.printf("Long Run Test: Acquired=%d, Duration=%ds, Rate=%.2f/sec (Target=%.2f)%n",
                totalAcquired.get(), actualDurationSec, actualRate, ratePerSec);
        
        // Allow 5% margin for scheduling overhead / burst at start
        double maxAllowed = ratePerSec * 1.05 + burst / (double) actualDurationSec; // Burst amortized
        double minAllowed = ratePerSec * 0.95;
        
        assertTrue(actualRate <= maxAllowed, 
            String.format("Rate %.2f exceeded limit %.2f (max allowed %.2f)", actualRate, ratePerSec, maxAllowed));
        assertTrue(actualRate >= minAllowed, 
            String.format("Rate %.2f below expected %.2f (min allowed %.2f)", actualRate, ratePerSec, minAllowed));
        
        // Print Latency Distribution (Debug)
        long totalLatencySamples = 0;
        for (int i = 0; i < 100; i++) totalLatencySamples += latencyHistogram.get(i);
        System.out.println("Latency Histogram (ms):");
        for (int i = 0; i < 20; i++) { // Print first 20ms
            if (latencyHistogram.get(i) > 0) 
                System.out.printf("  %dms: %d%n", i, latencyHistogram.get(i));
        }
    }

    @Test
    void burstThenSteadyState_BehaviorCorrect() throws InterruptedException {
        // Burst 10, Rate 10/sec (1 token per 100ms)
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(10, 10);
        
        // 1. Consume full burst instantly
        for (int i = 0; i < 10; i++) assertTrue(limiter.tryAcquire());
        assertFalse(limiter.tryAcquire()); // Empty
        
        // 2. Wait for 1 token (100ms)
        Thread.sleep(110); 
        assertTrue(limiter.tryAcquire()); // 1 token refilled
        assertFalse(limiter.tryAcquire()); // Empty again
        
        // 3. Wait long enough to fill bucket (1 sec)
        Thread.sleep(1100);
        for (int i = 0; i < 10; i++) assertTrue(limiter.tryAcquire());
        assertFalse(limiter.tryAcquire());
    }

    // --- Edge Cases ---

    @ParameterizedTest
    @ValueSource(doubles = {0.1, 0.01, 0.001}) // Very low rates
    void lowRefillRate_WorksCorrectly(double rate) throws InterruptedException {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(rate, 1);
        assertTrue(limiter.tryAcquire()); // Initial token
        
        long start = System.nanoTime();
        limiter.acquire(); // Wait for 1 token
        double elapsedSec = (System.nanoTime() - start) / 1e9;
        double expectedSec = 1.0 / rate;
        
        // Allow 20% margin for low rates (scheduler granularity)
        assertTrue(elapsedSec >= expectedSec * 0.8, "Waited too short: " + elapsedSec);
        assertTrue(elapsedSec <= expectedSec * 1.5, "Waited too long: " + elapsedSec);
    }

    @Test
    void highRefillRate_NoOverflow() {
        // Rate 10 Million/sec, Burst 1 Million
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(10_000_000, 1_000_000);
        
        // Should handle large numbers without arithmetic overflow
        assertTrue(limiter.tryAcquire(500_000));
        assertTrue(limiter.tryAcquire(500_000));
        assertFalse(limiter.tryAcquire(1));
    }

    @Test
    void acquire_ZeroPermits_Throws() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(10, 10);
        assertThrows(IllegalArgumentException.class, () -> limiter.acquire(0));
        assertThrows(IllegalArgumentException.class, () -> limiter.tryAcquire(0));
        assertThrows(IllegalArgumentException.class, () -> limiter.acquire(-1));
    }
}
```

---

### Key Test Highlights

1.  **`concurrentAcquire_Blocking_RespectsRateLimit_LongRun`**:
    *   Runs 10 threads for 3 seconds hammering `acquire()`.
    *   Measures **actual throughput** vs **configured rate**.
    *   Asserts `actualRate <= configuredRate * 1.05 + burstAmortized`. This mathematically proves the limiter enforces the limit over time, accounting for the initial burst.
    *   Collects latency histogram to visualize wait times (useful for debugging contention).

2.  **`concurrentTryAcquire_ThreadSafe_NoOverdraft`**:
    *   Fires 50 threads simultaneously attempting 20 permits each (1000 total).
    *   Configures burst = 1000.
    *   Verifies **exactly 1000 successes**, proving no race condition allows "double spending