package main;

import action.ActionEngine;
import action.ChannelCatalog;
import action.ChannelCatalog.RobotType;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

/** Owns one application start, its listener, and explicit ordered shutdown. */
final class ApplicationRuntime {
    interface Lifecycle {
        ActionEngine engine();
        void close();
        void awaitShutdown() throws Exception;
    }

    interface Starter {
        Lifecycle start(RobotType type) throws Exception;
    }

    interface TransportFactory {
        TCPServer create(int port, ActionEngine engine, ChannelCatalog catalog) throws Exception;
    }

    private final Object gate = new Object();
    private final CountDownLatch finished = new CountDownLatch(1);
    private final RobotType type;
    private final int port;
    private final Starter starter;
    private final TransportFactory transportFactory;
    private boolean started;
    private boolean stopping;
    private Shutdown shutdown;
    private Throwable resultFailure;

    ApplicationRuntime(RobotType type, int port, Starter starter, TransportFactory transportFactory) {
        this.type = Objects.requireNonNull(type, "type");
        this.port = port;
        this.starter = Objects.requireNonNull(starter, "starter");
        this.transportFactory = Objects.requireNonNull(transportFactory, "transportFactory");
    }

    static RobotType robotType(String name) {
        if ("Sota".equals(name)) return RobotType.SOTA;
        if ("CommU".equals(name)) return RobotType.COMMU;
        if ("Dog".equals(name)) return RobotType.DOG;
        throw new IllegalArgumentException("Unsupported ROBOT_TYPE: " + name);
    }

    /** The run thread owns startup, the accept loop, and final shutdown reporting. */
    void run() throws Exception { run(() -> {}); }

    void run(Runnable ready) throws Exception {
        synchronized (gate) {
            if (started) throw new IllegalStateException("Application already started");
            started = true;
        }

        Lifecycle lifecycle = null;
        TCPServer server = null;
        Throwable failure = null;
        try {
            if (!isStopping()) {
                lifecycle = Objects.requireNonNull(starter.start(type), "lifecycle");
                if (!isStopping()) {
                    server = Objects.requireNonNull(
                        transportFactory.create(port, lifecycle.engine(), new ChannelCatalog(type)), "transport");
                    publish(new Shutdown(lifecycle, server));
                    server.serve(ready);
                }
            }
        } catch (Throwable ex) {
            failure = ex;
        } finally {
            try {
                // Startup failure or stop during initialization may leave only the lifecycle.
                if (lifecycle != null && server == null) publish(new Shutdown(lifecycle, null));
                requestStop();
                if (shutdown != null) failure = shutdown.finish(failure);
            } catch (Throwable cleanup) {
                failure = combine(failure, cleanup);
            } finally {
                resultFailure = failure;
                finished.countDown();
            }
        }
        raise(failure);
    }

    private void publish(Shutdown ready) {
        synchronized (gate) {
            if (stopping && ready.server != null) ready.server.stopAdmission();
            shutdown = ready;
        }
    }

    private boolean isStopping() {
        synchronized (gate) { return stopping; }
    }

    /** Records stop during initialization and releases transport/Engine admission
     * when resources are available. It never waits for handler or Backend completion.
     */
    void requestStop() {
        Shutdown current;
        synchronized (gate) {
            stopping = true;
            current = shutdown;
            if (current != null && current.server != null) current.server.stopAdmission();
        }
        if (current != null) current.begin();
    }

    /** A waiting caller may be interrupted without aborting the owner thread. */
    void awaitStopped() throws Exception {
        try {
            finished.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw ex;
        }
        raise(resultFailure);
    }

    private static final class Shutdown {
        final Lifecycle lifecycle;
        final TCPServer server;
        private final AtomicBoolean claimed = new AtomicBoolean();
        private final CountDownLatch begun = new CountDownLatch(1);
        private Throwable beginFailure;

        Shutdown(Lifecycle lifecycle, TCPServer server) {
            this.lifecycle = lifecycle;
            this.server = server;
        }

        void begin() {
            if (!claimed.compareAndSet(false, true)) return;
            try {
                if (server != null) server.closeTransport();
            } catch (Throwable ex) {
                beginFailure = ex;
            } finally {
                try { lifecycle.close(); }
                catch (Throwable ex) { beginFailure = combine(beginFailure, ex); }
                finally { begun.countDown(); }
            }
        }

        Throwable finish(Throwable failure) {
            try {
                begun.await();
            } catch (InterruptedException ex) {
                if (begun.getCount() == 0) failure = combine(failure, beginFailure);
                Thread.currentThread().interrupt();
                return combine(failure, ex);
            }
            failure = combine(failure, beginFailure);
            try {
                lifecycle.awaitShutdown();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return combine(failure, ex);
            } catch (Throwable ex) {
                failure = combine(failure, ex);
            }
            if (server != null) {
                try { server.awaitHandlers(); }
                catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    failure = combine(failure, ex);
                } catch (Throwable ex) {
                    failure = combine(failure, ex);
                }
            }
            return failure;
        }
    }

    private static Throwable combine(Throwable primary, Throwable other) {
        if (primary == null) return other;
        if (other != null && other != primary) primary.addSuppressed(other);
        return primary;
    }

    private static void raise(Throwable failure) throws Exception {
        if (failure instanceof Error) throw (Error) failure;
        if (failure != null) throw (Exception) failure;
    }
}
