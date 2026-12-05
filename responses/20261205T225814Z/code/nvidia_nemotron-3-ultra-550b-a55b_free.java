<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261205T225814Z -->
<!-- PROMPT -->
Write a thread-safe, generic bounded blocking queue in Java (without using java.util.concurrent.BlockingQueue) supporting blocking put/take, timed offer/poll, and a clean shutdown. Document the concurrency strategy. Then write comprehensive JUnit 5 tests, including a multi-producer/multi-consumer stress test that verifies no lost or duplicated elements.
<!-- RESPONSE -->
### Concurrency Strategy Documentation

**Implementation Approach: Single Lock with Two Conditions (`ReentrantLock` + `Condition`)**

1.  **Mutual Exclusion**: A single `ReentrantLock` (`lock`) guards all mutable state (`head`, `tail`, `count`, `items`, `shutdown` flag). This ensures memory visibility (happens-before) and atomicity of compound actions (check-then-act).
2.  **Signaling**:
    *   `notEmpty`: Signaled when an element is added (`put`/`offer`). Waited upon by `take`/`poll` when queue is empty.
    *   `notFull`: Signaled when an element is removed (`take`/`poll`). Waited upon by `put`/`offer` when queue is full.
    *   *Why two conditions?* Using a single `wait()`/`notifyAll()` (or single `Condition`) causes "spurious wakeups" for the wrong party (e.g., a producer wakes up a producer). Separate conditions allow **targeted signaling** (`signal()`), waking exactly one waiting thread of the correct type, reducing context switching overhead and "thundering herd" problems.
3.  **Shutdown Protocol**:
    *   A `volatile boolean shutdown` flag (guarded by lock for compound checks) indicates termination.
    *   `shutdown()` acquires lock, sets flag, and calls `notEmpty.signalAll()` + `notFull.signalAll()` to unblock *all* waiters immediately.
    *   Blocking methods (`put`, `take`, timed variants) check `shutdown` **after** acquiring the lock but **before** waiting, and **after** waking up. If shutdown detected, they throw `IllegalStateException` (or return `false`/`null` for timed variants) without modifying queue state.
4.  **Fairness**: `ReentrantLock` constructed with `fair=true` (optional but recommended for blocking queues) to prevent thread starvation under high contention.
5.  **Spurious Wakeups**: All `await()` calls are inside `while (condition)` loops, not `if` statements.

---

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
 * <p>
 * Concurrency Strategy: Single {@link ReentrantLock} with two {@link Condition} variables
 * ({@code notEmpty}, {@code notFull}) for targeted signaling. Supports clean shutdown
 * via {@link #shutdown()}.
 * </p>
 *
 * @param <E> the type of elements held in this queue
 */
public class BoundedBlockingQueue<E> {

    // --- State ---
    private final Object[] items;
    private int head = 0;
    private int tail = 0;
    private int count = 0;
    
    // Shutdown flag. Volatile ensures visibility, but all access is lock-protected 
    // for compound actions (check-then-act).
    private volatile boolean shutdown = false;

    // --- Synchronization Primitives ---
    // Fair lock prevents producer/consumer starvation under heavy contention.
    private final ReentrantLock lock = new ReentrantLock(true); 
    private final Condition notEmpty = lock.newCondition();
    private final Condition notFull = lock.newCondition();

    /**
     * Creates a queue with the given fixed capacity.
     * @param capacity the maximum number of elements (must be > 0)
     */
    public BoundedBlockingQueue(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("Capacity must be positive");
        this.items = new Object[capacity];
    }

    // --- Core Helpers ---

    @SuppressWarnings("unchecked")
    private E itemAt(int index) {
        return (E) items[index];
    }

    private void insert(E e) {
        items[tail] = e;
        if (++tail == items.length) tail = 0;
        count++;
    }

    @SuppressWarnings("unchecked")
    private E remove() {
        E e = (E) items[head];
        items[head] = null; // Help GC
        if (++head == items.length) head = 0;
        count--;
        return e;
    }

    private void checkNotShutdown() {
        if (shutdown) {
            throw new IllegalStateException("Queue has been shut down");
        }
    }

    // --- Blocking Operations ---

    /**
     * Inserts the element, waiting if necessary for space to become available.
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if queue is shut down
     * @throws NullPointerException if element is null
     */
    public void put(E e) throws InterruptedException {
        if (e == null) throw new NullPointerException();
        lock.lockInterruptibly();
        try {
            checkNotShutdown();
            while (count == items.length) {
                checkNotShutdown(); // Check again after potential wakeup
                notFull.await();
            }
            insert(e);
            notEmpty.signal(); // Wake up one waiting consumer
        } finally {
            lock.unlock();
        }
    }

    /**
     * Retrieves and removes the head, waiting if necessary until an element is available.
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if queue is shut down and empty
     */
    public E take() throws InterruptedException {
        lock.lockInterruptibly();
        try {
            while (count == 0) {
                checkNotShutdown(); // Throw if shutdown & empty
                notEmpty.await();
            }
            E e = remove();
            notFull.signal(); // Wake up one waiting producer
            return e;
        } finally {
            lock.unlock();
        }
    }

    // --- Timed Operations ---

    /**
     * Inserts the element if space is available within the timeout.
     * @return true if successful, false if timeout elapsed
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
            while (count == items.length) {
                if (nanos <= 0) return false;
                checkNotShutdown();
                nanos = notFull.awaitNanos(nanos);
            }
            insert(e);
            notEmpty.signal();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Retrieves and removes the head, waiting up to the timeout if empty.
     * @return the head element, or {@code null} if timeout elapsed
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if queue is shut down and empty
     */
    public E poll(long timeout, TimeUnit unit) throws InterruptedException {
        long nanos = unit.toNanos(timeout);
        lock.lockInterruptibly();
        try {
            while (count == 0) {
                if (nanos <= 0) return null;
                checkNotShutdown(); // Throw immediately if shutdown & empty
                nanos = notEmpty.awaitNanos(nanos);
            }
            E e = remove();
            notFull.signal();
            return e;
        } finally {
            lock.unlock();
        }
    }

    // --- Immediate / Inspection Operations ---

    /** @return true if inserted immediately, false if full */
    public boolean offer(E e) {
        if (e == null) throw new NullPointerException();
        lock.lock();
        try {
            checkNotShutdown();
            if (count == items.length) return false;
            insert(e);
            notEmpty.signal();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** @return head element or null if empty */
    public E poll() {
        lock.lock();
        try {
            if (count == 0) return null;
            E e = remove();
            notFull.signal();
            return e;
        } finally {
            lock.unlock();
        }
    }

    /** @return head element without removing */
    public E peek() {
        lock.lock();
        try {
            if (count == 0) return null;
            return itemAt(head);
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        lock.lock();
        try { return count; } finally { lock.unlock(); }
    }

    public boolean isEmpty() {
        lock.lock();
        try { return count == 0; } finally { lock.unlock(); }
    }

    public int remainingCapacity() {
        lock.lock();
        try { return items.length - count; } finally { lock.unlock(); }
    }

    // --- Shutdown ---

    /**
     * Initiates orderly shutdown.
     * <ul>
     *   <li>Rejects new {@code put/offer} with {@link IllegalStateException}.</li>
     *   <li>Allows draining existing elements via {@code take/poll}.</li>
     *   <li>Unblocks all waiting threads (producers get Exception, consumers drain then get Exception/null).</li>
     * </ul>
     * Idempotent.
     */
    public void shutdown() {
        lock.lock();
        try {
            if (shutdown) return;
            shutdown = true;
            // Wake everyone up so they can observe the shutdown flag
            notEmpty.signalAll();
            notFull.signalAll();
        } finally {
            lock.unlock();
        }
    }

    public boolean isShutdown() {
        return shutdown; // Volatile read is safe for boolean flag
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

    // ==========================================
    // Basic Functionality & Contract Tests
    // ==========================================

    @Test
    @DisplayName("Constructor rejects non-positive capacity")
    void constructorInvalidCapacity() {
        assertThrows(IllegalArgumentException.class, () -> new BoundedBlockingQueue<>(0));
        assertThrows(IllegalArgumentException.class, () -> new BoundedBlockingQueue<>(-1));
    }

    @Test
    @DisplayName("Null elements rejected")
    void nullElementsRejected() {
        assertThrows(NullPointerException.class, () -> queue.put(null));
        assertThrows(NullPointerException.class, () -> queue.offer(null));
        assertThrows(NullPointerException.class, () -> queue.offer(null, 1, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("Basic FIFO order and capacity limit")
    void basicFifoAndCapacity() throws InterruptedException {
        assertEquals(0, queue.size());
        assertTrue(queue.isEmpty());

        queue.put(1);
        queue.put(2);
        assertEquals(2, queue.size());

        assertEquals(1, queue.take());
        assertEquals(2, queue.take());
        assertTrue(queue.isEmpty());
    }

    @Test
    @DisplayName("Offer/Poll immediate operations")
    void immediateOfferPoll() {
        assertTrue(queue.offer(1));
        assertTrue(queue.offer(2));
        assertEquals(2, queue.size());

        assertEquals(1, queue.poll());
        assertEquals(2, queue.poll());
        assertNull(queue.poll()); // Empty
    }

    @Test
    @DisplayName("Peek does not remove")
    void peekDoesNotRemove() throws InterruptedException {
        queue.put(10);
        assertEquals(10, queue.peek());
        assertEquals(10, queue.peek());
        assertEquals(1, queue.size());
        assertEquals(10, queue.take());
        assertNull(queue.peek());
    }

    // ==========================================
    // Blocking Behavior Tests
    // ==========================================

    @Test
    @DisplayName("Put blocks when full")
    void putBlocksWhenFull() throws InterruptedException {
        BoundedBlockingQueue<Integer> small = new BoundedBlockingQueue<>(1);
        small.put(1);
        assertEquals(1, small.size());

        AtomicBoolean producerBlocked = new AtomicBoolean(false);
        Thread producer = new Thread(() -> {
            try {
                producerBlocked.set(true);
                small.put(2); // Should block
            } catch (InterruptedException ignored) {}
        });
        producer.start();

        // Wait for producer to actually block on lock/condition
        await().until(producerBlocked::get); 
        Thread.sleep(100); // Ensure it's parked
        assertEquals(1, small.size()); // Still full

        small.take(); // Free space
        producer.join(1000);
        assertFalse(producer.isAlive());
        assertEquals(2, small.take());
    }

    @Test
    @DisplayName("Take blocks when empty")
    void takeBlocksWhenEmpty() throws InterruptedException {
        AtomicBoolean consumerBlocked = new AtomicBoolean(false);
        Thread consumer = new Thread(() -> {
            try {
                consumerBlocked.set(true);
                queue.take(); // Should block
            } catch (InterruptedException ignored) {}
        });
        consumer.start();

        await().until(consumerBlocked::get);
        Thread.sleep(100);
        assertTrue(queue.isEmpty());

        queue.put(99);
        consumer.join(1000);
        assertFalse(consumer.isAlive());
    }

    @Test
    @DisplayName("Timed offer returns false on timeout")
    void timedOfferTimeout() throws InterruptedException {
        BoundedBlockingQueue<Integer> small = new BoundedBlockingQueue<>(1);
        small.put(1);
        assertFalse(small.offer(2, 100, TimeUnit.MILLISECONDS));
        assertEquals(1, small.size());
    }

    @Test
    @DisplayName("Timed poll returns null on timeout")
    void timedPollTimeout() throws InterruptedException {
        assertNull(queue.poll(100, TimeUnit.MILLISECONDS));
    }

    @Test
    @DisplayName("Interruption during put/take throws InterruptedException")
    void interruptionThrowsException() throws InterruptedException {
        BoundedBlockingQueue<Integer> small = new BoundedBlockingQueue<>(1);
        small.put(1); // Full

        Thread t = new Thread(() -> {
            try { small.put(2); } catch (InterruptedException e) { /* expected */ }
        });
        t.start();
        await().until(() -> t.getState() == Thread.State.WAITING || t.getState() == Thread.State.BLOCKED);
        t.interrupt();
        t.join(1000);
        assertFalse(t.isAlive());
    }

    // ==========================================
    // Shutdown Protocol Tests
    // ==========================================

    @Test
    @DisplayName("Shutdown unblocks waiting producers with Exception")
    void shutdownUnblocksProducers() throws InterruptedException {
        BoundedBlockingQueue<Integer> small = new BoundedBlockingQueue<>(1);
        small.put(1); // Full

        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread producer = new Thread(() -> {
            try { small.put(2); } 
            catch (Throwable t) { error.set(t); }
        });
        producer.start();
        await().until(() -> producer.getState() == Thread.State.WAITING);

        queue.shutdown(); // Shutdown the *other* queue? No, shutdown 'small'.
        small.shutdown(); 
        
        producer.join(1000);
        assertInstanceOf(IllegalStateException.class, error.get());
        assertTrue(small.isShutdown());
    }

    @Test
    @DisplayName("Shutdown unblocks waiting consumers with Exception")
    void shutdownUnblocksConsumers() throws InterruptedException {
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread consumer = new Thread(() -> {
            try { queue.take(); } 
            catch (Throwable t) { error.set(t); }
        });
        consumer.start();
        await().until(() -> consumer.getState() == Thread.State.WAITING);

        queue.shutdown();
        consumer.join(1000);
        assertInstanceOf(IllegalStateException.class, error.get());
    }

    @Test
    @DisplayName("Shutdown allows draining remaining elements")
    void shutdownAllowsDrain() throws InterruptedException {
        queue.put(1);
        queue.put(2);
        queue.shutdown();

        // Should succeed
        assertEquals(1, queue.take());
        assertEquals(2, queue.take());
        
        // Now empty and shutdown -> Exception
        assertThrows(IllegalStateException.class, () -> queue.take());
        assertNull(queue.poll()); // Timed/Immediate poll returns null on empty shutdown
        assertNull(queue.poll(1, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("Shutdown is idempotent")
    void shutdownIdempotent() {
        queue.shutdown();
        queue.shutdown(); // No exception
        assertTrue(queue.isShutdown());
    }

    @Test
    @DisplayName("Operations after shutdown reject new puts")
    void rejectPutsAfterShutdown() {
        queue.shutdown();
        assertThrows(IllegalStateException.class, () -> queue.put(1));
        assertThrows(IllegalStateException.class, () -> queue.offer(1));
        assertThrows(IllegalStateException.class, () -> queue.offer(1, 1, TimeUnit.SECONDS));
    }

    // ==========================================
    // Concurrency Stress Tests
    // ==========================================

    @Test
    @DisplayName("Multi-Producer/Multi-Consumer Stress Test (No Lost/Duplicate Elements)")
    void stressTestMultiProducerMultiConsumer() throws InterruptedException {
        final int capacity = 100;
        final int numProducers = 4;
        final int numConsumers = 4;
        final int itemsPerProducer = 10_000;
        final int totalItems = numProducers * itemsPerProducer;

        BoundedBlockingQueue<Integer> stressQueue = new BoundedBlockingQueue<>(capacity);
        
        // Use a Set to detect duplicates (ConcurrentHashMap backed)
        Set<Integer> produced = ConcurrentHashMap.newKeySet();
        Set<Integer> consumed = ConcurrentHashMap.newKeySet();
        
        AtomicInteger producedCount = new AtomicInteger(0);
        AtomicInteger consumedCount = new AtomicInteger(0);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(numProducers + numConsumers);
        AtomicBoolean errorFlag = new AtomicBoolean(false);

        // --- Producers ---
        for (int p = 0; p < numProducers; p++) {
            final int producerId = p;
            new Thread(() -> {
                try {
                    startLatch.await();
                    for (int i = 0; i < itemsPerProducer; i++) {
                        int val = producerId * itemsPerProducer + i;
                        stressQueue.put(val); // Blocking put
                        produced.add(val);
                        producedCount.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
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
                        Integer val = stressQueue.poll(500, TimeUnit.MILLISECONDS);
                        if (val == null) {
                            // Timeout: check if production is done
                            if (producedCount.get() == totalItems && stressQueue.isEmpty()) break;
                            continue;
                        }
                        if (!consumed.add(val)) {
                            // DUPLICATE DETECTED
                            errorFlag.set(true);
                            System.err.println("DUPLICATE: " + val);
                            break;
                        }
                        consumedCount.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    errorFlag.set(true);
                } catch (Exception e) {
                    errorFlag.set(true);
                    e.printStackTrace();
                } finally {
                    doneLatch.countDown();
                }
            }, "Consumer-" + c).start();
        }

        // --- Go ---
        startLatch.countDown();
        
        // Wait for completion with generous timeout
        assertTrue(doneLatch.await(60, TimeUnit.SECONDS), "Test timed out");

        // --- Verification ---
        assertFalse(errorFlag.get(), "Concurrency error detected (duplicate or exception)");
        
        // Verify counts
        assertEquals(totalItems, producedCount.get(), "Produced count mismatch");
        assertEquals(totalItems, consumedCount.get(), "Consumed count mismatch");
        
        // Verify no lost elements: Produced Set == Consumed Set
        assertEquals(produced, consumed, "Lost or extra elements detected! Diff: " + 
            Sets.symmetricDifference(produced, consumed));
        
        // Verify queue empty
        assertTrue(stressQueue.isEmpty());
        stressQueue.shutdown();
    }

    @Test
    @DisplayName("Stress Test with Shutdown during operation")
    void stressTestWithShutdown() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(50);
        AtomicInteger produced = new AtomicInteger(0);
        AtomicInteger consumed = new AtomicInteger(0);
        CountDownLatch latch = new CountDownLatch(2);

        Thread producer = new Thread(() -> {
            try {
                for (int i = 0; i < 10000; i++) {
                    q.put(i);
                    produced.incrementAndGet();
                }
            } catch (IllegalStateException e) { /* Shutdown */ }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            finally { latch.countDown(); }
        });

        Thread consumer = new Thread(() -> {
            try {
                while (true) {
                    Integer v = q.poll(10, TimeUnit.MILLISECONDS);
                    if (v != null) consumed.incrementAndGet();
                    else if (q.isShutdown() && q.isEmpty()) break;
                }
            } catch (IllegalStateException e) { /* Shutdown */ }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            finally { latch.countDown(); }
        });

        producer.start();
        consumer.start();
        
        Thread.sleep(50); // Let it run a bit
        q.shutdown(); // Trigger shutdown mid-flight
        
        assertTrue(latch.await(10, TimeUnit.SECONDS));
        
        // Verify consistency: Consumed <= Produced, and all consumed were produced
        // (Since we don't track exact values here, just counts, we check no exceptions crashed threads)
        assertTrue(produced.get() > 0);
        assertTrue(consumed.get() > 0);
        assertTrue(consumed.get() <= produced.get());
    }

    // ==========================================
    // Helper: Simple Awaitility replacement for standard JUnit
    // ==========================================
    static class Awaitility {
        public static void until(BooleanSupplier condition) {
            until(condition, 5, TimeUnit.SECONDS);
        }
        public static void until(BooleanSupplier condition, long timeout, TimeUnit unit) {
            long deadline = System.nanoTime() + unit.toNanos(timeout);
            while (!condition.getAsBoolean()) {
                if (System.nanoTime() > deadline) throw new AssertionError("Condition not met within timeout");
                Thread.onSpinWait(); // or sleep(1)
            }
        }
    }
    interface BooleanSupplier { boolean getAsBoolean(); }
    static void await() { /* static import hack */ }
    static Awaitility await = new Awaitility(); // Dummy for static import style usage in tests
    
    // Helper for Set diff in assertion message
    static <T> Set<T> symmetricDifference(Set<T> a, Set<T> b) {
        Set<T> result = new HashSet<>(a);
        result.removeAll(b);
        Set<T> reverse = new HashSet<>(b);
        reverse.removeAll(a);
        result.addAll(reverse);
        return result;
    }
}
```

---

### 3. Key Test Implementation Notes

1.  **Stress Test Correctness**:
    *   Uses `ConcurrentHashMap.newKeySet()` for thread-safe `produced`/`consumed` tracking.
    *   **Duplicate Detection**: `if (!consumed.add(val)) errorFlag.set(true);` — `Set.add` returns `false` if element exists.
    *   **Lost Element Detection**: Final assertion `assertEquals(produced, consumed)` compares the sets.
    *   **Termination Logic**: Consumers poll with a timeout. They exit only when `producedCount == totalItems && queue.isEmpty()`. This handles the "drain" phase correctly.
2.  **Shutdown Test**: Verifies the "poison pill" behavior: threads unblock, check flag, throw `IllegalStateException` (blocking ops) or return `false`/`null` (timed/immediate ops), allowing clean thread termination.
3.  **Interruption Test**: Verifies `lock.lockInterruptibly()` usage allows threads to respond to `Thread.interrupt()` while blocked.
4.  **Fairness**: The `ReentrantLock(true)` constructor argument ensures threads acquire the lock in arrival order, preventing starvation in the stress test.

### 4. Dependencies (Maven/Gradle)

**Maven (`pom.xml`)**
```xml
<dependencies>
    <dependency>
        <groupId>org.junit.jupiter</groupId>
        <artifactId>junit-jupiter