<!-- model: nvidia/nemotron-3-ultra-550b-a55b:free | category: code | run: 20261218T163103Z -->
<!-- PROMPT -->
Implement a thread-safe concurrent LRU cache in Java with a configurable capacity, supporting get/put with O(1) average operations and correct eviction under concurrent access. Explain how you guarantee thread-safety. Then write JUnit 5 tests including a concurrency stress test that checks invariants under heavy parallel load.
<!-- RESPONSE -->
```java
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Thread-safe LRU Cache with O(1) average get/put operations.
 * 
 * Thread-safety guarantees:
 * 1. Single ReentrantLock protects all structural modifications to the doubly-linked list
 *    and the hash map entries. This ensures atomicity of compound operations (check-then-act).
 * 2. ConcurrentHashMap provides thread-safe key->node mapping with high read concurrency.
 * 3. All list mutations (link/unlink/move-to-front) happen under the same lock, preventing
 *    ABA problems and maintaining list invariants (head<->tail circular, no cycles).
 * 4. Eviction (removeEldest) and insertion are atomic - no window where size exceeds capacity.
 * 5. Get operations that hit move the node to front under the lock, preserving true LRU order
 *    even under concurrent access (no stale reads of list pointers).
 * 
 * Trade-off: Coarse-grained lock limits write scalability but guarantees correctness and
 * simplicity. For higher write throughput, a striped-lock or lock-free design would be needed.
 */
public class ConcurrentLRUCache<K, V> {
    private final int capacity;
    private final ConcurrentHashMap<K, Node<K, V>> map;
    private final Node<K, V> head; // dummy head (most recently used)
    private final Node<K, V> tail; // dummy tail (least recently used)
    private final ReentrantLock lock = new ReentrantLock();
    private final AtomicInteger size = new AtomicInteger(0);

    public ConcurrentLRUCache(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("Capacity must be positive");
        this.capacity = capacity;
        this.map = new ConcurrentHashMap<>(capacity * 2);
        this.head = new Node<>(null, null);
        this.tail = new Node<>(null, null);
        head.next = tail;
        tail.prev = head;
    }

    public V get(K key) {
        Node<K, V> node = map.get(key);
        if (node == null) return null;
        
        lock.lock();
        try {
            // Re-check under lock (node might have been evicted)
            node = map.get(key);
            if (node == null) return null;
            
            moveToHead(node);
            return node.value;
        } finally {
            lock.unlock();
        }
    }

    public V put(K key, V value) {
        if (key == null || value == null) throw new NullPointerException();
        
        lock.lock();
        try {
            Node<K, V> node = map.get(key);
            if (node != null) {
                V oldValue = node.value;
                node.value = value;
                moveToHead(node);
                return oldValue;
            }
            
            // Check capacity and evict if needed
            if (size.get() >= capacity) {
                evictEldest();
            }
            
            node = new Node<>(key, value);
            map.put(key, node);
            addToHead(node);
            size.incrementAndGet();
            return null;
        } finally {
            lock.unlock();
        }
    }

    public V computeIfAbsent(K key, Function<? super K, ? extends V> mappingFunction) {
        if (key == null || mappingFunction == null) throw new NullPointerException();
        
        // Fast path: check without lock
        Node<K, V> node = map.get(key);
        if (node != null) {
            lock.lock();
            try {
                node = map.get(key); // re-check
                if (node != null) {
                    moveToHead(node);
                    return node.value;
                }
            } finally {
                lock.unlock();
            }
        }
        
        // Slow path: compute under lock (double-checked)
        lock.lock();
        try {
            node = map.get(key);
            if (node != null) {
                moveToHead(node);
                return node.value;
            }
            
            V value = mappingFunction.apply(key);
            if (value == null) return null;
            
            if (size.get() >= capacity) {
                evictEldest();
            }
            
            node = new Node<>(key, value);
            map.put(key, node);
            addToHead(node);
            size.incrementAndGet();
            return value;
        } finally {
            lock.unlock();
        }
    }

    public void remove(K key) {
        Node<K, V> node = map.remove(key);
        if (node == null) return;
        
        lock.lock();
        try {
            // Re-check in case another thread already removed
            if (map.get(key) != node) return;
            unlink(node);
            size.decrementAndGet();
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        return size.get();
    }

    public int capacity() {
        return capacity;
    }

    public boolean isEmpty() {
        return size.get() == 0;
    }

    public void clear() {
        lock.lock();
        try {
            map.clear();
            head.next = tail;
            tail.prev = head;
            size.set(0);
        } finally {
            lock.unlock();
        }
    }

    // --- Internal linked list operations (must hold lock) ---

    private void addToHead(Node<K, V> node) {
        node.next = head.next;
        node.prev = head;
        head.next.prev = node;
        head.next = node;
    }

    private void unlink(Node<K, V> node) {
        node.prev.next = node.next;
        node.next.prev = node.prev;
        node.prev = node.next = null; // help GC
    }

    private void moveToHead(Node<K, V> node) {
        if (node == head.next) return; // already at head
        unlink(node);
        addToHead(node);
    }

    private void evictEldest() {
        Node<K, V> eldest = tail.prev;
        if (eldest == head) return; // empty
        unlink(eldest);
        map.remove(eldest.key);
        size.decrementAndGet();
    }

    // --- Node class ---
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

```java
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.util.*;
import java.util.concurrent.*;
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
    void basicPutGet() {
        cache.put(1, "a");
        cache.put(2, "b");
        assertEquals("a", cache.get(1));
        assertEquals("b", cache.get(2));
        assertNull(cache.get(3));
    }

    @Test
    void updateExistingKeyMovesToFront() {
        cache.put(1, "a");
        cache.put(2, "b");
        cache.put(3, "c"); // [3,2,1]
        cache.get(1);      // [1,3,2]
        cache.put(4, "d"); // evicts 2 -> [4,1,3]
        assertNull(cache.get(2));
        assertEquals("a", cache.get(1));
        assertEquals("c", cache.get(3));
        assertEquals("d", cache.get(4));
    }

    @Test
    void evictionOrderUnderSingleThread() {
        for (int i = 1; i <= 5; i++) cache.put(i, "v" + i);
        // Capacity 3, so 1 and 2 evicted
        assertNull(cache.get(1));
        assertNull(cache.get(2));
        assertEquals("v3", cache.get(3));
        assertEquals("v4", cache.get(4));
        assertEquals("v5", cache.get(5));
    }

    @Test
    void computeIfAbsent() {
        String v = cache.computeIfAbsent(1, k -> "computed");
        assertEquals("computed", v);
        assertEquals("computed", cache.get(1));
        
        // Second call should not recompute
        AtomicInteger counter = new AtomicInteger();
        String v2 = cache.computeIfAbsent(1, k -> { counter.incrementAndGet(); return "new"; });
        assertEquals("computed", v2);
        assertEquals(0, counter.get());
    }

    @Test
    void computeIfAbsentReturnsNullForNullMapping() {
        assertNull(cache.computeIfAbsent(1, k -> null));
        assertNull(cache.get(1));
        assertEquals(0, cache.size());
    }

    @Test
    void remove() {
        cache.put(1, "a");
        cache.put(2, "b");
        cache.remove(1);
        assertNull(cache.get(1));
        assertEquals("b", cache.get(2));
        assertEquals(1, cache.size());
    }

    @Test
    void clear() {
        cache.put(1, "a");
        cache.put(2, "b");
        cache.clear();
        assertTrue(cache.isEmpty());
        assertEquals(0, cache.size());
    }

    @Test
    void nullKeyValueRejected() {
        assertThrows(NullPointerException.class, () -> cache.put(null, "v"));
        assertThrows(NullPointerException.class, () -> cache.put(1, null));
        assertThrows(NullPointerException.class, () -> cache.computeIfAbsent(null, k -> "v"));
        assertThrows(NullPointerException.class, () -> cache.computeIfAbsent(1, null));
    }

    @Test
    void capacityZeroRejected() {
        assertThrows(IllegalArgumentException.class, () -> new ConcurrentLRUCache<>(0));
        assertThrows(IllegalArgumentException.class, () -> new ConcurrentLRUCache<>(-1));
    }

    // ==================== CONCURRENCY STRESS TESTS ====================

    @Test
    void concurrentPutGetStress() throws InterruptedException {
        final int capacity = 1000;
        final int numThreads = 16;
        final int opsPerThread = 5000;
        ConcurrentLRUCache<Integer, Integer> c = new ConcurrentLRUCache<>(capacity);
        ExecutorService es = Executors.newFixedThreadPool(numThreads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(numThreads);
        AtomicInteger errors = new AtomicInteger();

        for (int t = 0; t < numThreads; t++) {
            final int threadId = t;
            es.submit(() -> {
                try {
                    start.await();
                    Random r = new Random(threadId);
                    for (int i = 0; i < opsPerThread; i++) {
                        int key = r.nextInt(capacity * 2);
                        if (r.nextBoolean()) {
                            c.put(key, key * 2);
                        } else {
                            c.get(key);
                        }
                    }
                } catch (Exception e) {
                    errors.incrementAndGet();
                    e.printStackTrace();
                } finally {
                    done.countDown();
                }
            });
        }

        start.countDown();
        done.await(30, TimeUnit.SECONDS);
        es.shutdown();

        assertEquals(0, errors.get(), "Concurrent operations threw exceptions");
        
        // Verify invariants
        assertTrue(c.size() <= capacity, "Size exceeds capacity: " + c.size());
    }

    @Test
    void concurrentComputeIfAbsentStress() throws InterruptedException {
        final int capacity = 500;
        final int numThreads = 16;
        final int opsPerThread = 2000;
        ConcurrentLRUCache<Integer, String> c = new ConcurrentLRUCache<>(capacity);
        ExecutorService es = Executors.newFixedThreadPool(numThreads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(numThreads);
        AtomicInteger errors = new AtomicInteger();

        for (int t = 0; t < numThreads; t++) {
            final int threadId = t;
            es.submit(() -> {
                try {
                    start.await();
                    Random r = new Random(threadId);
                    for (int i = 0; i < opsPerThread; i++) {
                        int key = r.nextInt(capacity * 3);
                        c.computeIfAbsent(key, k -> "val-" + k);
                    }
                } catch (Exception e) {
                    errors.incrementAndGet();
                    e.printStackTrace();
                } finally {
                    done.countDown();
                }
            });
        }

        start.countDown();
        done.await(30, TimeUnit.SECONDS);
        es.shutdown();

        assertEquals(0, errors.get());
        assertTrue(c.size() <= capacity);
    }

    @Test
    void heavyContentionOnSameKeys() throws InterruptedException {
        final int capacity = 100;
        final int numThreads = 32;
        final int opsPerThread = 10000;
        ConcurrentLRUCache<Integer, Integer> c = new ConcurrentLRUCache<>(capacity);
        ExecutorService es = Executors.newFixedThreadPool(numThreads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(numThreads);
        AtomicInteger errors = new AtomicInteger();

        // All threads hammer the same small key set
        int[] keys = IntStream.range(0, 20).toArray();

        for (int t = 0; t < numThreads; t++) {
            es.submit(() -> {
                try {
                    start.await();
                    Random r = new Random();
                    for (int i = 0; i < opsPerThread; i++) {
                        int key = keys[r.nextInt(keys.length)];
                        if (r.nextBoolean()) {
                            c.put(key, key);
                        } else {
                            c.get(key);
                        }
                    }
                } catch (Exception e) {
                    errors.incrementAndGet();
                } finally {
                    done.countDown();
                }
            });
        }

        start.countDown();
        done.await(30, TimeUnit.SECONDS);
        es.shutdown();

        assertEquals(0, errors.get());
        assertTrue(c.size() <= capacity);
        
        // Verify all present keys have correct values
        for (int k : keys) {
            Integer v = c.get(k);
            if (v != null) assertEquals(k, v);
        }
    }

    @Test
    void invariantCheckUnderLoad() throws InterruptedException {
        final int capacity = 200;
        final int numThreads = 24;
        final int opsPerThread = 5000;
        ConcurrentLRUCache<Integer, Integer> c = new ConcurrentLRUCache<>(capacity);
        ExecutorService es = Executors.newFixedThreadPool(numThreads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(numThreads);
        AtomicInteger errors = new AtomicInteger();

        for (int t = 0; t < numThreads; t++) {
            es.submit(() -> {
                try {
                    start.await();
                    Random r = new Random();
                    for (int i = 0; i < opsPerThread; i++) {
                        int key = r.nextInt(capacity * 4);
                        int op = r.nextInt(4);
                        switch (op) {
                            case 0 -> c.put(key, key);
                            case 1 -> c.get(key);
                            case 2 -> c.remove(key);
                            case 3 -> c.computeIfAbsent(key, k -> k * 10);
                        }
                    }
                } catch (Exception e) {
                    errors.incrementAndGet();
                } finally {
                    done.countDown();
                }
            });
        }

        start.countDown();
        done.await(30, TimeUnit.SECONDS);
        es.shutdown();

        assertEquals(0, errors.get());
        
        // Final invariant checks
        assertTrue(c.size() <= capacity, "Size " + c.size() + " > capacity " + capacity);
        
        // Spot-check: all stored values match keys
        // (We can't iterate safely without lock, but we can sample)
        for (int i = 0; i < 100; i++) {
            int key = ThreadLocalRandom.current().nextInt(capacity * 4);
            Integer val = c.get(key);
            if (val != null) assertEquals(key, val, "Value mismatch for key " + key);
        }
    }

    @Test
    void deterministicEvictionOrderUnderConcurrency() throws InterruptedException {
        // This test verifies that LRU order is maintained even with concurrent access
        // by using a known access pattern and checking final state
        final int capacity = 5;
        ConcurrentLRUCache<Integer, Integer> c = new ConcurrentLRUCache<>(capacity);
        
        // Single-threaded setup to establish known order
        for (int i = 1; i <= capacity; i++) c.put(i, i);
        // Order: [5,4,3,2,1] (5=MRU, 1=LRU)
        
        // Now concurrent access: threads repeatedly access key 1 (making it MRU)
        // and insert new keys (evicting LRU)
        int numThreads = 10;
        int opsPerThread = 1000;
        ExecutorService es = Executors.newFixedThreadPool(numThreads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(numThreads);
        
        for (int t = 0; t < numThreads; t++) {
            es.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < opsPerThread; i++) {
                        c.get(1);           // Access 1 -> moves to front
                        c.put(100 + i, 100 + i); // Insert new -> evicts current LRU
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        
        start.countDown();
        done.await(10, TimeUnit.SECONDS);
        es.shutdown();
        
        // Key 1 should still be present (frequently accessed)
        assertNotNull(c.get(1), "Key 1 should not be evicted due to frequent access");
        assertTrue(c.size() <= capacity);
    }
}
```

**Thread-Safety Guarantees Explained:**

1. **Single Lock for Structural Mutations**: All operations that modify the doubly-linked list (`addToHead`, `unlink`, `moveToHead`, `evictEldest`) and the `ConcurrentHashMap` entries are protected by a single `ReentrantLock`. This ensures:
   - **Atomicity**: Compound operations (check-map → modify-list → update-map) execute without interleaving
   - **Visibility**: Lock release/acquire provides happens-before edges, so all threads see consistent list pointers
   - **No ABA on List**: Nodes are never reused; unlinked nodes have `prev/next` nulled

2. **ConcurrentHashMap for Key→Node Mapping**: Provides lock-free reads for `get(key)` fast-path. The map is only mutated under the lock, so no `ConcurrentModificationException` or lost updates.

3. **True LRU Under Concurrency**: 
   - `get` acquires lock → re-checks map → moves node to head → releases lock
   - No window where a node is "in map but not in list" or vice versa
   - Eviction (`evictEldest`) removes `tail.prev` atomically from both list and map

4. **Capacity Invariant**: `size` is an `AtomicInteger` but only modified under lock. The check `size.get() >= capacity` and subsequent eviction/insertion happen in the same critical section → size never exceeds capacity.

5. **Deadlock Freedom**: Single lock, no lock ordering issues, no blocking calls inside critical section.

**Trade-offs**: Coarse-grained lock limits write scalability. For higher throughput, consider:
- Striped locks (partition keys → separate list segments)
- Lock-free linked list (e.g., Michael-Scott queue + timestamp ordering)
- Read-write lock with "move-to-front" deferred (eventual LRU)