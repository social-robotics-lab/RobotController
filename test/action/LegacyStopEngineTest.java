package action;

import action.ActionEngine.Accepted;
import action.ActionEngine.Code;
import action.ActionEngine.Outcome;
import action.ActionEngine.Snapshot;
import action.ActionEngine.TrackState;
import action.ChannelCatalog.RobotType;
import action.ChannelId.Kind;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.json.JSONObject;
import servo.ServoConverter_CommU;
import servo.ServoConverter_Dog;
import servo.ServoConverter_Sota;
import static action.LegacyEngineTestSupport.*;

public final class LegacyStopEngineTest {
    private static final Checks CHECK = new Checks();
    private static final ChannelId SECOND = new ChannelId(Kind.SERVO, 201);
    private static final ChannelId THIRD = new ChannelId(Kind.SERVO, 202);

    public static void main(String[] args) throws Exception {
        Logger.getLogger(ActionEngine.class.getName()).setLevel(Level.OFF);
        CHECK.group("stop_motion no-op, latest partial ownership and other sources", LegacyStopEngineTest::motionScope);
        CHECK.group("latest Motion before send, during playback, replaced, finished and expired", LegacyStopEngineTest::motionStates);
        CHECK.group("concurrent Motion requests and stop use shared FIFO", LegacyStopEngineTest::motionFifo);
        CHECK.group("full FIFO rejects all stop, Idle start and legacy read requests", LegacyStopEngineTest::queueFull);
        CHECK.group("all robot holds and read JSON match raw inventory and old converters", LegacyStopEngineTest::rawAndJson);
        CHECK.group("incomplete/invalid/exceptional reads fail with zero holds", LegacyStopEngineTest::badAxes);
        CHECK.group("hold uses stable raw copy, LED ownership, old Servo cancellation and outcomes", LegacyStopEngineTest::holdStates);
        CHECK.group("first, middle and last hold failures cut off and issue audit", LegacyStopEngineTest::holdFailures);
        CHECK.group("hold serializes later Action and preserves ordinary LED deadlines", LegacyStopEngineTest::holdFifo);
        CHECK.group("close before stop execution, before read permit, and during permitted read", LegacyStopEngineTest::closeRead);
        CHECK.group("close before every hold send permit and during each permitted send", LegacyStopEngineTest::closeSends);
        CHECK.group("close before and after final hold result; no access after termination", LegacyStopEngineTest::closeResult);
        CHECK.group("legacy read request follows its own close permit and outcome", LegacyStopEngineTest::closeLegacyRead);
        CHECK.done("LEGACY STOP ENGINE TESTS");
    }

    private static Accepted motion(Fixture f, ActionDefinition definition) throws Exception {
        return get(f.engine.submitLegacyMotion(java.util.Optional.of(definition))).get();
    }

    private static TrackState track(Snapshot snapshot, Accepted run, ChannelId channel) {
        return snapshot.actions.get(run.actionId).tracks.get(channel);
    }

    private static void motionScope() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG)) {
            CHECK.eq(false, get(f.engine.stopLegacyMotion()));
            CHECK.eq(null, settle(f.engine).latestLegacyMotionId);
            Accepted old = motion(f, single(OTHER, 100));
            Accepted latest = motion(f, action(steps(SECOND, 1, 100, 10, 70), steps(LED, 1, 500, 10, 90)));
            Accepted replacement = get(f.engine.submit(single(SECOND, 100)));
            Accepted pose = get(f.engine.submitLegacyPose(java.util.Optional.of(single(THIRD, 100)))).get();
            Accepted idle = f.idle("{}");
            int before = f.backend.calls().size();
            CHECK.yes(get(f.engine.stopLegacyMotion()));
            CHECK.eq(false, get(f.engine.stopLegacyMotion()));
            Snapshot state = settle(f.engine);
            CHECK.eq(latest.actionId, state.latestLegacyMotionId);
            CHECK.eq(TrackState.REPLACED, track(state, latest, SECOND));
            CHECK.eq(TrackState.CANCELLED, track(state, latest, LED));
            CHECK.eq(Outcome.INTERRUPTED, state.actions.get(latest.actionId).outcome);
            CHECK.eq(TrackState.ACTIVE, track(state, old, OTHER));
            CHECK.eq(TrackState.ACTIVE, track(state, replacement, SECOND));
            CHECK.eq(TrackState.ACTIVE, track(state, pose, THIRD));
            CHECK.eq(TrackState.ACTIVE, track(state, idle, DOG_ELBOW));
            CHECK.eq(before, f.backend.calls().size());
        }
    }

    private static void motionStates() throws Exception {
        for (long offset : new long[] {0, 40}) {
            try (Fixture f = new Fixture(RobotType.DOG)) {
                Accepted latest = motion(f, single(LED, offset));
                settle(f.engine);
                int sends = offset == 0 ? 1 : 0;
                CHECK.eq(sends, f.backend.calls().size());
                CHECK.yes(get(f.engine.stopLegacyMotion()));
                f.advance(50);
                Snapshot state = settle(f.engine);
                CHECK.eq(TrackState.CANCELLED, track(state, latest, LED));
                CHECK.eq(0, state.eventCount);
                CHECK.eq(sends, f.backend.calls().size());
            }
        }
        for (int mode = 0; mode < 3; mode++) {
            try (Fixture f = new Fixture(RobotType.DOG)) {
                Accepted old = motion(f, single(OTHER, 120000));
                Accepted latest = motion(f, single(LED, 0));
                settle(f.engine);
                if (mode == 0) get(f.engine.submit(single(LED, 1000)));
                else f.advance(11);
                Snapshot state = settle(f.engine);
                if (mode == 2) {
                    f.advance(60001);
                    state = settle(f.engine);
                    CHECK.eq(false, state.actions.containsKey(latest.actionId));
                } else {
                    CHECK.eq(mode == 0 ? TrackState.REPLACED : TrackState.COMPLETED, track(state, latest, LED));
                }
                CHECK.eq(false, get(f.engine.stopLegacyMotion()));
                state = settle(f.engine);
                CHECK.eq(latest.actionId, state.latestLegacyMotionId);
                CHECK.eq(TrackState.ACTIVE, track(state, old, OTHER));
            }
        }
    }

    private static void motionFifo() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG)) {
            FakeBackend.Gate read = new FakeBackend.Gate();
            f.backend.readGate = read;
            try {
                Future<?> inFlight = f.engine.readAxes();
                read.awaitEntered();
                AtomicReference<Future<java.util.Optional<Accepted>>> first = new AtomicReference<>();
                CountDownLatch published = new CountDownLatch(1);
                Thread submitter = new Thread(() -> {
                    first.set(f.engine.submitLegacyMotion(java.util.Optional.of(single(OTHER, 100))));
                    published.countDown();
                });
                submitter.setDaemon(true);
                submitter.start();
                await(published);
                Future<Boolean> stop = f.engine.stopLegacyMotion();
                Future<java.util.Optional<Accepted>> second = f.engine.submitLegacyMotion(java.util.Optional.of(single(LED, 100)));
                CHECK.eq(3, f.engine.pendingRequests());
                read.open();
                get(inFlight);
                Accepted a = get(first.get()).get(), b = get(second).get();
                CHECK.yes(get(stop));
                CHECK.yes(a.acceptanceOrder < b.acceptanceOrder);
                Snapshot state = settle(f.engine);
                CHECK.eq(TrackState.CANCELLED, track(state, a, OTHER));
                CHECK.eq(TrackState.ACTIVE, track(state, b, LED));
                CHECK.eq(b.actionId, state.latestLegacyMotionId);
            } finally { read.open(); }
        }
    }

    private static void queueFull() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG)) {
            Accepted latest = motion(f, single(LED, 100));
            Accepted idle = f.idle("{}");
            Snapshot before = settle(f.engine);
            FakeBackend.Gate gate = new FakeBackend.Gate();
            f.backend.readGate = gate;
            try {
                Future<?> read = f.engine.readAxes();
                gate.awaitEntered();
                List<Future<Snapshot>> queued = new ArrayList<Future<Snapshot>>();
                for (int i = 0; i < ActionEngine.MAX_PENDING_REQUESTS; i++) queued.add(f.engine.snapshot());
                CHECK.eq(16, f.engine.pendingRequests());
                CHECK.failure(Code.RESOURCE_LIMIT, f.engine.stopLegacyPose(f.catalog));
                CHECK.failure(Code.RESOURCE_LIMIT, f.engine.stopLegacyMotion());
                CHECK.failure(Code.RESOURCE_LIMIT, f.engine.stopLegacyIdle());
                CHECK.failure(Code.RESOURCE_LIMIT, f.engine.startLegacyIdle(f.adapter.parseIdle("{}")));
                CHECK.failure(Code.RESOURCE_LIMIT, f.engine.readLegacyAxes(f.catalog));
                gate.open();
                get(read);
                for (Future<?> entry : queued) get(entry);
                Snapshot after = settle(f.engine);
                CHECK.eq(before.eventCount, after.eventCount);
                CHECK.eq(before.nextIdlePose, after.nextIdlePose);
                CHECK.eq(before.nextIdleNanos, after.nextIdleNanos);
                CHECK.eq(latest.actionId, after.latestLegacyMotionId);
                CHECK.eq(TrackState.ACTIVE, track(after, latest, LED));
                CHECK.eq(TrackState.ACTIVE, track(after, idle, DOG_ELBOW));
                CHECK.eq(3, f.backend.calls().size());
            } finally { gate.open(); }
        }
    }

    private static List<ChannelId> ordered(Map<ChannelId, Short> axes) {
        List<ChannelId> ids = new ArrayList<ChannelId>(axes.keySet());
        ids.sort(Comparator.comparingInt(ChannelId::getId));
        return ids;
    }

    private static JSONObject oldJson(RobotType type, Map<ChannelId, Short> axes) {
        Map<Byte, Short> bytes = new LinkedHashMap<Byte, Short>();
        for (Map.Entry<ChannelId, Short> entry : axes.entrySet()) {
            bytes.put((byte) entry.getKey().getId(), entry.getValue());
        }
        switch (type) {
        case SOTA: return ServoConverter_Sota.mapToJson(bytes);
        case COMMU: return ServoConverter_CommU.mapToJson(bytes);
        default: return ServoConverter_Dog.mapToJson(bytes);
        }
    }

    private static void rawAndJson() throws Exception {
        for (RobotType type : RobotType.values()) {
            try (Fixture f = new Fixture(type)) {
                JSONObject json = get(f.engine.readLegacyAxes(f.catalog));
                JSONObject expected = oldJson(type, f.axes);
                CHECK.eq(expected.keySet(), json.keySet());
                boolean differentFromRoundTrip = false;
                for (String field : expected.keySet()) {
                    CHECK.eq(expected.get(field), json.get(field));
                    CHECK.yes(json.get(field) instanceof Integer);
                    ChannelCatalog.Channel axis = f.catalog.requireChannel(Kind.SERVO, field);
                    if (f.catalog.toLegacyRaw(axis, json.getInt(field)) != f.axes.get(axis.getId())) {
                        differentFromRoundTrip = true;
                    }
                }
                CHECK.yes(differentFromRoundTrip);
                get(f.engine.stopLegacyPose(f.catalog));
                List<FakeBackend.Call> calls = f.backend.calls();
                CHECK.eq(f.axes.size() + 2, calls.size());
                CHECK.eq(null, calls.get(0).channel);
                CHECK.eq(null, calls.get(1).channel);
                int i = 2;
                for (ChannelId id : ordered(f.axes)) {
                    FakeBackend.Call call = calls.get(i++);
                    CHECK.eq(id, call.channel);
                    CHECK.eq(f.axes.get(id), call.value);
                    CHECK.eq(100, call.msec);
                    CHECK.eq(calls.get(0).thread, call.thread);
                }
            }
        }
    }

    private static void badAxes() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG)) {
            Map<ChannelId, Short> complete = f.axes;
            List<Map<ChannelId, Short>> cases = new ArrayList<>();
            cases.add(null);
            cases.add(Collections.emptyMap());
            Map<ChannelId, Short> missing = new LinkedHashMap<>(complete);
            missing.remove(DOG_ELBOW);
            cases.add(missing);
            Map<ChannelId, Short> extra = new LinkedHashMap<>(complete);
            extra.put(OTHER, (short) 13);
            cases.add(extra);
            Map<ChannelId, Short> wrong = new LinkedHashMap<>(missing);
            wrong.put(OTHER, (short) 13);
            cases.add(wrong);
            Map<ChannelId, Short> led = new LinkedHashMap<>(missing);
            led.put(new ChannelId(Kind.LED, DOG_ELBOW.getId()), (short) 13);
            cases.add(led);
            Map<ChannelId, Short> missingValue = new LinkedHashMap<>(complete);
            missingValue.put(DOG_ELBOW, null);
            cases.add(missingValue);
            cases.add(complete);
            int reads = 0;
            for (Map<ChannelId, Short> axes : cases) {
                f.axes = axes;
                f.backend.failRead = axes == complete;
                Accepted old = get(f.engine.submit(single(DOG_ELBOW, 40)));
                CHECK.failure(Code.INTERNAL_ERROR, f.engine.stopLegacyPose(f.catalog));
                CHECK.failure(Code.INTERNAL_ERROR, f.engine.readLegacyAxes(f.catalog));
                CHECK.eq(TrackState.CANCELLED, track(settle(f.engine), old, DOG_ELBOW));
                CHECK.eq(reads += 2, f.backend.calls().size());
            }
            f.advance(500);
            CHECK.eq(0, settle(f.engine).eventCount);
            CHECK.eq(reads, f.backend.calls().size());
        }
    }

    private static void holdStates() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG)) {
            Accepted mixed = get(f.engine.submit(action(steps(OTHER, 1, 100, 10, 32), steps(LED, 1, 100, 10, 33))));
            Accepted partial = motion(f, action(steps(DOG_ELBOW, 1, 0, 10, 31), steps(SECOND, 1, 100, 10, 32)));
            settle(f.engine);
            f.advance(10);
            settle(f.engine);
            Map<ChannelId, Short> original = new LinkedHashMap<>(f.axes);
            FakeBackend.Gate send = new FakeBackend.Gate();
            f.backend.sendGate = send;
            try {
                Future<Void> stopped = f.engine.stopLegacyPose(f.catalog);
                send.awaitEntered();
                f.axes.clear();
                send.open();
                get(stopped);
                Snapshot state = settle(f.engine);
                CHECK.eq(TrackState.CANCELLED, track(state, mixed, OTHER));
                CHECK.eq(TrackState.ACTIVE, track(state, mixed, LED));
                CHECK.eq(TrackState.COMPLETED, track(state, partial, DOG_ELBOW));
                CHECK.eq(TrackState.CANCELLED, track(state, partial, SECOND));
                CHECK.eq(Outcome.PARTIALLY_COMPLETED, state.actions.get(partial.actionId).outcome);
                CHECK.eq(2, state.eventCount);
                List<FakeBackend.Call> calls = f.backend.calls();
                int index = 2;
                for (ChannelId axis : ordered(original)) CHECK.eq(original.get(axis), calls.get(index++).value);
                f.advance(90);
                settle(f.engine);
                CHECK.eq(LED, f.backend.calls().get(index).channel);
                CHECK.eq(index + 1, f.backend.calls().size());
                f.advance(10);
                CHECK.eq(Outcome.PARTIALLY_COMPLETED, settle(f.engine).actions.get(mixed.actionId).outcome);
            } finally { send.open(); }
        }
    }

    private static void holdFailures() throws Exception {
        Logger logger = Logger.getLogger(ActionEngine.class.getName());
        boolean parents = logger.getUseParentHandlers();
        try (Fixture f = new Fixture(RobotType.DOG)) {
            List<ChannelId> axes = ordered(f.axes);
            for (int i : new int[] {0, 2, axes.size() - 1}) {
                ChannelId failed = axes.get(i);
                CountDownLatch logged = new CountDownLatch(1);
                AtomicReference<String> message = new AtomicReference<>();
                Handler handler = new Handler() {
                    @Override public void publish(LogRecord record) {
                        if (record.getMessage().startsWith("stop_pose hold aborted")) {
                            message.set(record.getMessage());
                            logged.countDown();
                        }
                    }
                    @Override public void flush() { }
                    @Override public void close() { }
                };
                logger.setUseParentHandlers(false);
                logger.setLevel(Level.WARNING);
                logger.addHandler(handler);
                try {
                    Accepted old = get(f.engine.submit(single(OTHER, 100)));
                    int before = f.backend.calls().size();
                    f.backend.failValue = f.axes.get(failed);
                    CHECK.failure(Code.INTERNAL_ERROR, f.engine.stopLegacyPose(f.catalog));
                    CHECK.eq(before + 2 + i, f.backend.calls().size());
                    CHECK.eq(failed, f.backend.calls().get(before + 1 + i).channel);
                    CHECK.eq(TrackState.CANCELLED, track(settle(f.engine), old, OTHER));
                    await(logged);
                    CHECK.yes(message.get().contains("sent=" + axes.subList(0, i) + " axis=" + failed));
                } finally {
                    logger.removeHandler(handler);
                    logger.setLevel(Level.OFF);
                    logger.setUseParentHandlers(parents);
                }
            }
            f.advance(200);
            CHECK.eq(0, settle(f.engine).eventCount);
        }
    }

    private static void holdFifo() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG)) {
            Accepted led = get(f.engine.submit(single(LED, 10)));
            FakeBackend.Gate send = new FakeBackend.Gate();
            f.backend.sendGate = send;
            try {
                Future<Void> stopped = f.engine.stopLegacyPose(f.catalog);
                send.awaitEntered();
                Future<Accepted> after = f.engine.submit(single(DOG_ELBOW, 0));
                f.advance(30);
                CHECK.eq(false, stopped.isDone());
                CHECK.eq(false, after.isDone());
                send.open();
                get(stopped);
                Accepted later = get(after);
                CHECK.eq(30 * MS, later.startNanos);
                CHECK.eq(Outcome.FAILED, settle(f.engine).actions.get(led.actionId).outcome);
                List<FakeBackend.Call> calls = f.backend.calls();
                CHECK.eq(f.axes.size() + 2, calls.size());
                CHECK.eq(100, calls.get(calls.size() - 2).msec);
                CHECK.eq(11, calls.get(calls.size() - 1).msec);
            } finally { send.open(); }
        }
    }

    private static void closeRead() throws Exception {
        for (int mode = 0; mode < 3; mode++) {
            try (Fixture f = new Fixture(RobotType.DOG)) {
                Accepted old = get(f.engine.submit(single(DOG_ELBOW, 100)));
                FakeBackend.Gate io = new FakeBackend.Gate();
                try {
                    Future<?> earlier = null;
                    if (mode == 0) {
                        f.backend.readGate = io;
                        earlier = f.engine.readAxes();
                        io.awaitEntered();
                    } else if (mode == 1) {
                        io = f.clock.pause("permitBackend", 1, "").gate;
                    } else {
                        f.backend.readGate = io;
                    }
                    Future<Void> stopped = f.engine.stopLegacyPose(f.catalog);
                    io.awaitEntered();
                    closeWhileBlocked(f.engine);
                    CHECK.failure(Code.ENGINE_UNAVAILABLE, stopped);
                    if (earlier != null) CHECK.failure(Code.ENGINE_UNAVAILABLE, earlier);
                    CHECK.eq(false, f.engine.termination().isDone());
                    CHECK.eq(mode == 1 ? 0 : 1, f.backend.calls().size());
                    io.open();
                    Snapshot finalState = get(f.engine.termination());
                    CHECK.eq(TrackState.CANCELLED, track(finalState, old, DOG_ELBOW));
                    CHECK.eq(0, finalState.eventCount);
                    CHECK.eq(mode == 1 ? 0 : 1, f.backend.calls().size());
                } finally { io.open(); }
            }
        }
    }

    private static void closeSends() throws Exception {
        for (boolean entered : new boolean[] {false, true}) {
            for (int i = 0; i < 5; i++) {
                try (Fixture f = new Fixture(RobotType.DOG)) {
                    Accepted old = get(f.engine.submit(single(DOG_ELBOW, 500)));
                    Pause before = f.clock.pause("permitBackend", i + 2, "");
                    FakeBackend.Gate send = new FakeBackend.Gate();
                    try {
                        Future<Void> stopped = f.engine.stopLegacyPose(f.catalog);
                        before.gate.awaitEntered();
                        if (entered) {
                            f.backend.sendGate = send;
                            before.gate.open();
                            send.awaitEntered();
                        }
                        Future<?> queued = f.engine.submit(single(OTHER, 0));
                        closeWhileBlocked(f.engine);
                        CHECK.failure(Code.ENGINE_UNAVAILABLE, stopped);
                        CHECK.failure(Code.ENGINE_UNAVAILABLE, queued);
                        CHECK.eq(false, f.engine.termination().isDone());
                        int calls = i + (entered ? 2 : 1);
                        CHECK.eq(calls, f.backend.calls().size());
                        before.gate.open();
                        send.open();
                        Snapshot end = get(f.engine.termination());
                        CHECK.eq(TrackState.CANCELLED, track(end, old, DOG_ELBOW));
                        CHECK.eq(calls, f.backend.calls().size());
                    } finally { before.gate.open(); send.open(); }
                }
            }
        }
    }

    private static void closeResult() throws Exception {
        for (boolean committed : new boolean[] {false, true}) {
            try (Fixture f = new Fixture(RobotType.DOG)) {
                Pause before = f.clock.pause("holdLegacyServos", 1, "permitBackend");
                try {
                    Future<Void> stopped = f.engine.stopLegacyPose(f.catalog);
                    before.gate.awaitEntered();
                    CHECK.eq(f.axes.size() + 1, f.backend.calls().size());
                    if (committed) {
                        before.gate.open();
                        CHECK.eq(null, get(stopped));
                    }
                    closeWhileBlocked(f.engine);
                    if (committed) CHECK.eq(null, get(stopped));
                    else CHECK.failure(Code.ENGINE_UNAVAILABLE, stopped);
                    before.gate.open();
                    get(f.engine.termination());
                    f.engine.close();
                    f.advance(10000);
                    CHECK.failure(Code.ENGINE_UNAVAILABLE, f.engine.stopLegacyPose(f.catalog));
                    CHECK.failure(Code.ENGINE_UNAVAILABLE, f.engine.stopLegacyMotion());
                    CHECK.failure(Code.ENGINE_UNAVAILABLE, f.engine.stopLegacyIdle());
                    CHECK.failure(Code.ENGINE_UNAVAILABLE, f.engine.startLegacyIdle(f.adapter.parseIdle("{}")));
                    CHECK.failure(Code.ENGINE_UNAVAILABLE, f.engine.readLegacyAxes(f.catalog));
                    CHECK.eq(f.axes.size() + 1, f.backend.calls().size());
                } finally { before.gate.open(); }
            }
        }
    }

    private static void closeLegacyRead() throws Exception {
        for (boolean entered : new boolean[] {false, true}) {
            try (Fixture f = new Fixture(RobotType.COMMU)) {
                FakeBackend.Gate io = entered ? new FakeBackend.Gate() : f.clock.pause("permitBackend", 1, "").gate;
                if (entered) f.backend.readGate = io;
                try {
                    Future<JSONObject> read = f.engine.readLegacyAxes(f.catalog);
                    io.awaitEntered();
                    closeWhileBlocked(f.engine);
                    CHECK.failure(Code.ENGINE_UNAVAILABLE, read);
                    CHECK.eq(false, f.engine.termination().isDone());
                    io.open();
                    get(f.engine.termination());
                    CHECK.eq(entered ? 1 : 0, f.backend.calls().size());
                } finally { io.open(); }
            }
        }
    }
}
