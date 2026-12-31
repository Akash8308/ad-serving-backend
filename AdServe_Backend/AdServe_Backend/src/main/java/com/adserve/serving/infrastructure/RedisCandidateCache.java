package com.adserve.serving.infrastructure;

import com.adserve.serving.domain.CandidateSource;
import com.adserve.serving.domain.CandidateSourceUnavailable;
import com.adserve.serving.domain.ServableCampaign;
import com.adserve.shared.AdFormat;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.TransactionException;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Read-through Redis cache of serving candidates per (format, region), falling back to Postgres (LLD section 6.2).
 * Redis is an optimisation only: when it is slow or down the breaker opens and every request goes to the database,
 * with at most {@code maxDbConcurrency} loads at once so a Redis outage cannot exhaust the connection pool.
 */
public final class RedisCandidateCache implements CandidateSource {
    static final String KEY_PREFIX = "adserve:cand:v1:";
    static final String KEY_REGISTRY = "adserve:cand:keys";
    private static final Logger LOG = Logger.getLogger(RedisCandidateCache.class.getName());

    private final StringRedisTemplate redis;
    private final JdbcCandidateQuery query;
    private final ObjectMapper json;
    private final Clock clock;
    private final Duration ttl;
    private final Duration dbTimeout;
    private final Semaphore dbPermits;
    private final CircuitBreaker breaker;
    private final SingleFlight<String, List<ServableCampaign>> singleFlight = new SingleFlight<>();
    /** Bumped by every local eviction; a load that started before an eviction must not write its result back. */
    private final AtomicLong evictions = new AtomicLong();

    private final Counter hits;
    private final Counter misses;
    private final Counter errors;
    private final Counter dbLoads;

    public RedisCandidateCache(StringRedisTemplate redis, JdbcCandidateQuery query, ObjectMapper json, Clock clock,
                               Duration ttl, Duration dbTimeout, int maxDbConcurrency, CircuitBreaker breaker,
                               MeterRegistry registry) {
        this.redis = redis;
        this.query = query;
        this.json = json;
        this.clock = clock;
        this.ttl = ttl;
        this.dbTimeout = dbTimeout;
        this.dbPermits = new Semaphore(Math.max(1, maxDbConcurrency), true);
        this.breaker = breaker;
        this.hits = Counter.builder("adserve.cache.requests").tag("result", "hit").register(registry);
        this.misses = Counter.builder("adserve.cache.requests").tag("result", "miss").register(registry);
        this.errors = Counter.builder("adserve.cache.requests").tag("result", "error").register(registry);
        this.dbLoads = Counter.builder("adserve.cache.db.loads").register(registry);
        Gauge.builder("adserve.cache.breaker.open", breaker, b -> b.isOpen() ? 1 : 0).register(registry);
    }

    static String keyFor(AdFormat format, String region) {
        return KEY_PREFIX + format.name() + ":" + (region == null || region.isBlank() ? "_" : region);
    }

    @Override
    public List<ServableCampaign> candidates(AdFormat format, String region) {
        String key = keyFor(format, region);
        boolean redisUsable = breaker.allowRequest();
        if (redisUsable) {
            CacheRead read = read(key);
            if (read.value() != null) {
                hits.increment();
                return read.value();
            }
            redisUsable = !read.failed();
        }
        misses.increment();
        boolean tryRedis = redisUsable;
        return singleFlight.run(key, () -> loadAndFill(key, format, region, tryRedis));
    }

    /** Removes every cached candidate list; called after a campaign change commits. Never throws. */
    public void evictAll() {
        evictions.incrementAndGet();
        try {
            Set<String> keys = redis.opsForSet().members(KEY_REGISTRY);
            if (keys == null || keys.isEmpty()) {
                return;
            }
            redis.unlink(keys);
            redis.opsForSet().remove(KEY_REGISTRY, keys.toArray());
        } catch (RuntimeException e) {
            breaker.recordFailure();
            LOG.log(Level.WARNING, "candidate cache eviction failed; entries expire within the TTL", e);
        }
    }

    private List<ServableCampaign> loadAndFill(String key, AdFormat format, String region, boolean redisUsable) {
        if (redisUsable && breaker.allowRequest()) {
            CacheRead again = read(key); // a leader that finished just before us may have filled it
            if (again.value() != null) {
                return again.value();
            }
        }
        long epoch = evictions.get();
        List<ServableCampaign> loaded = loadFromDatabase(format, region);
        if (epoch == evictions.get() && breaker.allowRequest()) {
            write(key, loaded);
        }
        return loaded;
    }

    private List<ServableCampaign> loadFromDatabase(AdFormat format, String region) {
        boolean acquired;
        try {
            acquired = dbPermits.tryAcquire(dbTimeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CandidateSourceUnavailable("interrupted while waiting for a database permit");
        }
        if (!acquired) {
            throw new CandidateSourceUnavailable("candidate database loads saturated");
        }
        try {
            dbLoads.increment();
            return query.load(format, region, clock.instant());
        } catch (DataAccessException | TransactionException e) {
            throw unavailable(e);
        } finally {
            dbPermits.release();
        }
    }

    private CacheRead read(String key) {
        String raw;
        try {
            raw = redis.opsForValue().get(key);
            breaker.recordSuccess();
        } catch (RuntimeException e) {
            breaker.recordFailure();
            errors.increment();
            LOG.log(Level.FINE, "candidate cache read failed", e);
            return CacheRead.FAILED;
        }
        if (raw == null) {
            return CacheRead.MISS;
        }
        try {
            CachedCandidates cached = json.readValue(raw, CachedCandidates.class);
            if (cached.schemaVersion() != CachedCandidates.SCHEMA_VERSION || cached.campaigns() == null) {
                return CacheRead.MISS;
            }
            return new CacheRead(cached.toCampaigns(), false);
        } catch (JsonProcessingException | RuntimeException e) {
            LOG.log(Level.FINE, "ignoring unreadable candidate cache entry " + key, e);
            return CacheRead.MISS;
        }
    }

    private void write(String key, List<ServableCampaign> campaigns) {
        String value;
        try {
            value = json.writeValueAsString(CachedCandidates.of(campaigns));
        } catch (JsonProcessingException e) {
            LOG.log(Level.WARNING, "could not encode candidate list", e);
            return;
        }
        try {
            redis.opsForValue().set(key, value, ttl);
            redis.opsForSet().add(KEY_REGISTRY, key);
            breaker.recordSuccess();
        } catch (RuntimeException e) {
            breaker.recordFailure();
            errors.increment();
            LOG.log(Level.FINE, "candidate cache write failed", e);
        }
    }

    private static CandidateSourceUnavailable unavailable(Exception cause) {
        CandidateSourceUnavailable e = new CandidateSourceUnavailable("candidate database unavailable");
        e.initCause(cause);
        return e;
    }

    private record CacheRead(List<ServableCampaign> value, boolean failed) {
        static final CacheRead MISS = new CacheRead(null, false);
        static final CacheRead FAILED = new CacheRead(null, true);
    }
}
