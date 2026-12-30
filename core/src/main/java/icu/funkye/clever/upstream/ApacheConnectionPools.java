package icu.funkye.clever.upstream;

import org.apache.hc.client5.http.EndpointInfo;
import org.apache.hc.client5.http.HttpRoute;
import org.apache.hc.client5.http.nio.AsyncClientConnectionManager;
import org.apache.hc.client5.http.nio.AsyncConnectionEndpoint;
import org.apache.hc.core5.concurrent.ComplexFuture;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.nio.AsyncClientExchangeHandler;
import org.apache.hc.core5.http.nio.AsyncPushConsumer;
import org.apache.hc.core5.http.nio.HandlerFactory;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.reactor.ConnectionInitiator;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.locks.ReentrantLock;

/** Routes leases to isolated pools, using the shared client's connection initiator for every connection. */
final class ApacheConnectionPools implements AsyncClientConnectionManager {
    private final ReentrantLock lock = new ReentrantLock();

    private final Set<AsyncClientConnectionManager> pools = new HashSet<>();
    private boolean closed;

    void register(AsyncClientConnectionManager pool) {
        lock.lock();
        try {
            if (closed) {
                pool.close(CloseMode.IMMEDIATE);
                throw new IllegalStateException("Apache HTTP runtime is closed");
            }
            pools.add(pool);
        } finally {
            lock.unlock();
        }
    }

    void close(AsyncClientConnectionManager pool) {
        lock.lock();
        try {
            if (!pools.remove(pool)) return;
        } finally {
            lock.unlock();
        }
        pool.close(CloseMode.IMMEDIATE);
    }

    @Override
    public void close() {
        close(CloseMode.GRACEFUL);
    }

    @Override
    public void close(CloseMode mode) {
        Set<AsyncClientConnectionManager> remaining;
        lock.lock();
        try {
            if (closed) return;
            closed = true;
            remaining = Set.copyOf(pools);
            pools.clear();
        } finally {
            lock.unlock();
        }
        remaining.forEach(pool -> pool.close(mode));
    }

    @Override
    public Future<AsyncConnectionEndpoint> lease(
            String id,
            HttpRoute route,
            Object state,
            Timeout timeout,
            FutureCallback<AsyncConnectionEndpoint> callback) {
        var profile = (ApacheHttpRuntime.Profile) state;
        var pool = profile.pool;
        var lease = new ComplexFuture<>(callback);
        lease.setDependency(pool.lease(id, route, state, timeout, new FutureCallback<>() {
            @Override
            public void completed(AsyncConnectionEndpoint endpoint) {
                if (!lease.completed(new Endpoint(pool, endpoint))) {
                    endpoint.close(CloseMode.IMMEDIATE);
                    pool.release(endpoint, state, TimeValue.ZERO_MILLISECONDS);
                }
            }

            @Override
            public void failed(Exception failure) {
                lease.failed(failure);
            }

            @Override
            public void cancelled() {
                lease.cancel();
            }
        }));
        return lease;
    }

    @Override
    public void release(AsyncConnectionEndpoint endpoint, Object state, TimeValue validDuration) {
        var owned = (Endpoint) endpoint;
        owned.pool.release(owned.delegate, state, validDuration);
    }

    @Override
    public Future<AsyncConnectionEndpoint> connect(
            AsyncConnectionEndpoint endpoint,
            ConnectionInitiator initiator,
            Timeout timeout,
            Object attachment,
            HttpContext context,
            FutureCallback<AsyncConnectionEndpoint> callback) {
        var owned = (Endpoint) endpoint;
        var result = new ComplexFuture<>(callback);
        result.setDependency(
                owned.pool.connect(owned.delegate, initiator, timeout, attachment, context, new FutureCallback<>() {
                    @Override
                    public void completed(AsyncConnectionEndpoint connected) {
                        result.completed(owned);
                    }

                    @Override
                    public void failed(Exception failure) {
                        result.failed(failure);
                    }

                    @Override
                    public void cancelled() {
                        result.cancel();
                    }
                }));
        return result;
    }

    @Override
    public void upgrade(AsyncConnectionEndpoint endpoint, Object attachment, HttpContext context) {
        var owned = (Endpoint) endpoint;
        owned.pool.upgrade(owned.delegate, attachment, context);
    }

    @Override
    public void upgrade(
            AsyncConnectionEndpoint endpoint,
            Object attachment,
            HttpContext context,
            FutureCallback<AsyncConnectionEndpoint> callback) {
        var owned = (Endpoint) endpoint;
        owned.pool.upgrade(
                owned.delegate,
                attachment,
                context,
                callback == null
                        ? null
                        : new FutureCallback<>() {
                            @Override
                            public void completed(AsyncConnectionEndpoint upgraded) {
                                callback.completed(owned);
                            }

                            @Override
                            public void failed(Exception failure) {
                                callback.failed(failure);
                            }

                            @Override
                            public void cancelled() {
                                callback.cancelled();
                            }
                        });
    }

    private static final class Endpoint extends AsyncConnectionEndpoint {
        private final AsyncClientConnectionManager pool;
        private final AsyncConnectionEndpoint delegate;

        private Endpoint(AsyncClientConnectionManager pool, AsyncConnectionEndpoint delegate) {
            this.pool = pool;
            this.delegate = delegate;
        }

        @Override
        public void execute(
                String id,
                AsyncClientExchangeHandler handler,
                HandlerFactory<AsyncPushConsumer> push,
                HttpContext context) {
            delegate.execute(id, handler, push, context);
        }

        @Override
        public boolean isConnected() {
            return delegate.isConnected();
        }

        @Override
        public void setSocketTimeout(Timeout timeout) {
            delegate.setSocketTimeout(timeout);
        }

        @Override
        public EndpointInfo getInfo() {
            return delegate.getInfo();
        }

        @Override
        public void close(CloseMode mode) {
            delegate.close(mode);
        }
    }
}
