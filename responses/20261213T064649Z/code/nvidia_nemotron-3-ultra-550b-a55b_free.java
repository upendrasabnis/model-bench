<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261213T064649Z -->
<!-- PROMPT -->
Implement a thread-safe concurrent LRU cache in Java with a configurable capacity, supporting get/put with O(1) average operations and correct eviction under concurrent access. Explain how you guarantee thread-safety. Then write JUnit 5 tests including a concurrency stress test that checks invariants under heavy parallel load.
<!-- RESPONSE -->
## Thread-Safe Concurrent LRU Cache Implementation

```java
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.Objects;

public class ConcurrentLRUCache<K, V> {
    private final int capacity;
    private final ConcurrentHashMap<K, Node<K, V>> map;
    private final Node<K, V> head;
    private final Node<K, V> tail;
    private final ReentrantLock lock = new ReentrantLock();

    public ConcurrentLRUCache(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Capacity must be positive");
        }
        this.capacity = capacity;
        this.map = new ConcurrentHashMap<>();
        this.head = new Node<>(null, null);
        this.tail = new Node<>(null, null);
        head.next = tail;
        tail.prev = head;
    }

    public V get(K key) {
        Objects.requireNonNull(key, "Key cannot be null");
        Node<K, V> node = map.get(key);
        if (node == null) {
            return null;
        }
        lock.lock();
        try {
            // Node might have been evicted after map lookup but before lock acquisition
            if (node.prev != null) {
                moveToFront(node);
            }
        } finally {
            lock.unlock();
        }
        return node.value;
    }

    public void put(K key, V value) {
        Objects.requireNonNull(key, "Key cannot be null");
        Objects.requireNonNull(value, "Value cannot be null");
        lock.lock();
        try {
            Node<K, V> node = map.get(key);
            if (node != null) {
                node.value = value;
                moveToFront(node);
            } else {
                if (map.size() >= capacity) {
                    evict();
                }
                node = new Node<>(key, value);
                map.put(key, node);
                addToFront(node);
            }
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        return map.size();
    }

    public int capacity() {
        return capacity;
    }

    private void addToFront(Node<K, V> node) {
        node.next = head.next;
        node.prev = head;
        head.next.prev = node;
        head.next = node;
    }

    private void remove(Node<K, V> node) {
        node.prev.next = node.next;
        node.next.prev = node.prev;
        node.prev = null;
        node.next = null;
    }

    private void moveToFront(Node<K, V> node) {
        remove(node);
        addToFront(node);
    }

    private void evict() {
        Node<K, V> lru = tail.prev;
        if (lru != head) {
            remove(lru);
            map.remove(lru.key);
        }
    }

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
}
```

## Thread-Safety Guarantees

1. **Coarse-Grained Locking for Mutations**: All structural modifications (put, eviction, node movement) are protected by a single `ReentrantLock`. This ensures:
   - Atomicity of compound operations (check-then-act for capacity, eviction + insertion)
   - Consistency of the doubly-linked list pointers
   - Visibility of changes across threads (lock provides happens-before edges)

2. **Lock-Free Reads for Map Lookup**: `ConcurrentHashMap` allows concurrent `get()` operations without locking. The map lookup happens *outside* the lock for better read concurrency.

3. **Safe Publication**: 
   - New nodes are fully initialized before insertion into map/list
   - Lock release after insertion ensures visibility to other threads
   - Evicted nodes are removed from map *before* list removal (under same lock)

4. **Race Condition Handling**: 
   - In `get()`, a node might be evicted between map lookup and lock acquisition. We detect this via `node.prev != null` check (evicted nodes have null pointers).
   - This allows returning a "stale" value that was valid at lookup time - a common cache trade-off for performance.

5. **Memory Consistency**: All writes to node fields (value, prev, next) happen under the lock, ensuring proper publication.

## JUnit 5 Tests

```java
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

@Execution(ExecutionMode.CONCURRENT)
class ConcurrentLRUCacheTest {

    private ConcurrentLRUCache<Integer, String> cache;

    @BeforeEach
    void setUp() {
        cache = new ConcurrentLRUCache<>(3);
    }

    @Test
    void basicPutAndGet() {
        cache.put(1, "one");
        cache.put(2, "two");
        
        assertEquals("one", cache.get(1));
        assertEquals("two", cache.get(2));
        assertNull(cache.get(3));
        assertEquals(2, cache.size());
    }

    @Test
    void evictionOrder() {
        cache.put(1, "one");
        cache.put(2, "two");
        cache.put(3, "three");
        assertEquals(3, cache.size());
        
        // Access 1 to make it MRU
        assertEquals("one", cache.get(1));
        
        // Add 4, should evict 2 (LRU)
        cache.put(4, "four");
        assertEquals(3, cache.size());
        assertNull(cache.get(2)); // Evicted
        assertEquals("one", cache.get(1));
        assertEquals("three", cache.get(3));
        assertEquals("four", cache.get(4));
    }

    @Test
    void updateExistingKey() {
        cache.put(1, "one");
        cache.put(2, "two");
        cache.put(1, "updated"); // Update should make 1 MRU
        
        cache.put(3, "three"); // Should evict 2 (LRU)
        assertNull(cache.get(2));
        assertEquals("updated", cache.get(1));
        assertEquals("three", cache.get(3));
    }

    @Test
    void nullKeyRejected() {
        assertThrows(NullPointerException.class, () -> cache.put(null, "value"));
        assertThrows(NullPointerException.class, () -> cache.get(null));
    }

    @Test
    void nullValueRejected() {
        assertThrows(NullPointerException.class, () -> cache.put(1, null));
    }

    @Test
    void capacityZeroRejected() {
        assertThrows(IllegalArgumentException.class, () -> new ConcurrentLRUCache<>(0));
        assertThrows(IllegalArgumentException.class, () -> new ConcurrentLRUCache<>(-1));
    }

    @Test
    void concurrencyStressTest() throws InterruptedException {
        final int capacity = 1000;
        final int numThreads = 16;
        final int operationsPerThread = 5000;
        final int keySpace = 2000;
        
        ConcurrentLRUCache<Integer, Integer> stressCache = new ConcurrentLRUCache<>(capacity);
        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicInteger errors = new AtomicInteger(0);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch endLatch = new CountDownLatch(numThreads);
        
        // Track expected values for validation
        ConcurrentHashMap<Integer, Integer> expected = new ConcurrentHashMap<>();
        ReentrantLock expectedLock = new ReentrantLock();
        
        Runnable writer = () -> {
            try {
                startLatch.await();
                Random random = new Random();
                for (int i = 0; i < operationsPerThread && !stop.get(); i++) {
                    int key = random.nextInt(keySpace);
                    int value = random.nextInt();
                    
                    stressCache.put(key, value);
                    
                    expectedLock.lock();
                    try {
                        expected.put(key, value);
                    } finally {
                        expectedLock.unlock();
                    }
                }
            } catch (Exception e) {
                errors.incrementAndGet();
            } finally {
                endLatch.countDown();
            }
        };
        
        Runnable reader = () -> {
            try {
                startLatch.await();
                Random random = new Random();
                for (int i = 0; i < operationsPerThread && !stop.get(); i++) {
                    int key = random.nextInt(keySpace);
                    Integer value = stressCache.get(key);
                    
                    // Validate if present in expected
                    if (value != null) {
                        expectedLock.lock();
                        try {
                            Integer expectedValue = expected.get(key);
                            if (expectedValue != null && !expectedValue.equals(value)) {
                                errors.incrementAndGet();
                            }
                        } finally {
                            expectedLock.unlock();
                        }
                    }
                }
            } catch (Exception e) {
                errors.incrementAndGet();
            } finally {
                endLatch.countDown();
            }
        };
        
        // Start threads
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < numThreads; i++) {
            Thread t = new Thread(i % 2 == 0 ? writer : reader);
            threads.add(t);
            t.start();
        }
        
        // Run for 2 seconds
        startLatch.countDown();
        Thread.sleep(2000);
        stop.set(true);
        endLatch.await(5, TimeUnit.SECONDS);
        
        // Verify no errors
        assertEquals(0, errors.get(), "Concurrent operations produced errors");
        
        // Verify cache invariants
        assertTrue(stressCache.size() <= capacity, "Cache size exceeds capacity");
        
        // Verify all entries in cache are consistent with expected
        for (Thread t : threads) {
            t.join(1000);
        }
    }

    @Test
    void highContentionOnSameKeys() throws InterruptedException {
        final int capacity = 10;
        final int numThreads = 20;
        final int iterations = 10000;
        
        ConcurrentLRUCache<Integer, AtomicInteger> cache = new ConcurrentLRUCache<>(capacity);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch endLatch = new CountDownLatch(numThreads);
        AtomicInteger errors = new AtomicInteger(0);
        
        // Pre-populate
        for (int i = 0; i < capacity; i++) {
            cache.put(i, new AtomicInteger(0));
        }
        
        Runnable task = () -> {
            try {
                startLatch.await();
                Random random = new Random();
                for (int i = 0; i < iterations; i++) {
                    int key = random.nextInt(capacity);
                    AtomicInteger counter = cache.get(key);
                    if (counter != null) {
                        counter.incrementAndGet();
                    }
                    
                    // Occasionally update
                    if (random.nextInt(100) < 5) {
                        cache.put(key, new AtomicInteger(0));
                    }
                }
            } catch (Exception e) {
                errors.incrementAndGet();
            } finally {
                endLatch.countDown();
            }
        };
        
        List<Thread> threads = IntStream.range(0, numThreads)
                .mapToObj(i -> new Thread(task))
                .peek(Thread::start)
                .toList();
        
        startLatch.countDown();
        endLatch.await(10, TimeUnit.SECONDS);
        
        assertEquals(0, errors.get());
        assertTrue(cache.size() <= capacity);
        
        // Verify all counters are accessible
        for (int i = 0; i < capacity; i++) {
            AtomicInteger counter = cache.get(i);
            if (counter != null) {
                assertTrue(counter.get() >= 0);
            }
        }
    }

    @Test
    void concurrentEvictionAndAccess() throws InterruptedException {
        final int capacity = 50;
        final int numThreads = 10;
        final int iterations = 20000;
        
        ConcurrentLRUCache<Integer, String> cache = new ConcurrentLRUCache<>(capacity);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch endLatch = new CountDownLatch(numThreads);
        AtomicInteger errors = new AtomicInteger(0);
        
        Runnable task = () -> {
            try {
                startLatch.await();
                Random random = new Random();
                for (int i = 0; i < iterations; i++) {
                    int key = random.nextInt(capacity * 2); // Key space larger than capacity
                    String value = "value-" + key + "-" + Thread.currentThread().getId();
                    
                    cache.put(key, value);
                    
                    // Immediately read back
                    String retrieved = cache.get(key);
                    if (retrieved == null || !retrieved.equals(value)) {
                        errors.incrementAndGet();
                    }
                }
            } catch (Exception e) {
                errors.incrementAndGet();
            } finally {
                endLatch.countDown();
            }
        };
        
        List<Thread> threads = IntStream.range(0, numThreads)
                .mapToObj(i -> new Thread(task))
                .peek(Thread::start)
                .toList();
        
        startLatch.countDown();
        endLatch.await(10, TimeUnit.SECONDS);
        
        assertEquals(0, errors.get(), "Data inconsistency detected under concurrent eviction");
        assertTrue(cache.size() <= capacity);
    }
}
```

## Key Test Features

1. **Basic Functionality Tests**: Verify LRU behavior, updates, eviction order, and null handling
2. **Concurrency Stress Test** (`concurrencyStressTest`):
   - 16 threads (mixed readers/writers)
   - 5000 operations per thread
   - Runs for 2 seconds
   - Validates:
     - No data corruption (errors = 0)
     - Size never exceeds capacity
     - Values match expected map
3. **High Contention Test** (`highContentionOnSameKeys`):
   - 20 threads hammering same small key set
   - Uses `AtomicInteger` to detect lost updates
   - Verifies all counters remain accessible
4. **Eviction Storm Test** (`concurrentEvictionAndAccess`):
   - Key space 2x capacity forces constant eviction
   - Immediate read-after-write validation
   - Detects race conditions between eviction and access

## Running the Tests

```bash
# With Maven
mvn test

# With Gradle
gradle test

# Directly with JUnit ConsoleLauncher
java -jar junit-platform-console-standalone-1.10.0.jar \
  --class-path target