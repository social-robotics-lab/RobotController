package main;

import action.ActionEngine;
import action.ActionEngine.ActionView;
import action.ActionEngine.TrackState;
import action.ChannelCatalog.RobotType;
import action.ChannelId;
import action.ChannelId.Kind;
import action.VstoneLifecycleTestFixture.Gate;
import action.VstoneLifecycleTestFixture.Send;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.json.JSONArray;
import org.json.JSONObject;
import static action.VstoneLifecycleTestFixture.get;
import static action.VstoneLifecycleTestFixture.settle;
import static main.ActionTcpTestSupport.*;
import static main.ApplicationTestSupport.*;

public final class ActionTcpProtocolTest {
    private static final Checks CHECK = new Checks();
    private static final String MIXED = "{\"ServoTracks\":{\"BODY_Y\":[{\"Msec\":40,\"Value\":4},"
        + "{\"Msec\":60,\"Value\":8}]},\"LedTracks\":{\"PWR_BTN_R\":[{\"Msec\":10,\"Value\":21},"
        + "{\"Msec\":90,\"Value\":32}]}}";

    public static void main(String[] args) throws Exception {
        Logger.getLogger(TCPServer.class.getName()).setLevel(Level.OFF);
        Logger.getLogger(ActionEngine.class.getName()).setLevel(Level.OFF);
        CHECK.group("3 models, independent Servo/LED tracks and shared old/new ownership", ActionTcpProtocolTest::models);
        CHECK.group("cancel live/partial and no-op completed, expired, repeated, unknown and nil", ActionTcpProtocolTest::cancellations);
        CHECK.group("strict cancel schema, canonical UUID and strict UTF-8", ActionTcpProtocolTest::strictCancel);
        CHECK.group("shared 64-byte command frame boundary and exact ASCII recognition", ActionTcpProtocolTest::commandFrames);
        CHECK.group("play/cancel body limits, missing/truncated frames and no oversized body read", ActionTcpProtocolTest::bodyFrames);
        CHECK.group("strict play and resource validation preserve ownership", ActionTcpProtocolTest::strictPlay);
        CHECK.group("event/queue capacity, closed Engine and later recovery", ActionTcpProtocolTest::capacity);
        CHECK.group("unavailable compatibility constructors, unexpected failure and throwing logger", ActionTcpProtocolTest::errors);
        CHECK.group("one response per connection, including extra frames after success or error", ActionTcpProtocolTest::oneReply);
        CHECK.done("ACTION TCP PROTOCOL TESTS");
    }

    private static ChannelId id(Fixture f, Kind kind, String name) {
        return f.device.catalog.requireChannel(kind, name).getId();
    }

    private static UUID play(Fixture f, String body) throws Exception {
        return success(CHECK, exchange(CHECK, f, PLAY, body), "accepted");
    }

    private static void cancel(Fixture f, String text, String expected) throws Exception {
        UUID id = success(CHECK, exchange(CHECK, f, CANCEL, cancelBody(text)), expected);
        CHECK.eq(UUID.fromString(text), id);
    }

    private static void old(Fixture f, String command, String body) throws Exception {
        try (Client client = f.listener.connect()) {
            client.frame(command);
            if (body != null) client.frame(body);
            client.eof(CHECK);
        }
    }

    private static Send sendFor(List<Send> sends, int from, ChannelId channel) {
        return sends.subList(from, sends.size()).stream().filter(call -> channel.equals(call.id)).findFirst().get();
    }

    private static void models() throws Exception {
        for (RobotType type : RobotType.values()) {
            try (Fixture f = new Fixture(type)) {
                ChannelId servo = id(f, Kind.SERVO, "BODY_Y");
                ChannelId led = id(f, Kind.LED, "PWR_BTN_R");
                UUID first = play(f, MIXED);
                ActionEngine.Snapshot snapshot = settle(f.engine());
                ActionView action = snapshot.actions.get(first);
                CHECK.eq(first, action.actionId);
                CHECK.eq(ActionEngine.State.RUNNING, action.state);
                CHECK.eq(null, action.outcome);
                CHECK.eq(2, action.tracks.size());
                CHECK.eq(2, f.device.sends().size());
                CHECK.eq(f.device.catalog.toRaw(Kind.SERVO, "BODY_Y", 4), sendFor(f.device.sends(), 0, servo).value);
                CHECK.eq(40, sendFor(f.device.sends(), 0, servo).duration);
                CHECK.eq(10, sendFor(f.device.sends(), 0, led).duration);
                f.device.advance(10);
                settle(f.engine());
                CHECK.eq(3, f.device.sends().size());
                CHECK.eq((short) 32, sendFor(f.device.sends(), 2, led).value);
                CHECK.eq(90, sendFor(f.device.sends(), 2, led).duration);
                f.device.advance(30);
                settle(f.engine());
                CHECK.eq(4, f.device.sends().size());
                CHECK.eq(f.device.catalog.toRaw(Kind.SERVO, "BODY_Y", 8), sendFor(f.device.sends(), 3, servo).value);
                CHECK.eq(60, sendFor(f.device.sends(), 3, servo).duration);

                old(f, "play_pose", "{\"Msec\":120,\"ServoMap\":{\"BODY_Y\":6}}");
                snapshot = settle(f.engine());
                CHECK.eq(TrackState.REPLACED, snapshot.actions.get(first).tracks.get(servo));
                CHECK.eq(TrackState.ACTIVE, snapshot.actions.get(first).tracks.get(led));
                UUID replacement = play(f, "{\"ServoTracks\":{\"BODY_Y\":[{\"Msec\":120,\"Value\":2}]},"
                    + "\"LedTracks\":{\"PWR_BTN_R\":[{\"Msec\":120,\"Value\":9}]}}");
                snapshot = settle(f.engine());
                CHECK.eq(TrackState.REPLACED, snapshot.actions.get(first).tracks.get(led));
                CHECK.eq(TrackState.REPLACED, snapshot.actions.values().stream()
                    .filter(view -> view.acceptanceOrder == 2).findFirst().get().tracks.get(servo));
                CHECK.eq(TrackState.ACTIVE, snapshot.actions.get(replacement).tracks.get(servo));
                CHECK.eq(TrackState.ACTIVE, snapshot.actions.get(replacement).tracks.get(led));
                old(f, "stop_pose", null);
                snapshot = settle(f.engine());
                CHECK.eq(TrackState.CANCELLED, snapshot.actions.get(replacement).tracks.get(servo));
                CHECK.eq(TrackState.ACTIVE, snapshot.actions.get(replacement).tracks.get(led));
                CHECK.eq(1, f.device.reads.get());
            }
        }
    }

    private static void cancellations() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG)) {
            ChannelId servo = id(f, Kind.SERVO, "BODY_Y");
            ChannelId red = id(f, Kind.LED, "PWR_BTN_R");
            ChannelId green = id(f, Kind.LED, "PWR_BTN_G");
            cancel(f, NIL, "no_op");
            UUID original = play(f, MIXED);
            UUID arm = play(f, POSE);
            UUID lamp = play(f, "{\"LedTracks\":{\"PWR_BTN_G\":[{\"Msec\":150,\"Value\":40}]}}");
            ActionEngine.Snapshot before = settle(f.engine());
            int sends = f.device.sends().size();
            cancel(f, original.toString().toUpperCase(Locale.ROOT), "cancelled");
            cancel(f, original.toString(), "no_op");
            ActionEngine.Snapshot after = settle(f.engine());
            CHECK.eq(TrackState.REPLACED, after.actions.get(original).tracks.get(servo));
            CHECK.eq(TrackState.CANCELLED, after.actions.get(original).tracks.get(red));
            CHECK.eq(TrackState.ACTIVE, after.actions.get(arm).tracks.get(servo));
            CHECK.eq(TrackState.ACTIVE, after.actions.get(lamp).tracks.get(green));
            CHECK.eq(before.eventCount - 2, after.eventCount);
            CHECK.eq(sends, f.device.sends().size());
            CHECK.eq(0, f.device.reads.get());

            f.device.advance(200);
            CHECK.eq(ActionEngine.Outcome.COMPLETED, settle(f.engine()).actions.get(arm).outcome);
            cancel(f, arm.toString(), "no_op");
            f.device.advance(60000);
            CHECK.eq(0, settle(f.engine()).historyCount);
            cancel(f, arm.toString(), "no_op");

            UUID completeSibling = play(f, "{\"ServoTracks\":{\"BODY_Y\":[{\"Msec\":10,\"Value\":4}]},"
                + "\"LedTracks\":{\"PWR_BTN_R\":[{\"Msec\":90,\"Value\":21}]}}");
            settle(f.engine());
            f.device.advance(10);
            settle(f.engine());
            cancel(f, completeSibling.toString(), "cancelled");
            ActionView result = settle(f.engine()).actions.get(completeSibling);
            CHECK.eq(TrackState.COMPLETED, result.tracks.get(servo));
            CHECK.eq(TrackState.CANCELLED, result.tracks.get(red));
            CHECK.eq(ActionEngine.Outcome.PARTIALLY_COMPLETED, result.outcome);
        }
    }

    private static void strictCancel() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG)) {
            String canonical = "abcdefab-cdef-fabc-1def-abcdefabcdef";
            cancel(f, canonical.toUpperCase(Locale.ROOT), "no_op");
            cancel(f, canonical, "no_op");
            for (String input : new String[] {"{}", "[]", "null", "{\"ActionId\":null}", "{\"ActionId\":3}",
                    "{\"ActionId\":false}", "{\"ActionId\":[]}", "{\"ActionId\":\"1-0-0-0-0\"}",
                    cancelBody("g0000000-0000-0000-0000-000000000000"), cancelBody(NIL + " "),
                    cancelBody(" " + NIL), "{\"ActionId\":\"" + NIL + "\",\"ActionId\":\"" + NIL + "\"}",
                    "{\"ActionId\":\"" + NIL + "\",\"Action\\u0049d\":\"" + NIL + "\"}",
                    "{\"ActionId\":\"" + NIL + "\",\"Other\":0}", cancelBody(NIL) + "{}",
                    "{'ActionId':'" + NIL + "'}", "{\"ActionId\":\"" + NIL + "\",}"}) {
                failure(CHECK, exchange(CHECK, f, CANCEL, input), "INVALID_REQUEST");
            }
            failure(CHECK, exchange(CHECK, f, CANCEL, new byte[] {(byte) 0xc3, 0x28}), "INVALID_REQUEST");
            failure(CHECK, exchange(CHECK, f, CANCEL, nest(9)), "RESOURCE_LIMIT");
            CHECK.eq(0, settle(f.engine()).actions.size());
            CHECK.eq(0, f.device.sends().size());
        }
    }

    private static void commandFrames() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG); Diagnostics log = new Diagnostics()) {
            try (Client client = f.listener.connect()) {
                client.socket.shutdownOutput();
                client.eof(CHECK);
            }
            for (String cmd : new String[] {"", repeated("x", 63), repeated("x", 64), PLAY + " ",
                    PLAY.toUpperCase(Locale.ROOT), CANCEL + (char) 0}) {
                try (Client client = f.listener.connect()) {
                    client.frame(utf8(cmd));
                    client.eof(CHECK);
                }
            }
            CHECK.eq(0, log.failures.size());
            for (int mode = 0; mode < 5; mode++) {
                try (Client client = f.listener.connect()) {
                    switch (mode) {
                    case 0: client.output.writeInt(65); break;
                    case 1: client.output.writeInt(Integer.MAX_VALUE); break;
                    case 2: client.output.writeInt(-1); break;
                    case 3: client.output.writeShort(0); break;
                    default: client.output.writeInt(8); client.output.writeByte(97);
                    }
                    client.output.flush();
                    if (mode >= 3) client.socket.shutdownOutput();
                    client.eof(CHECK);
                }
                ServerIO.FrameException error = (ServerIO.FrameException) log.next();
                CHECK.eq(mode < 2 ? ServerIO.FrameError.LIMIT_EXCEEDED : ServerIO.FrameError.INVALID, error.reason());
            }
            CHECK.eq(0, settle(f.engine()).actions.size());
        }
    }

    private static String repeated(String text, int count) {
        StringBuilder result = new StringBuilder(text.length() * count);
        for (int i = 0; i < count; i++) result.append(text);
        return result.toString();
    }

    private static String nest(int count) { return repeated("[", count) + "0" + repeated("]", count); }

    private static void bodyFrames() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG)) {
            for (String cmd : new String[] {PLAY, CANCEL}) {
                int bound = cmd.equals(PLAY) ? 65536 : 1024;
                String valid = cmd.equals(PLAY) ? POSE : cancelBody(NIL);
                for (int size : new int[] {bound - 1, bound}) {
                    JSONObject ack = exchange(CHECK, f, cmd, valid + repeated(" ", size - utf8(valid).length));
                    success(CHECK, ack, cmd.equals(PLAY) ? "accepted" : "no_op");
                }
                failure(CHECK, exchange(CHECK, f, cmd, new byte[0]), "INVALID_REQUEST");
                for (int mode = 0; mode < 6; mode++) {
                    try (Client client = f.listener.connect()) {
                        client.frame(utf8(cmd));
                        switch (mode) {
                        case 0: client.output.writeInt(bound + 1); break;
                        case 1: client.output.writeInt(Integer.MAX_VALUE); break;
                        case 2: client.output.writeInt(-1); break;
                        case 3: client.output.writeShort(0); break;
                        case 4: client.output.writeInt(3); client.output.writeByte(123); break;
                        default: break;
                        }
                        client.output.flush();
                        if (mode >= 3) client.socket.shutdownOutput();
                        failure(CHECK, readAck(CHECK, client), mode < 2 ? "RESOURCE_LIMIT" : "INVALID_REQUEST");
                    }
                }
                InputStream headerOnly = new ByteArrayInputStream(ByteBuffer.allocate(4).putInt(bound + 1).array()) {
                    @Override public synchronized int read(byte[] buffer, int offset, int length) {
                        if (available() == 0) throw new AssertionError("Attempted to consume oversized body");
                        return super.read(buffer, offset, length);
                    }
                };
                try {
                    new ServerIO(headerOnly, new ByteArrayOutputStream()).read(bound);
                    throw new AssertionError("Accepted oversized frame");
                } catch (ServerIO.FrameException ex) {
                    CHECK.eq(ServerIO.FrameError.LIMIT_EXCEEDED, ex.reason());
                }
            }
            CHECK.eq(2, settle(f.engine()).actions.size());
        }
    }

    private static String steps(int count, int duration) {
        return "[" + repeated("{\"Msec\":" + duration + ",\"Value\":0},", count - 1)
            + "{\"Msec\":" + duration + ",\"Value\":0}]";
    }

    private static String track(String sequence) { return "{\"ServoTracks\":{\"BODY_Y\":" + sequence + "}}"; }

    private static void strictPlay() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG)) {
            ChannelId servo = id(f, Kind.SERVO, "BODY_Y");
            UUID old = play(f, POSE);
            for (String input : new String[] {"{}", "[]", "null", "{\"ServoTracks\":null}", track("[]"),
                    track("[{\"Msec\":0,\"Value\":3}]"), track("[{\"Msec\":\"30\",\"Value\":3}]"),
                    track("[{\"Msec\":20.1,\"Value\":3}]"), track("[{\"Msec\":2e1,\"Value\":3}]"),
                    track("[{\"Msec\":20,\"Value\":1.1}]"), track("[{\"Msec\":20,\"Value\":false}]"),
                    track("[{\"Msec\":20,\"Value\":null}]"), track("[{\"Msec\":20,\"Value\":\"3\"}]"),
                    track("[{\"Msec\":20,\"Value\":1000000}]"), track("[{\"Msec\":20,\"Value\":1,\"Extra\":0}]"),
                    track("[{\"Msec\":20,\"Value\":1,\"Val\\u0075e\":2}]"),
                    POSE + "{}", POSE.replace("BODY_Y", "UNKNOWN"), "{\"Control\":{}}",
                    POSE.replace('\"', '\''), "{/* comment */\"ServoTracks\":{}}"}) {
                failure(CHECK, exchange(CHECK, f, PLAY, input), "INVALID_REQUEST");
            }
            byte[] invalidUtf8 = utf8(POSE);
            invalidUtf8[2] = (byte) 0x80;
            failure(CHECK, exchange(CHECK, f, PLAY, invalidUtf8), "INVALID_REQUEST");
            String unknown = repeated("raw-private-token-", 500);
            JSONObject reply = exchange(CHECK, f, PLAY, POSE.replace("BODY_Y", unknown));
            failure(CHECK, reply, "INVALID_REQUEST");
            CHECK.eq(false, reply.getString("Message").contains("raw-private-token"));

            JSONObject many = new JSONObject();
            f.device.catalog.getChannels(Kind.SERVO).keySet().forEach(name -> many.put(name, new JSONArray(steps(256, 1))));
            for (String input : new String[] {nest(9), track(steps(1, 60001)), track(steps(257, 1)),
                    track(steps(6, 60000)), new JSONObject().put("ServoTracks", many).toString()}) {
                failure(CHECK, exchange(CHECK, f, PLAY, input), "RESOURCE_LIMIT");
            }
            ActionEngine.Snapshot state = settle(f.engine());
            CHECK.eq(1, state.actions.size());
            CHECK.eq(TrackState.ACTIVE, state.actions.get(old).tracks.get(servo));
            CHECK.eq(1, state.eventCount);
            UUID bound = play(f, track(steps(5, 60000)));
            CHECK.eq(TrackState.ACTIVE, settle(f.engine()).actions.get(bound).tracks.get(servo));
        }
    }

    private static void capacity() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG)) {
            ChannelId led = id(f, Kind.LED, "PWR_BTN_R");
            ActionEngine.Accepted filler = get(f.engine().submit(scheduled(led, 4095, 1000, 1)));
            failure(CHECK, exchange(CHECK, f, PLAY, POSE), "RESOURCE_LIMIT");
            ActionEngine.Snapshot state = settle(f.engine());
            CHECK.eq(4096, state.eventCount);
            CHECK.eq(TrackState.ACTIVE, state.actions.get(filler.actionId).tracks.get(led));
            CHECK.eq(1, state.actions.size());
            CHECK.yes(get(f.engine().cancel(filler.actionId)));

            UUID live = play(f, POSE);
            settle(f.engine());
            Gate read = new Gate();
            f.device.inRead = read;
            try (Client blocker = f.listener.connect()) {
                blocker.frame("read_axes");
                read.awaitEntered();
                List<Future<?>> pending = new ArrayList<>();
                for (int i = 0; i < 16; i++) pending.add(f.engine().snapshot());
                failure(CHECK, exchange(CHECK, f, PLAY, POSE), "RESOURCE_LIMIT");
                failure(CHECK, exchange(CHECK, f, CANCEL, cancelBody(live.toString())), "RESOURCE_LIMIT");
                CHECK.eq(16, f.engine().pendingRequests());
                f.device.inRead = null;
                read.open();
                CHECK.yes(blocker.response().length > 0);
                blocker.eof(CHECK);
                for (Future<?> future : pending) get(future);
                CHECK.eq(ActionEngine.State.RUNNING, settle(f.engine()).actions.get(live).state);
            } finally { read.open(); }
            cancel(f, live.toString(), "cancelled");
            f.engine().close();
            failure(CHECK, exchange(CHECK, f, PLAY, POSE), "ENGINE_UNAVAILABLE");
            failure(CHECK, exchange(CHECK, f, CANCEL, cancelBody(live.toString())), "ENGINE_UNAVAILABLE");
            old(f, "stop_wav", null);
            CHECK.eq(1, f.wav.stops.get());
        }
    }

    private static void errors() throws Exception {
        TCPServer[] lazy = {new TCPServer(0), new TCPServer(0, new utils.StreamingAudioTestFixture(2, 20, 5000).player())};
        for (TCPServer server : lazy) {
            for (String cmd : new String[] {PLAY, CANCEL}) {
                MemorySocket socket = new MemorySocket(request(cmd, cmd.equals(PLAY) ? POSE : cancelBody(NIL)));
                server.handleConnection(socket);
                failure(CHECK, memoryAck(CHECK, socket.captured.toByteArray()), "ENGINE_UNAVAILABLE");
                CHECK.yes(socket.isClosed());
            }
        }

        try (Fixture f = new Fixture(RobotType.DOG); Diagnostics log = new Diagnostics()) {
            log.throwFromHandler = true;
            IllegalStateException problem = new IllegalStateException("private C:\\example\\secrets");
            for (boolean asynchronous : new boolean[] {false, true}) {
                TCPServer failureServer = new TCPServer(new InetSocketAddress(LOOPBACK, 0), ServerSocket::new,
                        f.engine(), f.device.catalog, f.wav, f.audio.player()) {
                    @Override <T> Future<T> enqueueMotion(Supplier<Future<T>> enqueue) {
                        if (!asynchronous) throw problem;
                        CompletableFuture<T> failed = new CompletableFuture<>();
                        failed.completeExceptionally(problem);
                        return failed;
                    }
                };
                MemorySocket socket = new MemorySocket(request(PLAY, POSE));
                failureServer.handleConnection(socket);
                JSONObject ack = memoryAck(CHECK, socket.captured.toByteArray());
                failure(CHECK, ack, "INTERNAL_ERROR");
                CHECK.eq(false, ack.getString("Message").contains("secrets"));
                Throwable diagnosed = log.next();
                CHECK.yes((asynchronous ? diagnosed.getCause() : diagnosed) == problem);
                CHECK.yes(socket.isClosed());
                CHECK.eq(0, settle(f.engine()).actions.size());
            }
            AssertionError fatal = new AssertionError("fatal test fault");
            TCPServer fatalServer = new TCPServer(new InetSocketAddress(LOOPBACK, 0), ServerSocket::new,
                    f.engine(), f.device.catalog, f.wav, f.audio.player()) {
                @Override <T> Future<T> enqueueMotion(Supplier<Future<T>> enqueue) {
                    CompletableFuture<T> failed = new CompletableFuture<>();
                    failed.completeExceptionally(fatal);
                    return failed;
                }
            };
            MemorySocket socket = new MemorySocket(request(CANCEL, cancelBody(NIL)));
            try {
                fatalServer.handleConnection(socket);
                throw new AssertionError("Unexpected fatal acknowledgement");
            } catch (AssertionError ex) {
                CHECK.yes(ex == fatal);
            }
            CHECK.yes(socket.isClosed());
            CHECK.eq(0, socket.captured.size());
            CHECK.eq(0, log.failures.size());
            UUID healthy = play(f, POSE);
            CHECK.eq(ActionEngine.State.RUNNING, settle(f.engine()).actions.get(healthy).state);
        }
    }

    private static void oneReply() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG)) {
            MemorySocket play = new MemorySocket(frames(utf8(PLAY), utf8(POSE), utf8(POSE), utf8(PLAY), utf8(POSE)));
            f.server.handleConnection(play);
            UUID accepted = success(CHECK, memoryAck(CHECK, play.captured.toByteArray()), "accepted");
            CHECK.eq(1, settle(f.engine()).actions.size());
            CHECK.yes(play.isClosed());

            MemorySocket invalid = new MemorySocket(frames(utf8(CANCEL), utf8("{}"), utf8(PLAY), utf8(POSE)));
            f.server.handleConnection(invalid);
            failure(CHECK, memoryAck(CHECK, invalid.captured.toByteArray()), "INVALID_REQUEST");
            CHECK.yes(invalid.isClosed());

            MemorySocket cancel = new MemorySocket(frames(utf8(CANCEL), utf8(cancelBody(accepted.toString())),
                utf8(PLAY), utf8(POSE)));
            f.server.handleConnection(cancel);
            CHECK.eq(accepted, success(CHECK, memoryAck(CHECK, cancel.captured.toByteArray()), "cancelled"));
            CHECK.yes(cancel.isClosed());
            CHECK.eq(1, settle(f.engine()).actions.size());
        }
    }
}
