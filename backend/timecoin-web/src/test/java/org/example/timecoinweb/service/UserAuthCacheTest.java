package org.example.timecoinweb.service;

import org.example.pojo.User;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

class UserAuthCacheTest {

    private User newUser(int id) {
        User u = new User();
        u.setId(id);
        u.setRole((short) 1);
        return u;
    }

    @Test
    void cachesWithinTtl() {
        UserAuthCache cache = new UserAuthCache(1000);
        AtomicInteger calls = new AtomicInteger();
        Supplier<User> loader = () -> { calls.incrementAndGet(); return newUser(1); };

        cache.get(1, loader);
        cache.get(1, loader);
        assertEquals(1, calls.get());
    }

    @Test
    void invalidateForcesReload() {
        UserAuthCache cache = new UserAuthCache(1000);
        AtomicInteger calls = new AtomicInteger();
        Supplier<User> loader = () -> { calls.incrementAndGet(); return newUser(1); };

        cache.get(1, loader);
        cache.invalidate(1);
        cache.get(1, loader);
        assertEquals(2, calls.get());
    }

    @Test
    void bypassesWhenTtlDisabled() {
        UserAuthCache cache = new UserAuthCache(0);
        AtomicInteger calls = new AtomicInteger();
        Supplier<User> loader = () -> { calls.incrementAndGet(); return newUser(1); };

        cache.get(1, loader);
        cache.get(1, loader);
        assertEquals(2, calls.get());
    }
}
