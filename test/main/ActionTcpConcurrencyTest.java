package main;

import action.ActionEngine;
import action.ActionEngine.Accepted;
import action.ActionEngine.ActionView;
import action.ActionEngine.TrackState;
import action.ChannelCatalog;
import action.ChannelCatalog.RobotType;
import action.ChannelId;
import action.ChannelId.Kind;
import action.VstoneLifecycleTestFixture;
import action.VstoneLifecycleTestFixture.Gate;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.json.JSONObject;
import utils.StreamingAudioTestFixture;
import static action.VstoneLifecycleTestFixture.get;
import static action.VstoneLifecycleTestFixture.settle;
import static main.ActionTcpTestSupport.*;
import static main.ApplicationTestSupport.*;

public final class ActionTcpConcurrencyTest {
    private static final Checks CHECK = new Checks();
    private static final RobotType TYPE = RobotType.DOG;
    private static final String LED = "{\"LedTracks\":{\"PWR_BTN_R\":[{\"Msec\":200,\"Value\":2}]}}";

    public static void main(String[] args) throws Exception {
        Logger.getLogger(TCPServer.class.getName()).setLevel(Level.OFF);
        Logger.getLogger(ActionEngine.class.getName()).setLevel(Level.OFF);
        CHECK.group("localhost A-ACK-B ordering, parallel ACKs and last accepted ownership", ActionTcpConcurrencyTest::ordering);
        CHECK.group("blocked worker holds both play and cancel ACKs until commitment", ActionTcpConcurrencyTest::beforeAck);
        CHECK.group("play/cancel committed after partial ACK write failure and no second reply", ActionTcpConcurrencyTest::ackWriteFailure);
        CHECK.group("localhost disconnect after enqueue leaves accepted Action", ActionTcpConcurrencyTest::disconnected);
        CHECK.group("close releases uncommitted requests and cutoff rejects validated handler", ActionTcpConcurrencyTest::beforeCommitClose);
        CHECK.group("blocked ACK stays outside admission gate and App stops in order", ActionTcpConcurrencyTest::blockedOutput);
        CHECK.group("handler interruption preserves status and does not cancel queued Action", ActionTcpConcurrencyTest::interrupt);
        CHECK.done("ACTION TCP CONCURRENCY TESTS");
    }

    private static UUID play(Fixture f, String json) throws Exception {
        return success(CHECK, exchange(CHECK, f, PLAY, json), "accepted");
    }

    private static ChannelId servo(ChannelCatalog catalog) {
        return catalog.requireChannel(Kind.SERVO, "BODY_Y").getId();
    }

    private static void ordering() throws Exception {
        try (Fixture f = new Fixture(TYPE)) {
            ChannelId axis = servo(f.device.catalog);
            UUID a = play(f, POSE);
            UUID b = play(f, POSE);
            ActionEngine.Snapshot snapshot = settle(f.engine());
            ActionView aView = snapshot.actions.get(a), bView = snapshot.actions.get(b);
            CHECK.yes(aView.acceptanceOrder < bView.acceptanceOrder);
            CHECK.eq(TrackState.REPLACED, aView.tracks.get(axis));
            CHECK.eq(TrackState.ACTIVE, bView.tracks.get(axis));
            CHECK.eq(ActionEngine.State.RUNNING, bView.state);

            int count = 8;
            CountDownLatch ready = new CountDownLatch(count), send = new CountDownLatch(1);
            ExecutorService clients = Executors.newFixedThreadPool(count);
            List<Future<JSONObject>> replies = new ArrayList<>();
            try {
                for (int i = 0; i < count; i++) {
                    replies.add(clients.submit(() -> {
                        try (Client client = f.listener.connect()) {
                            ready.countDown();
                            await(send);
                            client.frame(utf8(PLAY));
                            client.frame(utf8(POSE));
                            JSONObject result = new JSONObject(new String(client.response(), java.nio.charset.StandardCharsets.UTF_8));
                            if (client.input.read() != -1) throw new AssertionError("Expected one reply and EOF");
                            return result;
                        }
                    }));
                }
                await(ready);
                send.countDown();
                Set<UUID> ids = new HashSet<>();
                for (Future<JSONObject> future : replies) CHECK.yes(ids.add(success(CHECK, get(future), "accepted")));
                snapshot = settle(f.engine());
                Set<Long> orders = new HashSet<>();
                UUID last = null;
                long max = 0;
                for (UUID id : ids) {
                    ActionView view = snapshot.actions.get(id);
                    CHECK.yes(orders.add(view.acceptanceOrder));
                    CHECK.yes(view.acceptanceOrder > bView.acceptanceOrder);
                    if (view.acceptanceOrder > max) {
                        last = id;
                        max = view.acceptanceOrder;
                    }
                }
                for (UUID id : ids) CHECK.eq(id.equals(last) ? TrackState.ACTIVE : TrackState.REPLACED,
                    snapshot.actions.get(id).tracks.get(axis));
                CHECK.eq(TrackState.REPLACED, snapshot.actions.get(b).tracks.get(axis));
                CHECK.eq(0L, snapshot.nowNanos);
            } finally {
                send.countDown();
                clients.shutdownNow();
            }
        }
    }

    private static void beforeAck() throws Exception {
        try (Fixture f = new Fixture(TYPE)) {
            UUID old = play(f, POSE);
            settle(f.engine());
            Gate read = new Gate();
            f.device.inRead = read;
            ObservedServer play = new ObservedServer(f);
            ObservedServer cancel = new ObservedServer(f);
            try {
                Future<?> blocked = f.engine().readAxes();
                read.awaitEntered();
                Call next = new Call(play, new MemorySocket(request(PLAY, LED), outputAfterCommit(play)));
                Call stop = new Call(cancel, new MemorySocket(request(CANCEL, cancelBody(old.toString())), outputAfterCommit(cancel)));
                await(play.enqueued);
                await(cancel.enqueued);
                CHECK.eq(2, f.engine().pendingRequests());
                CHECK.eq(false, play.receipt.get().isDone());
                CHECK.eq(false, cancel.receipt.get().isDone());
                CHECK.eq(0, next.socket.captured.size());
                CHECK.eq(0, stop.socket.captured.size());
                f.device.inRead = null;
                read.open();
                get(blocked);
                UUID id = success(CHECK, next.ack(), "accepted");
                CHECK.eq(old, success(CHECK, stop.ack(), "cancelled"));
                ActionEngine.Snapshot snapshot = settle(f.engine());
                CHECK.eq(ActionEngine.State.RUNNING, snapshot.actions.get(id).state);
                CHECK.eq(TrackState.CANCELLED, snapshot.actions.get(old).tracks.get(servo(f.device.catalog)));
            } finally { read.open(); }
        }
    }

    private static ByteArrayOutputStream outputAfterCommit(ObservedServer server) {
        return new ByteArrayOutputStream() {
            @Override public synchronized void write(byte[] bytes, int offset, int length) {
                Future<?> future = server.receipt.get();
                if (future == null || !future.isDone()) throw new AssertionError("ACK write before commitment");
                super.write(bytes, offset, length);
            }
        };
    }

    private static void ackWriteFailure() throws Exception {
        try (Fixture f = new Fixture(TYPE)) {
            failedWrite(f.server, request(PLAY, POSE));
            ActionEngine.Snapshot snapshot = settle(f.engine());
            CHECK.eq(1, snapshot.actions.size());
            UUID id = snapshot.actions.keySet().iterator().next();
            CHECK.eq(ActionEngine.State.RUNNING, snapshot.actions.get(id).state);
            CHECK.eq(1, f.device.sends().size());
            failedWrite(f.server, request(CANCEL, cancelBody(id.toString())));
            snapshot = settle(f.engine());
            CHECK.eq(1, snapshot.actions.size());
            CHECK.eq(TrackState.CANCELLED, snapshot.actions.get(id).tracks.get(servo(f.device.catalog)));
            CHECK.eq(0, snapshot.eventCount);
            CHECK.eq(1, f.device.sends().size());
            CHECK.eq(id, success(CHECK, exchange(CHECK, f, CANCEL, cancelBody(id.toString())), "no_op"));
        }
    }

    private static void failedWrite(TCPServer server, byte[] request) throws Exception {
        IOException broken = new IOException("injected ACK write failure");
        AtomicInteger attempts = new AtomicInteger();
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        OutputStream output = new OutputStream() {
            @Override public void write(int value) { throw new AssertionError("Unexpected single-byte write"); }
            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                int call = attempts.incrementAndGet();
                if (call == 1) sent.write(bytes, offset, length);
                else {
                    sent.write(bytes[offset]);
                    throw broken;
                }
            }
        };
        MemorySocket socket = new MemorySocket(request, output);
        try {
            server.handleConnection(socket);
            throw new AssertionError("Socket write was reported as success");
        } catch (IOException ex) { CHECK.yes(ex == broken); }
        CHECK.yes(socket.isClosed());
        CHECK.eq(2, attempts.get());
        CHECK.eq(5, sent.size());
    }

    private static void disconnected() throws Exception {
        VstoneLifecycleTestFixture device = new VstoneLifecycleTestFixture(TYPE);
        Listener listener = new Listener();
        AtomicReference<ObservedServer> transport = new AtomicReference<>();
        ApplicationRuntime runtime = new ApplicationRuntime(TYPE, 0, ignored -> new Lifecycle(device.start()),
            (port, engine, catalog) -> {
                ObservedServer server = new ObservedServer(engine, catalog, () -> listener,
                    new FakeWav(), new StreamingAudioTestFixture(8, 20, 5000));
                transport.set(server);
                return server;
            });
        Run run = new Run(runtime);
        Gate read = new Gate();
        try {
            await(listener.bound);
            ObservedServer server = transport.get();
            device.inRead = read;
            Future<?> blocked = server.engine.readAxes();
            read.awaitEntered();
            try (Client client = listener.connect()) {
                client.frame(utf8(PLAY));
                client.frame(utf8(POSE));
                await(server.enqueued);
                CHECK.eq(false, server.receipt.get().isDone());
                client.socket.setSoLinger(true, 0);
            }
            read.open();
            get(blocked);
            Accepted accepted = (Accepted) get(server.receipt.get());
            CHECK.eq(ActionEngine.State.RUNNING, settle(server.engine).actions.get(accepted.actionId).state);
            CHECK.eq(1, device.sends().size());
        } finally { read.open(); runtime.requestStop(); run.succeeded(); }
    }

    private static void beforeCommitClose() throws Exception {
        try (Fixture f = new Fixture(TYPE)) {
            Gate read = new Gate();
            f.device.inRead = read;
            try {
                f.engine().readAxes();
                read.awaitEntered();
                ObservedServer server = new ObservedServer(f);
                Call call = new Call(server, new MemorySocket(request(PLAY, POSE)));
                await(server.enqueued);
                CHECK.eq(false, server.receipt.get().isDone());
                f.engine().close();
                failure(CHECK, call.ack(), "ENGINE_UNAVAILABLE");
                CHECK.eq(false, f.engine().termination().isDone());
                read.open();
                CHECK.eq(0, get(f.engine().termination()).actions.size());
                CHECK.eq(0, f.device.sends().size());
            } finally { read.open(); }
        }

        try (Fixture f = new Fixture(TYPE)) {
            Gate beforeEnqueue = new Gate();
            ObservedServer server = new ObservedServer(f);
            server.beforeEnqueue = beforeEnqueue;
            try {
                Call call = new Call(server, new MemorySocket(request(CANCEL, cancelBody(NIL))));
                beforeEnqueue.awaitEntered();
                server.stopAdmission();
                beforeEnqueue.open();
                failure(CHECK, call.ack(), "ENGINE_UNAVAILABLE");
                CHECK.eq(null, server.receipt.get());
                CHECK.eq(0, f.engine().pendingRequests());
                CHECK.eq(0, settle(f.engine()).actions.size());
            } finally { beforeEnqueue.open(); }
        }
    }

    private static void blockedOutput() throws Exception {
        try (Fixture f = new Fixture(TYPE)) {
            Gate output = new Gate();
            AtomicInteger writes = new AtomicInteger();
            ByteArrayOutputStream sink = new ByteArrayOutputStream() {
                @Override public synchronized void write(byte[] bytes, int offset, int length) {
                    if (writes.incrementAndGet() == 1) {
                        try { output.block(); }
                        catch (InterruptedException ex) { throw new AssertionError(ex); }
                    }
                    super.write(bytes, offset, length);
                }
            };
            try {
                Call call = new Call(f.server, new MemorySocket(request(PLAY, POSE), sink));
                output.awaitEntered();
                ActionEngine.Snapshot snapshot = settle(f.engine());
                UUID id = snapshot.actions.keySet().iterator().next();
                CHECK.eq(ActionEngine.State.RUNNING, snapshot.actions.get(id).state);
                // Stop on another thread so a regression holding the transport gate
                // during output is detected while the fake write remains blocked.
                CountDownLatch stopReturned = new CountDownLatch(1);
                Thread stop = new Thread(() -> {
                    try { f.runtime.requestStop(); }
                    finally { stopReturned.countDown(); }
                });
                stop.setDaemon(true);
                stop.start();
                await(stopReturned);
                await(f.lifecycle.engineClosed);
                await(f.lifecycle.awaitFinished);
                CHECK.yes(f.listener.isClosed());
                CHECK.yes(call.socket.isClosed());
                CHECK.eq(1L, f.run.returned.getCount());
                CHECK.eq(f.device.catalog.getChannelCount(), f.device.unlocks().size());
                CHECK.eq(1, writes.get());
                output.open();
                CHECK.eq(id, success(CHECK, call.ack(), "accepted"));
                CHECK.eq(2, writes.get());
                f.run.succeeded();
            } finally { output.open(); }
        }
    }

    private static void interrupt() throws Exception {
        try (Fixture f = new Fixture(TYPE)) {
            Gate read = new Gate();
            f.device.inRead = read;
            try {
                Future<?> blocked = f.engine().readAxes();
                read.awaitEntered();
                ObservedServer server = new ObservedServer(f);
                Call call = new Call(server, new MemorySocket(request(PLAY, POSE)));
                await(server.enqueued);
                call.thread.interrupt();
                await(call.returned);
                CHECK.yes(call.error instanceof InterruptedException);
                CHECK.yes(call.interrupted);
                CHECK.yes(call.socket.isClosed());
                CHECK.eq(0, call.socket.captured.size());
                CHECK.eq(false, server.receipt.get().isDone());
                read.open();
                get(blocked);
                Accepted accepted = (Accepted) get(server.receipt.get());
                CHECK.eq(ActionEngine.State.RUNNING, settle(f.engine()).actions.get(accepted.actionId).state);
                CHECK.eq(1, f.device.sends().size());
            } finally { read.open(); }
        }
    }

    private static final class ObservedServer extends TCPServer {
        final CountDownLatch enqueued = new CountDownLatch(1);
        final AtomicReference<Future<?>> receipt = new AtomicReference<>();
        final ActionEngine engine;
        volatile Gate beforeEnqueue;

        ObservedServer(Fixture f) {
            this(f.engine(), f.device.catalog, ServerSocket::new, f.wav, f.audio);
        }

        ObservedServer(ActionEngine engine, ChannelCatalog catalog, ListenerFactory listener,
                FakeWav wav, StreamingAudioTestFixture audio) {
            super(new InetSocketAddress(LOOPBACK, 0), listener, engine, catalog, wav, audio.player());
            this.engine = engine;
        }

        @Override <T> Future<T> enqueueMotion(Supplier<Future<T>> enqueue) throws IOException {
            Gate pause = beforeEnqueue;
            if (pause != null) {
                try { pause.block(); }
                catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IOException(ex);
                }
            }
            Future<T> result = super.enqueueMotion(enqueue);
            receipt.set(result);
            enqueued.countDown();
            return result;
        }
    }

    private static final class Call {
        final Thread thread;
        final CountDownLatch returned = new CountDownLatch(1);
        final MemorySocket socket;
        volatile Throwable error;
        volatile boolean interrupted;

        Call(TCPServer server, MemorySocket socket) {
            this.socket = socket;
            thread = new Thread(() -> {
                try { server.handleConnection(socket); }
                catch (Throwable ex) { error = ex; }
                finally {
                    interrupted = Thread.currentThread().isInterrupted();
                    returned.countDown();
                }
            }, "fake-action-tcp-handler");
            thread.setDaemon(true);
            thread.start();
        }

        JSONObject ack() throws Exception {
            await(returned);
            if (error != null) throw new AssertionError("Handler failed", error);
            CHECK.yes(socket.isClosed());
            return memoryAck(CHECK, socket.captured.toByteArray());
        }
    }
}
