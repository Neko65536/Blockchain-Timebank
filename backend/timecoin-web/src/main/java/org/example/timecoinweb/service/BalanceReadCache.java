package org.example.timecoinweb.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.concurrent.ExecutionException;

/**
 * J8：链上余额读的短 TTL 缓存，缓解「每次余额查询都实时 RPC」的热点压力。
 *
 * 正确性取舍：TTL 默认 3 秒且写操作主动失效，缓存仅用于读多写少的查询展示；
 * 结算/转账/发币的最终状态以链上和 settlement_order 为准，不依赖本缓存。
 * 缓存 miss 时才触发 RPC；同一 userId 的并发 miss 走 single-flight，只触发一次 RPC，
 * 其余等待同一结果，避免热点账户过期瞬间并发打穿链上节点。
 */
@Component
public class BalanceReadCache {
    private final boolean enabled;
    private final AsyncCache<String, BigInteger> cache;

    public BalanceReadCache(@Value("${app.balance-cache-ttl-seconds:3}") long ttlSeconds) {
        enabled = ttlSeconds > 0;
        cache = Caffeine.newBuilder().maximumSize(10_000)
                .expireAfterWrite(Duration.ofSeconds(Math.max(0, ttlSeconds))).buildAsync();
    }

    public BigInteger get(String userId, Supplier<BigInteger> loader) {
        if (!enabled) return loader.get();
        var pending = cache.getIfPresent(userId);
        if (pending != null) return await(pending);

        var loading = new CompletableFuture<BigInteger>();
        pending = cache.asMap().putIfAbsent(userId, loading);
        if (pending != null) return await(pending);
        // 只完成已登记的future。失效后晚到的RPC不能将旧结果重新写入缓存。
        try {
            BigInteger value = loader.get();
            loading.complete(value);
            return value;
        } catch (RuntimeException | Error e) {
            loading.completeExceptionally(e);
            throw e;
        }
    }

    private BigInteger await(CompletableFuture<BigInteger> future) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("余额查询被中断", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) throw re;
            throw new IllegalStateException("余额查询失败", cause);
        }
    }

    /** 写操作后主动失效，避免 TTL 内的陈旧展示。 */
    public void invalidate(String userId) {
        if (userId != null) cache.asMap().remove(userId);
    }

    public void clear() { cache.asMap().clear(); }

}
