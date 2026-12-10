<!-- model: google/gemma-4-31b-it:free | category: code | run: 20261210T084208Z -->
<!-- PROMPT -->
Implement a thread-safe concurrent LRU cache in Java with a configurable capacity, supporting get/put with O(1) average operations and correct eviction under concurrent access. Explain how you guarantee thread-safety. Then write JUnit 5 tests including a concurrency stress test that checks invariants under heavy parallel load.
<!-- RESPONSE -->
To implement a thread-safe LRU (Least Recently Used) cache in Java, the most efficient approach is to combine a `ConcurrentHashMap` for $O(1)$ lookups and a doubly linked list to track the order of access.

While `LinkedHashMap` provides LRU functionality, it is not thread-safe. Wrapping it in `Collections.synchronizedMap` locks the entire map for every operation, creating a bottleneck. The implementation below uses a custom doubly linked list with a `ReentrantLock` to manage the eviction order while allowing the `ConcurrentHashMap` to handle the data storage.

### Implementation

```java
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.Optional;

public class ConcurrentLRUCache<K, V> {
    private final int capacity;
    private final ConcurrentHashMap<K, Node<K, V>> map;
    private final ReentrantLock lock = new ReentrantLock();
    private final Node<K, V> head, tail;

    private static class Node<K, V> {
        K key;
        V value;
        Node<K, V> prev, next;

        Node(K key, V value) {
            this.key = key;
            this.value = value;
        }
    }

    public ConcurrentLRUCache(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("Capacity must be > 0");
        this.capacity = capacity;
        this.map = new ConcurrentHashMap<>(capacity);
        
        // Dummy head and tail to avoid null checks during pointer manipulation
        this.head = new Node<>(null, null);
        this.tail = new Node<>(null, null);
        head.next = tail;
        tail.prev = head;
    }

    public V get(K key) {
        Node<K, V> node = map.get(key);
        if (node == null) return null;

        // Move to front to mark as Most Recently Used
        lock.lock();
        try {
            moveToFront(node);
        } finally {
            lock.unlock();
        }
        return node.value;
    }

    public void put(K key, V value) {
        Node<K, V> node = map.get(key);

        if (node != null) {
            node.value = value;
            lock.lock();
            try {
                moveToFront(node);
            } finally {
                lock.unlock();
            }
        } else {
            Node<K, V> newNode = new Node<>(key, value);
            lock.lock();
            try {
                // Double-check inside lock to prevent race condition on put
                if (map.containsKey(key)) {
                    Node<K, V> existing = map.get(key);
                    existing.value = value;
                    moveToFront(existing);
                    return;
                }

                if (map.size() >= capacity) {
                    evict();
                }
                addToFront(newNode);
                map.put(key, newNode);
            } finally {
                lock.unlock();
            }
        }
    }

    public int size() {
        return map.size();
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
    }

    private void evict() {
        Node<K, V> last = tail.prev;
        if (last != head) {
            removeNode(last);
            map.remove(last.key);
        }
    }
}
```

### Thread-Safety Guarantees

1.  **ConcurrentHashMap**: Provides thread-safe access to the data. It allows multiple threads to read and write different segments of the map concurrently without blocking.
2.  **ReentrantLock**: The doubly linked list is **not** thread-safe. Any operation that modifies the pointers (`next`, `prev`) must be atomic. I used a lock to wrap all list manipulations (`moveToFront`, `addToFront`, `evict`).
3.  **Atomic Eviction**: The `put` method performs a "check-then-act" sequence (checking size $\rightarrow$ evicting $\rightarrow$ adding). This entire sequence is wrapped in the lock to prevent a race condition where multiple threads could exceed the capacity limit.
4.  **Double-Checked Locking**: Inside `put`, I re-verify if the key exists after acquiring the lock to ensure that another thread didn't insert the same key while the current thread was waiting for the lock.

---

### JUnit 5 Tests

```java
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class ConcurrentLRUCacheTest {

    @Test
    @DisplayName("Basic Put and Get functionality")
    void testBasicOperations() {
        ConcurrentLRUCache<Integer, String> cache = new ConcurrentLRUCache<>(2);
        cache.put(1, "A");
        cache.put(2, "B");
        assertEquals("A", cache.get(1));
        cache.put(3, "C"); // Evicts 2 because 1 was accessed last
        assertNull(cache.get(2));
        assertEquals("C", cache.get(3));
    }

    @Test
    @DisplayName("Concurrency Stress Test: Invariants under heavy load")
    void testConcurrency() throws InterruptedException {
        int capacity = 100;
        int threadCount = 16;
        int operationsPerThread = 10000;
        ConcurrentLRUCache<Integer, Integer> cache = new ConcurrentLRUCache<>(capacity);
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch latch = new CountDownLatch(threadCount);
        AtomicInteger errors = new AtomicInteger(0);

        for (int i = 0; i < threadCount; i++) {
            final int threadId = i;
            executor.submit(() -> {
                try {
                    for (int j = 0; j < operationsPerThread; j++) {
                        // Mix of puts and gets across a range larger than capacity
                        int key = (threadId * operationsPerThread + j) % (capacity * 2);
                        if (j % 2 == 0) {
                            cache.put(key, j);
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

        latch.await();
        executor.shutdown();

        assertEquals(0, errors.get(), "Exceptions occurred during concurrent execution");
        assertTrue(cache.size() <= capacity, "Cache size exceeded capacity: " + cache.size());
    }
}
```

### Complexity Analysis
- **Time Complexity**: 
    - `get(K key)`: $O(1)$ average for map lookup + $O(1)$ for lock-protected list update.
    - `put(K key, V value)`: $O(1)$ average for map update + $O(1)$ for lock-protected list update/eviction.
- **Space Complexity**: $O(C)$ where $C$ is the capacity.