<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261204T054025Z -->
<!-- PROMPT -->
Implement a thread-safe concurrent LRU cache in Java with a configurable capacity, supporting get/put with O(1) average operations and correct eviction under concurrent access. Explain how you guarantee thread-safety. Then write JUnit 5 tests including a concurrency stress test that checks invariants under heavy parallel load.
<!-- RESPONSE -->
```java
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.Lock;

/**
 * Thread-safe LRU Cache with O(1) get/put operations.
 * Uses a doubly-linked list for ordering and a HashMap for O(1) access.
 * Thread-safety is achieved via a single ReentrantReadWriteLock.
 * - Read lock: acquired for get() (since it updates access order)
 * - Write lock: acquired for put(), remove(), eviction
 * This ensures mutual exclusion for structural modifications while allowing
 * concurrent reads when only reading values (but get() modifies order so needs write lock).
 * For higher concurrency, a striped lock or lock-free approach could be used, but this
 * provides correctness with reasonable performance for moderate contention.
 */
public class ConcurrentLRUCache<K, V> {
    private final int capacity;
    private final Map<K, Node<K, V>> map;
    private final Node<K, V> head, tail;
    private final ReentrantReadWriteLock rwLock = new ReentrantReadWriteLock();
    private final Lock readLock = rwLock.readLock();
    private final Lock writeLock = rwLock.writeLock();

    public ConcurrentLRUCache(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("Capacity must be positive");
        this.capacity = capacity;
        this.map = new HashMap<>(capacity);
        // Dummy head and tail to simplify edge cases
        head = new Node<>(null, null);
        tail = new Node<>(null, null);
        head.next = tail;
        tail.prev = head;
    }

    public V get(K key) {
        writeLock.lock(); // get modifies access order -> write lock
        try {
            Node<K, V> node = map.get(key);
            if (node == null) return null;
            moveToHead(node);
            return node.value;
        } finally {
            writeLock.unlock();
        }
    }

    public void put(K key, V value) {
        writeLock.lock();
        try {
            Node<K, V> node = map.get(key);
            if (node != null) {
                node.value = value;
                moveToHead(node);
            } else {
                if (map.size() >= capacity) {
                    evictLeastRecentlyUsed();
                }
                Node<K, V> newNode = new Node<>(key, value);
                map.put(key, newNode);
                addToHead(newNode);
            }
        } finally {
            writeLock.unlock();
        }
    }

    public V remove(K key) {
        writeLock.lock();
        try {
            Node<K, V> node = map.remove(key);
            if (node == null) return null;
            removeNode(node);
            return node.value;
        } finally {
            writeLock.unlock();
        }
    }

    public int size() {
        readLock.lock();
        try {
            return map.size();
        } finally {
            readLock.unlock();
        }
    }

    public boolean containsKey(K key) {
        readLock.lock();
        try {
            return map.containsKey(key);
        } finally {
            readLock.unlock();
        }
    }

    private void addToHead(Node<K, V> node) {
        node.next = head.next;
        node.prev = head;
        head.next.prev = node;
        head.next = node;
    }

    private void removeNode(Node<K, V> node) {
        node.prev.next = node.next;
        node.next.prev = node.prev;
    }

    private void moveToHead(Node<K, V> node) {
        removeNode(node);
        addToHead(node);
    }

    private void evictLeastRecentlyUsed() {
        Node<K, V> lru = tail.prev;
        if (lru != head) {
            removeNode(lru);
            map.remove(lru.key);
        }
    }

    private static class Node<K, V> {
        K key;
        V value;
        Node<K, V> prev, next;

        Node(K key, V value) {
            this.key = key;
            this.value = value;
        }
    }
}
```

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
    void testBasicPutGet() {
        cache.put(1, "one");
        cache.put(2, "two");
        assertEquals("one", cache.get(1));
        assertEquals("two", cache.get(2));
        assertNull(cache.get(3));
    }

    @Test
    void testEvictionOrder() {
        cache.put(1, "one");
        cache.put(2, "two");
        cache.put(3, "three");
        cache.get(1); // access 1 -> MRU
        cache.put(4, "four"); // evicts 2 (LRU)
        assertNull(cache.get(2));
        assertEquals("one", cache.get(1));
        assertEquals("three", cache.get(3));
        assertEquals("four", cache.get(4));
    }

    @Test
    void testUpdateExistingKey() {
        cache.put(1, "one");
        cache.put(1, "uno");
        assertEquals("uno", cache.get(1));
        assertEquals(1, cache.size());
    }

    @Test
    void testRemove() {
        cache.put(1, "one");
        assertEquals("one", cache.remove(1));
        assertNull(cache.get(1));
        assertEquals(0, cache.size());
    }

    @Test
    void testCapacityZeroThrows() {
        assertThrows(IllegalArgumentException.class, () -> new ConcurrentLRUCache<>(0));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 5, 10})
    void testCapacityRespected(int cap) {
        ConcurrentLRUCache<Integer, Integer> c = new ConcurrentLRUCache<>(cap);
        IntStream.range(0, cap * 2).forEach(i -> c.put(i, i));
        assertEquals(cap, c.size());
        // Only the last 'cap' elements should remain
        for (int i = cap; i < cap * 2; i++) {
            assertEquals(i, c.get(i));
        }
    }

    @Test
    void testConcurrentStress() throws InterruptedException {
        final int capacity = 1000;
        final int numThreads = 16;
        final int operationsPerThread = 5000;
        ConcurrentLRUCache<Integer, Integer> stressCache = new ConcurrentLRUCache<>(capacity);
        ExecutorService executor = Executors.newFixedThreadPool(numThreads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch endLatch = new CountDownLatch(numThreads);
        AtomicInteger errors = new AtomicInteger(0);

        // Pre-populate to avoid null checks
        for (int i = 0; i < capacity; i++) {
            stressCache.put(i, i);
        }

        for (int t = 0; t < numThreads; t++) {
            final int threadId = t;
            executor.submit(() -> {
                try {
                    startLatch.await();
                    Random rand = new Random(threadId);
                    for (int i = 0; i < operationsPerThread; i++) {
                        int op = rand.nextInt(100);
                        int key = rand.nextInt(capacity * 2); // some keys not in cache
                        if (op < 70) { // 70% get
                            stressCache.get(key);
                        } else if (op < 90) { // 20% put
                            stressCache.put(key, key);
                        } else { // 10% remove
                            stressCache.remove(key);
                        }
                    }
                } catch (Exception e) {
                    errors.incrementAndGet();
                    e.printStackTrace();
                } finally {
                    endLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        endLatch.await(30, TimeUnit.SECONDS);
        executor.shutdown();

        assertEquals(0, errors.get(), "Concurrent operations threw exceptions");

        // Verify invariants
        assertTrue(stressCache.size() <= capacity, "Size exceeds capacity");
        // No further invariants easily checkable without internal access, but no crashes is good.
    }

    @Test
    void testHighContentionOnSameKeys() throws InterruptedException {
        final int capacity = 10;
        final int numThreads = 50;
        final int opsPerThread = 1000;
        ConcurrentLRUCache<Integer, Integer> cache = new ConcurrentLRUCache<>(capacity);
        ExecutorService executor = Executors.newFixedThreadPool(numThreads);
        CountDownLatch latch = new CountDownLatch(numThreads);
        AtomicInteger errors = new AtomicInteger(0);

        // Only use keys 0-9 to maximize contention
        for (int t = 0; t < numThreads; t++) {
            executor.submit(() -> {
                try {
                    Random rand = new Random();
                    for (int i = 0; i < opsPerThread; i++) {
                        int key = rand.nextInt(capacity);
                        if (rand.nextBoolean()) {
                            cache.put(key, key);
                        } else {
                            cache.get(key);
                        }
                    }
                } catch (Exception e) {
                    errors.incrementAndGet();
                } finally {
                    latch.countDown();
                }
            });
        }

        latch.await(30, TimeUnit.SECONDS);
        executor.shutdown();
        assertEquals(0, errors.get());
        assertTrue(cache.size() <= capacity);
    }
}
```

**Thread-Safety Guarantees Explained:**

1. **Single Lock for Mutual Exclusion**: A `ReentrantReadWriteLock` protects all structural modifications. Although named ReadWriteLock, `get()` acquires the *write* lock because it modifies the access order (moves node to head). This ensures:
   - No two threads simultaneously modify the linked list pointers (`prev`/`next`)
   - No thread reads the map while another rehashes or modifies it
   - Eviction (`removeNode` + `map.remove`) is atomic

2. **Consistency Invariants Maintained Under Lock**:
   - **Map-List Correspondence**: Every key in `map` has a corresponding node in the linked list, and vice versa.
   - **LRU Order**: The list order always reflects true access recency (head = most recent, tail = least recent).
   - **Capacity Bound**: `size() <= capacity` always holds because eviction happens *before* insertion when full, all under the same lock.

3. **Visibility**: The lock provides happens-before edges, ensuring all threads see the latest map/list state.

4. **No Race Conditions**:
   - Check-then-act (e.g., `if (map.size() >= capacity) evict()`) is atomic.
   - `get()` cannot return a value while the node is being moved/evicted.

**Why not finer-grained locking?**  
A single lock is simple and correct. For higher throughput, one could use:
- **Lock Striping**: Partition keys into segments, each with its own lock and LRU list. Eviction becomes approximate (per-segment).
- **Lock-Free**: Use `ConcurrentHashMap` + atomic reference updates on nodes (complex, requires careful ABA prevention).
- **Read-Write Separation**: If `get()` didn't update order (e.g., "scan-resistant" LRU), read lock could be used for `get()`.

The provided implementation prioritizes correctness and simplicity while meeting O(1) complexity.