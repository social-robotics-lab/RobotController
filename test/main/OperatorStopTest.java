package main;

import static main.ApplicationTestSupport.await;

import action.ChannelCatalog.RobotType;
import action.VstoneLifecycleTestFixture;
import action.VstoneLifecycleTestFixture.Gate;
import java.io.IOException;
import java.io.PipedReader;
import java.io.PipedWriter;
import java.io.Reader;
import java.io.StringReader;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import utils.StreamingAudioTestFixture;

public final class OperatorStopTest {
    private static final ApplicationTestSupport.Checks CHECK = new ApplicationTestSupport.Checks();

    public static void main(String[] args) throws Exception {
        CHECK.group("arguments and settings", OperatorStopTest::preflight);
        CHECK.group("bounded commands after readiness", OperatorStopTest::commands);
        CHECK.group("pending stop before initialization", OperatorStopTest::beforeStartup);
        CHECK.group("stop during initialization", OperatorStopTest::duringStartup);
        CHECK.group("stop during bind", OperatorStopTest::duringBind);
        CHECK.group("bind failure and blocked input", OperatorStopTest::bindFailure);
        CHECK.group("lost terminal and suppressed cleanup failure", OperatorStopTest::eof);
        CHECK.group("terminal I/O failure", OperatorStopTest::ioFailure);
        CHECK.group("stop preserves locks during backend work", OperatorStopTest::blockedBackend);
        CHECK.group("output failure cannot prevent cleanup", OperatorStopTest::outputFailure);
        CHECK.group("stop racing with accept rejects a late socket", OperatorStopTest::lateAccept);
        CHECK.group("stop joins Fake PCM and WAV handlers", OperatorStopTest::audioAndWav);
        CHECK.group("interruption status is preserved", OperatorStopTest::interrupt);
        CHECK.done("OPERATOR CONSOLE TESTS");
    }

    private static void preflight() throws Exception {
        StringReader terminal = new StringReader("");
        CHECK.eq(null, OperatorStop.terminal(new String[0], () -> { throw new AssertionError(); }));
        CHECK.eq(terminal, OperatorStop.terminal(new String[]{"--operator-console"}, () -> terminal));
        fails(IllegalArgumentException.class, () -> OperatorStop.terminal(new String[]{"--operator-console"}, () -> null));
        fails(IllegalArgumentException.class, () -> OperatorStop.terminal(new String[]{"--operator-console", "x"}, () -> terminal));
        fails(IllegalArgumentException.class, () -> OperatorStop.terminal(new String[]{"x"}, () -> terminal));
        Path dir = Files.createTempDirectory("operator-settings-test");
        Path settings = dir.resolve("System.properties");
        try {
            fails(IllegalArgumentException.class, () -> Params.Settings.load(settings));
            Files.write(settings, "ROBOT_TYPE=Sota\nPORT=0\n".getBytes(StandardCharsets.US_ASCII));
            CHECK.eq(0, Params.Settings.load(settings).port);
            Files.write(settings, "ROBOT_TYPE=Bad\nPORT=0\n".getBytes(StandardCharsets.US_ASCII));
            fails(IllegalArgumentException.class, () -> Params.Settings.load(settings));
            Files.write(settings, "ROBOT_TYPE=Sota\nPORT=65536\n".getBytes(StandardCharsets.US_ASCII));
            fails(IllegalArgumentException.class, () -> Params.Settings.load(settings));
        } finally {
            Files.deleteIfExists(settings);
            Files.delete(dir);
        }
    }

    private static void commands() throws Exception {
        try (Harness h = new Harness(new ApplicationTestSupport.Listener())) {
            h.start();
            await(h.ready);
            try (ApplicationTestSupport.Client client = h.listener.connect()) {
                h.write(" stop\nSTOP \n");
                for (int i = 0; i < 100; i++) h.write("x");
                h.write("STOP\nSTOP\r\nSTOP\n");
                h.join();
                client.eof(CHECK);
                CHECK.eq(Arrays.asList("READY", "STOP_REQUESTED", "APP_STOPPED"), h.lines);
                CHECK.eq(18, h.device.unlocks().size());
                CHECK.eq(0, h.wav.stops.get());
            }
        }
    }

    private static void beforeStartup() throws Exception {
        try (Harness h = new Harness(new ApplicationTestSupport.Listener())) {
            h.runtime.requestStop();
            h.start();
            h.join();
            CHECK.eq(null, h.lifecycle);
            CHECK.eq(Arrays.asList("APP_STOPPED"), h.lines);
        }
    }

    private static void duringStartup() throws Exception {
        try (Harness h = new Harness(new ApplicationTestSupport.Listener())) {
            Gate gate = new Gate();
            h.device.beforeReady = gate;
            h.start();
            gate.awaitEntered();
            h.write("STOP\n");
            await(h.stopped);
            CHECK.eq(0, h.device.unlocks().size());
            gate.open();
            h.join();
            CHECK.eq(Arrays.asList("STOP_REQUESTED", "APP_STOPPED"), h.lines);
            CHECK.eq(18, h.device.unlocks().size());
        }
    }

    private static void duringBind() throws Exception {
        Gate gate = new Gate();
        try (Harness h = new Harness(new ApplicationTestSupport.Listener() {
            @Override public void bind(SocketAddress address) throws IOException {
                try { gate.block(); }
                catch (InterruptedException ex) { throw new IOException(ex); }
                super.bind(address);
            }
        })) {
            h.start();
            gate.awaitEntered();
            h.write("STOP\n");
            await(h.stopped);
            gate.open();
            h.join();
            CHECK.eq(Arrays.asList("STOP_REQUESTED", "APP_STOPPED"), h.lines);
            CHECK.eq(18, h.device.unlocks().size());
        }
    }

    private static void bindFailure() throws Exception {
        IOException bind = new IOException("bind failed");
        try (Harness h = new Harness(new ApplicationTestSupport.Listener() {
            @Override public void bind(SocketAddress address) throws IOException { throw bind; }
        })) {
            h.start();
            CHECK.eq(bind, h.result());
            CHECK.eq(Arrays.asList("STOP_FAILED"), h.lines);
            CHECK.eq(18, h.device.unlocks().size());
        }
    }

    private static void eof() throws Exception {
        try (Harness h = new Harness(new ApplicationTestSupport.Listener())) {
            h.device.unlockFailure = new IOException("unlock failed");
            h.start();
            await(h.ready);
            h.writer.close();
            Throwable failure = h.result();
            CHECK.yes(failure.getMessage().contains("EOF"));
            CHECK.eq(1, failure.getSuppressed().length);
            CHECK.yes(failure.getSuppressed()[0].getMessage().contains("release"));
            CHECK.eq(Arrays.asList("READY", "STOP_REQUESTED", "STOP_FAILED"), h.lines);
            CHECK.eq(18, h.device.unlocks().size());
        }
    }

    private static void ioFailure() throws Exception {
        IOException failure = new IOException("broken terminal");
        try (Harness h = new Harness(new ApplicationTestSupport.Listener())) {
            h.start(new Reader() {
                @Override public int read(char[] chars, int offset, int length) throws IOException {
                    try { await(h.ready); }
                    catch (InterruptedException ex) { throw new IOException(ex); }
                    throw failure;
                }
                @Override public void close() { throw new AssertionError(); }
            });
            CHECK.eq(failure, h.result());
            CHECK.eq(Arrays.asList("READY", "STOP_REQUESTED", "STOP_FAILED"), h.lines);
        }
    }

    private static void blockedBackend() throws Exception {
        try (Harness h = new Harness(new ApplicationTestSupport.Listener())) {
            Gate gate = new Gate();
            h.device.inRead = gate;
            h.start();
            await(h.ready);
            try (ApplicationTestSupport.Client client = h.listener.connect()) {
                client.frame("read_axes");
                gate.awaitEntered();
                h.write("STOP\n");
                await(h.stopped);
                CHECK.eq(0, h.device.unlocks().size());
                CHECK.eq(1L, h.returned.getCount());
                gate.open();
                h.join();
                CHECK.eq(18, h.device.unlocks().size());
                client.eof(CHECK);
            }
        }
    }

    private static void lateAccept() throws Exception {
        Gate gate = new Gate();
        try (Harness h = new Harness(new ApplicationTestSupport.Listener() {
            @Override public Socket accept() throws IOException {
                Socket socket = super.accept();
                try { gate.block(); }
                catch (InterruptedException ex) { throw new IOException(ex); }
                return socket;
            }
        })) {
            h.start();
            await(h.ready);
            try (ApplicationTestSupport.Client late = h.listener.connect()) {
                gate.awaitEntered();
                h.write("STOP\n");
                await(h.stopped);
                gate.open();
                late.eof(CHECK);
                h.join();
                CHECK.eq(0, h.device.reads.get());
            } finally { gate.open(); }
        }
    }

    private static void audioAndWav() throws Exception {
        try (Harness h = new Harness(new ApplicationTestSupport.Listener())) {
            StreamingAudioTestFixture.FakeDevice device = h.audio.addDevice("console-stop");
            Gate wavCall = new Gate();
            h.wav.inPlay = wavCall;
            h.start();
            await(h.ready);
            try (ApplicationTestSupport.Client pcm = h.listener.connect();
                    ApplicationTestSupport.Client wav = h.listener.connect()) {
                pcm.frame("audio_stream_v1");
                CHECK.eq(2, pcm.response().length);
                pcm.frame(new byte[]{1});
                CHECK.eq(2, pcm.response().length);
                pcm.frame(new byte[]{2, 42, 0});
                device.awaitWriteEntered();
                wav.frame("play_wav");
                wav.frame(new byte[]{1, 2, 3});
                wavCall.awaitEntered();
                h.write("STOP\n");
                await(h.stopped);
                CHECK.eq(1L, h.returned.getCount());
                CHECK.eq(0, h.wav.stops.get());
                wavCall.open();
                h.join();
                pcm.eof(CHECK);
                device.awaitClosed();
                h.audio.awaitWritersTerminated();
                CHECK.eq(Arrays.asList("write:42", "drop", "close"), device.operations());
                CHECK.eq(18, h.device.unlocks().size());
                CHECK.eq("APP_STOPPED", h.lines.get(h.lines.size() - 1));
            } finally { wavCall.open(); }
        }
    }

    private static void outputFailure() throws Exception {
        try (Harness h = new Harness(new ApplicationTestSupport.Listener())) {
            RuntimeException failure = new IllegalStateException("broken observer");
            h.outputFailure = failure;
            h.start();
            CHECK.eq(failure, h.result());
            CHECK.eq(Arrays.asList("STOP_FAILED"), h.lines);
            CHECK.eq(18, h.device.unlocks().size());
        }
    }

    private static void interrupt() throws Exception {
        try (Harness h = new Harness(new ApplicationTestSupport.Listener())) {
            Gate gate = new Gate();
            h.device.beforeReady = gate;
            h.start();
            gate.awaitEntered();
            h.owner.interrupt();
            CHECK.yes(h.result() instanceof InterruptedException);
            CHECK.yes(h.interrupted);
            CHECK.eq(Arrays.asList("STOP_FAILED"), h.lines);
            CHECK.eq(18, h.device.unlocks().size());
        }
    }

    private static void fails(Class<? extends Throwable> type, ApplicationTestSupport.Test test) throws Exception {
        try { test.run(); }
        catch (Exception ex) { CHECK.yes(type.isInstance(ex)); return; }
        throw new AssertionError("Expected " + type);
    }

    private static final class Harness implements AutoCloseable {
        final VstoneLifecycleTestFixture device = new VstoneLifecycleTestFixture(RobotType.SOTA);
        final ApplicationTestSupport.Listener listener;
        final ApplicationTestSupport.FakeWav wav = new ApplicationTestSupport.FakeWav();
        final StreamingAudioTestFixture audio = new StreamingAudioTestFixture(8, 20, 5000);
        final PipedReader reader = new PipedReader();
        final PipedWriter writer = new PipedWriter(reader);
        final CountDownLatch ready = new CountDownLatch(1);
        final CountDownLatch stopped = new CountDownLatch(1);
        final CountDownLatch returned = new CountDownLatch(1);
        final List<String> lines = Collections.synchronizedList(new ArrayList<>());
        final ApplicationRuntime runtime;
        volatile ApplicationTestSupport.Lifecycle lifecycle;
        volatile boolean interrupted;
        volatile Throwable failure;
        volatile RuntimeException outputFailure;
        Thread owner;

        Harness(ApplicationTestSupport.Listener listener) throws Exception {
            this.listener = listener;
            runtime = new ApplicationRuntime(RobotType.SOTA, 0, robot -> {
                lifecycle = new ApplicationTestSupport.Lifecycle(device.start());
                return lifecycle;
            }, (port, engine, catalog) -> ApplicationTestSupport.tcp(port, engine, catalog,
                () -> listener, wav, audio));
        }

        void start() { start(reader); }

        void start(Reader input) {
            OperatorStop operator = new OperatorStop(input, line -> {
                if ("READY".equals(line) && outputFailure != null) throw outputFailure;
                lines.add(line);
                if ("READY".equals(line)) ready.countDown();
                if ("STOP_REQUESTED".equals(line)) stopped.countDown();
            }, Collections::emptyList);
            owner = new Thread(() -> {
                try { operator.run(runtime); }
                catch (Throwable ex) { failure = ex; }
                finally {
                    interrupted = Thread.currentThread().isInterrupted();
                    returned.countDown();
                }
            }, "fake-console-owner");
            owner.setDaemon(true);
            owner.start();
        }

        void write(String value) throws IOException { writer.write(value); writer.flush(); }
        Throwable result() throws Exception { await(returned); return failure; }
        void join() throws Exception { CHECK.eq(null, result()); }

        @Override public void close() throws IOException {
            runtime.requestStop();
            writer.close();
            reader.close();
            listener.close();
        }
    }
}
