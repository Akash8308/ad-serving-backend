package com.adserve.config;

import com.adserve.ops.RedisHealthIndicator;
import com.adserve.serving.domain.CandidateSource;
import com.adserve.serving.infrastructure.CandidateCacheEvictor;
import com.adserve.serving.infrastructure.CircuitBreaker;
import com.adserve.serving.infrastructure.JdbcCandidateQuery;
import com.adserve.serving.infrastructure.RedisCandidateCache;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;

/** Every profile except "memory": the Redis candidate cache in front of the Postgres candidate query (LLD 6). */
@Configuration
@Profile("!memory")
public class RedisCacheConfig {

    @Bean
    JdbcCandidateQuery jdbcCandidateQuery(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactions,
                                          ServingProperties serving) {
        return new JdbcCandidateQuery(jdbc, transactions, serving.dbTimeout());
    }

    @Bean
    CircuitBreaker candidateCacheBreaker(ServingProperties serving, Clock clock) {
        return new CircuitBreaker(serving.breakerFailureThreshold(), serving.breakerOpenDuration(), clock);
    }

    @Bean
    RedisCandidateCache candidateSource(StringRedisTemplate redis, JdbcCandidateQuery query, ObjectMapper json,
                                        Clock clock, ServingProperties serving, CircuitBreaker candidateCacheBreaker,
                                        MeterRegistry registry) {
        return new RedisCandidateCache(redis, query, json, clock, serving.candidateCacheTtl(), serving.dbTimeout(),
                serving.dbFallbackMaxConcurrency(), candidateCacheBreaker, registry);
    }

    @Bean
    CandidateCacheEvictor candidateCacheEvictor(RedisCandidateCache cache) {
        return new CandidateCacheEvictor(cache);
    }

    /** Replaces Boot's Redis indicator (disabled in properties), which would report the whole app DOWN. */
    @Bean
    RedisHealthIndicator redisHealthIndicator(RedisConnectionFactory connections) {
        return new RedisHealthIndicator(connections);
    }
}
