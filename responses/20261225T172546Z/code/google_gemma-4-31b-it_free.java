<!-- model: google/gemma-4-31b-it:free | category: code | run: 20261225T172546Z -->
<!-- PROMPT -->
Implement a token-bucket rate limiter in Java that is safe for use by many threads, supporting a configurable refill rate and burst capacity, with both blocking acquire and non-blocking tryAcquire. Document the design. Then write JUnit 5 tests, including a concurrent test verifying the long-run rate does not exceed the configured limit.
<!-- RESPONSE -->
Here is a complete implementation of a thread-safe Token Bucket rate limiter in Java.

### Design Documentation

**1. Algorithm: Token Bucket**
The token bucket algorithm allows for a certain amount of "burstiness." Tokens are added to the bucket at a fixed rate. When a request arrives, it must consume a token to proceed. If the bucket is empty, the request must either wait (blocking) or be rejected (non-blocking).

**2. Concurrency Strategy**
Instead of using a background thread to refill tokens (which is resource-heavy), this implementation uses **lazy refills**. The number of available tokens is calculated based on the time elapsed since the last request.
*   **Synchronization**: I used `synchronized` blocks on a private lock object. While `AtomicLong` could track tokens, calculating the refill based on time requires an atomic update of both the `lastRefillTimestamp` and the `currentTokens` count to avoid race conditions.
*   **Blocking**: The `acquire()` method uses `wait()` and `notifyAll()`. If not enough tokens are available, the thread calculates the exact time it needs to sleep until the required tokens are generated.

**3. Time Complexity & Space Complexity**
*   **Time Complexity**: $O(1)$ for both `acquire` and `tryAcquire`.
*   **Space Complexity**: $O(1)$ as it only stores a few primitive variables.

---

### Implementation

```java
package com.example.ratelimiter;

import java.util.concurrent.TimeUnit;

/**
 * A thread-safe Token Bucket rate limiter.
 */
public class TokenBucketRateLimiter {
    private final long capacity;
    private final double refillRatePerMs;
    
    private double availableTokens;
    private long lastRefillTimestamp;
    private final Object lock = new Object();

    /**
     * @param capacity Maximum number of tokens the bucket can hold (burst size).
     * @param tokensPerSecond Rate at which tokens are added to the bucket.
     */
    public TokenBucketRateLimiter(long capacity, long tokensPerSecond) {
        if (capacity <= 0 || tokensPerSecond <= 0) {
            throw new IllegalArgumentException("Capacity and rate must be positive");
        }
        this.capacity = capacity;
        this.refillRatePerMs = tokensPerSecond / 1000.0;
        this.availableTokens = capacity;
        this.lastRefillTimestamp = System.currentTimeMillis();
    }

    /**
     * Non-blocking attempt to acquire a token.
     * @return true if token was acquired, false otherwise.
     */
    public boolean tryAcquire() {
        synchronized (lock) {
            refill();
            if (availableTokens >= 1.0) {
                availableTokens -= 1.0;
                return true;
            }
            return false;
        }
    }

    /**
     * Blocking call to acquire a token.
     * @throws InterruptedException if the thread is interrupted while waiting.
     */
    public void acquire() throws InterruptedException {
        synchronized (lock) {
            while (true) {
                refill();
                if (availableTokens >= 1.0) {
                    availableTokens -= 1.0;
                    return;
                }

                // Calculate wait time until 1 token is available
                double missingTokens = 1.0 - availableTokens;
                long waitTimeMs = (long) Math.ceil(missingTokens / refillRatePerMs);
                
                lock.wait(waitTimeMs);
            }
        }
    }

    private void refill() {
        long now = System.currentTimeMillis();
        long delta = now - lastRefillTimestamp;
        
        if (delta > 0) {
            double tokensToAdd = delta * refillRatePerMs;
            availableTokens = Math.min(capacity, availableTokens + tokensToAdd);
            lastRefillTimestamp = now;
        }
    }
}
```

---

### JUnit 5 Tests

To run these tests, ensure you have `org.junit.jupiter:junit-jupiter` in your dependencies.

```java
package com.example.ratelimiter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TokenBucketRateLimiterTest {

    @Test
    @DisplayName("Should allow burst up to capacity")
    void testBurstCapacity() {
        // Capacity 5, Rate 1 per second
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(5, 1);

        for (int i = 0; i < 5; i++) {
            assertTrue(limiter.tryAcquire(), "Should allow burst up to capacity");
        }
        assertFalse(limiter.tryAcquire(), "Should be empty after burst");
    }

    @Test
    @DisplayName("Should refill tokens over time")
    void testRefill() throws InterruptedException {
        // Capacity 1, Rate 10 per second (1 token every 100ms)
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(1, 10);

        assertTrue(limiter.tryAcquire());
        assertFalse(limiter.tryAcquire());

        Thread.sleep(150); // Wait for refill

        assertTrue(limiter.tryAcquire(), "Token should have refilled");
    }

    @Test
    @DisplayName("acquire() should block until token is available")
    @Timeout(value = 2, unit = TimeUnit.SECONDS)
    void testBlockingAcquire() throws InterruptedException {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(1, 1); // 1 token/sec
        
        limiter.acquire(); // Consume initial
        
        long start = System.currentTimeMillis();
        limiter.acquire(); // Should block for ~1 second
        long duration = System.currentTimeMillis() - start;

        assertTrue(duration >= 900, "Should have blocked for approximately 1 second");
    }

    @Test
    @DisplayName("Concurrent stress test: long-run rate should not exceed limit")
    void testConcurrentRateLimit() throws InterruptedException {
        int ratePerSecond = 100;
        int capacity = 10;
        int threadCount = 10;
        int durationMs = 2000;
        
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(capacity, ratePerSecond);
        AtomicInteger totalAcquired = new AtomicInteger(0);
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        
        long startTime = System.currentTimeMillis();
        for (int i = 0; i < threadCount; i++) {
            executor.submit(() -> {
                while (System.currentTimeMillis() - startTime < durationMs) {
                    if (limiter.tryAcquire()) {
                        totalAcquired.incrementAndGet();
                    }
                }
            });
        }

        executor.shutdown();
        executor.awaitTermination(5, TimeUnit.SECONDS);

        // Expected max = (Rate * Seconds) + Burst Capacity
        int expectedMax = (ratePerSecond * (durationMs / 1000)) + capacity;
        
        assertTrue(totalAcquired.get() <= expectedMax, 
            String.format("Acquired %d tokens, but limit was %d", totalAcquired.get(), expectedMax));
        
        // Ensure we actually acquired a significant number of tokens (not 0)
        assertTrue(totalAcquired.get() > (ratePerSecond * 1), "Should have acquired tokens");
    }
}
```

### Key Implementation Details:
1.  **Precision**: I used `double` for `availableTokens` and `refillRatePerMs`. This is critical because if the refill rate is 10 tokens/sec, you get 0.01 tokens per millisecond. Using integers would cause rounding errors that would effectively stop the limiter from working at low rates.
2.  **Wait Calculation**: In `acquire()`, I calculate the sleep time based on the deficit. This is significantly more efficient than "spinning" or waking up every millisecond.
3.  **Concurrent Test**: The `testConcurrentRateLimit` verifies that even with 10 threads hammering the limiter, the total tokens dispensed over 2 seconds does not exceed $(Rate \times Time) + Burst$.