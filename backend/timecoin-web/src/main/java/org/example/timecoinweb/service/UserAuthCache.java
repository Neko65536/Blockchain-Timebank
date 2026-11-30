package org.example.timecoinweb.service;

import org.example.pojo.User;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 认证用户信息的短 TTL 本地缓存，减少 LoginCheckInterceptor 每请求查库的热点。
 * 登出/改密/refresh 重放（bumpTokenVersion）与冻结（setStatus）后主动失效，
 * 因此「冻结即停权」与「令牌版本即时失效」语义不受影响，最多延迟一个 TTL。
 */
@Component
public class UserAuthCache {
    private final long ttlMs;
    private final ConcurrentHashMap<Integer, Entry> cache = new ConcurrentHashMap<>();

    public UserAuthCache(@Value("${app.auth.cache-ttl-ms:1000}") long ttlMs) {
        this.ttlMs = Math.max(0, ttlMs);
    }

    public User get(Integer id, Supplier<User> loader) {
        if (ttlMs <= 0) return loader.get(); // 关闭缓存时直查
        long now = System.currentTimeMillis();
        Entry cached = cache.get(id);
        if (cached != null && cached.expiresAt > now) return cached.user;
        User user = loader.get();
        if (user != null) cache.put(id, new Entry(user, now + ttlMs));
        return user;
    }

    /** 登出/改密/重放/冻结后主动失效，保证即时停权语义。 */
    public void invalidate(Integer id) {
        if (id != null) cache.remove(id);
    }

    public void clear() { cache.clear(); }

    private record Entry(User user, long expiresAt) {}
}
