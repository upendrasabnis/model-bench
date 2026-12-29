<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261229T210319Z -->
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
 * A thread-safe, generic, bounded blocking queue implementation built on
 * {@link ReentrantLock} and {@link Condition} variables.
 *
 * <h2>Concurrency Strategy</h2>
 * This implementation uses a <b>Single Lock, Dual Condition</b> strategy:
 * <ul>
 *   <li><b>Lock:</b> A single {@link ReentrantLock} (`lock`) protects all mutable state
 *       ({@code head}, {@code tail}, {@code count}, {@code shutdown}, and the backing array).
 *       This ensures memory visibility and atomicity of compound actions (check-then-act).</li>
 *   <li><b>Conditions:</b> Two condition variables are used to avoid "spurious wakeup storms"
 *       inherent in {@code notifyAll()}:
 *       <ul>
 *         <li>{@code notEmpty}: Signaled when an element is added. Waiting consumers ({@code take}, {@code poll})
 *             park here.</li>
 *         <li>{@code notFull}: Signaled when an element is removed. Waiting producers ({@code put}, {@code offer})
 *             park here.</li>
 *       </ul>
 *       This allows <b>targeted signaling</b> ({@code signal()}) instead of broadcasting,
 *       significantly reducing context switching overhead under high contention.
 *   </li>
 *   <li><b>Circular Array:</b> Elements are stored in a fixed-size array {@code items}.
 *       {@code head} points to the next element to dequeue; {@code tail} points to the next free slot to enqueue.
 *       {@code count} tracks the current size (allows O(1) {@code size()} and distinguishes full/empty states
 *       where {@code head == tail}).</li>
 *   <li><b>Shutdown Protocol:</b> A volatile {@code shutdown} flag allows the queue to enter a terminal state.
 *       <ul>
 *         <li>Blocking operations ({@code put}, {@code take}) throw {@link IllegalStateException} if the queue
 *             is shutdown and empty (for take) or shutdown (for put).</li>
 *         <li>Waiting threads are unblocked via {@code signalAll()} on both conditions during shutdown.</li>
 *         <li>Non-blocking/timed operations return {@code false}/{@code null} immediately if shutdown.</li>
 *       </ul>
 *   </li>
 *   <li><b>Interruption Handling:</b> Blocking methods respond to thread interruption by throwing
 *       {@link InterruptedException}. The interrupted status is cleared by the JVM upon throw;
 *       callers should typically re-interrupt the thread ({@code Thread.currentThread().interrupt()})
 *       if they swallow the exception.</li>
 * </ul>
 *
 * @param <E> the type of elements held in this queue
 */
public class BoundedBlockingQueue<E> {

    // --- State ---
    private final Object[] items;
    private final int capacity;
    private int head = 0;
    private int tail = 0;
    private int count = 0;

    // --- Synchronization Primitives ---
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition notEmpty = lock.newCondition();
    private final Condition notFull = lock.newCondition();

    // --- Lifecycle ---
    private volatile boolean shutdown = false;

    /**
     * Constructs a queue with the given fixed capacity.
     *
     * @param capacity the maximum number of elements the queue can hold; must be > 0
     * @throws IllegalArgumentException if capacity <= 0
     */
    public BoundedBlockingQueue(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Capacity must be positive");
        }
        this.capacity = capacity;
        this.items = new Object[capacity];
    }

    // --- Helper Methods (Require Lock Held) ---

    private void enqueue(E e) {
        items[tail] = e;
        if (++tail == capacity) tail = 0;
        count++;
    }

    @SuppressWarnings("unchecked")
    private E dequeue() {
        E e = (E) items[head];
        items[head] = null; // Help GC
        if (++head == capacity) head = 0;
        count--;
        return e;
    }

    private void checkNotShutdown(String operation) {
        if (shutdown) {
            throw new IllegalStateException("Queue has been shut down, cannot " + operation);
        }
    }

    // --- Core Blocking Operations ---

    /**
     * Inserts the specified element at the tail of this queue, waiting if necessary
     * for space to become available.
     *
     * @param e the element to add
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if the queue has been shut down
     * @throws NullPointerException if the element is null
     */
    public void put(E e) throws InterruptedException {
        if (e == null) throw new NullPointerException("Elements cannot be null");
        lock.lockInterruptibly();
        try {
            checkNotShutdown("put");
            while (count == capacity) {
                notFull.await(); // Releases lock, waits for signal
                checkNotShutdown("put"); // Re-check shutdown after wakeup
            }
            enqueue(e);
            notEmpty.signal(); // Wake up one waiting consumer
        } finally {
            lock.unlock();
        }
    }

    /**
     * Retrieves and removes the head of this queue, waiting if necessary
     * until an element becomes available.
     *
     * @return the head of this queue
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if the queue has been shut down and is empty
     */
    public E take() throws InterruptedException {
        lock.lockInterruptibly();
        try {
            while (count == 0) {
                if (shutdown) {
                    throw new IllegalStateException("Queue shut down and empty");
                }
                notEmpty.await();
            }
            E e = dequeue();
            notFull.signal(); // Wake up one waiting producer
            return e;
        } finally {
            lock.unlock();
        }
    }

    // --- Timed Operations ---

    /**
     * Inserts the specified element at the tail of this queue, waiting up to the
     * specified wait time if necessary for space to become available.
     *
     * @param e the element to add
     * @param timeout how long to wait before giving up
     * @param unit the time unit of the timeout argument
     * @return {@code true} if successful, {@code false} if the waiting time elapsed
     *         before space was available, or if the queue is shut down
     * @throws InterruptedException if interrupted while waiting
     * @throws NullPointerException if the element is null
     */
    public boolean offer(E e, long timeout, TimeUnit unit) throws InterruptedException {
        if (e == null) throw new NullPointerException("Elements cannot be null");
        long nanos = unit.toNanos(timeout);
        lock.lockInterruptibly();
        try {
            if (shutdown) return false;
            while (count == capacity) {
                if (nanos <= 0) return false;
                nanos = notFull.awaitNanos(nanos);
                if (shutdown) return false;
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
     *
     * @param timeout how long to wait before giving up
     * @param unit the time unit of the timeout argument
     * @return the head of this queue, or {@code null} if the waiting time elapsed
     *         before an element was available, or if the queue is shut down and empty
     * @throws InterruptedException if interrupted while waiting
     */
    public E poll(long timeout, TimeUnit unit) throws InterruptedException {
        long nanos = unit.toNanos(timeout);
        lock.lockInterruptibly();
        try {
            while (count == 0) {
                if (shutdown) return null;
                if (nanos <= 0) return null;
                nanos = notEmpty.awaitNanos(nanos);
            }
            E e = dequeue();
            notFull.signal();
            return e;
        } finally {
            lock.unlock();
        }
    }

    // --- Non-Blocking Operations ---

    /**
     * Inserts the specified element at the tail of this queue if it is possible
     * to do so immediately without violating capacity restrictions, returning
     * {@code true} upon success and {@code false} if this queue is full or shut down.
     */
    public boolean offer(E e) {
        if (e == null) throw new NullPointerException("Elements cannot be null");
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

    /**
     * Retrieves and removes the head of this queue, or returns {@code null} if
     * this queue is empty or shut down.
     */
    public E poll() {
        lock.lock();
        try {
            if (count == 0) return null;
            E e = dequeue();
            notFull.signal();
            return e;
        } finally {
            lock.unlock();
        }
    }

    // --- Inspection & Lifecycle ---

    /**
     * Returns the number of elements in this queue.
     */
    public int size() {
        lock.lock();
        try {
            return count;
        } finally {
            lock.unlock();
        }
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

    /**
     * Initiates an orderly shutdown. 
     * <ul>
     *   <li>All waiting producers/consumers are unblocked ({@code signalAll}).</li>
     *   <li>Subsequent blocking calls ({@code put}, {@code take}) throw {@link IllegalStateException}.</li>
     *   <li>Non-blocking/timed calls return failure indicators ({@code false}/{@code null}).</li>
     *   <li>Existing elements remain accessible via {@code poll}/{@code take} until empty.</li>
     * </ul>
     */
    public void shutdown() {
        lock.lock();
        try {
            if (shutdown) return; // Idempotent
            shutdown = true;
            // Wake everyone up so they can observe the shutdown flag
            notEmpty.signalAll();
            notFull.signalAll();
        } finally {
            lock.unlock();
        }
    }

    public boolean isShutdown() {
        return shutdown;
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
 * Comprehensive test suite for {@link BoundedBlockingQueue}.
 * Covers functional correctness, blocking behavior, shutdown protocol,
 * and high-concurrency stress validation.
 */
class BoundedBlockingQueueTest {

    private BoundedBlockingQueue<Integer> queue;

    @BeforeEach
    void setUp() {
        queue = new BoundedBlockingQueue<>(10);
    }

    // ---------------------------------------------------------
    // Basic Functional & Contract Tests
    // ---------------------------------------------------------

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
    void testSizeAndEmptyFull() throws InterruptedException {
        assertTrue(queue.isEmpty());
        assertEquals(0, queue.size());
        assertFalse(queue.isFull());

        queue.put(1);
        assertEquals(1, queue.size());
        assertFalse(queue.isEmpty());

        for (int i = 2; i <= 10; i++) queue.put(i);
        assertTrue(queue.isFull());
        assertEquals(10, queue.size());

        queue.take();
        assertFalse(queue.isFull());
    }

    @Test
    void testOfferPollNonBlocking() {
        assertTrue(queue.offer(1));
        assertEquals(1, queue.size());
        
        // Fill up
        for (int i = 2; i <= 10; i++) assertTrue(queue.offer(i));
        assertFalse(queue.offer(11)); // Full
        
        assertEquals(1, queue.poll());
        assertEquals(10, queue.size());
        for (int i = 2; i <= 10; i++) assertEquals(i, queue.poll());
        assertNull(queue.poll()); // Empty
    }

    // ---------------------------------------------------------
    // Blocking & Timing Tests
    // ---------------------------------------------------------

    @Test
    void testPutBlocksWhenFull() throws Exception {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1);
        
        AtomicBoolean producerBlocked = new AtomicBoolean(false);
        Thread producer = new Thread(() -> {
            try {
                producerBlocked.set(true);
                q.put(2); // Should block
            } catch (InterruptedException ignored) {}
        });
        producer.start();
        
        // Wait for producer to park
        await().until(producerBlocked::get);
        assertTrue(producer.isAlive()); // Still blocked
        
        q.take(); // Free space
        producer.join(1000);
        assertFalse(producer.isAlive());
        assertEquals(2, q.take());
    }

    @Test
    void testTakeBlocksWhenEmpty() throws Exception {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        
        AtomicBoolean consumerBlocked = new AtomicBoolean(false);
        Thread consumer = new Thread(() -> {
            try {
                consumerBlocked.set(true);
                q.take(); // Should block
            } catch (InterruptedException ignored) {}
        });
        consumer.start();
        
        await().until(consumerBlocked::get);
        assertTrue(consumer.isAlive());
        
        q.put(99);
        consumer.join(1000);
        assertFalse(consumer.isAlive());
    }

    @Test
    void testTimedOfferTimeout() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1);
        assertFalse(q.offer(2, 100, MILLISECONDS)); // Timeout
        assertEquals(1, q.size());
    }

    @Test
    void testTimedOfferSuccess() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        assertTrue(q.offer(1, 100, MILLISECONDS));
        assertEquals(1, q.size());
    }

    @Test
    void testTimedPollTimeout() throws InterruptedException {
        assertNull(queue.poll(100, MILLISECONDS));
    }

    @Test
    void testTimedPollSuccess() throws InterruptedException {
        queue.put(42);
        assertEquals(42, queue.poll(100, MILLISECONDS));
    }

    @Test
    void testInterruptionDuringPut() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1); // Full
        
        Thread t = new Thread(() -> {
            try { q.put(2); } catch (InterruptedException ignored) {}
        });
        t.start();
        await().until(() -> t.getState() == Thread.State.WAITING || t.getState() == Thread.State.BLOCKED);
        t.interrupt();
        t.join(1000);
        assertFalse(t.isAlive());
    }

    @Test
    void testInterruptionDuringTake() throws InterruptedException {
        Thread t = new Thread(() -> {
            try { queue.take(); } catch (InterruptedException ignored) {}
        });
        t.start();
        await().until(() -> t.getState() == Thread.State.WAITING || t.getState() == Thread.State.BLOCKED);
        t.interrupt();
        t.join(1000);
        assertFalse(t.isAlive());
    }

    // ---------------------------------------------------------
    // Shutdown Protocol Tests
    // ---------------------------------------------------------

    @Test
    void testShutdownUnblocksProducers() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1); // Full
        
        Thread producer = new Thread(() -> {
            try { q.put(2); fail("Should throw ISE"); } 
            catch (IllegalStateException e) { /* Expected */ }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        producer.start();
        await().until(() -> producer.getState() == Thread.State.WAITING);
        
        q.shutdown();
        producer.join(1000);
        assertFalse(producer.isAlive());
        assertTrue(q.isShutdown());
    }

    @Test
    void testShutdownUnblocksConsumers() throws InterruptedException {
        Thread consumer = new Thread(() -> {
            try { queue.take(); fail("Should throw ISE"); } 
            catch (IllegalStateException e) { /* Expected */ }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        consumer.start();
        await().until(() -> consumer.getState() == Thread.State.WAITING);
        
        queue.shutdown();
        consumer.join(1000);
        assertFalse(consumer.isAlive());
    }

    @Test
    void testShutdownDrainsRemainingElements() throws InterruptedException {
        queue.put(1);
        queue.put(2);
        queue.shutdown();
        
        // Should still be able to take existing elements
        assertEquals(1, queue.take());
        assertEquals(2, queue.take());
        
        // Now empty and shutdown -> Exception
        assertThrows(IllegalStateException.class, () -> queue.take());
    }

    @Test
    void testShutdownRejectsNewPuts() {
        queue.shutdown();
        assertThrows(IllegalStateException.class, () -> queue.put(1));
        assertFalse(queue.offer(1));
        assertFalse(queue.offer(1, 1, SECONDS));
    }

    @Test
    void testShutdownIdempotent() {
        queue.shutdown();
        queue.shutdown(); // No exception
        assertTrue(queue.isShutdown());
    }

    // ---------------------------------------------------------
    // Concurrency Stress Test
    // ---------------------------------------------------------

    /**
     * Multi-Producer / Multi-Consumer Stress Test.
     * Verifies:
     * 1. No lost elements (Count matches).
     * 2. No duplicated elements (Set size matches Count).
     * 3. FIFO ordering per producer (optional, but we check global consistency).
     * 4. Graceful shutdown handling.
     */
    @Test
    @DisabledIfSystemProperty(named = "ci.skip.stress", matches = "true") // Allow skipping in constrained CI
    void stressTestMultiProducerMultiConsumer() throws InterruptedException {
        final int capacity = 100;
        final int producerCount = 4;
        final int consumerCount = 4;
        final int itemsPerProducer = 5000; // Total 20,000 items
        final int totalItems = producerCount * itemsPerProducer;

        BoundedBlockingQueue<Integer> stressQueue = new BoundedBlockingQueue<>(capacity);
        
        // Use LongAdder for high-throughput counting
        LongAdder producedCount = new LongAdder();
        LongAdder consumedCount = new LongAdder();
        
        // Track elements for duplication check (ConcurrentHashMap -> Key=Element, Value=Count)
        // Since elements are just integers 0..N-1, we can use an AtomicIntegerArray or Map.
        // We produce unique IDs: producerId * itemsPerProducer + sequence
        Map<Integer, AtomicInteger> elementTracker = new ConcurrentHashMap<>();
        
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(producerCount + consumerCount);
        AtomicBoolean errorFlag = new AtomicBoolean(false);

        // --- Producers ---
        for (int p = 0; p < producerCount; p++) {
            final int producerId = p;
            new Thread(() -> {
                try {
                    startLatch.await();
                    for (int i = 0; i < itemsPerProducer; i++) {
                        int item = producerId * itemsPerProducer + i;
                        stressQueue.put(item); // Blocking put
                        producedCount.increment();
                        elementTracker.computeIfAbsent(item, k -> new AtomicInteger()).incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    errorFlag.set(true);
                    e.printStackTrace();
                } finally {
                    doneLatch.countDown();
                }
            }, "Producer-" + p).start();
        }

        // --- Consumers ---
        for (int c = 0; c < consumerCount; c++) {
            new Thread(() -> {
                try {
                    startLatch.await();
                    // Consumers run until queue is shutdown AND empty
                    while (true) {
                        Integer item;
                        try {
                            // Use poll with timeout to allow checking shutdown flag periodically 
                            // if we didn't have a clean shutdown mechanism, but here we use take() 
                            // and rely on shutdown() throwing ISE.
                            item = stressQueue.take();
                        } catch (IllegalStateException e) {
                            // Queue shutdown and empty
                            break; 
                        }
                        if (item != null) {
                            consumedCount.increment();
                            AtomicInteger counter = elementTracker.get(item);
                            if (counter == null || counter.decrementAndGet() < 0) {
                                errorFlag.set(true);
                                System.err.println("Duplication or unknown item detected: " + item);
                            }
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    errorFlag.set(true);
                    e.printStackTrace();
                } finally {
                    doneLatch.countDown();
                }
            }, "Consumer-" + c).start();
        }

        // --- GO ---
        long startTime = System.nanoTime();
        startLatch.countDown();

        // Wait for producers to finish
        // We need a separate latch or logic to wait for producers specifically to call shutdown
        // Simple approach: wait for producer threads to finish (they count down doneLatch)
        // But consumers also count down. Let's wait for producers explicitly.
        
        // Actually, let's use a Phaser or just join producer threads. 
        // Since we used anonymous threads, let's track them.
        // Simpler: Wait for producedCount == totalItems, then shutdown.
        
        // Wait for production to complete
        while (producedCount.sum() < totalItems) {
            Thread.sleep(10);
            if (errorFlag.get()) fail("Error during production");
        }
        
        // Initiate shutdown
        stressQueue.shutdown();
        
        // Wait