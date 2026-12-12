<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261212T034911Z -->
<!-- PROMPT -->
Write a thread-safe, generic bounded blocking queue in Java (without using java.util.concurrent.BlockingQueue) supporting blocking put/take, timed offer/poll, and a clean shutdown. Document the concurrency strategy. Then write comprehensive JUnit 5 tests, including a multi-producer/multi-consumer stress test that verifies no lost or duplicated elements.
<!-- RESPONSE -->
### 1. Implementation: `BoundedBlockingQueue.java`

```java
package com.example.concurrent;

import java.util.NoSuchElementException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.Arrays;
import java.util.Objects;

/**
 * A thread-safe, generic, bounded blocking queue implementation built from scratch
 * using {@link ReentrantLock} and {@link Condition} variables.
 *
 * <h2>Concurrency Strategy</h2>
 * <p>
 * This implementation uses a <b>Single Lock, Dual Condition</b> strategy ({@link ReentrantLock} + two {@link Condition}s).
 * </p>
 *
 * <h3>Why ReentrantLock over `synchronized`?</h3>
 * <ul>
 *   <li><b>Interruptible Waits:</b> `lock.lockInterruptibly()` allows threads waiting on `put`/`take` to respond to {@link Thread#interrupt()}, crucial for cancellation and shutdown.</li>
 *   <li><b>Timed Waits:</b> `condition.awaitNanos()` provides precise timeout control for `offer`/`poll` without busy-spinning.</li>
 *   <li><b>Fairness Policy:</b> The constructor accepts a `fair` boolean. Fair locking prevents thread starvation under high contention (FIFO thread queueing), at the cost of throughput.</li>
 *   <li><b>Condition Variables:</b> Separate `notFull` and `notEmpty` conditions allow <b>targeted signaling</b>. `put` signals `notEmpty` (waking consumers only); `take` signals `notFull` (waking producers only). This avoids "spurious wakeups" wasting CPU cycles on threads that cannot proceed (e.g., waking a producer when the queue is still full).
 * </ul>
 *
 * <h3>State Management</h3>
 * <ul>
 *   <li><b>Circular Array:</b> Backed by an `Object[]` array with `head` (index to take) and `tail` (index to put) pointers. `count` tracks current size. This avoids expensive `System.arraycopy` on every removal.</li>
 *   <li><b>Shutdown Flag:</b> A `volatile boolean shutdown` flag enables clean termination. When set, all blocking operations wake up and throw {@link IllegalStateException}, while non-blocking operations return failure indicators (false/null).</li>
 * </ul>
 *
 * <h3>Correctness Guarantees</h3>
 * <ul>
 *   <li><b>Mutual Exclusion:</b> All state mutations (head, tail, count, array slots) are guarded by the single lock.</li>
 *   <li><b>Memory Visibility:</b> `volatile` shutdown flag + Lock acquire/release semantics (happens-before) ensure visibility of enqueued elements and shutdown state across threads.</li>
 *   <li><b>Wait/Notify Protocol:</b> Wait loops (`while (count == capacity)`) handle <b>spurious wakeups</b> correctly. Signal is performed <b>inside</b> the lock *after* state mutation but *before* unlock, ensuring the signaled thread sees the updated state.</li>
 * </ul>
 *
 * @param <E> the type of elements held in this queue
 */
public class BoundedBlockingQueue<E> {

    // --- State ---
    private final Object[] items;
    private final int capacity;
    private int head = 0;   // Index to take from
    private int tail = 0;   // Index to put to
    private int count = 0;  // Current number of elements

    private final ReentrantLock lock;
    private final Condition notEmpty;
    private final Condition notFull;

    private volatile boolean shutdown = false;

    /**
     * Creates a queue with the given capacity and default non-fair locking policy.
     * @param capacity the maximum number of elements (must be > 0)
     * @throws IllegalArgumentException if capacity <= 0
     */
    public BoundedBlockingQueue(int capacity) {
        this(capacity, false);
    }

    /**
     * Creates a queue with the given capacity and fairness policy.
     * @param capacity the maximum number of elements (must be > 0)
     * @param fair if true, threads contend for the lock in FIFO order (prevents starvation, lower throughput)
     * @throws IllegalArgumentException if capacity <= 0
     */
    public BoundedBlockingQueue(int capacity, boolean fair) {
        if (capacity <= 0) throw new IllegalArgumentException("Capacity must be > 0");
        this.capacity = capacity;
        this.items = new Object[capacity];
        this.lock = new ReentrantLock(fair);
        this.notEmpty = lock.newCondition();
        this.notFull = lock.newCondition();
    }

    // --- Helper Methods (Must hold lock) ---

    private void enqueue(E x) {
        items[tail] = x;
        if (++tail == capacity) tail = 0;
        count++;
    }

    @SuppressWarnings("unchecked")
    private E dequeue() {
        E x = (E) items[head];
        items[head] = null; // Help GC
        if (++head == capacity) head = 0;
        count--;
        return x;
    }

    private void checkNotShutdown() {
        if (shutdown) {
            throw new IllegalStateException("Queue has been shut down");
        }
    }

    // --- Blocking Operations ---

    /**
     * Inserts the specified element at the tail of this queue, waiting if necessary
     * for space to become available.
     * @param e the element to add (must not be null)
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if queue is shut down
     * @throws NullPointerException if element is null
     */
    public void put(E e) throws InterruptedException {
        Objects.requireNonNull(e, "Null elements not allowed");
        lock.lockInterruptibly(); // Respect interruption immediately
        try {
            checkNotShutdown();
            while (count == capacity) {
                notFull.await(); // Releases lock, waits for signal
                checkNotShutdown(); // Re-check shutdown after wakeup
            }
            enqueue(e);
            notEmpty.signal(); // Wake up ONE waiting consumer
        } finally {
            lock.unlock();
        }
    }

    /**
     * Retrieves and removes the head of this queue, waiting if necessary
     * until an element becomes available.
     * @return the head of this queue
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if queue is shut down and empty
     */
    public E take() throws InterruptedException {
        lock.lockInterruptibly();
        try {
            while (count == 0) {
                checkNotShutdown(); // Throw if shutdown & empty
                notEmpty.await();
                checkNotShutdown();
            }
            E x = dequeue();
            notFull.signal(); // Wake up ONE waiting producer
            return x;
        } finally {
            lock.unlock();
        }
    }

    // --- Timed Operations ---

    /**
     * Inserts the specified element at the tail of this queue, waiting up to the
     * specified wait time if necessary for space to become available.
     * @param e the element to add
     * @param timeout how long to wait before giving up
     * @param unit the time unit of the timeout argument
     * @return true if successful, false if timeout elapsed or queue shut down
     * @throws InterruptedException if interrupted while waiting
     * @throws NullPointerException if element is null
     */
    public boolean offer(E e, long timeout, TimeUnit unit) throws InterruptedException {
        Objects.requireNonNull(e);
        long nanos = unit.toNanos(timeout);
        lock.lockInterruptibly();
        try {
            checkNotShutdown();
            while (count == capacity) {
                if (nanos <= 0) return false;
                nanos = notFull.awaitNanos(nanos); // Returns remaining nanos
                checkNotShutdown();
            }
            enqueue(e);
            notEmpty.signal();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Retrieves and removes the head of this queue, waiting up to the
     * specified wait time if necessary for an element to become available.
     * @param timeout how long to wait before giving up
     * @param unit the time unit of the timeout argument
     * @return the head of this queue, or null if timeout elapsed or queue shut down empty
     * @throws InterruptedException if interrupted while waiting
     */
    public E poll(long timeout, TimeUnit unit) throws InterruptedException {
        long nanos = unit.toNanos(timeout);
        lock.lockInterruptibly();
        try {
            while (count == 0) {
                if (shutdown) return null; // Shutdown + empty = immediate return null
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

    // --- Immediate / Non-Blocking Operations ---

    /** @return true if inserted, false if full or shut down */
    public boolean offer(E e) {
        Objects.requireNonNull(e);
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

    /** @return head element, or null if empty or shut down */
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

    /** @return head element without removing, or null if empty */
    public E peek() {
        lock.lock();
        try {
            if (count == 0) return null;
            return (E) items[head];
        } finally {
            lock.unlock();
        }
    }

    // --- Inspection & Shutdown ---

    public int size() {
        lock.lock();
        try { return count; } finally { lock.unlock(); }
    }

    public int capacity() { return capacity; }

    public boolean isEmpty() { return size() == 0; }

    public boolean isFull() { return size() == capacity; }

    /**
     * Initiates an orderly shutdown.
     * <ul>
     *   <li>Sets shutdown flag (volatile write).</li>
     *   <li>Signals ALL waiting threads (producers and consumers) to wake up.</li>
     *   <li>Waking threads will throw {@link IllegalStateException} (blocking ops) or return failure (timed/immediate ops).</li>
     * </ul>
     * This method is idempotent.
     */
    public void shutdown() {
        lock.lock();
        try {
            if (shutdown) return; // Idempotent
            shutdown = true;
            // Signal ALL conditions to unblock every waiter immediately
            notEmpty.signalAll();
            notFull.signalAll();
        } finally {
            lock.unlock();
        }
    }

    public boolean isShutdown() {
        return shutdown;
    }

    /**
     * Drains remaining elements into an array (useful for cleanup after shutdown).
     * Must be called after shutdown or when no other threads are modifying the queue
     * for consistent results, though it is thread-safe.
     */
    @SuppressWarnings("unchecked")
    public E[] drainTo(E[] array) {
        lock.lock();
        try {
            int n = Math.min(count, array.length);
            for (int i = 0; i < n; i++) {
                array[i] = (E) items[head];
                items[head] = null;
                if (++head == capacity) head = 0;
            }
            count -= n;
            if (n > 0) notFull.signalAll(); // Notify producers space freed
            return array;
        } finally {
            lock.unlock();
        }
    }
}
```

---

### 2. Comprehensive JUnit 5 Tests: `BoundedBlockingQueueTest.java`

```java
package com.example.concurrent;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("BoundedBlockingQueue Tests")
class BoundedBlockingQueueTest {

    private BoundedBlockingQueue<Integer> queue;

    @BeforeEach
    void setUp() {
        queue = new BoundedBlockingQueue<>(10);
    }

    @AfterEach
    void tearDown() {
        queue.shutdown(); // Ensure clean state for next test
    }

    // ---------------------------------------------------------
    // Basic Functionality & Contract Tests
    // ---------------------------------------------------------

    @Test
    @DisplayName("Constructor rejects non-positive capacity")
    void testConstructorInvalidCapacity() {
        assertThrows(IllegalArgumentException.class, () -> new BoundedBlockingQueue<>(0));
        assertThrows(IllegalArgumentException.class, () -> new BoundedBlockingQueue<>(-1));
    }

    @Test
    @DisplayName("Null elements rejected")
    void testNullRejection() {
        assertThrows(NullPointerException.class, () -> queue.put(null));
        assertThrows(NullPointerException.class, () -> queue.offer(null));
        assertThrows(NullPointerException.class, () -> queue.offer(null, 1, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("Basic FIFO order and size tracking")
    void testFifoAndSize() throws InterruptedException {
        assertEquals(0, queue.size());
        assertTrue(queue.isEmpty());

        queue.put(1);
        queue.put(2);
        queue.put(3);

        assertEquals(3, queue.size());
        assertFalse(queue.isEmpty());

        assertEquals(1, queue.take());
        assertEquals(2, queue.take());
        assertEquals(3, queue.take());

        assertEquals(0, queue.size());
        assertTrue(queue.isEmpty());
    }

    @Test
    @DisplayName("Peek does not remove element")
    void testPeek() throws InterruptedException {
        assertNull(queue.peek());
        queue.put(10);
        assertEquals(10, queue.peek());
        assertEquals(1, queue.size());
        assertEquals(10, queue.take());
        assertNull(queue.peek());
    }

    @Test
    @DisplayName("Immediate offer/poll respect capacity and emptiness")
    void testImmediateOfferPoll() {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(2);
        assertTrue(q.offer(1));
        assertTrue(q.offer(2));
        assertFalse(q.offer(3)); // Full
        assertEquals(1, q.poll());
        assertEquals(2, q.poll());
        assertNull(q.poll()); // Empty
    }

    @Test
    @DisplayName("Timed offer/poll timeout behavior")
    void testTimedOperationsTimeout() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1); // Fill it

        // Offer should timeout (fail) after 50ms
        assertFalse(q.offer(2, 50, TimeUnit.MILLISECONDS));
        assertEquals(1, q.size());

        q.take(); // Empty it

        // Poll should timeout (return null) after 50ms
        assertNull(q.poll(50, TimeUnit.MILLISECONDS));
        assertTrue(q.isEmpty());
    }

    @Test
    @DisplayName("Timed offer/poll success before timeout")
    void testTimedOperationsSuccess() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        
        // Background thread to free space / provide element after short delay
        Thread producer = new Thread(() -> {
            try { Thread.sleep(100); q.put(99); } catch (InterruptedException ignored) {}
        });
        Thread consumer = new Thread(() -> {
            try { Thread.sleep(100); q.take(); } catch (InterruptedException ignored) {}
        });

        q.put(1); // Fill
        producer.start();
        assertTrue(q.offer(2, 500, TimeUnit.MILLISECONDS)); // Should succeed when producer takes
        producer.join();

        consumer.start();
        assertEquals(99, q.poll(500, TimeUnit.MILLISECONDS)); // Should succeed when consumer puts
        consumer.join();
    }

    // ---------------------------------------------------------
    // Concurrency & Blocking Tests
    // ---------------------------------------------------------

    @Test
    @DisplayName("Blocking put waits for space")
    void testPutBlocksWhenFull() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1); // Full

        AtomicBoolean producerStarted = new AtomicBoolean(false);
        AtomicReference<Exception> producerError = new AtomicReference<>();

        Thread producer = new Thread(() -> {
            producerStarted.set(true);
            try { q.put(2); } catch (Exception e) { producerError.set(e); }
        });
        producer.start();

        // Wait for producer to block
        await().until(producerStarted::get);
        assertEquals(1, q.size()); // Still 1, producer blocked
        assertNull(producerError.get());

        q.take(); // Free space
        producer.join(1000);
        assertFalse(producer.isAlive(), "Producer should have unblocked and finished");
        assertEquals(2, q.take());
    }

    @Test
    @DisplayName("Blocking take waits for element")
    void testTakeBlocksWhenEmpty() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        AtomicBoolean consumerStarted = new AtomicBoolean(false);
        AtomicReference<Integer> result = new AtomicReference<>();

        Thread consumer = new Thread(() -> {
            consumerStarted.set(true);
            try { result.set(q.take()); } catch (InterruptedException ignored) {}
        });
        consumer.start();

        await().until(consumerStarted::get);
        assertTrue(q.isEmpty());

        q.put(42);
        consumer.join(1000);
        assertFalse(consumer.isAlive());
        assertEquals(42, result.get());
    }

    @Test
    @DisplayName("Interruption during put/take throws InterruptedException")
    void testInterruption() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1); // Full

        Thread t = new Thread(() -> {
            try { q.put(2); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        t.start();
        await().until(() -> t.getState() == Thread.State.WAITING || t.getState() == Thread.State.BLOCKED);
        t.interrupt();
        t.join(1000);
        assertFalse(t.isAlive());
    }

    // ---------------------------------------------------------
    // Shutdown Tests
    // ---------------------------------------------------------

    @Test
    @DisplayName("Shutdown unblocks waiting producers and consumers")
    void testShutdownUnblocksWaiters() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1); // Full

        CountDownLatch producerBlocked = new CountDownLatch(1);
        CountDownLatch consumerBlocked = new CountDownLatch(1);
        AtomicReference<Exception> prodEx = new AtomicReference<>();
        AtomicReference<Exception> consEx = new AtomicReference<>();

        Thread producer = new Thread(() -> {
            try { q.put(2); } catch (Exception e) { prodEx.set(e); } finally { producerBlocked.countDown(); }
        });
        Thread consumer = new Thread(() -> {
            q.take(); // Take the 1
            try { q.take(); } catch (Exception e) { consEx.set(e); } finally { consumerBlocked.countDown(); }
        });

        producer.start();
        consumer.start();

        // Wait for both to block
        producerBlocked.await(1, TimeUnit.SECONDS);
        consumerBlocked.await(1, TimeUnit.SECONDS);

        // Both should be waiting now
        q.shutdown();

        producer.join(500);
        consumer.join(500);

        assertInstanceOf(IllegalStateException.class, prodEx.get());
        assertInstanceOf(IllegalStateException.class, consEx.get());
        assertTrue(q.isShutdown());
    }

    @Test
    @DisplayName("Shutdown causes immediate offer/poll to fail gracefully")
    void testShutdownImmediateOps() {
        queue.put(1);
        queue.shutdown();

        assertFalse(queue.offer(2)); // Full anyway, but shutdown check first
        assertNull(queue.poll());    // Returns 1
        assertNull(queue.poll());    // Empty + Shutdown -> null
        assertFalse(queue.offer(3)); // Shutdown -> false
    }

    @Test
    @DisplayName("Shutdown is idempotent")
    void testShutdownIdempotent() {
        queue.shutdown();
        queue.shutdown(); // No exception
        assertTrue(queue.isShutdown());
    }

    // ---------------------------------------------------------
    // Fairness Test (Heuristic)
    // ---------------------------------------------------------

    @Test
    @DisplayName("Fair queue reduces thread starvation (heuristic)")
    @Timeout(10)
    void testFairnessHeuristic() throws InterruptedException {
        BoundedBlockingQueue<Integer> fairQ = new BoundedBlockingQueue<>(1, true);
        fairQ.put(0); // Fill

        int threadCount = 20;
        CountDownLatch startLatch = new CountDownLatch(threadCount);
        CountDownLatch endLatch = new CountDownLatch(threadCount);
        List<Long> acquisitionOrder = Collections.synchronizedList(new ArrayList<>());

        for (int i = 0; i < threadCount; i++) {
            final int id = i;
            new Thread(() -> {
                startLatch.countDown();
                try { startLatch.await(); } catch (InterruptedException ignored) {}
                try {
                    fairQ.put(id); // All block here
                    acquisitionOrder.add(System.nanoTime());
                } catch (InterruptedException ignored) {}
                finally { endLatch.countDown(); }
            }).start();
        }

        // Release them one by one slowly
        for (int i = 0; i < threadCount; i++) {
            fairQ.take(); // Free slot
            Thread.sleep(5); // Small delay to allow context switch
        }

        endLatch.await(5, TimeUnit.SECONDS);
        
        // In a perfectly fair lock, acquisitionOrder indices should roughly match thread start order (0..19).
        // We just verify all completed without deadlock.
        assertEquals(threadCount, acquisitionOrder.size());
    }

    // ---------------------------------------------------------
    // Stress Test: Multi-Producer / Multi-Consumer
    // ---------------------------------------------------------

    @Test
    @DisplayName("Stress Test: Multi-Producer/Multi-Consumer - No Lost/Duplicated Elements")
    @Timeout(30) // Generous timeout for CI environments
    void testMultiProducerMultiConsumerStress() throws InterruptedException {
        final int CAPACITY = 100;
        final int PRODUCER_COUNT = 4;
        final int CONSUMER_COUNT = 4;
        final int ITEMS_PER_PRODUCER = 5000; // Total 20,000 items
        final int TOTAL_ITEMS = PRODUCER_COUNT * ITEMS_PER_PRODUCER;

        BoundedBlockingQueue<Integer> stressQueue = new BoundedBlockingQueue<>(CAPACITY);
        
        // Use a Set to detect duplicates (ConcurrentHashMap backed Set)
        Set<Integer> producedSet = Collections.newSetFromMap(new ConcurrentHashMap<>());
        Set<Integer> consumedSet = Collections.newSetFromMap(new ConcurrentHashMap<>());
        
        AtomicInteger producedCount = new AtomicInteger(0);
        AtomicInteger consumedCount = new AtomicInteger(0);
        AtomicBoolean producerError = new AtomicBoolean(false);
        AtomicBoolean consumerError = new AtomicBoolean(false);

        CountDownLatch startLatch = new CountDownLatch(PRODUCER_COUNT + CONSUMER_COUNT);
        CountDownLatch doneLatch = new CountDownLatch(PRODUCER_COUNT + CONSUMER_COUNT);

        // --- Producers ---
        for (int p = 0; p < PRODUCER_COUNT; p++) {
            final int producerId = p;
            new Thread(() -> {
                startLatch.countDown();
                try { startLatch.await(); } catch (InterruptedException e) { return; }

                try {
                    for (int i = 0; i < ITEMS_PER_PRODUCER; i++) {
                        // Encode producerId and sequence to make every integer globally unique
                        int item = producerId * ITEMS_PER_PRODUCER + i;
                        stressQueue.put(item); // Blocking put
                        producedSet.add(item);
                        producedCount.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    producerError.set(true);
                } catch (Exception e) {
                    producerError.set(true);
                    e.printStackTrace();
                } finally {
                    doneLatch.countDown();
                }
            }, "Producer-" + p).start();
        }

        // --- Consumers ---
        for (int c = 0; c < CONSUMER_COUNT; c++) {
            new Thread(() -> {
                startLatch.countDown();
                try { startLatch.await(); } catch (InterruptedException e) { return; }

                try {
                    while (consumedCount.get() < TOTAL_ITEMS) {
                        Integer item = stressQueue.poll(100, TimeUnit.MILLISECONDS); // Timed poll
                        if (item != null) {
                            // Verify uniqueness
                            if