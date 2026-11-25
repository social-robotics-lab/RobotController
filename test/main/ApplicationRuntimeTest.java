package main;

import action.ActionDefinition;
import action.ActionEngine;
import action.ChannelCatalog.RobotType;
import action.ChannelId;
import action.ChannelId.Kind;
import action.VstoneLifecycleTestFixture;
import action.VstoneLifecycleTestFixture.Gate;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketAddress;
import java.util.Arrays;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;
import utils.StreamingAudioTestFixture;
import static action.VstoneLifecycleTestFixture.get;
import static action.VstoneLifecycleTestFixture.settle;
import static main.ApplicationTestSupport.*;

public final class ApplicationRuntimeTest {
    private static final Checks CHECK = new Checks();
    private static final RobotType TYPE = RobotType.DOG;
    private static final ChannelId SERVO = new ChannelId(Kind.SERVO, 1);

    public static void main(String[] args) throws Exception {
        Logger.getLogger(TCPServer.class.getName()).setLevel(Level.OFF);
        Logger.getLogger(ActionEngine.class.getName()).setLevel(Level.OFF);
        CHECK.group("configuration and initialization-before-bind, then explicit repeatable stop",
            ApplicationRuntimeTest::initializeThenBind);
        CHECK.group("initialization failure and partial startup Lock release failure retain causes",
            ApplicationRuntimeTest::initializationFailures);
        CHECK.group("stop while starting or binding prevents acceptance", ApplicationRuntimeTest::stopDuringStartup);
        CHECK.group("bind and unexpected accept failures close lifecycle; cleanup failure is suppressed",
            ApplicationRuntimeTest::listenerFailures);
        CHECK.group("late accept cannot start a handler after stop", ApplicationRuntimeTest::lateAccept);
        CHECK.group("tracked partial sockets close, socket close failure is retained, remaining sockets close",
            ApplicationRuntimeTest::trackedSockets);
        CHECK.group("transport cutoff closes sockets before Engine and never enqueues after stop",
            ApplicationRuntimeTest::transportCutoff);
        CHECK.group("pending TCP Future releases before Backend return; Lock release happens once and afterwards",
            ApplicationRuntimeTest::pendingFutureAndLocks);
        CHECK.group("interrupted waiter/owner never force Lock release or publish success", ApplicationRuntimeTest::interruption);
        CHECK.group("failed Engine termination retains Lock ownership and durable failure",
            ApplicationRuntimeTest::terminationFailure);
        CHECK.group("handler and logger exceptions cannot leak sockets or stop the listener", ApplicationRuntimeTest::handlerFailure);
        CHECK.group("WAV permission cutoff, permitted work joined and no implicit stop", ApplicationRuntimeTest::wavStop);
        CHECK.group("audio listener dispatch, socket-driven cleanup and START cutoff", ApplicationRuntimeTest::audioStop);
        CHECK.done("APPLICATION RUNTIME TESTS");
    }

    private static ApplicationRuntime runtime(VstoneLifecycleTestFixture device, Listener listener,
            AtomicReference<Lifecycle> ready) {
        return runtime(() -> {
            Lifecycle lifecycle = new Lifecycle(device.start());
            ready.set(lifecycle);
            return lifecycle;
        }, listener, new FakeWav(), new StreamingAudioTestFixture(8, 20, 5000), new AtomicInteger());
    }

    private interface Start { Lifecycle start() throws Exception; }

    private static ApplicationRuntime runtime(Start starter, Listener listener, FakeWav wav,
            StreamingAudioTestFixture audio, AtomicInteger transports) {
        return new ApplicationRuntime(TYPE, 0, type -> {
            if (type != TYPE) throw new AssertionError("Wrong injected model: " + type);
            return starter.start();
        }, (port, engine, catalog) -> {
            transports.incrementAndGet();
            return tcp(port, engine, catalog, () -> listener, wav, audio);
        });
    }

    private static void sameFailure(Run run, Throwable expected) throws Exception {
        run.joined();
        CHECK.yes(run.failure == expected);
        try {
            run.runtime.awaitStopped();
            throw new AssertionError("Expected failed shutdown");
        } catch (Exception ex) { CHECK.yes(ex == expected); }
    }

    private static void allKeys(VstoneLifecycleTestFixture device) {
        CHECK.eq(device.catalog.getChannelCount(), device.unlocks().size());
        CHECK.eq(device.catalog.getChannelCount(), new HashSet<>(device.unlocks()).size());
    }

    private static void initializeThenBind() throws Exception {
        for (String[] row : new String[][] {{"Sota", "SOTA"}, {"CommU", "COMMU"}, {"Dog", "DOG"}}) {
            CHECK.eq(RobotType.valueOf(row[1]), ApplicationRuntime.robotType(row[0]));
        }
        for (String name : new String[] {"sota", "unknown", null}) {
            try { ApplicationRuntime.robotType(name); throw new AssertionError("Accepted " + name); }
            catch (IllegalArgumentException ex) { CHECK.yes(ex.getMessage().contains("ROBOT_TYPE")); }
        }
        VstoneLifecycleTestFixture device = new VstoneLifecycleTestFixture(TYPE);
        Gate init = new Gate();
        device.beforeReady = init;
        Listener listener = new Listener();
        AtomicReference<Lifecycle> ready = new AtomicReference<>();
        ApplicationRuntime runtime = runtime(device, listener, ready);
        Run run = new Run(runtime);
        try {
            init.awaitEntered();
            CHECK.eq(false, listener.isBound());
            CHECK.eq(null, ready.get());
            init.open();
            try (Client client = listener.connect()) {
                client.frame("read_axes");
                CHECK.yes(client.response().length > 0);
                client.eof(CHECK);
            }
            runtime.requestStop();
            run.succeeded();
            runtime.requestStop();
            runtime.awaitStopped();
            CHECK.eq(1, ready.get().closes.get());
            CHECK.eq(1, listener.closeCalls.get());
            CHECK.yes(listener.isClosed());
            allKeys(device);
        } finally { init.open(); runtime.requestStop(); run.joined(); }
    }

    private static void initializationFailures() throws Exception {
        for (boolean afterKeys : new boolean[] {false, true}) {
            VstoneLifecycleTestFixture device = new VstoneLifecycleTestFixture(TYPE);
            IOException primary = new IOException("injected initialization failure");
            IOException unlock = new IOException("injected unlock failure");
            if (afterKeys) {
                device.initialFailure = primary;
                device.unlockFailure = unlock;
            } else device.connectFailure = primary;
            AtomicInteger transports = new AtomicInteger();
            try (Listener listener = new Listener()) {
                ApplicationRuntime runtime = runtime(() -> new Lifecycle(device.start()), listener, new FakeWav(),
                    new StreamingAudioTestFixture(8, 20, 5000), transports);
                Run run = new Run(runtime);
                sameFailure(run, primary);
                runtime.requestStop();
                sameFailure(run, primary);
                CHECK.eq(0, transports.get());
                CHECK.eq(false, listener.isBound());
                CHECK.eq(afterKeys ? 1 : 0, primary.getSuppressed().length);
                if (afterKeys) {
                    allKeys(device);
                    CHECK.yes(primary.getSuppressed()[0].getSuppressed()[0].getCause() == unlock);
                } else CHECK.eq(0, device.unlocks().size());
            }
        }
    }

    private static void stopDuringStartup() throws Exception {
        for (boolean binding : new boolean[] {false, true}) {
            VstoneLifecycleTestFixture device = new VstoneLifecycleTestFixture(TYPE);
            Gate stage = new Gate();
            AtomicInteger accepts = new AtomicInteger();
            Listener listener = new Listener() {
                @Override public void bind(SocketAddress address) throws IOException {
                    if (binding) blockIo(stage);
                    super.bind(address);
                }
                @Override public Socket accept() throws IOException {
                    accepts.incrementAndGet();
                    return super.accept();
                }
            };
            if (!binding) device.beforeReady = stage;
            AtomicReference<Lifecycle> ready = new AtomicReference<>();
            ApplicationRuntime runtime = runtime(device, listener, ready);
            Run run = new Run(runtime);
            try {
                stage.awaitEntered();
                runtime.requestStop();
                runtime.requestStop();
                if (binding) {
                    CHECK.yes(listener.isClosed());
                    await(ready.get().engineClosed);
                } else {
                    CHECK.eq(null, ready.get());
                    CHECK.eq(0, listener.closeCalls.get());
                }
                CHECK.eq(1L, run.returned.getCount());
                stage.open();
                run.succeeded();
                CHECK.eq(false, listener.isBound());
                CHECK.eq(0, accepts.get());
                CHECK.eq(1, ready.get().closes.get());
                allKeys(device);
            } finally {
                stage.open();
                runtime.requestStop();
                run.joined();
                if (!binding) listener.close();
            }
        }
    }

    private static void listenerFailures() throws Exception {
        for (boolean duringBind : new boolean[] {true, false}) {
            VstoneLifecycleTestFixture device = new VstoneLifecycleTestFixture(TYPE);
            IOException primary = new IOException(duringBind ? "injected bind" : "injected accept");
            IOException unlock = new IOException("injected unlock");
            if (duringBind) device.unlockFailure = unlock;
            Listener listener = new Listener() {
                @Override public void bind(SocketAddress address) throws IOException {
                    if (duringBind) throw primary;
                    super.bind(address);
                }
                @Override public Socket accept() throws IOException { throw primary; }
            };
            AtomicReference<Lifecycle> ready = new AtomicReference<>();
            ApplicationRuntime runtime = runtime(device, listener, ready);
            Run run = new Run(runtime);
            sameFailure(run, primary);
            runtime.requestStop();
            sameFailure(run, primary);
            CHECK.yes(listener.isClosed());
            CHECK.eq(1, listener.closeCalls.get());
            CHECK.eq(1, ready.get().closes.get());
            CHECK.yes(ready.get().engine.termination().isDone());
            CHECK.eq(duringBind ? 1 : 0, primary.getSuppressed().length);
            if (duringBind) CHECK.yes(primary.getSuppressed()[0].getSuppressed()[0].getCause() == unlock);
            allKeys(device);
        }
    }

    private static void lateAccept() throws Exception {
        VstoneLifecycleTestFixture device = new VstoneLifecycleTestFixture(TYPE);
        Gate beforeRegistration = new Gate();
        AtomicReference<ObservedSocket> accepted = new AtomicReference<>();
        Listener listener = new Listener() {
            @Override public Socket accept() throws IOException {
                ObservedSocket socket = new ObservedSocket(super.accept());
                accepted.set(socket);
                blockIo(beforeRegistration);
                return socket;
            }
        };
        AtomicReference<Lifecycle> ready = new AtomicReference<>();
        ApplicationRuntime runtime = runtime(device, listener, ready);
        Run run = new Run(runtime);
        try (Client client = listener.connect()) {
            beforeRegistration.awaitEntered();
            runtime.requestStop();
            await(ready.get().engineClosed);
            CHECK.yes(listener.isClosed());
            CHECK.eq(1L, run.returned.getCount());
            CHECK.eq(false, accepted.get().isClosed());
            beforeRegistration.open();
            client.eof(CHECK);
            run.succeeded();
            CHECK.yes(accepted.get().isClosed());
            CHECK.eq(1L, accepted.get().reading.getCount());
            CHECK.eq(0, device.reads.get());
            allKeys(device);
        } finally { beforeRegistration.open(); runtime.requestStop(); run.joined(); }
    }

    private static void trackedSockets() throws Exception {
        VstoneLifecycleTestFixture device = new VstoneLifecycleTestFixture(TYPE);
        IOException socketFailure = new IOException("injected accepted socket close");
        IOException unlockFailure = new IOException("injected later unlock failure");
        device.unlockFailure = unlockFailure;
        ObservingListener listener = new ObservingListener();
        AtomicReference<Lifecycle> ready = new AtomicReference<>();
        ApplicationRuntime runtime = runtime(device, listener, ready);
        Run run = new Run(runtime);
        try (Client first = listener.connect(); Client second = listener.connect()) {
            ObservedSocket a = listener.next();
            ObservedSocket b = listener.next();
            await(a.reading);
            await(b.reading);
            first.output.writeByte(0);
            first.output.flush();
            second.frame("play_pose");
            ready.get().beforeClose = () -> {
                if (!listener.isClosed() || !a.isClosed() || !b.isClosed()) {
                    throw new AssertionError("Engine close preceded socket closure");
                }
            };
            a.closeFailure.set(socketFailure);
            runtime.requestStop();
            sameFailure(run, socketFailure);
            CHECK.yes(a.isClosed());
            CHECK.yes(b.isClosed());
            CHECK.eq(1, socketFailure.getSuppressed().length);
            CHECK.yes(socketFailure.getSuppressed()[0].getSuppressed()[0].getCause() == unlockFailure);
            CHECK.eq(1, ready.get().closes.get());
            CHECK.eq(0, device.sends().size());
            CHECK.eq(0, device.reads.get());
            allKeys(device);
        } finally { runtime.requestStop(); run.joined(); }
    }

    private static void transportCutoff() throws Exception {
        try (Fixture f = new Fixture(TYPE)) {
            ActionDefinition prepared = scheduled(SERVO, 1, 1000, 10);
            AtomicInteger enqueues = new AtomicInteger();
            Future<ActionEngine.Accepted> before = f.server.enqueueMotion(() -> {
                enqueues.incrementAndGet();
                return f.engine().submit(prepared);
            });
            ActionEngine.Accepted accepted = get(before);
            Gate beforeEnqueue = new Gate();
            AtomicReference<Throwable> after = new AtomicReference<>();
            CountDownLatch returned = new CountDownLatch(1);
            Thread parsingHandler = new Thread(() -> {
                try {
                    beforeEnqueue.block();
                    f.server.enqueueMotion(() -> {
                        enqueues.incrementAndGet();
                        return f.engine().submit(prepared);
                    });
                } catch (Throwable ex) { after.set(ex); }
                finally { returned.countDown(); }
            }, "fake-parsed-handler");
            parsingHandler.setDaemon(true);
            parsingHandler.start();
            try {
                beforeEnqueue.awaitEntered();
                f.runtime.requestStop();
                beforeEnqueue.open();
                await(returned);
                CHECK.yes(after.get() instanceof IOException);
                CHECK.yes(after.get().getMessage().contains("admission is closed"));
                CHECK.eq(1, enqueues.get());
                CHECK.eq(accepted.actionId, get(before).actionId);
                CHECK.eq(1, get(f.engine().termination()).actions.size());
                CHECK.eq(ActionEngine.TrackState.CANCELLED,
                    get(f.engine().termination()).actions.get(accepted.actionId).tracks.get(SERVO));
                Socket direct = new Socket() {
                    @Override public InputStream getInputStream() { throw new AssertionError("Late direct handler ran"); }
                };
                f.server.handleConnection(direct);
                CHECK.yes(direct.isClosed());
                f.run.succeeded();
            } finally { beforeEnqueue.open(); }
        }
    }

    private static void pendingFutureAndLocks() throws Exception {
        try (Fixture f = new Fixture(TYPE)) {
            Gate read = new Gate();
            f.device.inRead = read;
            try (Client client = f.listener.connect()) {
                client.frame("read_axes");
                read.awaitEntered();
                Future<?> pending = f.server.enqueueMotion(() -> f.engine().submit(scheduled(SERVO, 1, 100, 10)));
                CountDownLatch go = new CountDownLatch(1), returned = new CountDownLatch(2);
                AtomicReference<Throwable> stopFailure = new AtomicReference<>();
                for (int i = 0; i < 2; i++) {
                    Thread stopper = new Thread(() -> {
                        try { await(go); f.runtime.requestStop(); }
                        catch (Throwable ex) { stopFailure.set(ex); }
                        finally { returned.countDown(); }
                    }, "fake-parallel-stop");
                    stopper.setDaemon(true);
                    stopper.start();
                }
                go.countDown();
                await(returned);
                await(f.lifecycle.engineClosed);
                await(f.lifecycle.awaitEntered);
                client.eof(CHECK);
                CHECK.eq(null, stopFailure.get());
                CHECK.yes(f.listener.isClosed());
                CHECK.eq(1, f.listener.closeCalls.get());
                CHECK.eq(1, f.lifecycle.closes.get());
                CHECK.eq(0, f.device.unlocks().size());
                CHECK.eq(false, f.engine().termination().isDone());
                CHECK.eq(1L, f.run.returned.getCount());
                try {
                    get(pending);
                    throw new AssertionError("Uncommitted Engine request survived close");
                } catch (ExecutionException ex) {
                    CHECK.eq(ActionEngine.Code.ENGINE_UNAVAILABLE, ((ActionEngine.EngineException) ex.getCause()).getCode());
                }
                read.open();
                f.run.succeeded();
                allKeys(f.device);
                CHECK.eq(0, get(f.engine().termination()).actions.size());
                CHECK.eq(1, f.device.reads.get());
                f.runtime.requestStop();
                f.runtime.awaitStopped();
                allKeys(f.device);
            } finally { read.open(); }
        }
    }

    private static void interruption() throws Exception {
        VstoneLifecycleTestFixture device = new VstoneLifecycleTestFixture(TYPE);
        Listener listener = new Listener();
        AtomicReference<Lifecycle> ready = new AtomicReference<>();
        ApplicationRuntime runtime = runtime(device, listener, ready);
        Run run = new Run(runtime);
        Gate read = new Gate();
        device.inRead = read;
        try (Client client = listener.connect()) {
            CountDownLatch waiting = new CountDownLatch(1), waiterDone = new CountDownLatch(1);
            AtomicReference<Throwable> waiterFailure = new AtomicReference<>();
            AtomicReference<Boolean> waiterInterrupted = new AtomicReference<>();
            Thread waiter = new Thread(() -> {
                waiting.countDown();
                try { runtime.awaitStopped(); }
                catch (Throwable ex) { waiterFailure.set(ex); }
                finally {
                    waiterInterrupted.set(Thread.currentThread().isInterrupted());
                    waiterDone.countDown();
                }
            }, "fake-shutdown-waiter");
            waiter.setDaemon(true);
            waiter.start();
            await(waiting);
            waiter.interrupt();
            await(waiterDone);
            CHECK.yes(waiterFailure.get() instanceof InterruptedException);
            CHECK.eq(true, waiterInterrupted.get());
            CHECK.eq(false, listener.isClosed());

            client.frame("read_axes");
            read.awaitEntered();
            runtime.requestStop();
            await(ready.get().awaitEntered);
            run.thread.interrupt();
            run.joined();
            CHECK.yes(run.failure instanceof InterruptedException);
            CHECK.yes(run.interrupted);
            sameFailure(run, run.failure);
            CHECK.eq(0, device.unlocks().size());
            CHECK.eq(false, ready.get().engine.termination().isDone());
            client.eof(CHECK);
            read.open();
            get(ready.get().engine.termination());
            CHECK.eq(0, device.unlocks().size());
            // Retry the existing lifecycle from the test owner only, after return.
            ready.get().actual.awaitShutdown();
            allKeys(device);
            sameFailure(run, run.failure);
        } finally { read.open(); runtime.requestStop(); run.joined(); }
    }

    private static void terminationFailure() throws Exception {
        VstoneLifecycleTestFixture device = new VstoneLifecycleTestFixture(TYPE);
        IOException engineFailure = new IOException("injected clock teardown failure");
        device.terminationFailure = engineFailure;
        Listener listener = new Listener();
        AtomicReference<Lifecycle> ready = new AtomicReference<>();
        ApplicationRuntime runtime = runtime(device, listener, ready);
        Run run = new Run(runtime);
        await(listener.bound);
        runtime.requestStop();
        run.joined();
        CHECK.yes(run.failure instanceof ExecutionException);
        CHECK.yes(run.failure.getCause() == engineFailure);
        sameFailure(run, run.failure);
        CHECK.eq(1, ready.get().closes.get());
        CHECK.eq(0, device.unlocks().size());
        CHECK.yes(listener.isClosed());
        runtime.requestStop();
        sameFailure(run, run.failure);
        CHECK.eq(0, device.unlocks().size());
    }

    private static void handlerFailure() throws Exception {
        VstoneLifecycleTestFixture device = new VstoneLifecycleTestFixture(TYPE);
        IOException failure = new IOException("injected stream construction error");
        ObservingListener listener = new ObservingListener() {
            @Override ObservedSocket observe(Socket socket) {
                return new ObservedSocket(socket) {
                    @Override public InputStream getInputStream() throws IOException { throw failure; }
                };
            }
        };
        AtomicReference<Lifecycle> ready = new AtomicReference<>();
        ApplicationRuntime runtime = runtime(device, listener, ready);
        Run run = new Run(runtime);
        try (Diagnostics log = new Diagnostics()) {
            log.throwFromHandler = true;
            for (int i = 0; i < 2; i++) {
                try (Client client = listener.connect()) {
                    ObservedSocket socket = listener.next();
                    client.eof(CHECK);
                    CHECK.yes(socket.isClosed());
                    CHECK.yes(log.next() == failure);
                }
            }
            runtime.requestStop();
            run.succeeded();
            CHECK.eq(1, ready.get().closes.get());
            allKeys(device);
        } finally { runtime.requestStop(); run.joined(); }
    }

    private static void wavStop() throws Exception {
        try (Fixture f = new Fixture(TYPE)) {
            Gate wavCall = new Gate();
            f.wav.inPlay = wavCall;
            try (Client client = f.listener.connect()) {
                client.frame("play_wav");
                client.frame(new byte[] {1, 2, 3});
                wavCall.awaitEntered();
                f.runtime.requestStop();
                await(f.lifecycle.awaitFinished);
                CHECK.eq(1L, f.run.returned.getCount());
                CHECK.yes(f.listener.isClosed());
                client.eof(CHECK);
                CHECK.yes(Arrays.equals(new byte[] {1, 2, 3}, f.wav.played()));
                CHECK.eq(0, f.wav.stops.get());
                f.server.handleConnection(memorySocket("stop_wav"));
                CHECK.eq(0, f.wav.stops.get());
                CHECK.eq(0, f.wav.plays.size());
                wavCall.open();
                f.run.succeeded();
                allKeys(f.device);
                CHECK.eq(0, f.wav.stops.get());
            } finally { wavCall.open(); }
        }
        Gate beforePlay = new Gate();
        FakeWav wav = new FakeWav();
        VstoneLifecycleTestFixture device = new VstoneLifecycleTestFixture(TYPE);
        ObservingListener listener = pauseInput(beforePlay, "play_wav".length() + 4 + 4 + 1);
        ApplicationRuntime runtime = runtime(() -> new Lifecycle(device.start()), listener, wav,
            new StreamingAudioTestFixture(8, 20, 5000), new AtomicInteger());
        Run run = new Run(runtime);
        try (Client client = listener.connect()) {
            client.frame("play_wav");
            client.frame(new byte[] {42});
            beforePlay.awaitEntered();
            runtime.requestStop();
            CHECK.eq(1L, run.returned.getCount());
            beforePlay.open();
            client.eof(CHECK);
            run.succeeded();
            CHECK.eq(0, wav.plays.size());
            CHECK.eq(0, wav.stops.get());
            allKeys(device);
        } finally { beforePlay.open(); runtime.requestStop(); run.joined(); }
    }

    private static void audioStop() throws Exception {
        try (Fixture f = new Fixture(TYPE)) {
            StreamingAudioTestFixture.FakeDevice pcm = f.audio.addDevice("live-on-stop");
            try (Client client = f.listener.connect()) {
                client.frame("audio_stream_v1");
                CHECK.yes(Arrays.equals(new byte[] {(byte) 0x80, 1}, client.response()));
                client.frame(new byte[] {1});
                CHECK.yes(Arrays.equals(new byte[] {(byte) 0x80, 2}, client.response()));
                client.frame(new byte[] {2, 42, 0});
                pcm.awaitWriteEntered();
                f.runtime.requestStop();
                client.eof(CHECK);
                f.run.succeeded();
                pcm.awaitClosed();
                f.audio.awaitWritersTerminated();
                CHECK.eq(Arrays.asList("write:42", "drop", "close"), pcm.operations());
                CHECK.eq(0, f.wav.stops.get());
                allKeys(f.device);
            }
        }

        VstoneLifecycleTestFixture device = new VstoneLifecycleTestFixture(TYPE);
        StreamingAudioTestFixture audio = new StreamingAudioTestFixture(8, 20, 5000);
        Gate beforeStart = new Gate();
        ObservingListener listener = pauseInput(beforeStart, "audio_stream_v1".length() + 4 + 4 + 1);
        ApplicationRuntime runtime = runtime(() -> new Lifecycle(device.start()), listener, new FakeWav(), audio,
            new AtomicInteger());
        Run run = new Run(runtime);
        try (Client client = listener.connect()) {
            client.frame("audio_stream_v1");
            CHECK.yes(Arrays.equals(new byte[] {(byte) 0x80, 1}, client.response()));
            client.frame(new byte[] {1});
            beforeStart.awaitEntered();
            runtime.requestStop();
            CHECK.eq(1L, run.returned.getCount());
            beforeStart.open();
            client.eof(CHECK);
            run.succeeded();
            audio.awaitWritersTerminated();
            CHECK.eq(0, audio.events().size());
            allKeys(device);
        } finally { beforeStart.open(); runtime.requestStop(); run.joined(); }
    }

    private static ObservingListener pauseInput(Gate gate, int size) throws IOException {
        return new ObservingListener() {
            @Override ObservedSocket observe(Socket socket) {
                return new ObservedSocket(socket) {
                    @Override public InputStream getInputStream() throws IOException {
                        return new FilterInputStream(super.getInputStream()) {
                            private int remaining = size;

                            @Override public int read() throws IOException {
                                int result = super.read();
                                if (result >= 0) account(1);
                                return result;
                            }
                            @Override public int read(byte[] bytes, int offset, int len) throws IOException {
                                int count = super.read(bytes, offset, len);
                                if (count > 0) account(count);
                                return count;
                            }
                            private void account(int count) throws IOException {
                                remaining -= count;
                                if (remaining == 0) blockIo(gate);
                            }
                        };
                    }
                };
            }
        };
    }

    private static void blockIo(Gate gate) throws IOException {
        try { gate.block(); }
        catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException(ex);
        }
    }

    private static Socket memorySocket(String command) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream frame = new DataOutputStream(bytes);
        frame.writeInt(command.length());
        frame.writeBytes(command);
        return new Socket() {
            @Override public InputStream getInputStream() { return new ByteArrayInputStream(bytes.toByteArray()); }
            @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
        };
    }

    private static class ObservingListener extends Listener {
        private final LinkedBlockingQueue<ObservedSocket> sockets = new LinkedBlockingQueue<>();

        ObservingListener() throws IOException { }

        ObservedSocket observe(Socket socket) { return new ObservedSocket(socket); }

        @Override public Socket accept() throws IOException {
            ObservedSocket socket = observe(super.accept());
            sockets.add(socket);
            return socket;
        }

        ObservedSocket next() throws InterruptedException {
            ObservedSocket socket = sockets.poll(TIMEOUT, TimeUnit.MILLISECONDS);
            if (socket == null) throw new AssertionError("No accepted Fake socket");
            return socket;
        }
    }

    private static class ObservedSocket extends Socket {
        final Socket actual;
        final CountDownLatch reading = new CountDownLatch(1);
        final AtomicReference<IOException> closeFailure = new AtomicReference<>();

        ObservedSocket(Socket actual) { this.actual = actual; }

        @Override public InputStream getInputStream() throws IOException {
            reading.countDown();
            return actual.getInputStream();
        }
        @Override public OutputStream getOutputStream() throws IOException { return actual.getOutputStream(); }
        @Override public boolean isClosed() { return actual.isClosed(); }
        @Override public void close() throws IOException {
            IOException failure = closeFailure.getAndSet(null);
            actual.close();
            if (failure != null) throw failure;
        }
    }
}
