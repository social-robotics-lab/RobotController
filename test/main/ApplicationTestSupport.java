package main;

import action.ActionDefinition;
import action.ActionEngine;
import action.ChannelCatalog;
import action.ChannelCatalog.RobotType;
import action.ChannelId;
import action.ScheduledStep;
import action.TrackDefinition;
import action.VstoneActionLifecycle;
import action.VstoneLifecycleTestFixture;
import action.VstoneLifecycleTestFixture.Gate;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import utils.StreamingAudioTestFixture;

final class ApplicationTestSupport {
    static final int TIMEOUT = 8000;
    static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    interface Test { void run() throws Exception; }

    static final class Checks {
        private int groups;
        private int count;

        void group(String name, Test test) throws Exception {
            test.run();
            groups++;
            System.out.println("PASS: " + name);
        }

        void eq(Object expected, Object actual) {
            count++;
            if (!Objects.equals(expected, actual)) {
                throw new AssertionError("Expected " + expected + ", got " + actual);
            }
        }

        void yes(boolean value) { eq(true, value); }

        void done(String name) {
            System.out.println("ALL " + name + " PASSED (" + groups + " groups, " + count + " checks)");
        }
    }

    static class Listener extends ServerSocket {
        final CountDownLatch bound = new CountDownLatch(1);
        final AtomicInteger closeCalls = new AtomicInteger();

        Listener() throws IOException { }

        @Override public void bind(SocketAddress address) throws IOException {
            super.bind(address);
            bound.countDown();
        }

        @Override public void close() throws IOException {
            closeCalls.incrementAndGet();
            super.close();
        }

        Client connect() throws Exception {
            await(bound);
            return new Client(getLocalPort());
        }
    }

    static final class Client implements AutoCloseable {
        final Socket socket;
        final DataInputStream input;
        final DataOutputStream output;

        Client(int port) throws IOException {
            socket = new Socket(LOOPBACK, port);
            socket.setSoTimeout(TIMEOUT);
            input = new DataInputStream(socket.getInputStream());
            output = new DataOutputStream(socket.getOutputStream());
        }

        void frame(String text) throws IOException { frame(text.getBytes()); }
        void frame(byte[] value) throws IOException {
            output.writeInt(value.length);
            output.write(value);
            output.flush();
        }
        byte[] response() throws IOException {
            int size = input.readInt();
            if (size < 0 || size > 4096) throw new AssertionError("Unexpected response size " + size);
            byte[] value = new byte[size];
            input.readFully(value);
            return value;
        }
        void eof(Checks checks) throws IOException { checks.eq(-1, input.read()); }

        @Override public void close() throws IOException { socket.close(); }
    }

    static final class FakeWav implements TCPServer.Wav {
        final AtomicInteger stops = new AtomicInteger();
        final LinkedBlockingQueue<byte[]> plays = new LinkedBlockingQueue<>();
        volatile Gate inPlay;
        volatile IOException failure;

        @Override public void play(byte[] bytes) throws IOException {
            plays.add(Arrays.copyOf(bytes, bytes.length));
            Gate gate = inPlay;
            if (gate != null) {
                try { gate.block(); }
                catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IOException(ex);
                }
            }
            if (failure != null) throw failure;
        }
        @Override public void stop() { stops.incrementAndGet(); }

        byte[] played() throws InterruptedException {
            byte[] result = plays.poll(TIMEOUT, TimeUnit.MILLISECONDS);
            if (result == null) throw new AssertionError("Missing WAV call");
            return result;
        }
    }

    static final class Lifecycle implements ApplicationRuntime.Lifecycle {
        final VstoneActionLifecycle actual;
        final ActionEngine engine;
        final CountDownLatch engineClosed = new CountDownLatch(1);
        final CountDownLatch awaitEntered = new CountDownLatch(1);
        final CountDownLatch awaitFinished = new CountDownLatch(1);
        final AtomicInteger closes = new AtomicInteger();
        Runnable beforeClose = () -> { };

        Lifecycle(VstoneActionLifecycle actual) {
            this.actual = actual;
            engine = actual.engine();
        }

        @Override public ActionEngine engine() { return engine; }
        @Override public void close() {
            closes.incrementAndGet();
            beforeClose.run();
            actual.close();
            engineClosed.countDown();
        }
        @Override public void awaitShutdown() throws Exception {
            awaitEntered.countDown();
            actual.awaitShutdown();
            awaitFinished.countDown();
        }
    }

    static final class Run {
        final ApplicationRuntime runtime;
        final Thread thread;
        final CountDownLatch returned = new CountDownLatch(1);
        volatile Throwable failure;
        volatile boolean interrupted;

        Run(ApplicationRuntime runtime) {
            this.runtime = runtime;
            thread = new Thread(() -> {
                try { runtime.run(); }
                catch (Throwable ex) { failure = ex; }
                finally {
                    interrupted = Thread.currentThread().isInterrupted();
                    returned.countDown();
                }
            }, "fake-application-owner");
            thread.setDaemon(true);
            thread.start();
        }

        void joined() throws Exception {
            await(returned);
            thread.join(TIMEOUT);
            if (thread.isAlive()) throw new AssertionError("App owner still running");
        }

        void succeeded() throws Exception {
            joined();
            runtime.awaitStopped();
            if (failure != null) throw new AssertionError(failure);
        }
    }

    static final class Fixture implements AutoCloseable {
        final VstoneLifecycleTestFixture device;
        final FakeWav wav = new FakeWav();
        final StreamingAudioTestFixture audio = new StreamingAudioTestFixture(8, 20, 5000);
        final Listener listener;
        final ApplicationRuntime runtime;
        final Run run;
        volatile TCPServer server;
        volatile Lifecycle lifecycle;

        Fixture(RobotType type) throws Exception {
            device = new VstoneLifecycleTestFixture(type);
            listener = new Listener();
            runtime = new ApplicationRuntime(type, 0, ignored -> {
                lifecycle = new Lifecycle(device.start());
                return lifecycle;
            }, (port, engine, catalog) -> {
                server = tcp(port, engine, catalog, () -> listener, wav, audio);
                return server;
            });
            run = new Run(runtime);
            await(listener.bound);
        }

        ActionEngine engine() { return lifecycle.engine; }

        @Override public void close() {
            runtime.requestStop();
            try { run.succeeded(); }
            catch (Exception ex) { throw new AssertionError("Unexpected runtime exit", ex); }
        }
    }

    static TCPServer tcp(int port, ActionEngine engine, ChannelCatalog catalog, TCPServer.ListenerFactory listener,
            FakeWav wav, StreamingAudioTestFixture audio) {
        return new TCPServer(new InetSocketAddress(LOOPBACK, port), listener, engine, catalog, wav, audio.player());
    }

    static final class Diagnostics extends Handler implements AutoCloseable {
        final Logger logger = Logger.getLogger(TCPServer.class.getName());
        final LinkedBlockingQueue<Throwable> failures = new LinkedBlockingQueue<>();
        final Level previous = logger.getLevel();
        final boolean parents = logger.getUseParentHandlers();
        volatile boolean throwFromHandler;

        Diagnostics() {
            logger.setUseParentHandlers(false);
            logger.addHandler(this);
            logger.setLevel(Level.WARNING);
        }
        @Override public void publish(LogRecord record) {
            if (record.getThrown() != null) failures.add(record.getThrown());
            if (throwFromHandler) throw new IllegalStateException("Injected log Handler error");
        }
        @Override public void flush() { }
        @Override public void close() {
            logger.removeHandler(this);
            logger.setLevel(previous);
            logger.setUseParentHandlers(parents);
        }

        Throwable next() throws InterruptedException {
            Throwable failure = failures.poll(TIMEOUT, TimeUnit.MILLISECONDS);
            if (failure == null) throw new AssertionError("Expected TCP diagnostic");
            return failure;
        }
    }

    static void await(CountDownLatch latch) throws InterruptedException {
        if (!latch.await(TIMEOUT, TimeUnit.MILLISECONDS)) throw new AssertionError("Latch timed out");
    }

    static ActionDefinition scheduled(ChannelId id, int count, long offset, int duration) {
        List<ScheduledStep> steps = new ArrayList<>();
        for (int i = 0; i < count; i++) steps.add(new ScheduledStep(offset + (long) i * duration, duration, (short) 10));
        TrackDefinition track = new TrackDefinition(id, steps, offset + (long) count * duration);
        return new ActionDefinition(Collections.singletonList(track));
    }
}
