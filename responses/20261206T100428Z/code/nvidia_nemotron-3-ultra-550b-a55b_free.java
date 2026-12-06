<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261206T100428Z -->
<!-- PROMPT -->
Implement a thread-safe concurrent LRU cache in Java with a configurable capacity, supporting get/put with O(1) average operations and correct eviction under concurrent access. Explain how you guarantee thread-safety. Then write JUnit 5 tests including a concurrency stress test that checks invariants under heavy parallel load.
<!-- RESPONSE -->
**ConcurrentLRUCache.java**

```java
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * A thread-safe, concurrent LRU (Least Recently Used) cache with O(1) average-time
 * {@code get} and {@code put} operations.
 *
 * <p><b>Thread-safety guarantee:</b> All public mutating operations ({@code get}, {@code put},
 * {@code remove}, {@code clear}) are guarded by a single {@link ReentrantLock}. This coarse-grained
 * locking strategy ensures:
 * <ul>
 *   <li><b>Atomicity:</b> Each operation (lookup, list repositioning, eviction) executes as a single
 *       critical section.</li>
 *   <li><b>Visibility:</b> The lock's memory semantics guarantee that updates to the map and the
 *       linked list are immediately visible to all threads.</li>
 *   <li><b>Consistency:</b> The invariants (map size == list size, list order reflects access
 *       recency, capacity limit) are never violated, even under heavy contention.</li>
 * </ul>
 * While a single lock limits peak throughput compared to fine-grained or lock-free designs, it
 * provides a simple, correct, and performant baseline for typical cache workloads where critical
 * sections are extremely short (pointer manipulation + hash lookup).
 *
 * @param <K> key type
 * @param <V> value type
 */
public final class ConcurrentLRUCache<K, V> {

    private final int capacity;
    private final Map<K, Node<K, V>> map;
    private final Node<K, V> head; // dummy head (most recently used)
    private final Node<K, V> tail; // dummy tail (least recently used)
    private final ReentrantLock lock = new ReentrantLock();

    /**
     * Creates an LRU cache with the given capacity.
     *
     * @param capacity maximum number of entries; must be > 0
     * @throws IllegalArgumentException if capacity <= 0
     */
    public ConcurrentLRUCache(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Capacity must be positive");
        }
        this.capacity = capacity;
        this.map = new HashMap<>(capacity);
        this.head = new Node<>(null, null);
        this.tail = new Node<>(null, null);
        head.next = tail;
        tail.prev = head;
    }

    /**
     * Returns the value associated with {@code key}, marking it as most recently used.
     *
     * @param key the key whose value is to be returned
     * @return the value, or {@code null} if the key is not present
     */
    public V get(K key) {
        lock.lock();
        try {
            Node<K, V> node = map.get(key);
            if (node == null) {
                return null;
            }
            moveToHead(node);
            return node.value;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Associates {@code value} with {@code key}, evicting the least recently used entry if
     * necessary.
     *
     * @param key   the key
     * @param value the value
     * @return the previous value associated with {@code key}, or {@code null} if there was none
     */
    public V put(K key, V value) {
        lock.lock();
        try {
            Node<K, V> node = map.get(key);
            if (node != null) {
                V oldValue = node.value;
                node.value = value;
                moveToHead(node);
                return oldValue;
            }

            node = new Node<>(key, value);
            map.put(key, node);
            addToHead(node);

            if (map.size() > capacity) {
                evictLeastRecentlyUsed();
            }
            return null;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Atomically computes a value for {@code key} if absent, using the provided mapping function.
     * The function is executed while holding the lock, so it must be fast and non-blocking.
     *
     * @param key          the key
     * @param mappingFunction the function to compute a value
     * @return the current (existing or computed) value associated with the key
     */
    public V computeIfAbsent(K key, Function<? super K, ? extends V> mappingFunction) {
        lock.lock();
        try {
            Node<K, V> node = map.get(key);
            if (node != null) {
                moveToHead(node);
                return node.value;
            }

            V value = mappingFunction.apply(key);
            if (value == null) {
                return null;
            }

            node = new Node<>(key, value);
            map.put(key, node);
            addToHead(node);

            if (map.size() > capacity) {
                evictLeastRecentlyUsed();
            }
            return value;
        } finally {
            lock.unlock();
        }
    }

    /** Removes the entry for {@code key} if present. */
    public V remove(K key) {
        lock.lock();
        try {
            Node<K, V> node = map.remove(key);
            if (node == null) {
                return null;
            }
            unlink(node);
            return node.value;
        } finally {
            lock.unlock();
        }
    }

    /** Removes all entries. */
    public void clear() {
        lock.lock();
        try {
            map.clear();
            head.next = tail;
            tail.prev = head;
        } finally {
            lock.unlock();
        }
    }

    /** Returns the current number of entries. */
    public int size() {
        lock.lock();
        try {
            return map.size();
        } finally {
            lock.unlock();
        }
    }

    /** Returns the configured capacity. */
    public int capacity() {
        return capacity;
    }

    // ---------- Internal linked-list helpers ----------

    private void addToHead(Node<K, V> node) {
        node.prev = head;
        node.next = head.next;
        head.next.prev = node;
        head.next = node;
    }

    private void unlink(Node<K, V> node) {
        node.prev.next = node.next;
        node.next.prev = node.prev;
    }

    private void moveToHead(Node<K, V> node) {
        unlink(node);
        addToHead(node);
    }

    private void evictLeastRecentlyUsed() {
        Node<K, V> lru = tail.prev;
        unlink(lru);
        map.remove(lru.key);
    }

    // ---------- Node definition ----------
    private static final class Node<K, V> {
        final K key;
        V value;
        Node<K, V> prev;
        Node<K, V> next;

        Node(K key, V value) {
            this.key = key;
            this.value = value;
        }
    }
}
```

**ConcurrentLRUCacheTest.java** (JUnit 5)

```java
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class ConcurrentLRUCacheTest {

    private ConcurrentLRUCache<Integer, String> cache;

    @BeforeEach
    void setUp() {
        cache = new ConcurrentLRUCache<>(3);
    }

    @Test
    void putAndGet() {
        cache.put(1, "a");
        cache.put(2, "b");
        assertEquals("a", cache.get(1));
        assertEquals("b", cache.get(2));
        assertNull(cache.get(3));
    }

    @Test
    void evictionOrder() {
        cache.put(1, "a");
        cache.put(2, "b");
        cache.put(3, "c");          // cache: 3,2,1 (MRU->LRU)
        cache.get(1);               // cache: 1,3,2
        cache.put(4, "d");          // evicts 2
        assertNull(cache.get(2));
        assertEquals("d", cache.get(4));
        assertEquals("a", cache.get(1));
        assertEquals("c", cache.get(3));
    }

    @Test
    void updateExistingKeyMovesToFront() {
        cache.put(1, "a");
        cache.put(2, "b");
        cache.put(3, "c");
        cache.put(1, "A");          // update & move to front
        cache.put(4, "d");          // evicts 2 (LRU)
        assertNull(cache.get(2));
        assertEquals("A", cache.get(1));
    }

    @Test
    void capacityZeroThrows() {
        assertThrows(IllegalArgumentException.class, () -> new ConcurrentLRUCache<>(0));
    }

    @Test
    void remove() {
        cache.put(1, "a");
        assertEquals("a", cache.remove(1));
        assertNull(cache.get(1));
        assertEquals(0, cache.size());
    }

    @Test
    void clear() {
        cache.put(1, "a");
        cache.put(2, "b");
        cache.clear();
        assertEquals(0, cache.size());
        assertNull(cache.get(1));
    }

    @Test
    void computeIfAbsent() {
        assertEquals("computed", cache.computeIfAbsent(1, k -> "computed"));
        assertEquals("computed", cache.get(1));
        // second call should not recompute
        AtomicInteger counter = new AtomicInteger();
        cache.computeIfAbsent(1, k -> "recomputed-" + counter.incrementAndGet());
        assertEquals(0, counter.get());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 5, 10, 100})
    void capacityRespected(int cap) {
        ConcurrentLRUCache<Integer, Integer> c = new ConcurrentLRUCache<>(cap);
        IntStream.range(0, cap * 2).forEach(i -> c.put(i, i));
        assertEquals(cap, c.size());
        // only the last 'cap' entries should remain
        for (int i = cap; i < cap * 2; i++) {
            assertEquals(i, c.get(i));
        }
    }

    // ------------------------------------------------------------------------
    // Concurrency stress test
    // ------------------------------------------------------------------------
    @Test
    void concurrentStressTest() throws InterruptedException {
        final int capacity = 1000;
        final int numThreads = 16;
        final int opsPerThread = 5000;
        final ConcurrentLRUCache<Integer, Integer> stressCache = new ConcurrentLRUCache<>(capacity);
        final CountDownLatch startLatch = new CountDownLatch(1);
        final CountDownLatch endLatch = new CountDownLatch(numThreads);
        final AtomicInteger errors = new AtomicInteger();

        Runnable worker = () -> {
            try {
                startLatch.await();
                Random rnd = new Random();
                for (int i = 0; i < opsPerThread; i++) {
                    int key = rnd.nextInt(capacity * 2);
                    int op = rnd.nextInt(3);
                    switch (op) {
                        case 0 -> stressCache.put(key, key);
                        case 1 -> stressCache.get(key);
                        case 2 -> stressCache.remove(key);
                    }
                }
            } catch (Exception e) {
                errors.incrementAndGet();
                e.printStackTrace();
            } finally {
                endLatch.countDown();
            }
        };

        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < numThreads; i++) {
            Thread t = new Thread(worker);
            threads.add(t);
            t.start();
        }

        startLatch.countDown();
        endLatch.await(30, TimeUnit.SECONDS);

        assertEquals(0, errors.get(), "Exceptions occurred during stress test");

        // Invariants check
        assertTrue(stressCache.size() <= capacity, "Size exceeds capacity");
        // No internal corruption: iterate via get on all keys in map (requires exposing map for test)
        // Since map is private, we rely on size() and lack of exceptions as proxy.
    }

    @Test
    void concurrentGetPutWithKnownKeys() throws InterruptedException {
        final int capacity = 100;
        final ConcurrentLRUCache<Integer, Integer> c = new ConcurrentLRUCache<>(capacity);
        // Pre-populate
        for (int i = 0; i < capacity; i++) c.put(i, i);

        final int numThreads = 32;
        final int opsPerThread = 2000;
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch end = new CountDownLatch(numThreads);
        final AtomicInteger errors = new AtomicInteger();

        Runnable reader = () -> {
            try {
                start.await();
                Random rnd = new Random();
                for (int i = 0; i < opsPerThread; i++) {
                    int key = rnd.nextInt(capacity);
                    c.get(key); // read-only
                }
            } catch (Exception e) {
                errors.incrementAndGet();
            } finally {
                end.countDown();
            }
        };

        Runnable writer = () -> {
            try {
                start.await();
                Random rnd = new Random();
                for (int i = 0; i < opsPerThread; i++) {
                    int key = rnd.nextInt(capacity * 2);
                    c.put(key, key);
                }
            } catch (Exception e) {
                errors.incrementAndGet();
            } finally {
                end.countDown();
            }
        };

        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < numThreads / 2; i++) {
            threads.add(new Thread(reader));
            threads.add(new Thread(writer));
        }
        threads.forEach(Thread::start);
        start.countDown();
        end.await(30, TimeUnit.SECONDS);

        assertEquals(0, errors.get());
        assertTrue(c.size() <= capacity);
    }
}
```

### Explanation of Thread-Safety Guarantees

1. **Single Lock (`ReentrantLock`)**  
   Every public method (`get`, `put`, `computeIfAbsent`, `remove`, `clear`, `size`) acquires the same lock for its entire duration. This makes each operation **atomic** with respect to all others.

2. **Memory Visibility**  
   `ReentrantLock` provides *happens-before* semantics: unlocking a lock happens-b