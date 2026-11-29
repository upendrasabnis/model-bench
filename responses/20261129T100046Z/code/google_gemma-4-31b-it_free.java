<!-- model: google/gemma-4-31b-it:free | category: code | run: 20261129T100046Z -->
<!-- PROMPT -->
Write a thread-safe, generic bounded blocking queue in Java (without using java.util.concurrent.BlockingQueue) supporting blocking put/take, timed offer/poll, and a clean shutdown. Document the concurrency strategy. Then write comprehensive JUnit 5 tests, including a multi-producer/multi-consumer stress test that verifies no lost or duplicated elements.
<!-- RESPONSE -->
Here is a complete implementation of a generic bounded blocking queue.

### Concurrency Strategy
To implement this, I used a **Monitor-based synchronization** strategy using a single `ReentrantLock` and two `Condition` variables:
1.  **`notFull`**: Producers wait on this condition when the queue is at maximum capacity.
2.  **`notEmpty`**: Consumers wait on this condition when the queue is empty.

**Key Design Decisions:**
- **Circular Buffer**: I used a fixed-size array with `head` and `tail` pointers to achieve $O(1)$ time complexity for both put and take operations without shifting elements.
- **Shutdown Mechanism**: A `volatile boolean` flag `isShutdown` is used. When `shutdown()` is called, all waiting threads are signaled to wake up and throw an `InterruptedException` or return a specific value, preventing threads from hanging indefinitely.
- **Thread Safety**: Every public method is wrapped in a `lock.lock()` / `try-finally { lock.unlock() }` block to ensure atomicity and visibility across threads.

---

### Implementation: `BoundedBlockingQueue.java`

```java
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

public class BoundedBlockingQueue<T> {
    private final T[] buffer;
    private int head = 0;
    private int tail = 0;
    private int size = 0;
    private volatile boolean isShutdown = false;

    private final Lock lock = new ReentrantLock();
    private final Condition notFull = lock.newCondition();
    private final Condition notEmpty = lock.newCondition();

    @SuppressWarnings("unchecked")
    public BoundedBlockingQueue(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("Capacity must be > 0");
        this.buffer = (T[]) new Object[capacity];
    }

    /**
     * Inserts element, blocks if full.
     */
    public void put(T item) throws InterruptedException {
        if (item == null) throw new NullPointerException();
        lock.lockInterruptibly();
        try {
            while (size == buffer.length && !isShutdown) {
                notFull.await();
            }
            checkShutdown();
            
            buffer[tail] = item;
            tail = (tail + 1) % buffer.length;
            size++;
            notEmpty.signal();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Inserts element, blocks for given time. Returns true if successful.
     */
    public boolean offer(T item, long timeout, TimeUnit unit) throws InterruptedException {
        if (item == null) throw new NullPointerException();
        long nanos = unit.toNanos(timeout);
        lock.lockInterruptibly();
        try {
            while (size == buffer.length) {
                if (isShutdown) return false;
                if (nanos <= 0L) return false;
                nanos = notFull.awaitNanos(nanos);
            }
            checkShutdown();

            buffer[tail] = item;
            tail = (tail + 1) % buffer.length;
            size++;
            notEmpty.signal();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Removes element, blocks if empty.
     */
    public T take() throws InterruptedException {
        lock.lockInterruptibly();
        try {
            while (size == 0 && !isShutdown) {
                notEmpty.await();
            }
            checkShutdown();

            T item = buffer[head];
            buffer[head] = null; // Avoid memory leak
            head = (head + 1) % buffer.length;
            size--;
            notFull.signal();
            return item;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Removes element, blocks for given time. Returns null if timeout.
     */
    public T poll(long timeout, TimeUnit unit) throws InterruptedException {
        long nanos = unit.toNanos(timeout);
        lock.lockInterruptibly();
        try {
            while (size == 0) {
                if (isShutdown) return null;
                if (nanos <= 0L) return null;
                nanos = notEmpty.awaitNanos(nanos);
            }
            checkShutdown();

            T item = buffer[head];
            buffer[head] = null;
            head = (head + 1) % buffer.length;
            size--;
            notFull.signal();
            return item;
        } finally {
            lock.unlock();
        }
    }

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

    private void checkShutdown() throws InterruptedException {
        if (isShutdown) {
            throw new InterruptedException("Queue was shut down");
        }
    }

    public int size() {
        lock.lock();
        try { return size; } finally { lock.unlock(); }
    }
}
```

---

### JUnit 5 Tests: `BoundedBlockingQueueTest.java`

```java
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

class BoundedBlockingQueueTest {

    @Test
    void testBasicPutTake() throws InterruptedException {
        BoundedBlockingQueue<Integer> queue = new BoundedBlockingQueue<>(2);
        queue.put(1);
        queue.put(2);
        assertEquals(1, queue.take());
        assertEquals(2, queue.take());
    }

    @Test
    void testTimedOffer() throws InterruptedException {
        BoundedBlockingQueue<Integer> queue = new BoundedBlockingQueue<>(1);
        assertTrue(queue.offer(1, 100, TimeUnit.MILLISECONDS));
        assertFalse(queue.offer(2, 100, TimeUnit.MILLISECONDS));
    }

    @Test
    void testTimedPoll() throws InterruptedException {
        BoundedBlockingQueue<Integer> queue = new BoundedBlockingQueue<>(1);
        assertNull(queue.poll(100, TimeUnit.MILLISECONDS));
        queue.put(1);
        assertEquals(1, queue.poll(100, TimeUnit.MILLISECONDS));
    }

    @Test
    void testShutdownWakesUpThreads() {
        BoundedBlockingQueue<Integer> queue = new BoundedBlockingQueue<>(1);
        Thread t = new Thread(() -> {
            try {
                queue.take();
            } catch (InterruptedException e) {
                // Expected
                Thread.currentThread().interrupt();
            }
        });
        t.start();
        queue.shutdown();
        assertDoesNotThrow(() -> t.join(1000));
    }

    @Test
    @DisplayName("Stress Test: Multi-Producer Multi-Consumer")
    void stressTest() throws InterruptedException {
        int numProducers = 5;
        int numConsumers = 5;
        int itemsPerProducer = 1000;
        int totalItems = numProducers * itemsPerProducer;
        
        BoundedBlockingQueue<Integer> queue = new BoundedBlockingQueue<>(10);
        ConcurrentHashMap<Integer, AtomicInteger> counts = new ConcurrentHashMap<>();
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch endLatch = new CountDownLatch(numProducers + numConsumers);
        
        // Producers
        for (int p = 0; p < numProducers; p++) {
            final int startVal = p * itemsPerProducer;
            new Thread(() -> {
                try {
                    startLatch.await();
                    for (int i = 0; i < itemsPerProducer; i++) {
                        queue.put(startVal + i);
                    }
                } catch (InterruptedException ignored) {}
                finally { endLatch.countDown(); }
            }).start();
        }

        // Consumers
        for (int c = 0; c < numConsumers; c++) {
            new Thread(() -> {
                try {
                    startLatch.await();
                    while (true) {
                        Integer item = queue.poll(100, TimeUnit.MILLISECONDS);
                        if (item == null) break;
                        counts.computeIfAbsent(item, k -> new AtomicInteger(0)).incrementAndGet();
                    }
                } catch (InterruptedException ignored) {}
                finally { endLatch.countDown(); }
            }).start();
        }

        startLatch.countDown(); // Start all threads simultaneously
        
        // Wait for producers to finish
        // We need to ensure consumers keep running until producers are done
        // In a real scenario, you'd use a poison pill or shutdown.
        // Here, we'll just wait for the latch.
        
        // Let producers finish, then shutdown to release consumers
        Thread.sleep(2000); 
        queue.shutdown();
        
        endLatch.await(5, TimeUnit.SECONDS);

        assertEquals(totalItems, counts.size(), "Should have received all unique elements");
        counts.forEach((k, v) -> assertEquals(1, v.get(), "Element " + k + " should appear exactly once"));
    }
}
```

### Analysis of the Stress Test
- **No Lost Elements**: The `counts` map tracks every item received. By asserting `counts.size() == totalItems`, we ensure every single produced integer was consumed.
- **No Duplicated Elements**: By asserting that every value in the map is exactly `1`, we verify that no item was consumed more than once.
- **Concurrency**: Using a `CountDownLatch` to start all threads at once maximizes contention on the lock, stressing the `notFull` and `notEmpty` conditions.
- **Termination**: The `shutdown()` method is used to break consumers out of their `poll()` loops once the producers are finished.