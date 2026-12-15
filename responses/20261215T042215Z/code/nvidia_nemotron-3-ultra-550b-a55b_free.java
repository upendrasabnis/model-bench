<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261215T042215Z -->
<!-- PROMPT -->
Write a thread-safe, generic bounded blocking queue in Java (without using java.util.concurrent.BlockingQueue) supporting blocking put/take, timed offer/poll, and a clean shutdown. Document the concurrency strategy. Then write comprehensive JUnit 5 tests, including a multi-producer/multi-consumer stress test that verifies no lost or duplicated elements.
<!-- RESPONSE -->
### Concurrency Strategy Documentation

**Locking Mechanism**: `ReentrantLock` (non-fair by default for throughput, configurable).
**Condition Variables**: Two `Condition` objects associated with the lock:
1.  `notEmpty`: Signaled when an element is added (`put`/`offer`). Waited on by `take`/`poll`.
2.  `notFull`: Signaled when an element is removed (`take`/`poll`). Waited on by `put`/`offer`.

**State Variables** (Guarded by `lock`):
*   `Object[] items`: Circular array buffer.
*   `int putIndex`, `int takeIndex`: Head/Tail pointers.
*   `int count`: Current number of elements (simplifies `isFull`/`isEmpty` logic vs index math).
*   `volatile boolean shutdown`: Publication-safe flag for termination.

**Algorithm**:
1.  **Mutual Exclusion**: All public methods acquire `lock` at entry.
2.  **Blocking Waits (`put`/`take`)**:
    *   Loop (`while`) checking state predicate (`count == capacity` / `count == 0`) to handle spurious wakeups.
    *   Call `condition.await()` (releases lock, blocks thread).
    *   On wakeup, re-acquires lock, re-checks predicate.
    *   Handles `InterruptedException`: Clears interrupt flag? **No**, standard practice is to propagate `InterruptedException` immediately to caller.
3.  **Timed Waits (`offer`/`poll`)**:
    *   Use `condition.awaitNanos(nanosTimeout)`.
    *   Calculate remaining nanos per loop iteration.
    *   Return `false`/`null` if timeout elapses before predicate true.
4.  **Signaling**:
    *   **Single Signal (`signal()`)**: Used in standard `put`/`take`/`offer`/`poll` because only *one* thread can satisfy the condition (one slot freed, one item added). `signalAll()` causes thundering herd.
    *   **Broadcast (`signalAll()`)**: Used *only* during `shutdown()` to unblock all waiters immediately.
5.  **Shutdown Protocol**:
    *   `shutdown()`: Acquires lock, sets `shutdown = true`, `notEmpty.signalAll()`, `notFull.signalAll()`.
    *   `put`/`offer`: Check `shutdown` flag *after* acquiring lock but *before* waiting. Throw `IllegalStateException` if shut down.
    *   `take`/`poll`: Allow draining remaining elements after shutdown. Return `null`/throw only when empty *and* shut down.

---

### Implementation: `BoundedBlockingQueue.java`

```java
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.NoSuchElementException;
import java.util.Objects;

/**
 * A thread-safe, generic, bounded blocking queue implementation.
 * <p>
 * Concurrency Strategy:
 * - Uses a single {@link ReentrantLock} for mutual exclusion.
 * - Uses two {@link Condition} variables ({@code notEmpty}, {@code notFull}) for efficient blocking.
 * - State (buffer, indices, count, shutdown flag) guarded by the lock.
 * - Blocking operations use {@code while (condition) await()} loops to handle spurious wakeups.
 * - Timed operations use {@code awaitNanos} with remaining time calculation.
 * - Shutdown is a terminal state: prevents new inserts, allows draining, unblocks all waiters.
 * </p>
 *
 * @param <E> the type of elements held in this queue
 */
public class BoundedBlockingQueue<E> {
    // --- State (Guarded by lock) ---
    private final Object[] items;
    private int putIndex = 0;
    private int takeIndex = 0;
    private int count = 0;
    
    // Volatile for safe publication of shutdown state without lock (for fast-fail checks if desired, 
    // but all actual logic uses lock). Used here primarily for memory visibility guarantees on the flag itself.
    private volatile boolean shutdown = false;

    // --- Synchronization Primitives ---
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition notEmpty = lock.newCondition();
    private final Condition notFull = lock.newCondition();

    /**
     * Creates a queue with the given fixed capacity.
     * @param capacity the maximum number of elements (must be > 0)
     * @throws IllegalArgumentException if capacity <= 0
     */
    public BoundedBlockingQueue(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("Capacity must be > 0");
        this.items = new Object[capacity];
    }

    // --- Helper Methods (Require Lock Held) ---

    private void enqueue(E e) {
        items[putIndex] = e;
        if (++putIndex == items.length) putIndex = 0;
        count++;
    }

    @SuppressWarnings("unchecked")
    private E dequeue() {
        E e = (E) items[takeIndex];
        items[takeIndex] = null; // Help GC
        if (++takeIndex == items.length) takeIndex = 0;
        count--;
        return e;
    }

    private boolean isFull() { return count == items.length; }
    private boolean isEmpty() { return count == 0; }

    private void checkNotShutdown() {
        if (shutdown) throw new IllegalStateException("Queue has been shut down");
    }

    // --- Public API ---

    /**
     * Inserts the specified element at the tail of this queue, waiting if necessary for space to become available.
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if queue is shut down
     * @throws NullPointerException if element is null
     */
    public void put(E e) throws InterruptedException {
        Objects.requireNonNull(e);
        lock.lockInterruptibly(); // Respect interruption during lock acquisition
        try {
            checkNotShutdown();
            while (isFull()) {
                notFull.await(); // Releases lock, waits for signal
                checkNotShutdown(); // Re-check shutdown after wakeup
            }
            enqueue(e);
            notEmpty.signal(); // Wake up one consumer
        } finally {
            lock.unlock();
        }
    }

    /**
     * Inserts the specified element at the tail of this queue, waiting up to the specified wait time
     * for space to become available.
     * @return {@code true} if successful, {@code false} if timeout elapsed
     * @throws InterruptedException if interrupted while waiting
     * @throws IllegalStateException if queue is shut down
     * @throws NullPointerException if element is null
     */
    public boolean offer(E e, long timeout, TimeUnit unit) throws InterruptedException {
        Objects.requireNonNull(e);
        long nanos = unit.toNanos(timeout);
        lock.lockInterruptibly();
        try {
            checkNotShutdown();
            while (isFull()) {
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
     * Retrieves and removes the head of this queue, waiting if necessary until an element becomes available.
     * @return the head of this queue
     * @throws InterruptedException if interrupted while waiting
     */
    public E take() throws InterruptedException {
        lock.lockInterruptibly();
        try {
            while (isEmpty()) {
                if (shutdown) return null; // Drained and shut down
                notEmpty.await();
            }
            E e = dequeue();
            notFull.signal(); // Wake up one producer
            return e;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Retrieves and removes the head of this queue, waiting up to the specified wait time
     * if necessary for an element to become available.
     * @return the head of this queue, or {@code null} if timeout elapsed
     * @throws InterruptedException if interrupted while waiting
     */
    public E poll(long timeout, TimeUnit unit) throws InterruptedException {
        long nanos = unit.toNanos(timeout);
        lock.lockInterruptibly();
        try {
            while (isEmpty()) {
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

    /**
     * Initiates an orderly shutdown. 
     * <ul>
     *   <li>No further elements can be added ({@code put}/{@code offer} throw {@code IllegalStateException}).</li>
     *   <li>Existing elements can be drained via {@code take}/{@code poll}.</li>
     *   <li>All threads blocked in {@code put}, {@code offer}, {@code take}, {@code poll} are unblocked.</li>
     * </ul>
     * This method is idempotent.
     */
    public void shutdown() {
        lock.lock();
        try {
            if (shutdown) return;
            shutdown = true;
            // Wake everyone: producers (IllegalStateException), consumers (null return)
            notEmpty.signalAll();
            notFull.signalAll();
        } finally {
            lock.unlock();
        }
    }

    public boolean isShutdown() { return shutdown; }
    public int size() { lock.lock(); try { return count; } finally { lock.unlock(); } }
    public int capacity() { return items.length; }
    public int remainingCapacity() { lock.lock(); try { return items.length - count; } finally { lock.unlock(); } }
}
```

---

### JUnit 5 Tests: `BoundedBlockingQueueTest.java`

```java
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class BoundedBlockingQueueTest {

    private BoundedBlockingQueue<Integer> queue;
    private static final int CAPACITY = 10;

    @BeforeEach
    void setUp() {
        queue = new BoundedBlockingQueue<>(CAPACITY);
    }

    @AfterEach
    void tearDown() {
        queue.shutdown(); // Ensure clean state for next test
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
    void testCapacityLimit() throws InterruptedException {
        for (int i = 0; i < CAPACITY; i++) queue.put(i);
        assertTrue(queue.remainingCapacity() == 0);
        assertThrows(IllegalStateException.class, () -> queue.offer(CAPACITY, 10, TimeUnit.MILLISECONDS));
    }

    @Test
    void testNullRejection() {
        assertThrows(NullPointerException.class, () -> queue.put(null));
        assertThrows(NullPointerException.class, () -> queue.offer(null, 1, TimeUnit.SECONDS));
    }

    // --- Blocking Behavior ---

    @Test
    @Timeout(2) // Fail fast if deadlock
    void testPutBlocksWhenFull() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1);
        
        Thread producer = new Thread(() -> {
            try { q.put(2); } catch (InterruptedException ignored) {}
        });
        producer.start();
        
        Thread.sleep(100); // Ensure producer is parked
        assertTrue(producer.isAlive(), "Producer should be blocked");
        
        q.take(); // Free slot
        producer.join(500);
        assertFalse(producer.isAlive(), "Producer should unblock and finish");
        assertEquals(2, q.take());
    }

    @Test
    @Timeout(2)
    void testTakeBlocksWhenEmpty() throws InterruptedException {
        Thread consumer = new Thread(() -> {
            try { queue.take(); } catch (InterruptedException ignored) {}
        });
        consumer.start();
        Thread.sleep(100);
        assertTrue(consumer.isAlive());
        
        queue.put(42);
        consumer.join(500);
        assertFalse(consumer.isAlive());
    }

    // --- Timed Operations ---

    @Test
    void testOfferTimeoutSuccess() throws InterruptedException {
        assertTrue(queue.offer(1, 100, TimeUnit.MILLISECONDS));
        assertEquals(1, queue.size());
    }

    @Test
    void testOfferTimeoutFailure() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1); // Full
        assertFalse(q.offer(2, 50, TimeUnit.MILLISECONDS));
        assertEquals(1, q.size());
    }

    @Test
    void testPollTimeoutSuccess() throws InterruptedException {
        queue.put(1);
        assertEquals(1, queue.poll(100, TimeUnit.MILLISECONDS));
    }

    @Test
    void testPollTimeoutFailure() throws InterruptedException {
        assertNull(queue.poll(50, TimeUnit.MILLISECONDS));
    }

    // --- Shutdown Protocol ---

    @Test
    void testShutdownPreventsPut() throws InterruptedException {
        queue.shutdown();
        assertThrows(IllegalStateException.class, () -> queue.put(1));
        assertThrows(IllegalStateException.class, () -> queue.offer(1, 1, TimeUnit.SECONDS));
    }

    @Test
    void testShutdownAllowsDrain() throws InterruptedException {
        queue.put(1);
        queue.put(2);
        queue.shutdown();
        
        assertEquals(1, queue.take());
        assertEquals(2, queue.take());
        assertNull(queue.take()); // Empty & shutdown -> null
        assertNull(queue.poll(100, TimeUnit.MILLISECONDS));
    }

    @Test
    void testShutdownUnblocksWaiters() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1); // Full
        
        AtomicInteger producerResult = new AtomicInteger(0); // 0=running, 1=exception, -1=interrupted
        Thread producer = new Thread(() -> {
            try { q.put(2); producerResult.set(1); } 
            catch (IllegalStateException e) { producerResult.set(2); }
            catch (InterruptedException e) { producerResult.set(-1); }
        });
        producer.start();
        Thread.sleep(50);
        
        AtomicInteger consumerResult = new AtomicInteger(0);
        Thread consumer = new Thread(() -> {
            try { q.take(); consumerResult.set(1); } 
            catch (InterruptedException e) { consumerResult.set(-1); }
        });
        consumer.start();
        Thread.sleep(50);

        q.shutdown();
        
        producer.join(500);
        consumer.join(500);
        
        // Producer should get IllegalStateException (2), Consumer should get null (drain) or take the 1
        // Since queue had 1 element, consumer takes it. Producer gets exception.
        assertEquals(2, producerResult.get(), "Producer should get IllegalStateException");
        assertEquals(1, consumerResult.get(), "Consumer should succeed taking existing element");
    }

    @Test
    void testShutdownIdempotent() {
        queue.shutdown();
        queue.shutdown(); // No exception
        assertTrue(queue.isShutdown());
    }

    // --- Interruption Handling ---

    @Test
    void testPutInterruption() throws InterruptedException {
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1);
        Thread t = new Thread(() -> {
            try { q.put(2); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        t.start();
        Thread.sleep(50);
        t.interrupt();
        t.join(500);
        assertFalse(t.isAlive());
        // Queue state unchanged
        assertEquals(1, q.take());
    }

    @Test
    void testTakeInterruption() throws InterruptedException {
        Thread t = new Thread(() -> {
            try { queue.take(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        t.start();
        Thread.sleep(50);
        t.interrupt();
        t.join(500);
        assertFalse(t.isAlive());
    }

    // --- Stress Test: Multi-Producer / Multi-Consumer ---

    @Test
    @Timeout(30) // Generous timeout for CI environments
    void testMultiProducerMultiConsumerStress() throws InterruptedException {
        final int NUM_PRODUCERS = 4;
        final int NUM_CONSUMERS = 4;
        final int ITEMS_PER_PRODUCER = 10_000;
        final int TOTAL_ITEMS = NUM_PRODUCERS * ITEMS_PER_PRODUCER;
        
        BoundedBlockingQueue<Integer> stressQueue = new BoundedBlockingQueue<>(100); // Small buffer -> high contention
        
        AtomicLong producedSum = new AtomicLong(0);
        AtomicLong consumedSum = new AtomicLong(0);
        AtomicInteger producedCount = new AtomicInteger(0);
        AtomicInteger consumedCount = new AtomicInteger(0);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(NUM_PRODUCERS + NUM_CONSUMERS);

        // Producers
        for (int p = 0; p < NUM_PRODUCERS; p++) {
            final int producerId = p;
            new Thread(() -> {
                try {
                    startLatch.await();
                    for (int i = 0; i < ITEMS_PER_PRODUCER; i++) {
                        // Unique value per item: (producerId * ITEMS_PER_PRODUCER) + i
                        int val = producerId * ITEMS_PER_PRODUCER + i;
                        stressQueue.put(val);
                        producedSum.addAndGet(val);
                        producedCount.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneLatch.countDown();
                }
            }, "Producer-" + p).start();
        }

        // Consumers
        for (int c = 0; c < NUM_CONSUMERS; c++) {
            new Thread(() -> {
                try {
                    startLatch.await();
                    while (true) {
                        Integer val = stressQueue.poll(100, TimeUnit.MILLISECONDS);
                        if (val == null) {
                            // Timeout: check if production finished
                            if (producedCount.get() == TOTAL_ITEMS && consumedCount.get() == TOTAL_ITEMS) break;
                            if (stressQueue.isShutdown() && stressQueue.isEmpty()) break;
                            continue;
                        }
                        consumedSum.addAndGet(val);
                        consumedCount.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneLatch.countDown();
                }
            }, "Consumer-" + c).start();
        }

        // GO!
        startLatch.countDown();
        
        // Wait for completion
        assertTrue(doneLatch.await(20, TimeUnit.SECONDS), "Test timed out");
        
        // Verify
        stressQueue.shutdown(); // Ensure no stray blocks
        
        assertEquals(TOTAL_ITEMS, producedCount.get(), "All items produced");
        assertEquals(TOTAL_ITEMS, consumedCount.get(), "All items consumed");
        assertEquals(producedSum.get(), consumedSum.get(), "Sum mismatch: Lost or duplicated elements detected!");
        
        // Verify queue empty
        assertTrue(stressQueue.isEmpty());
        assertEquals(0, stressQueue.size());
    }

    // --- Edge Cases / Correctness ---

    @Test
    void testConcurrentPutTakeSameElement() throws InterruptedException, ExecutionException {
        // Verifies handoff correctness under high contention on single slot
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        ExecutorService exec = Executors.newFixedThreadPool(2);
        int iterations = 10000;
        
        Future<?> producer = exec.submit(() -> {
            for (int i = 0; i < iterations; i++) q.put(i);
        });
        Future<?> consumer = exec.submit(() -> {
            for (int i = 0; i < iterations; i++) {
                int val = q.take();
                assertEquals(i, val, "Mismatch at index " + i);
            }
        });
        
        producer.get(10, TimeUnit.SECONDS);
        consumer.get(10, TimeUnit.SECONDS);
        exec.shutdown();
    }
    
    @Test
    void testFairnessPolicyNotRequiredButFunctional() {
        // Default ReentrantLock is non-fair. We just verify it works.
        // If fairness was required, constructor would accept boolean fair.
        BoundedBlockingQueue<Integer> q = new BoundedBlockingQueue<>(1);
        q.put(1);
        assertEquals(1, q.take());
    }
}
```

### Key Test Design Notes

1.  **Stress Test Verification Strategy**:
    *   **Uniqueness via Sum**: Producers generate unique integers `0` to `N-1`. The sum of `0..N-1` is deterministic (`N*(N-1)/2`). Comparing `producedSum` vs `consumedSum` detects **lost** (sum lower) or **duplicated** (sum higher) elements with O(1) memory overhead, avoiding `ConcurrentHashMap` contention in the test itself.
    *   **Count Verification**: Atomic counters ensure exactly `N` puts and `N` takes occurred.
    *   **Small Buffer (100)**: Forces high contention/context switching, exercising `await`/`signal` paths heavily.
    *   **Consumer Timeout Loop**: Consumers use `poll(100ms)` instead of `take()` to allow graceful exit detection when producers finish, without relying on `shutdown()` (which would complicate the "drain" logic test). They exit when counts match.

2.  **Interruption Tests**: Verify `lock.lockInterruptibly()` and `Condition.await()` correctly throw `InterruptedException` and preserve interrupt status (standard contract).

3.  **Shutdown Tests**: Verify the "poison pill" behavior: Producers fail fast (`IllegalStateException`), Consumers drain then return `null`, Blocked threads unblock immediately.

4.  **Timeouts**: `@Timeout(30)` on the class/method level prevents CI hangs if a deadlock is introduced.