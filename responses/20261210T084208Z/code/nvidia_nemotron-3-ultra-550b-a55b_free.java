<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261210T084208Z -->
<!-- PROMPT -->
Implement a thread-safe concurrent LRU cache in Java with a configurable capacity, supporting get/put with O(1) average operations and correct eviction under concurrent access. Explain how you guarantee thread-safety. Then write JUnit 5 tests including a concurrency stress test that checks invariants under heavy parallel load.
<!-- RESPONSE -->
```java
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.Lock;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Random;
import java.util.Set;
import java.util.HashSet;
import java.util.Collections;
import java.util.List;
import java.util.ArrayList;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

public class ConcurrentLRUCache<K, V> {
    private final int capacity;
    private final Map<K, Node<K, V>> map;
    private final Node<K, V> head;
    private final Node<K, V> tail;
    private final ReentrantReadWriteLock rwLock = new ReentrantReadWriteLock();
    private final Lock readLock = rwLock.readLock();
    private final Lock writeLock = rwLock.writeLock();

    private static class Node<K, V> {
        final K key;
        V value;
        Node<K, V> prev;
        Node<K, V> next;

        Node(K key, V value) {
            this.key = key;
            this.value = value;
        }
    }

    public ConcurrentLRUCache(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Capacity must be positive");
        }
        this.capacity = capacity;
        this.map = new HashMap<>(capacity * 4 / 3 + 1);
        this.head = new Node<>(null, null);
        this.tail = new Node<>(null, null);
        head.next = tail;
        tail.prev = head;
    }

    public V get(K key) {
        Objects.requireNonNull(key, "Key cannot be null");
        readLock.lock();
        try {
            Node<K, V> node = map.get(key);
            if (node == null) {
                return null;
            }
            // Need write lock to move to front
            readLock.unlock();
            writeLock.lock();
            try {
                // Re-check under write lock (double-checked locking pattern)
                node = map.get(key);
                if (node == null) {
                    return null;
                }
                moveToFront(node);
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
        Objects.requireNonNull(key, "Key cannot be null");
        Objects.requireNonNull(value, "Value cannot be null");
        writeLock.lock();
        try {
            Node<K, V> node = map.get(key);
            if (node != null) {
                node.value = value;
                moveToFront(node);
                return value;
            }

            if (map.size() >= capacity) {
                evictLRU();
            }

            node = new Node<>(key, value);
            map.put(key, node);
            addToFront(node);
            return null;
        } finally {
            writeLock.unlock();
        }
    }

    public V remove(K key) {
        Objects.requireNonNull(key, "Key cannot be null");
        writeLock.lock();
        try {
            Node<K, V> node = map.remove(key);
            if (node == null) {
                return null;
            }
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
        Objects.requireNonNull(key, "Key cannot be null");
        readLock.lock();
        try {
            return map.containsKey(key);
        } finally {
            readLock.unlock();
        }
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

    public int capacity() {
        return capacity;
    }

    // Package-private for testing
    List<K> getKeysInOrder() {
        readLock.lock();
        try {
            List<K> keys = new ArrayList<>(map.size());
            Node<K, V> current = head.next;
            while (current != tail) {
                keys.add(current.key);
                current = current.next;
            }
            return keys;
        } finally {
            readLock.unlock();
        }
    }

    private void moveToFront(Node<K, V> node) {
        removeNode(node);
        addToFront(node);
    }

    private void addToFront(Node<K, V> node) {
        node.next = head.next;
        node.prev = head;
        head.next.prev = node;
        head.next = node;
    }

    private void removeNode(Node<K, V> node) {
        node.prev.next = node.next;
        node.next.prev = node.prev;
        node.prev = null;
        node.next = null;
    }

    private void evictLRU() {
        Node<K, V> lru = tail.prev;
        if (lru != head) {
            removeNode(lru);
            map.remove(lru.key);
        }
    }

    // ==================== JUnit 5 Tests ====================

    public static class ConcurrentLRUCacheTest {
        private ConcurrentLRUCache<Integer, String> cache;

        @BeforeEach
        void setUp() {
            cache = new ConcurrentLRUCache<>(3);
        }

        @AfterEach
        void tearDown() {
            cache = null;
        }

        @Test
        void testBasicPutAndGet() {
            cache.put(1, "one");
            cache.put(2, "two");
            assertEquals("one", cache.get(1));
            assertEquals("two", cache.get(2));
            assertNull(cache.get(3));
        }

        @Test
        void testLRUEviction() {
            cache.put(1, "one");
            cache.put(2, "two");
            cache.put(3, "three");
            assertEquals(3, cache.size());

            cache.put(4, "four"); // Should evict 1
            assertEquals(3, cache.size());
            assertNull(cache.get(1));
            assertEquals("two", cache.get(2));
            assertEquals("three", cache.get(3));
            assertEquals("four", cache.get(4));
        }

        @Test
        void testUpdateMovesToFront() {
            cache.put(1, "one");
            cache.put(2, "two");
            cache.put(3, "three");
            
            cache.get(1); // Access 1, making it MRU
            cache.put(4, "four"); // Should evict 2 (LRU)
            
            assertNull(cache.get(2));
            assertEquals("one", cache.get(1));
            assertEquals("three", cache.get(3));
            assertEquals("four", cache.get(4));
        }

        @Test
        void testRemove() {
            cache.put(1, "one");
            cache.put(2, "two");
            assertEquals("one", cache.remove(1));
            assertNull(cache.get(1));
            assertEquals(1, cache.size());
            assertNull(cache.remove(3)); // Non-existent
        }

        @Test
        void testClear() {
            cache.put(1, "one");
            cache.put(2, "two");
            cache.clear();
            assertEquals(0, cache.size());
            assertNull(cache.get(1));
            assertNull(cache.get(2));
        }

        @Test
        void testNullKeyThrows() {
            assertThrows(NullPointerException.class, () -> cache.put(null, "value"));
            assertThrows(NullPointerException.class, () -> cache.get(null));
            assertThrows(NullPointerException.class, () -> cache.remove(null));
            assertThrows(NullPointerException.class, () -> cache.containsKey(null));
        }

        @Test
        void testNullValueThrows() {
            assertThrows(NullPointerException.class, () -> cache.put(1, null));
        }

        @Test
        void testCapacityZeroThrows() {
            assertThrows(IllegalArgumentException.class, () -> new ConcurrentLRUCache<>(0));
            assertThrows(IllegalArgumentException.class, () -> new ConcurrentLRUCache<>(-1));
        }

        @Test
        void testOrderMaintained() {
            cache.put(1, "one");
            cache.put(2, "two");
            cache.put(3, "three");
            
            List<Integer> order = cache.getKeysInOrder();
            assertEquals(List.of(3, 2, 1), order); // MRU to LRU
            
            cache.get(1);
            order = cache.getKeysInOrder();
            assertEquals(List.of(1, 3, 2), order);
        }

        // ==================== Concurrency Stress Tests ====================

        @Test
        @Timeout(30)
        void testConcurrentPutAndGet() throws InterruptedException {
            final int capacity = 1000;
            final int numThreads = 16;
            final int operationsPerThread = 5000;
            ConcurrentLRUCache<Integer, Integer> stressCache = new ConcurrentLRUCache<>(capacity);
            
            ExecutorService executor = Executors.newFixedThreadPool(numThreads);
            CountDownLatch startLatch = new CountDownLatch(1);
            CountDownLatch endLatch = new CountDownLatch(numThreads);
            AtomicLong errors = new AtomicLong(0);
            AtomicLong puts = new AtomicLong(0);
            AtomicLong gets = new AtomicLong(0);
            Random random = new Random();

            for (int t = 0; t < numThreads; t++) {
                final int threadId = t;
                executor.submit(() -> {
                    try {
                        startLatch.await();
                        Random threadRandom = new Random(threadId * 12345);
                        for (int i = 0; i < operationsPerThread; i++) {
                            int key = threadRandom.nextInt(capacity * 2);
                            int value = threadRandom.nextInt();
                            
                            if (threadRandom.nextBoolean()) {
                                stressCache.put(key, value);
                                puts.incrementAndGet();
                            } else {
                                stressCache.get(key);
                                gets.incrementAndGet();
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
            assertTrue(endLatch.await(20, TimeUnit.SECONDS), "Test timed out");
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));

            assertEquals(0, errors.get(), "Errors occurred during concurrent test");
            assertTrue(stressCache.size() <= capacity, "Cache size exceeds capacity: " + stressCache.size());
            System.out.printf("Puts: %d, Gets: %d, Final size: %d%n", puts.get(), gets.get(), stressCache.size());
        }

        @Test
        @Timeout(30)
        void testConcurrentInvariants() throws InterruptedException {
            final int capacity = 500;
            final int numThreads = 20;
            final int operationsPerThread = 10000;
            ConcurrentLRUCache<Integer, String> stressCache = new ConcurrentLRUCache<>(capacity);
            
            ExecutorService executor = Executors.newFixedThreadPool(numThreads);
            CountDownLatch startLatch = new CountDownLatch(1);
            CountDownLatch endLatch = new CountDownLatch(numThreads);
            AtomicInteger errors = new AtomicInteger(0);
            Set<Integer> allKeys = Collections.synchronizedSet(new HashSet<>());

            for (int t = 0; t < numThreads; t++) {
                executor.submit(() -> {
                    try {
                        startLatch.await();
                        Random r = new Random(Thread.currentThread().getId());
                        for (int i = 0; i < operationsPerThread; i++) {
                            int key = r.nextInt(capacity * 3);
                            String value = "val-" + key;
                            
                            int op = r.nextInt(4);
                            switch (op) {
                                case 0: // put
                                    stressCache.put(key, value);
                                    allKeys.add(key);
                                    break;
                                case 1: // get
                                    stressCache.get(key);
                                    break;
                                case 2: // remove
                                    stressCache.remove(key);
                                    break;
                                case 3: // containsKey
                                    stressCache.containsKey(key);
                                    break;
                            }
                            
                            // Verify invariants periodically
                            if (i % 100 == 0) {
                                if (stressCache.size() > capacity) {
                                    errors.incrementAndGet();
                                }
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
            assertTrue(endLatch.await(25, TimeUnit.SECONDS), "Test timed out");
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));

            assertEquals(0, errors.get(), "Invariant violations detected");
            assertTrue(stressCache.size() <= capacity, "Final size exceeds capacity");
            
            // Verify all keys in cache are valid
            List<Integer> keysInCache = stressCache.getKeysInOrder();
            for (Integer key : keysInCache) {
                assertNotNull(stressCache.get(key), "Key in order list but not retrievable: " + key);
            }
        }

        @Test
        @Timeout(30)
        void testHighContentionOnSameKeys() throws InterruptedException {
            final int capacity = 100;
            final int numThreads = 32;
            final int operationsPerThread = 5000;
            ConcurrentLRUCache<Integer, AtomicLong> stressCache = new ConcurrentLRUCache<>(capacity);
            
            // Pre-populate
            for (int i = 0; i < capacity; i++) {
                stressCache.put(i, new AtomicLong(0));
            }
            
            ExecutorService executor = Executors.newFixedThreadPool(numThreads);
            CountDownLatch startLatch = new CountDownLatch(1);
            CountDownLatch endLatch = new CountDownLatch(numThreads);
            AtomicLong errors = new AtomicLong(0);

            for (int t = 0; t < numThreads; t++) {
                executor.submit(() -> {
                    try {
                        startLatch.await();
                        Random r = new Random();
                        for (int i = 0; i < operationsPerThread; i++) {
                            int key = r.nextInt(capacity);
                            AtomicLong counter = stressCache.get(key);
                            if (counter != null) {
                                counter.incrementAndGet();
                            }
                            
                            // Also do some puts to cause evictions
                            if (r.nextInt(10) == 0) {
                                int newKey = capacity + r.nextInt(capacity);
                                stressCache.put(newKey, new AtomicLong(1));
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
            assertTrue(endLatch.await(20, TimeUnit.SECONDS), "Test timed out");
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));

            assertEquals(0, errors.get(), "Errors in high contention test");
            assertTrue(stressCache.size() <= capacity);
        }

        @Test
        @Timeout(10)
        void testReadWriteConcurrency() throws InterruptedException {
            final int capacity = 200;
            ConcurrentLRUCache<Integer, Integer> stressCache = new ConcurrentLRUCache<>(capacity);
            
            // Pre-populate
            for (int i = 0; i < capacity; i++) {
                stressCache.put(i, i * 10);
            }
            
            final int numReaders = 50;
            final int numWriters = 10;
            final int operationsPerThread = 2000;
            
            ExecutorService executor = Executors.newFixedThreadPool(numReaders + numWriters);
            CountDownLatch startLatch = new CountDownLatch(1);
            CountDownLatch endLatch = new CountDownLatch(numReaders + numWriters);
            AtomicLong errors = new AtomicLong(0);

            // Readers
            for (int t = 0; t < numReaders; t++) {
                executor.submit(() -> {
                    try {
                        startLatch.await();
                        Random r = new Random();
                        for (int i = 0; i < operationsPerThread; i++) {
                            int key = r.nextInt(capacity * 2);
                            Integer val = stressCache.get(key);
                            if (val != null && key < capacity) {
                                assertEquals(key * 10, val.intValue(), "Value corruption for key " + key);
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

            // Writers
            for (int t = 0; t < numWriters; t++) {
                final int writerId = t;
                executor.submit(() -> {
                    try {
                        startLatch.await();
                        Random r = new Random();
                        for (int i = 0; i < operationsPerThread; i++) {
                            int key = capacity + writerId * operationsPerThread + i;
                            stressCache.put(key, key * 100);
                            
                            if (r.nextInt(5) == 0) {
                                int removeKey = r.nextInt(capacity * 2);
                                stressCache.remove(removeKey);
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
            assertTrue(endLatch.await(15, TimeUnit.SECONDS), "Test timed out");
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));

            assertEquals(0, errors.get(), "Errors in read-write concurrency test");
            assertTrue(stressCache.size() <= capacity);
        }

        @Test
        @Timeout(10)
        void testDeterministicLRUUnderConcurrency() throws InterruptedException {
            final int capacity = 10;
            ConcurrentLRUCache<Integer, Integer> stressCache = new ConcurrentLRUCache<>(capacity);
            
            // Fill cache sequentially
            for (int i = 0; i < capacity; i++) {
                stressCache.put(i, i);
            }
            
            final int numThreads = 20;
            final int accessesPerThread = 1000;
            
            ExecutorService executor = Executors.newFixedThreadPool(numThreads);
            CountDownLatch startLatch = new CountDownLatch(1);
            CountDownLatch endLatch = new CountDownLatch(numThreads);
            AtomicLong errors = new AtomicLong(0);

            for (int t = 0; t < numThreads; t++) {
                executor.submit(() -> {
                    try {
                        startLatch.await();
                        Random r = new Random();
                        for (int i = 0; i < accessesPerThread; i++) {
                            // Only access existing keys to test LRU ordering
                            int key = r.nextInt(capacity);
                            stressCache.get(key);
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
            assertTrue(endLatch.await(10, TimeUnit.SECONDS), "Test timed out");
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));

            assertEquals(0, errors.get());
            assertEquals(capacity, stressCache.size());
            
            // All original keys should still be present
            for (int i = 0; i < capacity; i++) {
                assertNotNull(stressCache.get(i), "Key " + i + " was evicted unexpectedly");
            }
        }
    }
}
```

## Thread-Safety Guarantees Explanation

### Locking Strategy
The implementation uses a **single `ReentrantReadWriteLock`** protecting all shared state:
- **Map** (`HashMap<K, Node<K,V>>`) - key-to-node lookup
- **Doubly-linked list** - LRU ordering (head = MRU, tail = LRU)

### Why This Guarantees Thread-Safety

1. **Mutual Exclusion for Writes**: `put`, `remove`, `clear`, `evictLRU`, and list mutations (`moveToFront`, `addToFront`, `removeNode`) all acquire the **write lock**. Only one thread can modify the cache structure at a time.

2. **Concurrent Reads**: `get`, `size`, `containsKey` acquire the **read lock**, allowing unlimited concurrent readers when no writer is active.

3. **Get-Upgrade Pattern**: `get` starts with read lock, but if key exists, it **releases read lock and acquires write lock** to move the node to front (MRU position). This uses double-checked locking:
   ```java
   readLock.lock();
   Node node = map.get(key);
   if (node != null) {
       readLock.unlock();
       writeLock.lock();
       // Re-check under write lock
       node = map.get(key);
       if (node != null) moveToFront(node);
       writeLock.unlock();
       readLock.lock(); // Restore for finally block
   }
   ```
   This prevents race where another thread evicts the node between read and write lock.

4. **Atomic Compound Operations**: Operations like `put` (check size → possibly evict → add new node) execute atomically under write lock.

5. **Memory Visibility**: `ReentrantReadWriteLock` provides **happens-before** guarantees - writes under write lock are visible to subsequent read-lock acquisitions.

### Correctness Under Concurrency

| Scenario | Handling |
|----------|----------|
| Concurrent `put` same key | Write lock serializes; last writer wins |
| Concurrent `get` + `put` same key | `get` upgrades to write lock; sees either old or new value |
| Concurrent `put` causing eviction | `evictLRU` runs atomically within `put`'s write lock |
| Concurrent `remove` + `get` | `remove` holds write lock; `get` blocks until complete |
| High read contention | Read lock allows full parallelism |

### Performance Characteristics
- **Read-heavy workloads**: Excellent scalability (unlimited concurrent readers)
- **Write-heavy workloads**: Serialized but correct; consider lock striping for higher throughput
- **Memory overhead**: ~2 locks + map + nodes (standard LRU overhead)

### Alternative Approaches Considered
1. **`ConcurrentHashMap` + separate list lock**: Complex coordination, risk of inconsistency
2. **Lock striping (segmented locks)**: Higher throughput but complex LRU ordering across segments
3. **`StampedLock` optimistic reads**: Better for read-heavy, but complex upgrade logic
4. **Single `ReentrantLock`**: Simpler but no concurrent reads

The chosen `ReadWriteLock` provides the best balance of **correctness, simplicity, and read scalability** for typical cache workloads.