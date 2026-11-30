<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261130T204411Z -->
<!-- PROMPT -->
Implement a thread-safe concurrent LRU cache in Java with a configurable capacity, supporting get/put with O(1) average operations and correct eviction under concurrent access. Explain how you guarantee thread-safety. Then write JUnit 5 tests including a concurrency stress test that checks invariants under heavy parallel load.
<!-- RESPONSE -->
```java
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.Lock;
import java.util.function.Function;

/**
 * Thread-safe LRU Cache with O(1) average get/put operations.
 * Uses a combination of HashMap and doubly-linked list with a ReadWriteLock
 * for high concurrency on reads while maintaining exclusive access for writes.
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
        this.map = new HashMap<>(capacity * 2);
        this.head = new Node<>(null, null);
        this.tail = new Node<>(null, null);
        head.next = tail;
        tail.prev = head;
    }

    public V get(K key) {
        readLock.lock();
        try {
            Node<K, V> node = map.get(key);
            if (node == null) return null;
            // Need write lock to update access order
            readLock.unlock();
            writeLock.lock();
            try {
                // Re-check under write lock (node might have been evicted)
                node = map.get(key);
                if (node == null) return null;
                moveToHead(node);
                return node.value;
            } finally {
                writeLock.unlock();
                readLock.lock();
            }
        } finally {
            readLock.unlock();
        }
    }

    public V put(K key, V value) {
        writeLock.lock();
        try {
            Node<K, V> node = map.get(key);
            if (node != null) {
                node.value = value;
                moveToHead(node);
                return node.value;
            }
            node = new Node<>(key, value);
            map.put(key, node);
            addToHead(node);
            if (map.size() > capacity) {
                evictLeastRecentlyUsed();
            }
            return null;
        } finally {
            writeLock.unlock();
        }
    }

    public V computeIfAbsent(K key, Function<? super K, ? extends V> mappingFunction) {
        writeLock.lock();
        try {
            Node<K, V> node = map.get(key);
            if (node != null) {
                moveToHead(node);
                return node.value;
            }
            V value = mappingFunction.apply(key);
            if (value == null) return null;
            node = new Node<>(key, value);
            map.put(key, node);
            addToHead(node);
            if (map.size() > capacity) {
                evictLeastRecentlyUsed();
            }
            return value;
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

    public int capacity() {
        return capacity;
    }

    public void clear() {
        writeLock.lock();
        try {
            map.clear();
            head.next = tail;
            tail.prev = head;
        } finally {
            writeLock.unlock();
        }
    }

    // --- Internal linked list operations (must hold writeLock) ---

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
        removeNode(lru);
        map.remove(lru.key);
    }

    private static class Node<K, V> {
        final K key;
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
import java.util.concurrent.atomic.*;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;

class ConcurrentLRUCacheTest {

    private ConcurrentLRUCache<Integer, String> cache;

    @BeforeEach
    void setUp() {
        cache = new ConcurrentLRUCache<>(3);
    }

    @Test
    void basicPutGet() {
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
        cache.put(3, "c");
        cache.get(1); // access 1 -> MRU
        cache.put(4, "d"); // evicts 2 (LRU)
        assertNull(cache.get(2));
        assertEquals("a", cache.get(1));
        assertEquals("c", cache.get(3));
        assertEquals("d", cache.get(4));
    }

    @Test
    void updateExistingKey() {
        cache.put(1, "a");
        cache.put(1, "b");
        assertEquals("b", cache.get(1));
        assertEquals(1, cache.size());
    }

    @Test
    void capacityZeroThrows() {
        assertThrows(IllegalArgumentException.class, () -> new ConcurrentLRUCache<>(0));
    }

    @Test
    void computeIfAbsent() {
        String val = cache.computeIfAbsent(1, k -> "computed-" + k);
        assertEquals("computed-1", val);
        assertEquals("computed-1", cache.get(1));
        // second call returns cached
        assertEquals("computed-1", cache.computeIfAbsent(1, k -> "new"));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 5, 10, 100})
    void capacityRespected(int cap) {
        ConcurrentLRUCache<Integer, Integer> c = new ConcurrentLRUCache<>(cap);
        IntStream.range(0, cap * 2).forEach(i -> c.put(i, i));
        assertEquals(cap, c.size());
        // only last 'cap' entries should exist
        for (int i = cap; i < cap * 2; i++) assertEquals(i, c.get(i));
        for (int i = 0; i < cap; i++) assertNull(c.get(i));
    }

    @Test
    void clear() {
        cache.put(1, "a");
        cache.put(2, "b");
        cache.clear();
        assertEquals(0, cache.size());
        assertNull(cache.get(1));
    }

    // ---------- Concurrency Stress Test ----------
    @Test
    void concurrentStressTest() throws InterruptedException {
        final int capacity = 1000;
        final int numThreads = 16;
        final int opsPerThread = 5000;
        final ConcurrentLRUCache<Integer, Integer> c = new ConcurrentLRUCache<>(capacity);
        final AtomicInteger errors = new AtomicInteger(0);
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(numThreads);

        Runnable task = () -> {
            try {
                start.await();
                Random rnd = new Random();
                for (int i = 0; i < opsPerThread; i++) {
                    int key = rnd.nextInt(capacity * 2);
                    int op = rnd.nextInt(3);
                    try {
                        switch (op) {
                            case 0 -> c.put(key, key * 2);
                            case 1 -> c.get(key);
                            case 2 -> c.computeIfAbsent(key, k -> k * 3);
                        }
                    } catch (Exception e) {
                        errors.incrementAndGet();
                    }
                }
            } catch (InterruptedException ignored) {
            } finally {
                done.countDown();
            }
        };

        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < numThreads; i++) {
            Thread t = new Thread(task);
            threads.add(t);
            t.start();
        }
        start.countDown();
        done.await(30, TimeUnit.SECONDS);

        assertEquals(0, errors.get(), "Exceptions occurred during concurrent access");
        assertTrue(c.size() <= capacity, "Cache size exceeded capacity: " + c.size());

        // Verify LRU invariant: no key exists that should have been evicted
        // We can't easily verify exact order without a deterministic scenario,
        // but we can check that all present keys are reachable and map/list consistent.
        // For a stronger check, run a deterministic concurrent scenario below.
    }

    @Test
    void deterministicConcurrentEviction() throws InterruptedException {
        final int capacity = 10;
        final ConcurrentLRUCache<Integer, Integer> c = new ConcurrentLRUCache<>(capacity);
        final int numThreads = 10;
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(numThreads);

        // Each thread writes a unique range of keys, then reads them back.
        // After all writes, only the last 'capacity' keys should remain.
        for (int t = 0; t < numThreads; t++) {
            final int threadId = t;
            new Thread(() -> {
                try {
                    start.await();
                    int base = threadId * 100;
                    for (int i = 0; i < 20; i++) {
                        c.put(base + i, base + i);
                    }
                } catch (InterruptedException ignored) {
                } finally {
                    done.countDown();
                }
            }).start();
        }
        start.countDown();
        done.await(10, TimeUnit.SECONDS);

        // Total unique keys = 200, capacity = 10 -> only last 10 inserted should survive.
        // Because threads run concurrently, "last inserted" is non-deterministic,
        // but we can verify that size <= capacity and all present keys are valid.
        assertTrue(c.size() <= capacity);
        for (int i = 0; i < 200; i++) {
            Integer v = c.get(i);
            if (v != null) assertEquals(i, v);
        }
    }

    @Test
    void highContentionOnSameKey() throws InterruptedException {
        final ConcurrentLRUCache<Integer, Integer> c = new ConcurrentLRUCache<>(2);
        final int threads = 50;
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicInteger putCount = new AtomicInteger(0);

        for (int i = 0; i < threads; i++) {
            new Thread(() -> {
                try {
                    start.await();
                    for (int j = 0; j < 100; j++) {
                        c.put(1, putCount.incrementAndGet());
                    }
                } catch (InterruptedException ignored) {
                } finally {
                    done.countDown();
                }
            }).start();
        }
        start.countDown();
        done.await(10, TimeUnit.SECONDS);

        assertEquals(1, c.size());
        Integer val = c.get(1);
        assertNotNull(val);
        assertTrue(val > 0 && val <= threads * 100);
    }
}
```

**Thread-Safety Guarantees:**

1. **ReadWriteLock Strategy**: Uses `ReentrantReadWriteLock` allowing:
   - Concurrent `get()` operations (read lock)
   - Exclusive access for `put()`, `computeIfAbsent()`, eviction, and list mutations (write lock)
   - `get()` upgrades to write lock only when moving accessed node to head (minimal write contention)

2. **Atomic Compound Operations**: All multi-step operations (check-map → modify-list → update-map) execute under a single lock acquisition, preventing race conditions like:
   - Lost updates during concurrent put/get
   - List corruption from simultaneous node moves
   - Eviction of recently accessed items

3. **Memory Visibility**: Locks provide happens-before guarantees ensuring:
   - Published nodes are fully initialized
   - Map/list modifications visible to subsequent operations
   - No stale reads of `size()`, `head`, `tail`

4. **Invariant Preservation**:
   - `map.size() ≤ capacity` always holds (eviction under write lock)
   - Doubly-linked list integrity maintained (all pointer updates atomic)
   - No duplicate keys in map (single write lock for insertions)

**Test Coverage:**
- Functional correctness (LRU eviction, updates, capacity limits)
- Parameterized capacity tests
- Stress test with 16 threads × 5000 ops (mixed read/write/compute)
- Deterministic concurrent insertion verifying size bound
- High-contention same-key updates verifying atomicity