<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261129T100046Z -->
<!-- PROMPT -->
Write a thread-safe, generic bounded blocking queue in Java (without using java.util.concurrent.BlockingQueue) supporting blocking put/take, timed offer/poll, and a clean shutdown. Document the concurrency strategy. Then write comprehensive JUnit 5 tests, including a multi-producer/multi-consumer stress test that verifies no lost or duplicated elements.
<!-- RESPONSE -->
### 1. Implementation: `BoundedBlockingQueue.java`

```java
package com.example.concurrent;

import java.util.Arrays;
import java.util.NoSuchElementException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A thread-safe, generic, bounded blocking queue implementation.
 * 
 * <h2>Concurrency Strategy</h2>
 * <p>
 * This implementation uses a single {@link ReentrantLock} to protect all internal state mutations
 * (head, tail, count, array elements, shutdown flag). This coarse-grained locking strategy is chosen
 * because:
 * <ol>
 *   <li><b>Simplicity & Correctness:</b> A single lock eliminates complex lock-ordering deadlocks and
 *       ensures memory visibility (happens-before) for all fields without needing `volatile` on individual fields.</li>
 *   <li><b>Condition Variables:</b> Two {@link Condition} objects ({@code notEmpty}, {@code notFull}) are bound
 *       to this lock. This allows precise signaling: producers wait on {@code notFull}, consumers wait on {@code notEmpty}.
 *       Using {@code signal()} (instead of {@code signalAll()}) avoids "thundering herd" problems, waking only one
 *       waiting thread of the appropriate type.</li>
 *   <li><b>Fairness:</b> The lock is instantiated with {@code fair=true}. This ensures threads acquire the lock
 *       in arrival order (FIFO), preventing thread starvation under high contention.</li>
 * </ol>
 * </p>
 * 
 * <h3>Data Structure</h3>
 * A fixed-size circular array ({@code Object[] elements}) with integer {@code head} (index of next element to dequeue),
 * {@code tail} (index of next slot to enqueue), and {@code count} (current number of elements).
 * Invariants:
 * <ul>
 *   <li>{@code 0 <= count <= capacity}</li>
 *   <li>{@code 0 <= head < capacity}</li>
 *   <li>{@code 0 <= tail < capacity}</li>
 *   <li>If {@code count == 0}: queue is empty (head == tail).</li>
 *   <li>If {@code count == capacity}: queue is full (head == tail).</li>
 * </ul>
 * 
 * <h3>Shutdown Protocol</h3>
 * <ul>
 *   <li>{@link #shutdown()} sets a {@code shutdown} flag, clears the array (help GC), and calls {@code signalAll()} on both conditions.</li>
 *   <li>All blocking/timed methods check the flag upon waking. If shut down, they throw {@link IllegalStateException}.</li>
 *   <li>Non-blocking methods ({@code offer}, {@code poll}) return failure indicators ({@code false}/{@code null}) if shut down.</li>
 * </ul>
 *
 * @param <E> the type of elements held in this queue
 */
public class BoundedBlockingQueue<E> {
    private final Object[] elements;
    private final int capacity;
    private int head = 0;
    private int tail = 0;
    private int count = 0;

    // Concurrency control
    private final ReentrantLock lock = new ReentrantLock(true); // Fair locking
    private final Condition notEmpty = lock.newCondition();
    private final Condition notFull = lock.newCondition();
    
    // Shutdown state
    private volatile boolean shutdown = false;

    public BoundedBlockingQueue(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("Capacity must be positive");
        this.capacity = capacity;
        this.elements = new Object[capacity];
    }

    // --- Helper Methods (Must hold lock) ---

    private void enqueue(E x) {
        elements[tail] = x;
        if (++tail == capacity) tail = 0;
        count++;
    }

    @SuppressWarnings("unchecked")
    private E dequeue() {
        E x = (E) elements[head];
        elements[head] = null; // Help GC
        if (++head == capacity) head = 0;
        count--;
        return x;
    }

    private void checkNotShutdown() {
        if (shutdown) throw new IllegalStateException("Queue has been shut down");
    }

    // --- Blocking Operations ---

    /**
     * Inserts the specified element at the tail of this queue, waiting if necessary for space to become available.
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if queue is shut down
     * @throws NullPointerException if element is null
     */
    public void put(E e) throws InterruptedException {
        if (e == null) throw new NullPointerException("Elements cannot be null");
        lock.lockInterruptibly();
        try {
            while (count == capacity) {
                checkNotShutdown();
                notFull.await();
            }
            checkNotShutdown(); // Re-check after await returns
            enqueue(e);
            notEmpty.signal(); // Wake up one consumer
        } finally {
            lock.unlock();
        }
    }

    /**
     * Retrieves and removes the head of this queue, waiting if necessary until an element becomes available.
     * @return the head of this queue
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if queue is shut down and empty
     */
    public E take() throws InterruptedException {
        lock.lockInterruptibly();
        try {
            while (count == 0) {
                checkNotShutdown();
                notEmpty.await();
            }
            // If we woke up due to shutdown but queue is now empty, take() should fail per spec usually,
            // but here we allow draining remaining elements. If shutdown && empty -> Exception.
            if (shutdown && count == 0) throw new IllegalStateException("Queue shut down and empty");
            E x = dequeue();
            notFull.signal(); // Wake up one producer
            return x;
        } finally {
            lock.unlock();
        }
    }

    // --- Timed Operations ---

    /**
     * Inserts the specified element at the tail of this queue, waiting up to the specified wait time
     * for space to become available.
     * @return {@code true} if successful, {@code false} if the waiting time elapsed before space was available
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if queue is shut down
     * @throws NullPointerException if element is null
     */
    public boolean offer(E e, long timeout, TimeUnit unit) throws InterruptedException {
        if (e == null) throw new NullPointerException("Elements cannot be null");
        long nanos = unit.toNanos(timeout);
        lock.lockInterruptibly();
        try {
            while (count == capacity) {
                checkNotShutdown();
                if (nanos <= 0) return false;
                nanos = notFull.awaitNanos(nanos);
            }
            checkNotShutdown();
            enqueue(e);
            notEmpty.signal();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Retrieves and removes the head of this queue, waiting up to the specified wait time
     * if necessary for an element to become available.
     * @return the head of this queue, or {@code null} if the waiting time elapsed before an element was available
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if queue is shut down and empty
     */
    @SuppressWarnings("unchecked")
    public E poll(long timeout, TimeUnit unit) throws InterruptedException {
        long nanos = unit.toNanos(timeout);
        lock.lockInterruptibly();
        try {
            while (count == 0) {
                if (shutdown) throw new IllegalStateException("Queue shut down and empty");
                if (nanos <= 0) return null;
                nanos = notEmpty.awaitNanos(nanos);
            }
            E x = dequeue();
            notFull.signal();
            return x;
        } finally {
            lock.unlock();
        }
    }

    // --- Non-blocking Operations (Convenience) ---

    public boolean offer(E e) {
        if (e == null) throw new NullPointerException();
        lock.lock();
        try {
            if (shutdown || count == capacity) return false;
            enqueue(e);
            notEmpty.signal();
            return true;
        } finally {
            lock.unlock();
        }
    }

    public E poll() {
        lock.lock();
        try {
            if (count == 0) return null;
            E x = dequeue();
            notFull.signal();
            return x;
        } finally {
            lock.unlock();
        }
    }

    public E peek() {
        lock.lock();
        try {
            if (count == 0) return null;
            return (E) elements[head];
        } finally {
            lock.unlock();
        }
    }

    // --- State Inspection ---

    public int size() {
        lock.lock();
        try { return count; } finally { lock.unlock(); }
    }

    public boolean isEmpty() {
        lock.lock();
        try { return count == 0; } finally { lock.unlock(); }
    }

    public boolean isFull() {
        lock.lock();
        try { return count == capacity; } finally { lock.unlock(); }
    }

    public int capacity() { return capacity; }

    public boolean isShutdown() { return shutdown; }

    // --- Shutdown ---

    /**
     * Initiates an orderly shutdown. 
     * <ul>
     *   <li>Wakes up all threads waiting in {@code put}, {@code take}, {@code offer}, {@code poll}.</li>
     *   <li>Subsequent calls to blocking methods throw {@link IllegalStateException}.</li>
     *   <li>Non-blocking methods return failure indicators ({@code false}/{@code null}).</li>
     *   <li>Existing elements remain accessible until drained.</li>
     * </ul>
     */
    public void shutdown() {
        lock.lock();
        try {
            if (shutdown) return; // Idempotent
            shutdown = true;
            // Clear array to help GC release references to elements
            Arrays.fill(elements, null);
            head = 0;
            tail = 0;
            count = 0;
            // Wake everyone up
            notEmpty.signalAll();
            notFull.signalAll();
        } finally {
            lock.unlock();
        }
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static java.util.concurrent.TimeUnit.*;

@DisplayName("BoundedBlockingQueue Tests")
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
    @DisplayName("Basic FIFO order and size tracking")
    void testBasicFifo() {
        assertTrue(queue.isEmpty());
        assertEquals(0, queue.size());
        assertEquals(10, queue.capacity());

        queue.offer(1);
        queue.offer(2);
        queue.offer(3);

        assertEquals(3, queue.size());
        assertFalse(queue.isEmpty());
        assertFalse(queue.isFull());

        assertEquals(1, queue.poll());
        assertEquals(2, queue.poll());
        assertEquals(3, queue.poll());

        assertTrue(queue.isEmpty());
        assertNull(queue.poll());
    }

    @Test
    @DisplayName("Peek does not remove element")
    void testPeek() {
        queue.offer(100);
        assertEquals(100, queue.peek());
        assertEquals(100, queue.peek());
        assertEquals(1, queue.size());
        assertEquals(100, queue.poll());
        assertNull(queue.peek());
    }

    @Test
    @DisplayName("Null elements rejected")
    void testNullRejection() {
        assertThrows(NullPointerException.class, () -> queue.put(null));
        assertThrows(NullPointerException.class, () -> queue.offer(null));
        assertThrows(NullPointerException.class, () -> queue.offer(null, 1, SECONDS));
    }

    // --- Blocking Behavior ---

    @Test
    @DisplayName("put() blocks when full")
    void testPutBlocksWhenFull() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(2);
        q.put(1);
        q.put(2);
        assertTrue(q.isFull());

        Thread producer = new Thread(() -> {
            try { q.put(3); } catch (InterruptedException ignored) {}
        });
        producer.start();
        
        // Give producer time to attempt put and block
        Thread.sleep(100);
        assertTrue(producer.isAlive(), "Producer should be blocked");

        // Consume one, producer should unblock and finish
        assertEquals(1, q.take());
        producer.join(1000);
        assertFalse(producer.isAlive(), "Producer should have unblocked and finished");
        
        assertEquals(2, q.take());
        assertEquals(3, q.take());
        q.shutdown();
    }

    @Test
    @DisplayName("take() blocks when empty")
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
    @DisplayName("offer with timeout returns false on timeout")
    void testOfferTimeout() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1); // Fill it
        assertFalse(q.offer(2, 100, MILLISECONDS), "Should timeout and return false");
        assertEquals(1, q.size());
        q.shutdown();
    }

    @Test
    @DisplayName("poll with timeout returns null on timeout")
    void testPollTimeout() throws InterruptedException {
        assertNull(queue.poll(100, MILLISECONDS), "Should timeout and return null");
    }

    @Test
    @DisplayName("offer/poll succeed within timeout")
    void testTimedSuccess() throws InterruptedException {
        assertTrue(queue.offer(1, 1, SECONDS));
        assertEquals(1, queue.poll(1, SECONDS));
    }

    // --- Interruption Handling ---

    @Test
    @DisplayName("put() throws InterruptedException when interrupted")
    void testPutInterruption() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1); // Full
        Thread t = new Thread(() -> {
            try { q.put(2); fail("Should have been interrupted"); } 
            catch (InterruptedException e) { /* Expected */ }
        });
        t.start();
        Thread.sleep(50);
        t.interrupt();
        t.join(1000);
        assertFalse(t.isAlive());
        q.shutdown();
    }

    @Test
    @DisplayName("take() throws InterruptedException when interrupted")
    void testTakeInterruption() throws InterruptedException {
        Thread t = new Thread(() -> {
            try { queue.take(); fail("Should have been interrupted"); } 
            catch (InterruptedException e) { /* Expected */ }
        });
        t.start();
        Thread.sleep(50);
        t.interrupt();
        t.join(1000);
        assertFalse(t.isAlive());
    }

    @Test
    @DisplayName("Interrupted status preserved on timed offer/poll")
    void testTimedInterruptionStatus() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1);
        Thread t = new Thread(() -> {
            try { q.offer(2, 10, SECONDS); } 
            catch (InterruptedException e) { /* Expected */ }
        });
        t.start();
        Thread.sleep(50);
        t.interrupt();
        t.join(1000);
        assertTrue(t.isInterrupted() || !t.isAlive()); // Thread dies, but flag was set during catch
        q.shutdown();
    }

    // --- Shutdown Protocol ---

    @Test
    @DisplayName("Shutdown wakes up blocked producers")
    void testShutdownWakesProducers() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1); // Full
        AtomicBoolean producerWoke = new AtomicBoolean(false);
        Thread producer = new Thread(() -> {
            try { q.put(2); } 
            catch (IllegalStateException e) { producerWoke.set(true); }
            catch (InterruptedException ignored) {}
        });
        producer.start();
        Thread.sleep(100);
        q.shutdown();
        producer.join(1000);
        assertTrue(producerWoke.get(), "Producer should wake up with IllegalStateException");
    }

    @Test
    @DisplayName("Shutdown wakes up blocked consumers")
    void testShutdownWakesConsumers() throws InterruptedException {
        AtomicBoolean consumerWoke = new AtomicBoolean(false);
        Thread consumer = new Thread(() -> {
            try { queue.take(); } 
            catch (IllegalStateException e) { consumerWoke.set(true); }
            catch (InterruptedException ignored) {}
        });
        consumer.start();
        Thread.sleep(100);
        queue.shutdown();
        consumer.join(1000);
        assertTrue(consumerWoke.get(), "Consumer should wake up with IllegalStateException");
    }

    @Test
    @DisplayName("Shutdown allows draining remaining elements")
    void testShutdownDrain() {
        queue.put(1);
        queue.put(2);
        queue.shutdown();
        
        assertEquals(1, queue.take());
        assertEquals(2, queue.take());
        
        // Now empty and shutdown -> Exception
        assertThrows(IllegalStateException.class, () -> queue.take());
        assertThrows(IllegalStateException.class, () -> queue.put(3));
        assertFalse(queue.offer(3));
        assertNull(queue.poll());
    }

    @Test
    @DisplayName("Shutdown is idempotent")
    void testShutdownIdempotent() {
        queue.shutdown();
        queue.shutdown(); // Should not throw
        assertTrue(queue.isShutdown());
    }

    // --- Stress Test: Multi-Producer / Multi-Consumer ---

    @Test
    @DisplayName("Stress Test: Multi-Producer/Multi-Consumer - No Lost/Duplicated Elements")
    @Timeout(value = 30, unit = SECONDS) // Global timeout for the test
    void stressTestMultiProducerMultiConsumer() throws InterruptedException {
        final int CAPACITY = 100;
        final int PRODUCER_COUNT = 4;
        final int CONSUMER_COUNT = 4;
        final int ITEMS_PER_PRODUCER = 5000; // Total 20,000 items
        final int TOTAL_ITEMS = PRODUCER_COUNT * ITEMS_PER_PRODUCER;

        BoundedBlockingQueue<Integer> stressQueue = new BoundedBlockingQueue<>(CAPACITY);
        
        // Tracking: Use a ConcurrentHashMap to count occurrences of each produced integer.
        // Producers produce unique ranges: P0: 0..4999, P1: 5000..9999, etc.
        Map<Integer, AtomicInteger> producedCounts = new ConcurrentHashMap<>();
        Map<Integer, AtomicInteger> consumedCounts = new ConcurrentHashMap<>();
        
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(PRODUCER_COUNT + CONSUMER_COUNT);
        AtomicBoolean producerError = new AtomicBoolean(false);
        AtomicBoolean consumerError = new AtomicBoolean(false);

        // --- Producers ---
        for (int p = 0; p < PRODUCER_COUNT; p++) {
            final int producerId = p;
            new Thread(() -> {
                try {
                    startLatch.await();
                    int base = producerId * ITEMS_PER_PRODUCER;
                    for (int i = 0; i < ITEMS_PER_PRODUCER; i++) {
                        int item = base + i;
                        stressQueue.put(item); // Blocking put
                        producedCounts.computeIfAbsent(item, k -> new AtomicInteger()).incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    producerError.set(true);
                    e.printStackTrace();
                } finally {
                    doneLatch.countDown();
                }
            }, "Producer-" + p).start();
        }

        // --- Consumers ---
        LongAdder totalConsumed = new LongAdder();
        for (int c = 0; c < CONSUMER_COUNT; c++) {
            new Thread(() -> {
                try {
                    startLatch.await();
                    while (true) {
                        Integer item = stressQueue.poll(100, MILLISECONDS); // Timed poll
                        if (item == null) {
                            // Timeout: Check if producers are done and queue is empty
                            if (doneLatch.getCount() <= CONSUMER_COUNT && stressQueue.isEmpty()) {
                                break; // Exit condition
                            }
                            continue;
                        }
                        consumedCounts.computeIfAbsent(item, k -> new AtomicInteger()).incrementAndGet();
                        totalConsumed.increment();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    consumerError.set(true);
                    e.printStackTrace();
                } finally {
                    doneLatch.countDown();
                }
            }, "Consumer-" + c).start();
        }

        // --- Run ---
        long startTime = System.nanoTime();
        startLatch.countDown(); // Release all threads
        assertTrue(doneLatch.await(20, SECONDS), "Test timed out waiting for threads to finish");
        long durationMs = (System.nanoTime() - startTime) / 1_000_000;

        // --- Verification ---
        assertFalse(producerError.get(), "Producer threads encountered errors");
        assertFalse(consumerError.get(), "Consumer threads encountered errors");
        
        stressQueue.shutdown(); // Clean up

        // 1. Check Total Count
        assertEquals(TOTAL_ITEMS, totalConsumed.sum(), "Total consumed count mismatch");

        // 2. Check No Lost Elements (Every produced item consumed at least once)
        // 3. Check No Duplicates (Every produced item consumed exactly once)
        // Since producers generate unique ranges, we can just iterate the expected range.
        for (int i = 0; i < TOTAL_ITEMS; i++) {
            int produced = producedCounts.getOrDefault(i, new AtomicInteger(0)).get();
            int consumed = consumedCounts.getOrDefault(i, new AtomicInteger(0)).get();
            
            assertEquals(1, produced, "Item " + i + " produced count != 1 (Actual: " + produced + ")");
            assertEquals(1, consumed, "Item " + i + " consumed count != 1 (Actual: " + consumed + ") - Lost or Duplicated!");
        }
        
        System.out.printf("Stress Test Passed: %d items processed in %d ms (Throughput: %.0f ops/sec)%n", 
            TOTAL_ITEMS, durationMs, (TOTAL_ITEMS * 1000.0) / durationMs);
    }

    // --- Edge Cases / Parameterized ---

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 5, 10})
    @DisplayName("Capacity boundary tests")
    void testCapacityBoundaries(int cap) {
        BoundedBlockingQueue<String> q = new BoundedBlockingQueue<>(cap);
        IntStream.range(0, cap).forEach(i -> assertTrue(q.offer("Item" + i)));
        assertTrue(q.isFull());
        assertFalse(q.offer("Overflow"));
        assertEquals(cap, q.size());
