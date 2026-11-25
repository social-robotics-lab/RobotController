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
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.json.JSONObject;
import servo.ServoConverter_CommU;
import servo.ServoConverter_Dog;
import servo.ServoConverter_Sota;
import utils.StreamingAudioTestFixture;
import static action.VstoneLifecycleTestFixture.get;
import static action.VstoneLifecycleTestFixture.settle;
import static main.ApplicationTestSupport.*;

public final class LegacyTcpIntegrationTest {
    private static final Checks CHECK = new Checks();

    public static void main(String[] args) throws Exception {
        Logger.getLogger(TCPServer.class.getName()).setLevel(Level.OFF);
        Logger.getLogger(ActionEngine.class.getName()).setLevel(Level.OFF);
        CHECK.group("WAV bytes, stop, zero-length body, Action v2 dispatch and unknown commands", LegacyTcpIntegrationTest::wavAndUnknown);
        CHECK.group("all nine commands through the TCP runtime; Sota, CommU and Dog motion/axis paths",
            LegacyTcpIntegrationTest::robotMotions);
        CHECK.group("validation/resource rejections preserve existing ownership and add no reply",
            LegacyTcpIntegrationTest::failedAdmission);
        CHECK.group("full Engine FIFO, closed Engine and subsequent connections", LegacyTcpIntegrationTest::queueAndClosed);
        CHECK.group("read/hold errors close without partial JSON or revived tracks", LegacyTcpIntegrationTest::backendFailures);
        CHECK.group("clean, missing and truncated frames; negative lengths and zero-length frames",
            LegacyTcpIntegrationTest::frameEnds);
        CHECK.group("compatibility constructors have no native or implicit motion setup", LegacyTcpIntegrationTest::compatibility);
        CHECK.done("LEGACY TCP INTEGRATION TESTS");
    }

    private static void send(Fixture fixture, String cmd, String body) throws Exception {
        try (Client client = fixture.listener.connect()) {
            client.frame(cmd);
            if (body != null) client.frame(body);
            client.eof(CHECK);
        }
    }

    private static void wavAndUnknown() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG); Diagnostics log = new Diagnostics()) {
            byte[] bytes = new byte[70000];
            for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) (i * 17);
            try (Client client = f.listener.connect()) {
                client.frame("play_wav");
                client.frame(bytes);
                client.eof(CHECK);
            }
            CHECK.yes(Arrays.equals(bytes, f.wav.played()));
            try (Client client = f.listener.connect()) {
                client.frame("play_wav");
                client.frame(new byte[0]);
                client.eof(CHECK);
            }
            CHECK.eq(0, f.wav.played().length);
            send(f, "stop_wav", null);
            CHECK.eq(1, f.wav.stops.get());
            for (String command : new String[] {"play_action_v2", "cancel_action_v2"}) {
                try (Client client = f.listener.connect()) {
                    client.frame(command);
                    client.socket.shutdownOutput();
                    JSONObject ack = new JSONObject(new String(client.response(), StandardCharsets.UTF_8));
                    CHECK.eq("error", ack.getString("Status"));
                    CHECK.eq("INVALID_REQUEST", ack.getString("Code"));
                    client.eof(CHECK);
                }
            }
            send(f, "play_action_v3", null);
            send(f, String.join("", Collections.nCopies(3, "abcdefghijklmnopqrstuvwxyz")), null);
            Throwable oversized = log.next();
            CHECK.yes(oversized instanceof ServerIO.FrameException);
            CHECK.eq(ServerIO.FrameError.LIMIT_EXCEEDED, ((ServerIO.FrameException) oversized).reason());
            CHECK.eq(0, settle(f.engine()).actions.size());
            CHECK.eq(0, f.device.reads.get());
            CHECK.eq(0, f.wav.plays.size());
            CHECK.eq(0, log.failures.size());
        }
    }

    private static ChannelId id(Fixture f, Kind kind, String name) {
        return f.device.catalog.requireChannel(kind, name).getId();
    }

    private static ActionView view(ActionEngine.Snapshot state, long order) {
        return state.actions.values().stream().filter(v -> v.acceptanceOrder == order).findFirst().get();
    }

    private static Send command(List<Send> sends, int first, ChannelId id) {
        return sends.subList(first, sends.size()).stream().filter(send -> id.equals(send.id)).findFirst().get();
    }

    private static void robotMotions() throws Exception {
        for (RobotType type : RobotType.values()) {
            try (Fixture f = new Fixture(type)) {
                ChannelId body = id(f, Kind.SERVO, "BODY_Y");
                ChannelId head = id(f, Kind.SERVO, "HEAD_P");
                ChannelId led = id(f, Kind.LED, "PWR_BTN_R");
                send(f, "play_pose", "{\"Msec\":50,\"ServoMap\":{\"BODY_Y\":10},\"LedMap\":{\"PWR_BTN_R\":21}}");
                ActionEngine.Snapshot state = settle(f.engine());
                CHECK.eq(ActionEngine.State.RUNNING, view(state, 1).state);
                CHECK.eq(0L, state.nowNanos);
                CHECK.eq(2, f.device.sends().size());
                CHECK.eq(f.device.catalog.toRaw(Kind.SERVO, "BODY_Y", 10), command(f.device.sends(), 0, body).value);
                CHECK.eq((short) 21, command(f.device.sends(), 0, led).value);

                send(f, "play_motion", "[{\"Msec\":20,\"ServoMap\":{\"BODY_Y\":-10}},"
                    + "{\"Msec\":30,\"ServoMap\":{\"HEAD_P\":-10}}]");
                state = settle(f.engine());
                CHECK.eq(TrackState.REPLACED, view(state, 1).tracks.get(body));
                CHECK.eq(TrackState.ACTIVE, view(state, 1).tracks.get(led));
                CHECK.eq(3, f.device.sends().size());
                CHECK.eq(f.device.catalog.toRaw(Kind.SERVO, "BODY_Y", -10), command(f.device.sends(), 2, body).value);
                f.device.advance(20);
                settle(f.engine());
                CHECK.eq(4, f.device.sends().size());
                CHECK.eq(f.device.catalog.toRaw(Kind.SERVO, "HEAD_P", -10), command(f.device.sends(), 3, head).value);
                CHECK.eq(30, command(f.device.sends(), 3, head).duration);
                send(f, "stop_motion", null);
                send(f, "stop_motion", null);
                state = settle(f.engine());
                CHECK.eq(TrackState.CANCELLED, view(state, 2).tracks.get(head));
                CHECK.eq(TrackState.ACTIVE, view(state, 1).tracks.get(led));

                String idle = "{\"Speed\":\"20\",\"Pause\":10}";
                send(f, "play_idle_motion", idle);
                settle(f.engine());
                int afterIdle = f.device.sends().size();
                CHECK.yes(afterIdle > 4);
                send(f, "play_idle_motion", idle);
                settle(f.engine());
                List<Send> idleSends = f.device.sends();
                CHECK.eq(2 * (afterIdle - 4) + 4, idleSends.size());
                for (int i = 0; i < afterIdle - 4; i++) {
                    CHECK.eq(idleSends.get(4 + i).id, idleSends.get(afterIdle + i).id);
                    CHECK.eq(idleSends.get(4 + i).value, idleSends.get(afterIdle + i).value);
                    CHECK.eq(50, idleSends.get(afterIdle + i).duration);
                }
                send(f, "stop_idle_motion", null);
                send(f, "stop_idle_motion", null);
                CHECK.eq(1, settle(f.engine()).eventCount);

                send(f, "play_pose", "{\"Msec\":80,\"ServoMap\":{\"BODY_Y\":5}}");
                settle(f.engine());
                int beforeHold = f.device.sends().size();
                send(f, "stop_pose", null);
                state = settle(f.engine());
                CHECK.eq(TrackState.CANCELLED, view(state, 5).tracks.get(body));
                CHECK.eq(TrackState.ACTIVE, view(state, 1).tracks.get(led));
                assertAxesAndHolds(f, type, beforeHold);
                f.device.advance(1000);
                state = settle(f.engine());
                CHECK.eq(0, state.eventCount);
                CHECK.eq(TrackState.COMPLETED, view(state, 1).tracks.get(led));
                CHECK.eq(beforeHold + f.device.values.length, f.device.sends().size());
            }
        }
    }

    private static void assertAxesAndHolds(Fixture f, RobotType type, int beforeHold) throws Exception {
        List<ChannelId> ids = new ArrayList<>();
        f.device.catalog.getChannels(Kind.SERVO).values().forEach(axis -> ids.add(axis.getId()));
        ids.sort(Comparator.comparingInt(ChannelId::getId));
        if (type == RobotType.DOG) {
            List<Integer> numbers = new ArrayList<>();
            ids.forEach(id -> numbers.add(id.getId()));
            CHECK.eq(Arrays.asList(1, 3, 5, 7, 8), numbers);
        }
        Map<Byte, Short> raw = new LinkedHashMap<>();
        List<Send> sends = f.device.sends();
        CHECK.eq(beforeHold + ids.size(), sends.size());
        for (int i = 0; i < ids.size(); i++) {
            Send hold = sends.get(beforeHold + i);
            raw.put((byte) ids.get(i).getId(), f.device.values[i]);
            CHECK.eq(ids.get(i), hold.id);
            CHECK.eq(f.device.values[i], hold.value);
            CHECK.eq(100, hold.duration);
        }
        JSONObject expected;
        switch (type) {
        case SOTA: expected = ServoConverter_Sota.mapToJson(raw); break;
        case COMMU: expected = ServoConverter_CommU.mapToJson(raw); break;
        default: expected = ServoConverter_Dog.mapToJson(raw);
        }
        try (Client client = f.listener.connect()) {
            client.frame("read_axes");
            JSONObject response = new JSONObject(new String(client.response()));
            CHECK.eq(expected.keySet(), response.keySet());
            for (String name : expected.keySet()) CHECK.eq(expected.get(name), response.get(name));
            client.eof(CHECK);
        }
        CHECK.eq(2, f.device.reads.get());
    }

    private static void failedAdmission() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG); Diagnostics log = new Diagnostics()) {
            ChannelId body = id(f, Kind.SERVO, "BODY_Y");
            ChannelId head = id(f, Kind.SERVO, "HEAD_P");
            ActionEngine.Accepted old = get(f.engine().submit(scheduled(body, 4095, 10000, 1)));
            for (String[] bad : new String[][] {
                    {"play_pose", "{\"Msec\":5,\"ServoMap\":{\"HEAD_P\":-10}}"},
                    {"play_pose", "{\"Msec\":0,\"ServoMap\":{\"BODY_Y\":2}}"},
                    {"play_pose", "{\"Msec\":2,\"ServoMap\":{\"MISSING\":0}}"},
                    {"play_motion", "[{\"Msec\":2,\"ServoMap\":{\"BODY_Y\":2}},null]"},
                    {"play_idle_motion", "{\"Speed\":false}"},
                    {"play_pose", ""}}) {
                send(f, bad[0], bad[1]);
                Throwable diagnostic = log.next();
                CHECK.yes(diagnostic.getMessage().contains(bad[0]));
                if (bad[1].contains("HEAD_P")) CHECK.yes(diagnostic.getMessage().contains("RESOURCE_LIMIT"));
                ActionEngine.Snapshot state = settle(f.engine());
                CHECK.eq(4096, state.eventCount);
                CHECK.eq(1, state.actions.size());
                CHECK.eq(TrackState.ACTIVE, state.actions.get(old.actionId).tracks.get(body));
                CHECK.eq(0, f.device.sends().size());
            }
            send(f, "play_pose", "{\"Msec\":0}");
            CHECK.eq(4096, settle(f.engine()).eventCount);
            CHECK.eq(0, log.failures.size());
            get(f.engine().cancel(old.actionId));
            send(f, "play_pose", "{\"Msec\":5,\"ServoMap\":{\"HEAD_P\":-10}}");
            CHECK.eq(TrackState.ACTIVE, view(settle(f.engine()), 2).tracks.get(head));
        }
    }

    private static void queueAndClosed() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG); Diagnostics log = new Diagnostics()) {
            Gate read = new Gate();
            f.device.inRead = read;
            try (Client client = f.listener.connect()) {
                client.frame("read_axes");
                read.awaitEntered();
                List<Future<?>> queued = new ArrayList<>();
                for (int i = 0; i < ActionEngine.MAX_PENDING_REQUESTS; i++) queued.add(f.engine().snapshot());
                send(f, "stop_pose", null);
                CHECK.yes(log.next().getMessage().contains("RESOURCE_LIMIT"));
                CHECK.eq(16, f.engine().pendingRequests());
                CHECK.eq(1, f.device.reads.get());
                f.device.inRead = null;
                read.open();
                CHECK.yes(client.response().length > 0);
                client.eof(CHECK);
                for (Future<?> future : queued) get(future);
            } finally { read.open(); }
            f.engine().close();
            send(f, "read_axes", null);
            CHECK.yes(log.next().getMessage().contains("ENGINE_UNAVAILABLE"));
            send(f, "stop_wav", null);
            CHECK.eq(1, f.wav.stops.get());
            CHECK.eq(0, get(f.engine().termination()).actions.size());
        }
    }

    private static void backendFailures() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG); Diagnostics log = new Diagnostics()) {
            Short[] normal = f.device.values;
            f.device.values = null;
            ChannelId servo = id(f, Kind.SERVO, "BODY_Y");
            ActionEngine.Accepted old = get(f.engine().submit(scheduled(servo, 1, 1000, 50)));
            send(f, "read_axes", null);
            CHECK.yes(log.next().getMessage().contains("INTERNAL_ERROR"));
            send(f, "stop_pose", null);
            CHECK.yes(log.next().getMessage().contains("INTERNAL_ERROR"));
            CHECK.eq(0, f.device.sends().size());
            CHECK.eq(TrackState.CANCELLED, settle(f.engine()).actions.get(old.actionId).tracks.get(servo));

            f.device.values = normal;
            f.device.failHold = true;
            send(f, "stop_pose", null);
            CHECK.yes(log.next().getMessage().contains("INTERNAL_ERROR"));
            CHECK.eq(1, f.device.sends().size());
            f.device.advance(2000);
            CHECK.eq(0, settle(f.engine()).eventCount);
            CHECK.eq(1, f.device.sends().size());
            try (Client client = f.listener.connect()) {
                client.frame("read_axes");
                CHECK.yes(client.response().length > 0);
                client.eof(CHECK);
            }
        }
    }

    private static void frameEnds() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG); Diagnostics log = new Diagnostics()) {
            try (Client client = f.listener.connect()) {
                client.socket.shutdownOutput();
                client.eof(CHECK);
            }
            send(f, "", null);
            CHECK.eq(0, log.failures.size());
            for (int mode = 0; mode < 6; mode++) {
                try (Client client = f.listener.connect()) {
                    if (mode >= 3) client.frame("play_pose");
                    switch (mode) {
                    case 0: client.output.writeShort(0); break;
                    case 1: client.output.writeInt(-1); break;
                    case 2: client.output.writeInt(8); client.output.writeByte(97); break;
                    case 3: break;  // missing body frame
                    case 4: client.output.writeInt(5); client.output.writeByte(123); break;
                    default: client.output.writeInt(-1);
                    }
                    client.output.flush();
                    client.socket.shutdownOutput();
                    client.eof(CHECK);
                }
                Throwable failure = log.next();
                String detail = (failure.getCause() == null ? failure : failure.getCause()).getMessage();
                if (mode == 1 || mode == 5) CHECK.yes(detail.contains("Negative"));
                else CHECK.yes(detail.contains(mode == 3 ? "Missing" : "Truncated"));
            }
            CHECK.eq(0, settle(f.engine()).actions.size());
            CHECK.eq(0, f.device.sends().size());
            send(f, "play_pose", "{\"Msec\":10,\"ServoMap\":{\"BODY_Y\":5}}");
            CHECK.eq(1, settle(f.engine()).actions.size());
        }
    }

    private static void compatibility() throws Exception {
        CHECK.yes(new TCPServer(0) != null);
        TCPServer server = new TCPServer(0, new StreamingAudioTestFixture(2, 20, 5000).player());
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream encoded = new DataOutputStream(bytes);
        encoded.writeInt("read_axes".length());
        encoded.writeBytes("read_axes");
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        Socket socket = new Socket() {
            @Override public InputStream getInputStream() { return new ByteArrayInputStream(bytes.toByteArray()); }
            @Override public OutputStream getOutputStream() { return response; }
        };
        try {
            server.handleConnection(socket);
            throw new AssertionError("Uninjected motion was silently accepted");
        } catch (IOException ex) {
            CHECK.yes(ex.getCause().getMessage().contains("Motion runtime is unavailable"));
        }
        CHECK.yes(socket.isClosed());
        CHECK.eq(0, response.size());
    }
}
