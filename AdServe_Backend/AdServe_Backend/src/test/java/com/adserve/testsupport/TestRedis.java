package com.adserve.testsupport;

import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import com.github.fppt.jedismock.RedisServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;

/**
 * One in-process Redis per test JVM (jedis-mock: a pure-Java server that speaks the Redis protocol over TCP, so the
 * real Lettuce client and Spring Data Redis are exercised; no Docker and no native binary), on a free local port.
 */
public final class TestRedis {
    private static RedisServer server;
    private static int port;

    private TestRedis() { }

    public static synchronized int port() {
        if (server == null) {
            try {
                server = RedisServer.newRedisServer(0, InetAddress.getLoopbackAddress()).start();
                port = server.getBindPort();
            } catch (IOException e) {
                throw new UncheckedIOException("could not start embedded Redis", e);
            }
            RedisServer started = server;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    started.stop();
                } catch (IOException ignored) {
                    // the JVM is exiting anyway
                }
            }));
        }
        return port;
    }

    /** A started connection factory for the embedded server. */
    public static LettuceConnectionFactory connectionFactory() {
        return connectionFactory(port());
    }

    /** A started connection factory for any port; point it at {@link #freePort()} to simulate Redis being down. */
    public static LettuceConnectionFactory connectionFactory(int targetPort) {
        LettuceClientConfiguration client = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(300))
                .build();
        LettuceConnectionFactory factory =
                new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", targetPort), client);
        factory.afterPropertiesSet();
        factory.start();
        return factory;
    }

    public static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            s.setReuseAddress(true);
            return s.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
