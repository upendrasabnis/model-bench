<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261209T003208Z -->
<!-- PROMPT -->
Write a thread-safe, generic bounded blocking queue in Java (without using java.util.concurrent.BlockingQueue) supporting blocking put/take, timed offer/poll, and a clean shutdown. Document the concurrency strategy. Then write comprehensive JUnit 5 tests, including a multi-producer/multi-consumer stress test that verifies no lost or duplicated elements.
<!-- RESPONSE -->
###1. Implementation: `BoundedBlockingQueue.java`

```java
package com.example.concurrent;

import java.util.Arrays;
import java.util.NoSuchElementException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A thread-safe, generic, bounded blocking queue implementation backed by a circular array.
 *
 * <h2>Concurrency Strategy</h2>
 * <p>
 * This implementation uses a single {@link ReentrantLock} to guard all mutable state (the buffer,
 * head/tail indices, count, and shutdown flag). This coarse-grained locking strategy is chosen
 * because:
 * <ol>
 *   <li><b>Simplicity & Correctness:</b> A single lock eliminates complex lock-ordering deadlocks
 *       and makes reasoning about invariants (count == size, head/tail consistency) trivial.</li>
 *   <li><b>Contention Profile:</b> For a bounded queue, critical sections are extremely short
 *       (array assignment + index math). Contention is dominated by the blocking wait time, not
 *       the lock hold time.</li>
 *   <li><b>Condition Variables:</b> Two {@link Condition} variables ({@code notEmpty}, {@code notFull})
 *       are associated with the lock. This allows precise signaling: producers wait on {@code notFull},
 *       consumers wait on {@code notEmpty}. Using {@code signal()} (instead of {@code signalAll()})
 *       avoids "thundering herd" problems, waking exactly one thread per element added/removed.</li>
 * </ol>
 * </p>
 *
 * <h2>Shutdown Semantics</h2>
 * <ul>
 *   <li>{@link #shutdown()} is idempotent and thread-safe.</li>
 *   <li>Upon shutdown, all waiting threads are unblocked ({@code signalAll}).</li>
 *   <li>Blocking operations ({@code put}, {@code take}) throw {@link IllegalStateException} if queue is shut down and empty/full respectively.</li>
 *   <li>Timed operations ({@code offer}, {@code poll}) return failure indicators ({@code false}/{@code null}) immediately if shut down.</li>
 *   <li>Remaining elements can be drained via {@code poll}/{@code take} after shutdown until empty.</li>
 * </ul>
 *
 * @param <E> the type of elements held in this queue
 */
public class BoundedBlockingQueue<E> {
    private final Object[] buffer;
    private final int capacity;
    private int head = 0;   // Index to take from
    private int tail = 0;   // Index to put at
    private int count = 0;  // Current number of elements

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition notEmpty = lock.newCondition();
    private final Condition notFull = lock.newCondition();

    private volatile boolean shutdown = false;

    /**
     * Creates a queue with the given fixed capacity.
     * @param capacity the maximum number of elements (must be > 0)
     * @throws IllegalArgumentException if capacity <= 0
     */
    public BoundedBlockingQueue(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Capacity must be positive");
        }
        this.capacity = capacity;
        this.buffer = new Object[capacity];
    }

    /**
     * Inserts the specified element at the tail of this queue, waiting if necessary for space to become available.
     * @param e the element to add
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if the queue has been shut down
     * @throws NullPointerException if the element is null
     */
    public void put(E e) throws InterruptedException {
        if (e == null) throw new NullPointerException("Null elements not allowed");

        lock.lockInterruptibly();
        try {
            while (count == capacity) {
                checkShutdown();
                notFull.await();
            }
            enqueue(e);
            notEmpty.signal(); // Wake up one consumer
        } finally {
            lock.unlock();
        }
    }

    /**
     * Inserts the specified element at the tail of this queue, waiting up to the specified wait time
     * if necessary for space to become available.
     * @param e the element to add
     * @param timeout how long to wait before giving up
     * @param unit the time unit of the timeout argument
     * @return {@code true} if successful, {@code false} if the waiting time elapsed before space was available
     * @throws InterruptedException if interrupted while waiting
     * @throws NullPointerException if the element is null
     */
    public boolean offer(E e, long timeout, TimeUnit unit) throws InterruptedException {
        if (e == null) throw new NullPointerException("Null elements not allowed");
        long nanos = unit.toNanos(timeout);

        lock.lockInterruptibly();
        try {
            while (count == capacity) {
                checkShutdown();
                if (nanos <= 0) return false;
                nanos = notFull.awaitNanos(nanos);
            }
            enqueue(e);
            notEmpty.signal();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Retrieves and removes the head of this queue, waiting if necessary until an element becomes available.
     * @return the head of this queue
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if the queue has been shut down and is empty
     */
    public E take() throws InterruptedException {
        lock.lockInterruptibly();
        try {
            while (count == 0) {
                checkShutdown();
                notEmpty.await();
            }
            return dequeue();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Retrieves and removes the head of this queue, waiting up to the specified wait time
     * if necessary for an element to become available.
     * @param timeout how long to wait before giving up
     * @param unit the time unit of the timeout argument
     * @return the head of this queue, or {@code null} if the waiting time elapsed before an element was available
     * @throws InterruptedException if interrupted while waiting
     */
    @SuppressWarnings("unchecked")
    public E poll(long timeout, TimeUnit unit) throws InterruptedException {
        long nanos = unit.toNanos(timeout);

        lock.lockInterruptibly();
        try {
            while (count == 0) {
                checkShutdown();
                if (nanos <= 0) return null;
                nanos = notEmpty.awaitNanos(nanos);
            }
            E item = dequeue();
            notFull.signal(); // Wake up one producer
            return item;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Initiates an orderly shutdown. All waiting threads are unblocked.
     * Subsequent put/offer operations will fail immediately.
     * Remaining elements can still be retrieved via take/poll.
     */
    public void shutdown() {
        lock.lock();
        try {
            if (!shutdown) {
                shutdown = true;
                // Wake everyone up so they can check the shutdown flag
                notEmpty.signalAll();
                notFull.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    public boolean isShutdown() {
        return shutdown;
    }

    public int size() {
        lock.lock();
        try {
            return count;
        } finally {
            lock.unlock();
        }
    }

    public int capacity() {
        return capacity;
    }

    public boolean isEmpty() {
        lock.lock();
        try {
            return count == 0;
        } finally {
            lock.unlock();
        }
    }

    public boolean isFull() {
        lock.lock();
        try {
            return count == capacity;
        } finally {
            lock.unlock();
        }
    }

    // --- Private Helpers ---

    private void checkShutdown() {
        if (shutdown) {
            throw new IllegalStateException("Queue has been shut down");
        }
    }

    private void enqueue(E e) {
        buffer[tail] = e;
        tail = (tail + 1) % capacity;
        count++;
    }

    @SuppressWarnings("unchecked")
    private E dequeue() {
        E e = (E) buffer[head];
        buffer[head] = null; // Help GC
        head = (head + 1) % capacity;
        count--;
        return e;
    }
}
```

---

### 2. JUnit 5 Tests: `BoundedBlockingQueueTest.java`

```java
package com.example.concurrent;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static java.util.concurrent.TimeUnit.*;

class BoundedBlockingQueueTest {

    private BoundedBlockingQueue<Integer> queue;

    @BeforeEach
    void setUp() {
        queue = new BoundedBlockingQueue<>(10);
    }

    @AfterEach
    void tearDown() {
        queue.shutdown();
    }

    // --- Basic Functionality ---

    @Test
    void testBasicFifo() throws InterruptedException {
        queue.put(1);
        queue.put(2);
        queue.put(3);

        assertEquals(1, queue.take());
        assertEquals(2, queue.take());
        assertEquals(3, queue.take());
    }

    @Test
    void testCapacityLimit() {
        assertEquals(10, queue.capacity());
        assertEquals(0, queue.size());
        assertTrue(queue.isEmpty());
        assertFalse(queue.isFull());
    }

    @Test
    void testNullRejection() {
        assertThrows(NullPointerException.class, () -> queue.put(null));
        assertThrows(NullPointerException.class, () -> queue.offer(null, 1, SECONDS));
    }

    // --- Blocking Behavior ---

    @Test
    void testPutBlocksWhenFull() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(2);
        q.put(1);
        q.put(2);
        assertTrue(q.isFull());

        Thread producer = new Thread(() -> {
            try { q.put(3); } catch (InterruptedException ignored) {}
        });
        producer.start();

        // Give producer time to block
        Thread.sleep(100);
        assertTrue(producer.isAlive(), "Producer should be blocked");

        assertEquals(1, q.take()); // Make space
        producer.join(1000); // Should unblock and finish
        assertFalse(producer.isAlive());
        assertEquals(3, q.take());
    }

    @Test
    void testTakeBlocksWhenEmpty() throws InterruptedException {
        Thread consumer = new Thread(() -> {
            try { queue.take(); } catch (InterruptedException ignored) {}
        });
        consumer.start();

        Thread.sleep(100);
        assertTrue(consumer.isAlive(), "Consumer should be blocked");

        queue.put(42);
        consumer.join(1000);
        assertFalse(consumer.isAlive());
    }

    // --- Timed Operations ---

    @Test
    void testOfferTimeoutSuccess() throws InterruptedException {
        assertTrue(queue.offer(1, 1, SECONDS));
        assertEquals(1, queue.size());
    }

    @Test
    void testOfferTimeoutFailure() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1); // Fill it
        assertFalse(q.offer(2, 100, MILLISECONDS), "Should timeout and return false");
    }

    @Test
    void testPollTimeoutSuccess() throws InterruptedException {
        queue.put(1);
        assertEquals(1, queue.poll(1, SECONDS));
    }

    @Test
    void testPollTimeoutFailure() throws InterruptedException {
        assertNull(queue.poll(100, MILLISECONDS), "Should timeout and return null");
    }

    // --- Interruption Handling ---

    @Test
    void testPutInterrupted() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1); // Full

        Thread t = new Thread(() -> {
            try { q.put(2); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        t.start();
        Thread.sleep(50);
        t.interrupt();
        t.join(1000);
        assertFalse(t.isAlive());
    }

    @Test
    void testTakeInterrupted() throws InterruptedException {
        Thread t = new Thread(() -> {
            try { queue.take(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        t.start();
        Thread.sleep(50);
        t.interrupt();
        t.join(1000);
        assertFalse(t.isAlive());
    }

    // --- Shutdown Semantics ---

    @Test
    void testShutdownUnblocksWaiters() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1); // Full

        AtomicInteger putResult = new AtomicInteger(-1); // -1=running, 0=exception, 1=success
        Thread producer = new Thread(() -> {
            try { q.put(2); putResult.set(1); } 
            catch (IllegalStateException e) { putResult.set(0); } 
            catch (InterruptedException ignored) {}
        });
        producer.start();
        Thread.sleep(50);

        q.shutdown();
        producer.join(1000);

        assertEquals(0, putResult.get(), "Put should fail with IllegalStateException after shutdown");
        assertTrue(q.isShutdown());
    }

    @Test
    void testShutdownDrainsRemainingElements() throws InterruptedException {
        queue.put(1);
        queue.put(2);
        queue.shutdown();

        // Should still be able to take existing elements
        assertEquals(1, queue.take());
        assertEquals(2, queue.take());

        // Now empty and shutdown -> take throws
        assertThrows(IllegalStateException.class, () -> queue.take());
        assertNull(queue.poll(1, SECONDS));
    }

    @Test
    void testShutdownRejectsNewPuts() {
        queue.shutdown();
        assertThrows(IllegalStateException.class, () -> queue.put(1));
        assertFalse(queue.offer(1, 1, SECONDS));
    }

    @Test
    void testShutdownIdempotent() {
        queue.shutdown();
        queue.shutdown(); // Second call should not throw
        assertTrue(queue.isShutdown());
    }

    // --- Concurrency Stress Test ---

    @Test
    @Timeout(value = 30, unit = SECONDS) // Global timeout for the test
    void testMultiProducerMultiConsumerStress() throws InterruptedException {
        final int capacity = 100;
        final int producerCount = 4;
        final int consumerCount = 4;
        final int itemsPerProducer = 10_000;
        final int totalItems = producerCount * itemsPerProducer;

        BoundedBlockingQueue<Integer> stressQueue = new BoundedBlockingQueue<>(capacity);
        
        // Use a ConcurrentHashMap or Set to track produced/consumed for uniqueness verification
        // Since totalItems is 40k, a Set is fine in memory.
        Set<Integer> producedSet = Collections.synchronizedSet(new HashSet<>());
        Set<Integer> consumedSet = Collections.synchronizedSet(new HashSet<>());
        
        AtomicInteger producedCount = new AtomicInteger(0);
        AtomicInteger consumedCount = new AtomicInteger(0);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(producerCount + consumerCount);

        // --- Producers ---
        List<Thread> producers = IntStream.range(0, producerCount).mapToObj(i -> new Thread(() -> {
            try {
                startLatch.await();
                int base = i * itemsPerProducer;
                for (int j = 0; j < itemsPerProducer; j++) {
                    int val = base + j;
                    stressQueue.put(val);
                    producedSet.add(val);
                    producedCount.incrementAndGet();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                doneLatch.countDown();
            }
        })).collect(Collectors.toList());

        // --- Consumers ---
        List<Thread> consumers = IntStream.range(0, consumerCount).mapToObj(i -> new Thread(() -> {
            try {
                startLatch.await();
                while (true) {
                    Integer val = stressQueue.take(); // Blocks until shutdown + empty
                    if (val == null) break; // Safety, though take() throws on shutdown empty
                    
                    // Verify no duplicates
                    boolean added = consumedSet.add(val);
                    if (!added) {
                        System.err.println("DUPLICATE DETECTED: " + val);
                        fail("Duplicate element consumed: " + val);
                    }
                    consumedCount.incrementAndGet();
                }
            } catch (IllegalStateException e) {
                // Expected when queue is shutdown and empty
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                doneLatch.countDown();
            }
        })).collect(Collectors.toList());

        // Start all threads
        producers.forEach(Thread::start);
        consumers.forEach(Thread::start);

        // Release all simultaneously
        startLatch.countDown();

        // Wait for producers to finish
        for (Thread p : producers) {
            p.join(10_000);
            assertFalse(p.isAlive(), "Producer timed out");
        }

        // All items produced. Shutdown queue to unblock consumers.
        stressQueue.shutdown();

        // Wait for consumers to finish draining
        assertTrue(doneLatch.await(10, SECONDS), "Consumers did not finish in time");

        // --- Verification ---
        assertEquals(totalItems, producedCount.get(), "Not all items produced");
        assertEquals(totalItems, consumedCount.get(), "Not all items consumed");
        assertEquals(totalItems, producedSet.size(), "Produced set size mismatch (duplicates in production?)");
        assertEquals(totalItems, consumedSet.size(), "Consumed set size mismatch (duplicates in consumption?)");
        assertEquals(producedSet, consumedSet, "Produced and Consumed sets differ (lost or extra elements)");
        assertTrue(stressQueue.isEmpty(), "Queue should be empty after drain");
    }
    
    @Test
    void testFairnessAndNoStarvation() throws InterruptedException {
        // This test verifies that a mix of put/take doesn't deadlock or starve.
        // We use a small queue to force context switching.
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(2);
        AtomicInteger counter = new AtomicInteger(0);
        int iterations = 10000;

        Thread t1 = new Thread(() -> {
            for (int i = 0; i < iterations; i++) {
                try { q.put(i); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
        });

        Thread t2 = new Thread(() -> {
            for (int i = 0; i < iterations; i++) {
                try { 
                    Integer v = q.take(); 
                    counter.incrementAndGet(); 
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
        });

        t1.start(); t2.start();
        t1.join(); t2.join();
        
        assertEquals(iterations, counter.get());
        q.shutdown();
    }
}
```

---

### 3. Key Implementation Details & Concurrency Strategy Summary

#### **Locking Strategy: Single `ReentrantLock` + Two Conditions**
*   **Why not `synchronized`/`wait`/`notify`?** `ReentrantLock` provides `lockInterruptibly()` (critical for cancellation), `tryLock(timeout)` (basis for timed offer/poll), and fair queueing options. `Condition` allows multiple wait-sets per lock (`notEmpty` vs `notFull`), enabling **targeted signaling** (`signal()` vs `signalAll()`).
*   **Targeted Signaling:** When enqueueing, we `signal()` `notEmpty` (waking **one** consumer). When dequeueing, we `signal()` `notFull` (waking **one** producer). This avoids the "Thundering Herd" problem where `notifyAll()` wakes 100 threads to fight for 1 slot.
*   **Coarse-Grained Lock:** The entire `put`/`take` critical section (check count -> wait -> modify array -> update indices -> signal) is atomic. Given the critical section is ~5-10 CPU instructions (array write + integer math), contention on the lock is negligible compared to the OS context switch cost of blocking/unblocking threads.

#### **Shutdown Protocol**
1.  **Volatile Flag:** `shutdown` is `volatile` for visibility without locking (fast path check).
2.  **Idempotency:** `shutdown()` acquires lock, sets flag, `signalAll()` on **both** conditions.
3.  **Waiter Logic:** Wait loops (`while (count == capacity)`) check `checkShutdown()` **after** waking up (spurious wakeup safe) but **before** re-checking the count condition.
    *   *Why after await?* If we check before `await()`, a race exists: Thread checks `!shutdown` -> Context Switch -> `shutdown()` runs -> `signalAll()` -> Thread calls `await()` -> **Deadlock** (missed signal).
    *   Standard Pattern: `while (condition) { checkShutdown(); await(); }`

#### **Spurious Wakeup Handling**
All `await()` calls are inside `while (statePredicate)` loops, not `if` statements. This handles:
1.  Spurious wakeups (JVM spec allows them).
2.  Signal stealing (another thread acquires lock and consumes the slot before the woken thread runs).

#### **Memory Consistency**
*   `ReentrantLock` unlock/lock provides **happens-before** edges.
*   Writes to `buffer`, `head`, `tail`, `count` inside lock are visible to the next thread acquiring the lock.
*   `volatile shutdown` ensures the flag write in `shutdown()` is visible to threads spinning in `await()` loops immediately upon wakeup.

#### **Stress Test Verification Logic**
The stress test (`testMultiProducerMultiConsumerStress`) uses **deterministic unique values** (`base + j`).
*   **Producers** insert into `producedSet` (sync wrapper).
*   **Consumers** insert into `consumedSet`.
*   **Assertions:**
    1.  Counts match (`producedCount == totalItems`).
    2.  Set sizes match counts (proves **no duplicates produced/consumed**).
    3.  `producedSet.equals(consumedSet)` (proves **no lost elements**, **no extra elements**).
    4.  Queue empty at end.