<!-- model: google/gemma-4-26b-a4b-it:free | category: code | run: 20270101T183711Z -->
<!-- PROMPT -->
Write a thread-safe, generic bounded blocking queue in Java (without using java.util.concurrent.BlockingQueue) supporting blocking put/take, timed offer/poll, and a clean shutdown. Document the concurrency strategy. Then write comprehensive JUnit 5 tests, including a multi-producer/multi-consumer stress test that verifies no lost or duplicated elements.
<!-- RESPONSE -->
This implementation uses a **Monitor Pattern** with a single `ReentrantLock` and two `Condition` variables to manage thread synchronization.

### 1. Implementation: `BoundedBlockingQueue.java`

```java
import java.util.LinkedList;
import java.util.Queue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A thread-safe, generic bounded blocking queue.
 * 
 * Concurrency Strategy:
 * 1. Monitor Pattern: Uses a single ReentrantLock to protect the internal state (the queue and shutdown flag).
 * 2. Condition Variables: Uses two separate conditions:
 *    - 'notFull': Producers wait on this when the queue is at capacity.
 *    - 'notEmpty': Consumers wait on this when the queue is empty.
 * 3. Fairness: The lock is initialized with 'fair = true' to prevent thread starvation 
 *    under high contention, ensuring FIFO ordering for waiting threads.
 * 4. Shutdown Mechanism: A volatile-like boolean flag 'isShutdown' is checked under the lock.
 *    Once shutdown is initiated, all waiting threads are interrupted and subsequent operations fail.
 *
 * @param <T> the type of elements held in this queue
 */
public class BoundedBlockingQueue<T> {

    private final Queue<T> queue;
    private final int capacity;
    private final ReentrantLock lock;
    private final Condition notFull;
    private final Condition notEmpty;
    private boolean isShutdown = false;

    public BoundedBlockingQueue(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("Capacity must be > 0");
        this.capacity = capacity;
        this.queue = new LinkedList<>();
        // Fair lock to prevent starvation in high-contention scenarios
        this.lock = new ReentrantLock(true);
        this.notFull = lock.newCondition();
        this.notEmpty = lock.newCondition();
    }

    /**
     * Inserts element, waiting if necessary for space to become available.
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if queue is shut down
     */
    public void put(T element) throws InterruptedException {
        lock.lockInterruptibly();
        try {
            ensureNotShutdown();
            while (queue.size() == capacity) {
                notFull.await();
                ensureNotShutdown(); // Re-check after waking up
            }
            queue.add(element);
            notEmpty.signal();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Retrieves and removes the head, waiting if necessary until an element is available.
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if queue is shut down
     */
    public T take() throws InterruptedException {
        lock.lockInterruptibly();
        try {
            ensureNotShutdown();
            while (queue.isEmpty()) {
                notEmpty.await();
                ensureNotShutdown();
            }
            T element = queue.poll();
            notFull.signal();
            return element;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Inserts element if space is available, waiting up to the specified timeout.
     */
    public boolean offer(T element, long timeout, TimeUnit unit) throws InterruptedException {
        long nanos = unit.toNanos(timeout);
        lock.lockInterruptibly();
        try {
            ensureNotShutdown();
            while (queue.size() == capacity) {
                if (nanos <= 0) return false;
                nanos = notFull.awaitNanos(nanos);
                ensureNotShutdown();
            }
            queue.add(element);
            notEmpty.signal();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Retrieves and removes the head, waiting up to the specified timeout.
     */
    public T poll(long timeout, TimeUnit unit) throws InterruptedException {
        long nanos = unit.toNanos(timeout);
        lock.lockInterruptibly();
        try {
            ensureNotShutdown();
            while (queue.isEmpty()) {
                if (nanos <= 0) return null;
                nanos = notEmpty.awaitNanos(nanos);
                ensureNotShutdown();
            }
            T element = queue.poll();
            notFull.signal();
            return element;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Gracefully shuts down the queue. 
     * Prevents new puts and wakes up all waiting threads.
     */
    public void shutdown() {
        lock.lock();
        try {
            isShutdown = true;
            notFull.signalAll();
            notEmpty.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private void ensureNotShutdown() {
        if (isShutdown) {
            throw new IllegalStateException("Queue is shut down");
        }
    }

    public int size() {
        lock.lock();
        try {
            return queue.size();
        } finally {
            lock.unlock();
        }
    }
}
```

---

### 2. Testing: `BoundedBlockingQueueTest.java`

This test suite uses JUnit 5 and includes a heavy stress test using `CountDownLatch` and `AtomicInteger` to ensure data integrity.

```java
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class BoundedBlockingQueueTest {

    @Test
    @DisplayName("Basic Put and Take functionality")
    void testBasicPutTake() throws InterruptedException {
        BoundedBlockingQueue<Integer> queue = new BoundedBlockingQueue<>(2);
        queue.put(1);
        queue.put(2);
        
        assertEquals(2, queue.size());
        assertEquals(1, queue.take());
        assertEquals(2, queue.take());
        assertEquals(0, queue.size());
    }

    @Test
    @DisplayName("Offer and Poll with timeouts")
    void testTimedOperations() throws InterruptedException {
        BoundedBlockingQueue<Integer> queue = new BoundedBlockingQueue<>(1);
        
        assertTrue(queue.offer(10, 100, TimeUnit.MILLISECONDS));
        assertFalse(queue.offer(20, 100, TimeUnit.MILLISECONDS), "Should fail when full");
        
        assertEquals(10, queue.poll(100, TimeUnit.MILLISECONDS));
        assertNull(queue.poll(100, TimeUnit.MILLISECONDS), "Should return null when empty");
    }

    @Test
    @DisplayName("Shutdown prevents new operations and wakes threads")
    void testShutdown() throws InterruptedException {
        BoundedBlockingQueue<Integer> queue = new BoundedBlockingQueue<>(1);
        
        Thread blocker = new Thread(() -> {
            try {
                queue.take(); // Will block
            } catch (InterruptedException | IllegalStateException e) {
                // Expected
            }
        });
        
        blocker.start();
        Thread.sleep(50); // Ensure thread is blocking
        queue.shutdown();
        blocker.join(1000);
        
        assertFalse(blocker.isAlive(), "Blocking thread should have been released");
        assertThrows(IllegalStateException.class, () -> queue.put(1));
    }

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    @DisplayName("Multi-Producer Multi-Consumer Stress Test")
    void stressTest() throws InterruptedException {
        final int numProducers = 5;
        final int numConsumers = 5;
        final int itemsPerProducer = 2000;
        final int totalItems = numProducers * itemsPerProducer;
        
        BoundedBlockingQueue<Integer> queue = new BoundedBlockingQueue<>(10);
        ExecutorService executor = Executors.newFixedThreadPool(numProducers + numConsumers);
        
        // Use a thread-safe set to track seen elements
        Set<Integer> consumedItems = Collections.newSetFromMap(new ConcurrentHashMap<>());
        AtomicInteger totalConsumedCount = new AtomicInteger(0);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(numProducers + numConsumers);

        // Producers
        for (int i = 0; i < numProducers; i++) {
            final int producerId = i;
            executor.submit(() -> {
                try {
                    startLatch.await();
                    for (int j = 0; j < itemsPerProducer; j++) {
                        // Unique value: producerId * offset + j
                        queue.put(producerId * 10000 + j);
                    }
                } catch (Exception ignored) {
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        // Consumers
        for (int i = 0; i < numConsumers; i++) {
            executor.submit(() -> {
                try {
                    startLatch.await();
                    while (totalConsumedCount.get() < totalItems) {
                        Integer item = queue.poll(50, TimeUnit.MILLISECONDS);
                        if (item != null) {
                            if (!consumedItems.add(item)) {
                                fail("Duplicate element detected: " + item);
                            }
                            totalConsumedCount.incrementAndGet();
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        startLatch.countDown(); // Fire!
        doneLatch.await();
        executor.shutdown();

        assertEquals(totalItems, totalConsumedCount.get(), "Total items consumed mismatch");
        assertEquals(totalItems, consumedItems.size(), "Unique items count mismatch");
    }
}
```

### Key Design Decisions

1.  **Fairness**: `new ReentrantLock(true)` is used. While this has a performance penalty compared to non-fair locks, it is critical for a "Blocking Queue" to ensure that a thread waiting for a long time isn't perpetually bypassed by newer threads, which is a common issue in high-throughput producer/consumer scenarios.
2.  **Condition Variables**: Using two conditions (`notFull`, `notEmpty`) is significantly more efficient than using `notifyAll()`. `notifyAll()` wakes up *every* thread (both producers and consumers), leading to the "Thundering Herd" problem. With two conditions, a `put()` only signals a `take()`, and a `take()` only signals a `put()`.
3.  **Graceful Shutdown**: The `shutdown()` method uses `signalAll()` on both conditions. This is vital because threads might be stuck in `await()` indefinitely. The `ensureNotShutdown()` check inside the loop handles the case where a thread wakes up but the queue is no longer valid.
4.  **Stress Test Logic**: The stress test uses a `ConcurrentHashMap`-backed Set to detect duplicates and an `AtomicInteger` to track the count. By using unique IDs (calculated via `producerId * 10000 + j`), we can mathematically guarantee that if the final count and set size match the expected total, no elements were lost or duplicated.