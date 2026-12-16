<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261216T065323Z -->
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
 * Uses a doubly-linked list for recency ordering and a HashMap for O(1) lookups.
 * Thread-safety is achieved via a ReadWriteLock: multiple concurrent reads (get) are allowed,
 * but writes (put, eviction, node relocation) require exclusive access.
 */
public class ConcurrentLRUCache<K, V> {
    private final int capacity;
    private final Map<K, Node<K, V>> map;
    private final Node<K, V> head; // dummy head (most recently used)
    private final Node<K, V> tail; // dummy tail (least recently used)
    private final ReentrantReadWriteLock rwLock = new ReentrantReadWriteLock();
    private final Lock readLock = rwLock.readLock();
    private final Lock writeLock = rwLock.writeLock();

    public ConcurrentLRUCache(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("Capacity must be positive");
        this.capacity = capacity;
        this.map = new HashMap<>(capacity);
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
            // Must upgrade to write lock to move node to front
            readLock.unlock();
            writeLock.lock();
            try {
                // Re-check in case node was evicted during lock upgrade
                node = map.get(key);
                if (node == null) return null;
                moveToHead(node);
                return node.value;
            } finally {
                writeLock.unlock();
                readLock.lock(); // re-acquire read lock for finally block symmetry
            }
        } finally {
            readLock.unlock();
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
                node = new Node<>(key, value);
                map.put(key, node);
                addToHead(node);
            }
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
        K key;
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
    void testCapacityZeroThrows() {
        assertThrows(IllegalArgumentException.class, () -> new ConcurrentLRUCache<>(0));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 5, 100})
    void testCapacityRespected(int cap) {
        ConcurrentLRUCache<Integer, Integer> c = new ConcurrentLRUCache<>(cap);
        IntStream.range(0, cap * 2).forEach(i -> c.put(i, i));
        assertEquals(cap, c.size());
    }

    @Test
    void testConcurrentStress() throws InterruptedException {
        final int capacity = 1000;
        final int numThreads = 16;
        final int opsPerThread = 5000;
        ConcurrentLRUCache<Integer, Integer> stressCache = new ConcurrentLRUCache<>(capacity);
        ExecutorService executor = Executors.newFixedThreadPool(numThreads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch endLatch = new CountDownLatch(numThreads);
        AtomicInteger errors = new AtomicInteger();

        for (int t = 0; t < numThreads; t++) {
            final int threadId = t;
            executor.submit(() -> {
                try {
                    startLatch.await();
                    Random rnd = new Random(threadId);
                    for (int i = 0; i < opsPerThread; i++) {
                        int key = rnd.nextInt(capacity * 2);
                        if (rnd.nextBoolean()) {
                            stressCache.put(key, key);
                        } else {
                            stressCache.get(key);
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
        executor.shutdownNow();

        assertEquals(0, errors.get(), "Concurrent operations threw exceptions");
        assertTrue(stressCache.size() <= capacity, "Cache exceeded capacity: " + stressCache.size());
        // Verify structural integrity: every key in map is in list and vice versa
        verifyIntegrity(stressCache);
    }

    @Test
    void testHighContentionOnSameKeys() throws InterruptedException {
        final int capacity = 10;
        final int numThreads = 32;
        final int opsPerThread = 10000;
        ConcurrentLRUCache<Integer, Integer> stressCache = new ConcurrentLRUCache<>(capacity);
        ExecutorService executor = Executors.newFixedThreadPool(numThreads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch endLatch = new CountDownLatch(numThreads);
        AtomicInteger errors = new AtomicInteger();

        for (int t = 0; t < numThreads; t++) {
            executor.submit(() -> {
                try {
                    startLatch.await();
                    Random rnd = new Random();
                    for (int i = 0; i < opsPerThread; i++) {
                        int key = rnd.nextInt(capacity); // only keys 0..capacity-1
                        if (rnd.nextBoolean()) {
                            stressCache.put(key, key);
                        } else {
                            stressCache.get(key);
                        }
                    }
                } catch (Exception e) {
                    errors.incrementAndGet();
                } finally {
                    endLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        endLatch.await(30, TimeUnit.SECONDS);
        executor.shutdownNow();

        assertEquals(0, errors.get());
        assertTrue(stressCache.size() <= capacity);
        verifyIntegrity(stressCache);
    }

    /** Validates internal doubly-linked list consistency. */
    private void verifyIntegrity(ConcurrentLRUCache<Integer, Integer> cache) {
        // Use reflection to access private fields for verification
        try {
            java.lang.reflect.Field mapField = ConcurrentLRUCache.class.getDeclaredField("map");
            mapField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<Integer, ConcurrentLRUCache.Node<Integer, Integer>> map =
                    (Map<Integer, ConcurrentLRUCache.Node<Integer, Integer>>) mapField.get(cache);

            java.lang.reflect.Field headField = ConcurrentLRUCache.class.getDeclaredField("head");
            headField.setAccessible(true);
            ConcurrentLRUCache.Node<Integer, Integer> head = (ConcurrentLRUCache.Node<Integer, Integer>) headField.get(cache);

            java.lang.reflect.Field tailField = ConcurrentLRUCache.class.getDeclaredField("tail");
            tailField.setAccessible(true);
            ConcurrentLRUCache.Node<Integer, Integer> tail = (ConcurrentLRUCache.Node<Integer, Integer>) tailField.get(cache);

            // Traverse list forward
            Set<Integer> seenKeys = new HashSet<>();
            ConcurrentLRUCache.Node<Integer, Integer> curr = head.next;
            while (curr != tail) {
                assertNotNull(curr.key);
                assertTrue(map.containsKey(curr.key), "Node key missing from map");
                assertSame(map.get(curr.key), curr, "Map entry points to different node");
                assertFalse(seenKeys.contains(curr.key), "Duplicate key in list");
                seenKeys.add(curr.key);
                curr = curr.next;
            }
            // Traverse backward
            curr = tail.prev;
            while (curr != head) {
                assertNotNull(curr.key);
                assertTrue(map.containsKey(curr.key));
                assertSame(map.get(curr.key), curr);
                curr = curr.prev;
            }
            assertEquals(map.size(), seenKeys.size(), "Map size differs from list node count");
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException("Reflection failed", e);
        }
    }
}
```

**Thread-Safety Guarantees:**

1. **ReadWriteLock Strategy**:  
   - `get()` acquires read lock initially for map lookup. If key exists, it *upgrades* to write lock (by releasing read lock first) to atomically move the node to front. This allows concurrent reads for cache misses while serializing structural modifications.
   - `put()` always uses write lock for map updates, list insertion, and potential eviction.
   - Lock ordering (read → write upgrade) prevents deadlocks since no thread holds read lock while waiting for write lock.

2. **Atomic Compound Operations**:  
   - Eviction (remove tail + map removal) and node relocation (unlink + relink) execute under exclusive write lock.
   - Map and list modifications are always paired atomically.

3. **Memory Visibility**:  
   - `ReentrantReadWriteLock` provides happens-before guarantees: writes to map/list under write lock are visible to subsequent read/write lock acquisitions.

4. **No Stale Reads During Upgrade**:  
   - After upgrading to write lock in `get()`, the key is re-checked in the map to handle concurrent eviction.

**Test Coverage:**
- Functional correctness (LRU order, updates, capacity)
- Parameterized capacity tests
- **Stress Test 1**: 16 threads × 5K ops on 2K key space (read/write mix)
- **Stress Test 2**: 32 threads × 10K ops on tiny key space (high contention)
- **Integrity Verification**: Reflection-based validation of map/list consistency after concurrent execution
- All tests assert: no exceptions, size ≤ capacity, structural invariants hold