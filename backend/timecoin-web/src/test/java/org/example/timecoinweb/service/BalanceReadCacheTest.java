package org.example.timecoinweb.service;

import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

class BalanceReadCacheTest {

    @Test
    void returnsCachedValueWithinTtl() {
        BalanceReadCache cache = new BalanceReadCache(60);
        AtomicInteger calls = new AtomicInteger();
        Supplier<BigInteger> loader = () -> { calls.incrementAndGet(); return BigInteger.valueOf(42); };

        assertEquals(BigInteger.valueOf(42), cache.get("u1", loader));
        assertEquals(BigInteger.valueOf(42), cache.get("u1", loader));
        assertEquals(1, calls.get());
    }

    @Test
    void bypassesCacheWhenTtlDisabled() {
        BalanceReadCache cache = new BalanceReadCache(0);
        AtomicInteger calls = new AtomicInteger();
        Supplier<BigInteger> loader = () -> { calls.incrementAndGet(); return BigInteger.valueOf(7); };

        cache.get("u1", loader);
        cache.get("u1", loader);
        assertEquals(2, calls.get());
    }

    @Test
    void singleFlightOnConcurrentMiss() throws Exception {
        BalanceReadCache cache = new BalanceReadCache(60);
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch enter = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Supplier<BigInteger> slowLoader = () -> {
            calls.incrementAndGet();
            try { release.countDown(); enter.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
            return BigInteger.valueOf(42);
        };

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<BigInteger> first = pool.submit(() -> cache.get("u1", slowLoader));
            // 等第一个线程进入 loader（并发 miss 已登记 inFlight）
            assertTrue(release.await(5, TimeUnit.SECONDS));
            Future<BigInteger> second = pool.submit(() -> cache.get("u1", slowLoader));
            // 释放 loader，两个线程都应拿到同一结果
            enter.countDown();

            assertEquals(BigInteger.valueOf(42), first.get(5, TimeUnit.SECONDS));
            assertEquals(BigInteger.valueOf(42), second.get(5, TimeUnit.SECONDS));
            // 关键：并发 miss 只触发一次 RPC
            assertEquals(1, calls.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void invalidatedInFlightReadCannotRestoreOldBalance() throws Exception {
        var cache = new BalanceReadCache(60);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var oldRead = pool.submit(() -> cache.get("u1", () -> {
                started.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("RPC release timed out");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return BigInteger.ONE;
            }));
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                cache.invalidate("u1");
                assertEquals(BigInteger.TWO, cache.get("u1", () -> BigInteger.TWO));
            } finally {
                release.countDown();
            }
            assertEquals(BigInteger.ONE, oldRead.get(5, TimeUnit.SECONDS));
            assertEquals(BigInteger.TWO, cache.get("u1", () -> fail("fresh balance should be cached")));
        }
    }

    @Test
    void invalidateRemovesEntry() {
        BalanceReadCache cache = new BalanceReadCache(60);
        AtomicInteger calls = new AtomicInteger();
        Supplier<BigInteger> loader = () -> { calls.incrementAndGet(); return BigInteger.valueOf(42); };

        cache.get("u1", loader);
        cache.invalidate("u1");
        cache.get("u1", loader);
        assertEquals(2, calls.get());
    }
}
