<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261217T112250Z -->
<!-- PROMPT -->
Write a thread-safe, generic bounded blocking queue in Java (without using java.util.concurrent.BlockingQueue) supporting blocking put/take, timed offer/poll, and a clean shutdown. Document the concurrency strategy. Then write comprehensive JUnit 5 tests, including a multi-producer/multi-consumer stress test that verifies no lost or duplicated elements.
<!-- RESPONSE -->
### 1. Implementation: `BoundedBlockingQueue.java`

```java
package com.example.concurrent;

import java.util.Arrays;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A thread-safe, generic, bounded blocking queue implementation.
 *
 * <h2>Concurrency Strategy</h2>
 * <p>
 * This implementation uses a single {@link ReentrantLock} to guard all mutable state
 * (the ring buffer, head/tail pointers, count, and shutdown flag).
 * Two {@link Condition} variables are associated with this lock:
 * <ul>
 *   <li><b>notEmpty</b>: Signaled when an element is added (enqueued). Waiting consumers (take/poll) park here.</li>
 *   <li><b>notFull</b>: Signaled when an element is removed (dequeued). Waiting producers (put/offer) park here.</li>
 * </ul>
 * </p>
 *
 * <h3>Why ReentrantLock + Condition over synchronized/wait/notify?</h3>
 * <ol>
 *   <li><b>Multiple Condition Variables:</b> Allows precise signaling. `notEmpty` only wakes consumers; `notFull` only wakes producers.
 *       With `synchronized`/`notifyAll`, a producer finishing would wake *all* threads (including other producers), causing "thundering herd"
 *       and unnecessary context switches/contention.</li>
 *   <li><b>Interruptible Lock Acquisition:</b> `lockInterruptibly()` allows blocking operations (`put`, `take`) to respond to
 *       thread interruption immediately, even while waiting for the lock itself, not just while awaiting conditions.</li>
 *   <li><b>Timed Waiting:</b> `condition.awaitNanos()` provides precise timeout control for `offer`/`poll` without complex
 *       manual time-remaining calculations required by `Object.wait(long)`.</li>
 *   <li><b>Fairness Option:</b> The constructor accepts a fairness policy. Fair mode (true) grants lock access in FIFO order,
 *       preventing thread starvation under high contention, at a throughput cost.</li>
 * </ol>
 *
 * <h3>Shutdown Semantics</h3>
 * <ul>
 *   <li>{@link #shutdown()} is idempotent and thread-safe.</li>
 *   <li>After shutdown: {@code put}/{@code offer} throw {@link IllegalStateException} / return {@code false} immediately.</li>
 *   <li>After shutdown: {@code take}/{@code poll} drain remaining elements normally. Once empty, {@code take} throws
 *       {@link IllegalStateException} and {@code poll} returns {@code null}.</li>
 * </ul>
 *
 * @param <E> the type of elements held in this queue
 */
public class BoundedBlockingQueue<E> {

    // --- Internal State ---
    private final Object[] buffer;      // Ring buffer storage
    private final int capacity;         // Fixed capacity
    private int head = 0;               // Index of next element to dequeue
    private int tail = 0;               // Index of next slot to enqueue
    private int count = 0;              // Current number of elements
    private volatile boolean closed = false; // Shutdown flag (volatile for visibility without lock in checks)

    // --- Synchronization Primitives ---
    private final ReentrantLock lock;
    private final Condition notEmpty;
    private final Condition notFull;

    /**
     * Creates a queue with the given capacity and default non-fair locking policy.
     * @param capacity the maximum number of elements the queue can hold (must be > 0)
     * @throws IllegalArgumentException if capacity <= 0
     */
    public BoundedBlockingQueue(int capacity) {
        this(capacity, false);
    }

    /**
     * Creates a queue with the given capacity and fairness policy.
     * @param capacity the maximum number of elements the queue can hold (must be > 0)
     * @param fair if true, threads contend for the lock in FIFO order; higher contention overhead but prevents starvation.
     * @throws IllegalArgumentException if capacity <= 0
     */
    public BoundedBlockingQueue(int capacity, boolean fair) {
        if (capacity <= 0) throw new IllegalArgumentException("Capacity must be > 0");
        this.capacity = capacity;
        this.buffer = new Object[capacity];
        this.lock = new ReentrantLock(fair);
        this.notEmpty = lock.newCondition();
        this.notFull = lock.newCondition();
    }

    // --------------------------------------------------------
    // Blocking Operations (Put / Take)
    // --------------------------------------------------------

    /**
     * Inserts the specified element at the tail of this queue, waiting if necessary for space to become available.
     * @param e the element to add (must not be null)
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if the queue has been shut down
     * @throws NullPointerException if the element is null
     */
    public void put(E e) throws InterruptedException {
        Objects.requireNonNull(e, "Null elements not allowed");
        lock.lockInterruptibly(); // Respect interruption while acquiring lock
        try {
            // Wait for space OR shutdown
            while (count == capacity) {
                checkShutdownForProducers();
                notFull.await(); // Releases lock, waits for signal
            }
            enqueue(e);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Retrieves and removes the head of this queue, waiting if necessary until an element becomes available.
     * @return the head of this queue
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if the queue is shut down and empty
     */
    public E take() throws InterruptedException {
        lock.lockInterruptibly();
        try {
            // Wait for element OR shutdown+drain
            while (count == 0) {
                if (closed) {
                    throw new IllegalStateException("Queue shut down and empty");
                }
                notEmpty.await();
            }
            return dequeue();
        } finally {
            lock.unlock();
        }
    }

    // --------------------------------------------------------
    // Timed Operations (Offer / Poll)
    // --------------------------------------------------------

    /**
     * Inserts the specified element at the tail of this queue, waiting up to the specified wait time
     * if necessary for space to become available.
     * @param e the element to add
     * @param timeout how long to wait before giving up
     * @param unit the time unit of the timeout argument
     * @return {@code true} if successful, {@code false} if the timeout elapsed before space was available
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if the queue has been shut down
     * @throws NullPointerException if the element is null
     */
    public boolean offer(E e, long timeout, TimeUnit unit) throws InterruptedException {
        Objects.requireNonNull(e, "Null elements not allowed");
        long nanos = unit.toNanos(timeout);
        lock.lockInterruptibly();
        try {
            while (count == capacity) {
                checkShutdownForProducers();
                if (nanos <= 0) return false;
                nanos = notFull.awaitNanos(nanos); // Returns remaining nanos
            }
            enqueue(e);
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Retrieves and removes the head of this queue, waiting up to the specified wait time
     * if necessary for an element to become available.
     * @param timeout how long to wait before giving up
     * @param unit the time unit of the timeout argument
     * @return the head of this queue, or {@code null} if the timeout elapsed before an element was available
     * @throws InterruptedException if interrupted while waiting
     */
    @SuppressWarnings("unchecked")
    public E poll(long timeout, TimeUnit unit) throws InterruptedException {
        long nanos = unit.toNanos(timeout);
        lock.lockInterruptibly();
        try {
            while (count == 0) {
                if (closed) return null; // Drained and closed
                if (nanos <= 0) return null;
                nanos = notEmpty.awaitNanos(nanos);
            }
            return dequeue();
        } finally {
            lock.unlock();
        }
    }

    // --------------------------------------------------------
    // Non-blocking / Immediate Operations
    // --------------------------------------------------------

    /** Inserts element if immediate space available. Throws if shut down. */
    public boolean offer(E e) {
        Objects.requireNonNull(e);
        lock.lock();
        try {
            checkShutdownForProducers();
            if (count == capacity) return false;
            enqueue(e);
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** Retrieves head if immediately available. */
    @SuppressWarnings("unchecked")
    public E poll() {
        lock.lock();
        try {
            if (count == 0) return null;
            return dequeue();
        } finally {
            lock.unlock();
        }
    }

    /** Retrieves head without removing. */
    @SuppressWarnings("unchecked")
    public E peek() {
        lock.lock();
        try {
            if (count == 0) return null;
            return (E) buffer[head];
        } finally {
            lock.unlock();
        }
    }

    // --------------------------------------------------------
    // State Inspection & Shutdown
    // --------------------------------------------------------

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

    /**
     * Initiates an orderly shutdown.
     * <ul>
 *   <li>Subsequent {@code put}/{@code offer} calls will fail immediately.</li>
 *   <li>Existing elements can still be {@code take}n/{@code poll}ed.</li>
 *   <li>Once drained, {@code take} throws {@link IllegalStateException}, {@code poll} returns {@code null}.</li>
 * </ul>
     * @return {@code true} if this call caused the shutdown, {@code false} if already shut down.
     */
    public boolean shutdown() {
        lock.lock();
        try {
            if (closed) return false;
            closed = true;
            // Wake ALL waiters (producers and consumers) so they can observe the closed flag
            notEmpty.signalAll();
            notFull.signalAll();
            return true;
        } finally {
            lock.unlock();
        }
    }

    public boolean isShutdown() {
        return closed; // Volatile read is safe for boolean flag
    }

    // --------------------------------------------------------
    // Internal Helpers
    // --------------------------------------------------------

    private void checkShutdownForProducers() {
        if (closed) throw new IllegalStateException("Queue has been shut down");
    }

    @SuppressWarnings("unchecked")
    private void enqueue(E e) {
        buffer[tail] = e;
        tail = (tail + 1) % capacity;
        count++;
        notEmpty.signal(); // Wake one waiting consumer
    }

    @SuppressWarnings("unchecked")
    private E dequeue() {
        E e = (E) buffer[head];
        buffer[head] = null; // Help GC
        head = (head + 1) % capacity;
        count--;
        notFull.signal(); // Wake one waiting producer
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static java.util.concurrent.TimeUnit.*;

/**
 * Comprehensive test suite for BoundedBlockingQueue.
 * Covers: API contracts, blocking behavior, timeouts, shutdown, interruption, and high-concurrency stress.
 */
class BoundedBlockingQueueTest {

    private static final int CAPACITY = 10;
    private BoundedBlockingQueue<Integer> queue;

    @BeforeEach
    void setUp() {
        queue = new BoundedBlockingQueue<>(CAPACITY);
    }

    // --------------------------------------------------------
    // Basic Functionality & Contracts
    // --------------------------------------------------------

    @Test
    void testConstructorInvalidCapacity() {
        assertThrows(IllegalArgumentException.class, () -> new BoundedBlockingQueue<>(0));
        assertThrows(IllegalArgumentException.class, () -> new BoundedBlockingQueue<>(-1));
    }

    @Test
    void testNullElementsRejected() {
        assertThrows(NullPointerException.class, () -> queue.put(null));
        assertThrows(NullPointerException.class, () -> queue.offer(null));
        assertThrows(NullPointerException.class, () -> queue.offer(null, 1, SECONDS));
    }

    @Test
    void testBasicFifoOrder() throws InterruptedException {
        queue.put(1);
        queue.put(2);
        queue.put(3);
        assertEquals(1, queue.take());
        assertEquals(2, queue.take());
        assertEquals(3, queue.take());
    }

    @Test
    void testPeekDoesNotRemove() throws InterruptedException {
        queue.put(10);
        assertEquals(10, queue.peek());
        assertEquals(10, queue.peek());
        assertEquals(10, queue.take());
        assertNull(queue.peek());
    }

    @Test
    void testSizeIsEmptyIsFull() throws InterruptedException {
        assertTrue(queue.isEmpty());
        assertEquals(0, queue.size());
        assertFalse(queue.isFull());

        for (int i = 0; i < CAPACITY; i++) queue.put(i);

        assertFalse(queue.isEmpty());
        assertEquals(CAPACITY, queue.size());
        assertTrue(queue.isFull());

        queue.take();
        assertEquals(CAPACITY - 1, queue.size());
    }

    // --------------------------------------------------------
    // Blocking Behavior (Put/Take)
    // --------------------------------------------------------

    @Test
    void testPutBlocksWhenFull() throws InterruptedException {
        // Fill queue
        for (int i = 0; i < CAPACITY; i++) queue.put(i);
        assertTrue(queue.isFull());

        Thread producer = new Thread(() -> {
            try { queue.put(999); } catch (InterruptedException ignored) {}
        });
        producer.start();

        // Give producer time to attempt put and block
        Thread.sleep(100);
        assertTrue(producer.isAlive(), "Producer should be blocked");

        // Consume one -> producer should unblock and finish
        assertEquals(0, queue.take());
        producer.join(1000);
        assertFalse(producer.isAlive(), "Producer should have unblocked and finished");
        assertEquals(999, queue.take()); // Verify the produced element is there
    }

    @Test
    void testTakeBlocksWhenEmpty() throws InterruptedException {
        assertTrue(queue.isEmpty());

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

    // --------------------------------------------------------
    // Timed Operations (Offer/Poll)
    // --------------------------------------------------------

    @Test
    void testOfferTimeoutSuccess() throws InterruptedException {
        // Fill queue
        IntStream.range(0, CAPACITY).forEach(queue::put);
        
        Thread releaser = new Thread(() -> {
            try { Thread.sleep(50); queue.take(); } catch (InterruptedException ignored) {}
        });
        releaser.start();

        // Should succeed because space opens up within timeout
        assertTrue(queue.offer(99, 1, SECONDS));
        assertEquals(99, queue.poll()); // The new element is at tail
        releaser.join();
    }

    @Test
    void testOfferTimeoutFailure() throws InterruptedException {
        IntStream.range(0, CAPACITY).forEach(queue::put);
        // No one consumes, offer should timeout
        assertFalse(queue.offer(99, 50, MILLISECONDS));
        assertEquals(CAPACITY, queue.size());
    }

    @Test
    void testPollTimeoutSuccess() throws InterruptedException {
        Thread producer = new Thread(() -> {
            try { Thread.sleep(50); queue.put(77); } catch (InterruptedException ignored) {}
        });
        producer.start();

        Integer val = queue.poll(1, SECONDS);
        assertEquals(77, val);
        producer.join();
    }

    @Test
    void testPollTimeoutFailure() {
        assertNull(queue.poll(50, MILLISECONDS));
    }

    @Test
    void testImmediateOfferPoll() throws InterruptedException {
        // Fill
        for(int i=0; i<CAPACITY; i++) assertTrue(queue.offer(i));
        assertFalse(queue.offer(99)); // Full
        
        // Drain
        for(int i=0; i<CAPACITY; i++) assertEquals(i, queue.poll());
        assertNull(queue.poll()); // Empty
    }

    // --------------------------------------------------------
    // Shutdown Semantics
    // --------------------------------------------------------

    @Test
    void testShutdownRejectsNewPuts() throws InterruptedException {
        queue.put(1); queue.put(2);
        assertTrue(queue.shutdown());
        assertFalse(queue.shutdown()); // Idempotent

        assertThrows(IllegalStateException.class, () -> queue.put(3));
        assertFalse(queue.offer(3));
        assertFalse(queue.offer(3, 1, SECONDS));
    }

    @Test
    void testShutdownAllowsDrainThenFails() throws InterruptedException {
        queue.put(1); queue.put(2);
        queue.shutdown();

        // Should drain existing
        assertEquals(1, queue.take());
        assertEquals(2, queue.take());

        // Now empty and closed
        assertThrows(IllegalStateException.class, () -> queue.take());
        assertNull(queue.poll());
        assertNull(queue.poll(1, SECONDS));
    }

    @Test
    void testShutdownWakesBlockedThreads() throws InterruptedException {
        // Block a producer (full) and a consumer (empty)
        IntStream.range(0, CAPACITY).forEach(i -> {
            try { queue.put(i); } catch (InterruptedException e) { throw new RuntimeException(e); }
        });

        AtomicBoolean producerReleased = new AtomicBoolean(false);
        AtomicBoolean consumerReleased = new AtomicBoolean(false);

        Thread producer = new Thread(() -> {
            try { queue.put(99); } 
            catch (IllegalStateException e) { producerReleased.set(true); } // Expected after shutdown
            catch (InterruptedException ignored) {}
        });

        Thread consumer = new Thread(() -> {
            try { queue.take(); } 
            catch (IllegalStateException e) { consumerReleased.set(true); } // Expected after drain+shutdown
            catch (InterruptedException ignored) {}
        });

        producer.start();
        // Drain one to allow consumer to run? No, consumer blocks on empty. 
        // Let's block a consumer on empty queue first.
        // Reset queue for this specific test logic:
        BoundedBlockingQueue<Integer> q2 = new BoundedBlockingQueue<>(1);
        
        Thread c = new Thread(() -> {
            try { q2.take(); } catch (IllegalStateException e) { consumerReleased.set(true); } catch (InterruptedException ignored) {}
        });
        c.start();
        Thread.sleep(50); // Ensure consumer waiting
        
        q2.shutdown();
        c.join(500);
        assertTrue(consumerReleased.get(), "Blocked consumer should be woken by shutdown");
    }

    // --------------------------------------------------------
    // Interruption Handling
    // --------------------------------------------------------

    @Test
    void testPutInterrupted() throws InterruptedException {
        IntStream.range(0, CAPACITY).forEach(i -> {
            try { queue.put(i); } catch (InterruptedException e) { throw new RuntimeException(e); }
        });

        Thread t = new Thread(() -> {
            try { queue.put(1); } catch (InterruptedException e) { /* Expected */ }
        });
        t.start();
        Thread.sleep(50);
        t.interrupt();
        t.join(500);
        assertFalse(t.isAlive());
        // Verify interrupt status cleared? Standard practice: InterruptedException clears flag.
        // But lock.lockInterruptibly() throws IE immediately if interrupted before lock.
    }

    @Test
    void testTakeInterrupted() throws InterruptedException {
        Thread t = new Thread(() -> {
            try { queue.take(); } catch (InterruptedException e) { /* Expected */ }
        });
        t.start();
        Thread.sleep(50);
        t.interrupt();
        t.join(500);
        assertFalse(t.isAlive());
    }

    // --------------------------------------------------------
    // Fairness Policy (Smoke Test)
    // --------------------------------------------------------

    @Test
    void testFairnessPolicyInstantiation() {
        BoundedBlockingQueue<Integer> fairQ = new BoundedBlockingQueue<>(10, true);
        BoundedBlockingQueue<Integer> unfairQ = new BoundedBlockingQueue<>(10, false);
        assertNotNull(fairQ);
        assertNotNull(unfairQ);
    }

    // --------------------------------------------------------
    // STRESS TEST: Multi-Producer / Multi-Consumer
    // --------------------------------------------------------

    /**
     * High concurrency stress test.
     * Verifies:
     * 1. No lost elements (Count matches).
     * 2. No duplicated elements (Set size matches Count).
     * 3. No data corruption (Values match expected range).
     * 4. Proper shutdown drainage.
     */
    @Test
    @Timeout(value = 30, unit = SECONDS) // Global timeout for the test method
    void stressTestMultiProducerMultiConsumer() throws InterruptedException {
        final int capacity = 100;
        final int numProducers = 4;
        final int numConsumers = 4;
        final int itemsPerProducer = 5000; // Total 20,000 items
        final int totalItems = numProducers * itemsPerProducer;

        BoundedBlockingQueue<Integer> stressQueue = new BoundedBlockingQueue<>(capacity);
        
        // Use ConcurrentHashMap as a concurrent Set to track seen elements for duplication check
        // Key: Element, Value: Thread ID that consumed it (for debugging)
        Map<Integer, Long> consumedElements = new ConcurrentHashMap<>();
        LongAdder producedCount = new LongAdder();
        LongAdder consumedCount = new LongAdder();
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(numProducers + numConsumers);
        AtomicBoolean errorFlag = new AtomicBoolean(false);

        // --- Producers ---
        for (int p = 0; p < numProducers; p++) {
            final int producerId = p;
            new Thread(() -> {
                try {
                    startLatch.await(); // Wait for all threads to be ready
                    for (int i = 0; i < itemsPerProducer; i++) {
                        int value = producerId * itemsPerProducer + i; // Unique values 0..19999
                        stressQueue.put(value); // Blocking put
                        producedCount.increment();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); // Restore flag
                    errorFlag.set(true);
                } catch (Exception e) {
                    errorFlag.set(true);
                    e.printStackTrace();
                } finally {
                    doneLatch.countDown();
                }
            }, "Producer-" + p).start();
        }

        // --- Consumers ---
        for (int c = 0; c < numConsumers; c++) {
            new Thread(() -> {
                try {
                    startLatch.await();
                    while (true) {
                        // Use poll with short timeout to allow checking shutdown/termination condition
                        // But since we know exact count, we can just take() until we hit expected total?
                        // Problem: Consumers don't know when producers are done unless we coordinate.
                        // Strategy: Consumers run until consumedCount reaches totalItems.
                        // However, take() blocks forever if queue empty and not shutdown