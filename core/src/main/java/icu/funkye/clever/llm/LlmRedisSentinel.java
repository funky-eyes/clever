package icu.funkye.clever.llm;

import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import redis.clients.jedis.Connection;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisClientConfig;
import redis.clients.jedis.RedisSentinelClient;
import redis.clients.jedis.exceptions.JedisException;

import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Performs Sentinel discovery off the request path. Jedis owns primary changes and their connection pools. */
final class LlmRedisSentinel implements AutoCloseable {
    private final ScheduledExecutorService discovery = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon(true).name("clever-llm-redis-sentinel").factory());
    private volatile RedisSentinelClient client;
    private boolean closed;

    LlmRedisSentinel(
            String master,
            Set<HostAndPort> seeds,
            JedisClientConfig sentinelConfig,
            JedisClientConfig primaryConfig,
            GenericObjectPoolConfig<Connection> pool) {
        discovery.scheduleWithFixedDelay(
                () -> connect(master, seeds, sentinelConfig, primaryConfig, pool), 0, 2, TimeUnit.SECONDS);
    }

    private void connect(
            String master,
            Set<HostAndPort> seeds,
            JedisClientConfig sentinelConfig,
            JedisClientConfig primaryConfig,
            GenericObjectPoolConfig<Connection> pool) {
        synchronized (this) {
            if (closed || client != null) return;
        }
        RedisSentinelClient discovered;
        try {
            discovered = RedisSentinelClient.builder()
                    .masterName(master)
                    .sentinels(seeds)
                    .sentinelClientConfig(sentinelConfig)
                    .clientConfig(primaryConfig)
                    .poolConfig(pool)
                    .build();
        } catch (JedisException unavailable) {
            // Redis may become available after the gateway has started running.
            return;
        }
        synchronized (this) {
            if (!closed) {
                client = discovered;
                discovery.shutdown();
                return;
            }
        }
        discovered.close();
    }

    Jedis acquire() {
        var current = client;
        if (current == null) return null;
        var pool = current.getPrimaryNodesConnectionMap().values().iterator().next();
        var connection = new Jedis(pool.getResource());
        boolean primary = false;
        try {
            var role = connection.role();
            primary = !role.isEmpty() && "master".equals(role.getFirst());
            return primary ? connection : null;
        } finally {
            if (!primary) connection.close();
        }
    }

    @Override
    public void close() {
        RedisSentinelClient current;
        synchronized (this) {
            closed = true;
            current = client;
            client = null;
        }
        discovery.shutdownNow();
        if (current != null) current.close();
    }
}
