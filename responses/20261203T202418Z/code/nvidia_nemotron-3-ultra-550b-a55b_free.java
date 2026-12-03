<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261203T202418Z -->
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
 * A thread-safe, generic, bounded blocking queue implementation.
 * 
 * <h2>Concurrency Strategy</h2>
 * <p>
 * This implementation uses a single {@link ReentrantLock} ("monitor lock") to guard all mutable state
 * ({@code head}, {@code tail}, {@code count}, {@code items}, {@code shutdown}).
 * This coarse-grained locking strategy ensures simplicity and linearizability: every public operation
 * appears to occur instantaneously at some point between its invocation and completion.
 * </p>
 * 
 * <h3>Condition Variables</h3>
 * Two {@link Condition} variables are associated with the lock:
 * <ul>
 *   <li><b>notEmpty</b>: Signaled when an element is added ({@code put}/{@code offer}). Waited upon by {@code take}/{@code poll} when queue is empty.</li>
 *   <li><b>notFull</b>: Signaled when an element is removed ({@code take}/{@code poll}). Waited upon by {@code put}/{@code offer} when queue is full.</li>
 * </ul>
 * Using two separate conditions allows <b>targeted signaling</b> ({@code signal()}) instead of {@code signalAll()}.
 * This avoids the "thundering herd" problem where all waiting threads (producers and consumers) wake up
 * only for one to proceed and the rest to re-check the predicate and sleep again.
 * 
 * <h3>Wait Loops & Spurious Wakeups</h3>
 * All waiting is performed in <b>while-loops</b> checking the state predicate (e.g., {@code count == 0}).
 * This handles <b>spurious wakeups</b> (threads waking without a signal) and ensures that if a thread
 * is signaled but another thread "steals" the slot/item before it acquires the lock, it correctly re-waits.
 * 
 * <h3>Interruption Handling</h3>
 * <ul>
 *   <li>Blocking methods ({@code put}, {@code take}) use {@code lock.lockInterruptibly()} and {@code condition.await()}.
 *       They throw {@link InterruptedException} immediately if the thread is interrupted, clearing the interrupt flag.
 *       The queue state remains consistent (no item lost/duplicated) because the operation is atomic relative to the lock.
 *   </li>
 *   <li>Timed methods ({@code offer}, {@code poll}) use {@code condition.awaitNanos()}. They return {@code false}/{@code null}
 *       on timeout. If interrupted during timed wait, they throw {@link InterruptedException}.</li>
 * </ul>
 * 
 * <h3>Shutdown Protocol</h3>
 * <ul>
 *   <li>{@code shutdown()} atomically sets a {@code volatile boolean shutdown} flag and signals <b>all</b> waiting threads ({@code signalAll()}).</li>
 *   <li>Waking threads re-check the predicate loop. If {@code shutdown} is true, they throw {@link IllegalStateException}.</li>
 *   <li>New operations (put/offer/take/poll) check {@code shutdown} immediately upon acquiring the lock and throw {@link IllegalStateException}.</li>
 *   <li>This guarantees <b>clean unblocking</b>: no thread stays blocked indefinitely after shutdown.</li>
 * </ul>
 * 
 * <h3>Memory Visibility</h3>
 * The {@code ReentrantLock} provides the necessary <b>happens-before</b> edges.
 * The {@code shutdown} flag is {@code volatile} for safe publication without locking during the check in {@code isShutdown()},
 * though all mutative operations hold the lock anyway.
 * 
 * @param <E> the type of elements held in this queue
 */
public class BoundedBlockingQueue<E> {
    private final Object[] items;
    private final int capacity;
    
    // Head index (next to take), Tail index (next to put)
    private int head = 0;
    private int tail = 0;
    private int count = 0;
    
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition notEmpty = lock.newCondition();
    private final Condition notFull = lock.newCondition();
    
    private volatile boolean shutdown = false;

    /**
     * Creates a queue with the given fixed capacity.
     * @param capacity the maximum number of elements the queue can hold (must be > 0)
     */
    public BoundedBlockingQueue(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("Capacity must be positive");
        this.capacity = capacity;
        this.items = new Object[capacity];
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
        if (e == null) throw new NullPointerException();
        lock.lockInterruptibly();
        try {
            checkNotShutdown();
            while (count == capacity) {
                checkNotShutdown(); // Re-check after potential spurious wakeup or shutdown signal
                notFull.await();
            }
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
                checkNotShutdown(); // Throws ISE if shutdown && empty
                notEmpty.await();
            }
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
        if (e == null) throw new NullPointerException();
        long nanos = unit.toNanos(timeout);
        lock.lockInterruptibly();
        try {
            checkNotShutdown();
            while (count == capacity) {
                checkNotShutdown();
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
     * Retrieves and removes the head of this queue, waiting up to the specified wait time
     * if necessary for an element to become available.
     * @return the head of this queue, or {@code null} if the waiting time elapsed before an element was available
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if queue is shut down and empty
     */
    public E poll(long timeout, TimeUnit unit) throws InterruptedException {
        long nanos = unit.toNanos(timeout);
        lock.lockInterruptibly();
        try {
            while (count == 0) {
                checkNotShutdown();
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

    // --- Immediate Operations (Non-blocking) ---

    /** Inserts element if space available immediately. */
    public boolean offer(E e) {
        if (e == null) throw new NullPointerException();
        lock.lock();
        try {
            checkNotShutdown();
            if (count == capacity) return false;
            enqueue(e);
            notEmpty.signal();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** Retrieves head if available immediately. */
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

    // --- Inspection & Lifecycle ---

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

    /**
     * Initiates an orderly shutdown.
     * All waiting threads are unblocked and throw {@link IllegalStateException}.
     * Subsequent operations throw {@link IllegalStateException}.
     * Already enqueued elements remain accessible until drained.
     */
    public void shutdown() {
        lock.lock();
        try {
            if (shutdown) return; // Idempotent
            shutdown = true;
            // Signal ALL to unblock both producers and consumers immediately
            notEmpty.signalAll();
            notFull.signalAll();
        } finally {
            lock.unlock();
        }
    }
    
    /**
     * Drains remaining elements into a collection (thread-safe snapshot).
     * Useful for cleanup after shutdown.
     */
    public int drainTo(java.util.Collection<? super E> c) {
        if (c == null) throw new NullPointerException();
        if (c == this) throw new IllegalArgumentException("Cannot drain to self");
        lock.lock();
        try {
            int n = 0;
            while (count > 0) {
                c.add(dequeue());
                n++;
            }
            if (n > 0) notFull.signalAll(); // Wake producers if any waiting (unlikely post-shutdown)
            return n;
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
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.value.ValueSource;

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

    // --- Basic Functionality ---

    @Test
    @DisplayName("Basic FIFO order and capacity")
    void testBasicFifo() throws InterruptedException {
        assertEquals(10, queue.capacity());
        assertTrue(queue.isEmpty());
        assertFalse(queue.isFull());

        for (int i = 0; i < 10; i++) queue.put(i);
        assertTrue(queue.isFull());
        assertEquals(10, queue.size());

        for (int i = 0; i < 10; i++) assertEquals(i, queue.take());
        assertTrue(queue.isEmpty());
    }

    @Test
    @DisplayName("Offer/Poll immediate operations")
    void testOfferPollImmediate() {
        assertTrue(queue.offer(1));
        assertTrue(queue.offer(2));
        assertEquals(1, queue.poll());
        assertEquals(2, queue.poll());
        assertNull(queue.poll());
        
        // Fill to capacity
        IntStream.range(0, 10).forEach(i -> assertTrue(queue.offer(i)));
        assertFalse(queue.offer(99)); // Full
        assertEquals(10, queue.size());
    }

    @Test
    @DisplayName("Timed Offer/Poll success and timeout")
    void testTimedOperations() throws InterruptedException {
        // Timed offer success
        assertTrue(queue.offer(1, 100, TimeUnit.MILLISECONDS));
        assertEquals(1, queue.poll(100, TimeUnit.MILLISECONDS));

        // Timed offer timeout (queue full)
        IntStream.range(0, 10).forEach(i -> queue.put(i));
        assertFalse(queue.offer(99, 50, TimeUnit.MILLISECONDS));
        
        // Timed poll timeout (queue empty)
        queue.drainTo(new ArrayList<>());
        assertNull(queue.poll(50, TimeUnit.MILLISECONDS));
    }

    @Test
    @DisplayName("Null elements rejected")
    void testNullRejection() {
        assertThrows(NullPointerException.class, () -> queue.put(null));
        assertThrows(NullPointerException.class, () -> queue.offer(null));
        assertThrows(NullPointerException.class, () -> queue.offer(null, 1, TimeUnit.SECONDS));
    }

    // --- Blocking Behavior ---

    @Test
    @DisplayName("Put blocks when full")
    @Timeout(2) // Test timeout safety net
    void testPutBlocksWhenFull() throws InterruptedException {
        int capacity = 3;
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(capacity);
        
        // Fill it
        for (int i=0; i<capacity; i++) q.put(i);
        assertTrue(q.isFull());

        AtomicBoolean producerStarted = new AtomicBoolean(false);
        AtomicReference<Exception> producerError = new AtomicReference<>();
        
        Thread producer = new Thread(() -> {
            producerStarted.set(true);
            try { q.put(99); } 
            catch (Exception e) { producerError.set(e); }
        });
        
        producer.start();
        // Wait for producer to block
        while (!producerStarted.get()) Thread.yield();
        Thread.sleep(100); // Ensure it's parked
        
        assertTrue(producer.isAlive(), "Producer should be blocked");
        assertNull(producerError.get());

        // Consume one -> Producer should unblock
        assertEquals(0, q.take());
        producer.join(500);
        assertFalse(producer.isAlive(), "Producer should have completed");
        assertEquals(99, q.take()); // Verify element was enqueued
    }

    @Test
    @DisplayName("Take blocks when empty")
    @Timeout(2)
    void testTakeBlocksWhenEmpty() throws InterruptedException {
        AtomicBoolean consumerStarted = new AtomicBoolean(false);
        AtomicReference<Integer> result = new AtomicReference<>();
        AtomicReference<Exception> error = new AtomicReference<>();

        Thread consumer = new Thread(() -> {
            consumerStarted.set(true);
            try { result.set(queue.take()); } 
            catch (Exception e) { error.set(e); }
        });

        consumer.start();
        while (!consumerStarted.get()) Thread.yield();
        Thread.sleep(100);
        assertTrue(consumer.isAlive(), "Consumer should be blocked");

        queue.put(42);
        consumer.join(500);
        assertFalse(consumer.isAlive());
        assertEquals(42, result.get());
    }

    // --- Interruption Handling ---

    @Test
    @DisplayName("Put responds to interruption")
    void testPutInterruption() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1); // Fill
        
        Thread t = new Thread(() -> {
            try { q.put(2); fail("Should have been interrupted"); }
            catch (InterruptedException e) { /* Expected */ }
        });
        t.start();
        Thread.sleep(50); // Ensure waiting
        t.interrupt();
        t.join(500);
        assertFalse(t.isAlive());
        // State consistency: queue still has 1 element
        assertEquals(1, q.take());
    }

    @Test
    @DisplayName("Take responds to interruption")
    void testTakeInterruption() throws InterruptedException {
        Thread t = new Thread(() -> {
            try { queue.take(); fail("Should have been interrupted"); }
            catch (InterruptedException e) { /* Expected */ }
        });
        t.start();
        Thread.sleep(50);
        t.interrupt();
        t.join(500);
        assertFalse(t.isAlive());
    }

    @Test
    @DisplayName("Timed operations respond to interruption")
    void testTimedInterruption() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1);
        
        Thread t = new Thread(() -> {
            try { q.offer(2, 10, TimeUnit.SECONDS); fail("Should interrupt"); }
            catch (InterruptedException e) { /* Expected */ }
        });
        t.start(); Thread.sleep(50); t.interrupt(); t.join(500);
        assertFalse(t.isAlive());
    }

    // --- Shutdown Protocol ---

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
            try { q.put(2); } 
            catch (IllegalStateException e) { prodEx.set(e); } 
            catch (Exception e) { prodEx.set(e); }
            finally { producerBlocked.countDown(); }
        });
        
        Thread consumer = new Thread(() -> {
            q.drainTo(new ArrayList<>()); // Empty it
            try { q.take(); } 
            catch (IllegalStateException e) { consEx.set(e); } 
            catch (Exception e) { consEx.set(e); }
            finally { consumerBlocked.countDown(); }
        });

        producer.start(); consumer.start();
        producerBlocked.await(1, TimeUnit.SECONDS); // Wait for block
        consumerBlocked.await(1, TimeUnit.SECONDS);

        assertTrue(producer.isAlive() || prodEx.get() != null); // Either blocked or finished (unlikely finished without shutdown)
        assertTrue(consumer.isAlive() || consEx.get() != null);

        q.shutdown(); // Trigger unblock

        producer.join(500);
        consumer.join(500);

        assertNotNull(prodEx.get(), "Producer should get IllegalStateException");
        assertNotNull(consEx.get(), "Consumer should get IllegalStateException");
        assertTrue(prodEx.get() instanceof IllegalStateException);
        assertTrue(consEx.get() instanceof IllegalStateException);
    }

    @Test
    @DisplayName("Operations after shutdown throw IllegalStateException")
    void testOperationsAfterShutdown() {
        queue.shutdown();
        assertThrows(IllegalStateException.class, () -> queue.put(1));
        assertThrows(IllegalStateException.class, () -> queue.offer(1));
        assertThrows(IllegalStateException.class, () -> queue.offer(1, 1, TimeUnit.SECONDS));
        assertThrows(IllegalStateException.class, () -> queue.take());
        assertThrows(IllegalStateException.class, () -> queue.poll());
        assertThrows(IllegalStateException.class, () -> queue.poll(1, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("Drain after shutdown works")
    void testDrainAfterShutdown() throws InterruptedException {
        queue.put(1); queue.put(2); queue.put(3);
        queue.shutdown();
        List<Integer> list = new ArrayList<>();
        assertEquals(3, queue.drainTo(list));
        assertEquals(List.of(1,2,3), list);
        assertTrue(queue.isEmpty());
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
    @Timeout(30) // Generous timeout for CI environments
    void testStressMultiProducerMultiConsumer() throws InterruptedException {
        final int capacity = 100;
        final int numProducers = 4;
        final int numConsumers = 4;
        final int itemsPerProducer = 5000; // Total 20,000 items
        final int totalItems = numProducers * itemsPerProducer;

        BoundedBlockingQueue<Integer> stressQueue = new BoundedBlockingQueue<>(capacity);
        
        // Use a Phaser to start all threads simultaneously for maximum contention
        Phaser startPhaser = new Phaser(numProducers + numConsumers + 1); // +1 for main
        CountDownLatch doneLatch = new CountDownLatch(numProducers + numConsumers);
        
        // Track produced/consumed counts for verification
        AtomicLong producedSum = new AtomicLong(0);
        AtomicLong consumedSum = new AtomicLong(0);
        AtomicInteger producedCount = new AtomicInteger(0);
        AtomicInteger consumedCount = new AtomicInteger(0);
        AtomicReference<Throwable> firstError = new AtomicReference<>();

        // --- Producers ---
        for (int p = 0; p < numProducers; p++) {
            final int producerId = p;
            new Thread(() -> {
                try {
                    startPhaser.arriveAndAwaitAdvance(); // Sync start
                    for (int i = 0; i < itemsPerProducer; i++) {
                        int value = producerId * itemsPerProducer + i; // Unique values
                        stressQueue.put(value); // Blocking put
                        producedSum.addAndGet(value);
                        producedCount.incrementAndGet();
                    }
                } catch (Throwable t) {
                    firstError.compareAndSet(null, t);
                } finally {
                    doneLatch.countDown();
                }
            }, "Producer-" + p).start();
        }

        // --- Consumers ---
        for (int c = 0; c < numConsumers; c++) {
            new Thread(() -> {
                try {
                    startPhaser.arriveAndAwaitAdvance(); // Sync start
                    while (true) {
                        Integer val = stressQueue.poll(100, TimeUnit.MILLISECONDS); // Timed poll
                        if (val == null) {
                            // Check if production is done and queue empty
                            if (producedCount.get() == totalItems && stressQueue.isEmpty()) break;
                            continue; // Spurious timeout, retry
                        }
                        consumedSum.addAndGet(val);
                        consumedCount.incrementAndGet();
                    }
                } catch (Throwable t) {
                    firstError.compareAndSet(null, t);
                } finally {
                    doneLatch.countDown();
                }
            }, "Consumer-" + c).start();
        }

        // --- Go! ---
        startPhaser.arriveAndAwaitAdvance(); // Release all threads
        
        // Wait for completion
        assertTrue(doneLatch.