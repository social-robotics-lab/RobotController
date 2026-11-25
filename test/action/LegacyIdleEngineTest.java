package action;

import action.ActionEngine.Accepted;
import action.ActionEngine.ActionView;
import action.ActionEngine.Code;
import action.ActionEngine.Outcome;
import action.ActionEngine.Snapshot;
import action.ActionEngine.TrackState;
import action.ChannelCatalog.RobotType;
import action.ChannelId.Kind;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import static action.LegacyEngineTestSupport.*;

public final class LegacyIdleEngineTest {
    private static final Checks CHECK = new Checks();
    private static final ChannelId EXTRA = new ChannelId(Kind.SERVO, 201);
    private static final String FAST = "{\"Speed\":10,\"Pause\":40}";

    public static void main(String[] args) throws Exception {
        Logger.getLogger(ActionEngine.class.getName()).setLevel(Level.OFF);
        CHECK.group("alternating poses, exact period and no late cycle catch-up", LegacyIdleEngineTest::cadence);
        CHECK.group("ordinary replacement, Idle replacement, restart and source-aware stop", LegacyIdleEngineTest::ownership);
        CHECK.group("stop_pose retains generator and later Idle can move again", LegacyIdleEngineTest::stopPose);
        CHECK.group("Idle errors use ordinary Action failure semantics", LegacyIdleEngineTest::failures);
        CHECK.group("repeated start/stop stays bounded and invalid options leave state alone", LegacyIdleEngineTest::bounded);
        CHECK.group("due cycle and stop follow request/event alternation", LegacyIdleEngineTest::fairness);
        CHECK.group("4096 includes the cycle; failed restart and initial admission are atomic", LegacyIdleEngineTest::capacity);
        CHECK.group("restart accounts for old cycle, Idle cancellation and ordinary replacement once", LegacyIdleEngineTest::replacementCapacity);
        CHECK.group("capacity deferral retains index/ownership and reuses one cycle slot", LegacyIdleEngineTest::defer);
        CHECK.group("schedule time, retry time, event order and acceptance order overflow", LegacyIdleEngineTest::overflow);
        CHECK.group("close wins before Idle restart/cycle commit; committed results survive", LegacyIdleEngineTest::closeRaces);
        CHECK.group("blocked and throwing Idle audit Handler cannot delay close or termination", LegacyIdleEngineTest::audit);
        CHECK.done("LEGACY IDLE ENGINE TESTS");
    }

    private static void next(Snapshot snapshot, long dueMsec, int pose) {
        CHECK.eq(dueMsec * MS, snapshot.nextIdleNanos);
        CHECK.eq(pose, snapshot.nextIdlePose);
    }

    private static TrackState track(Snapshot state, Accepted run, ChannelId channel) {
        return state.actions.get(run.actionId).tracks.get(channel);
    }

    private static void calls(Fixture f, int offset, ActionDefinition pose, long atMsec) {
        List<FakeBackend.Call> sent = f.backend.calls();
        for (int i = 0; i < pose.getTracks().size(); i++) {
            TrackDefinition track = pose.getTracks().get(i);
            ScheduledStep step = track.getSteps().get(0);
            FakeBackend.Call call = sent.get(offset + i);
            CHECK.eq(track.getChannel(), call.channel);
            CHECK.eq(step.getValue(), call.value);
            CHECK.eq(step.getDurationMsec(), call.msec);
            CHECK.eq(atMsec * MS, call.time);
        }
    }

    private static void cadence() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG)) {
            LegacyIdleDefinition definition = f.adapter.parseIdle(FAST);
            Accepted first = f.idle(FAST);
            Snapshot state = settle(f.engine);
            CHECK.eq(0L, first.startNanos);
            CHECK.eq(3, state.eventCount);
            next(state, 140, 1);
            calls(f, 0, definition.pose(0), 0);
            f.advance(100);
            state = settle(f.engine);
            CHECK.eq(Outcome.COMPLETED, state.actions.get(first.actionId).outcome);
            CHECK.eq(1, state.eventCount);
            f.advance(39);
            settle(f.engine);
            CHECK.eq(2, f.backend.calls().size());
            f.advance(1);
            next(settle(f.engine), 280, 0);
            calls(f, 2, definition.pose(1), 140);
            f.advance(140);
            next(settle(f.engine), 420, 1);
            calls(f, 4, definition.pose(0), 280);
            f.advance(850);
            state = settle(f.engine);
            next(state, 1270, 0);
            CHECK.eq(4, state.actions.size());
            CHECK.eq(8, f.backend.calls().size());
            calls(f, 6, definition.pose(1), 1130);
            f.advance(139);
            settle(f.engine);
            CHECK.eq(8, f.backend.calls().size());
            f.advance(1);
            next(settle(f.engine), 1410, 1);
            calls(f, 8, definition.pose(0), 1270);
        }
    }

    private static void ownership() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG)) {
            Accepted motion = get(f.engine.submitLegacyMotion(Optional.of(single(LED, 6000)))).get();
            Accepted old = get(f.engine.submit(single(DOG_ELBOW, 2500)));
            Accepted idle = f.idle("{}");
            CHECK.eq(TrackState.REPLACED, track(settle(f.engine), old, DOG_ELBOW));
            Accepted ordinary = get(f.engine.submit(single(DOG_ELBOW, 2500)));
            CHECK.eq(TrackState.REPLACED, track(settle(f.engine), idle, DOG_ELBOW));
            f.advance(2000);
            Snapshot state = settle(f.engine);
            CHECK.eq(TrackState.REPLACED, track(state, ordinary, DOG_ELBOW));
            next(state, 4000, 0);
            ActionView second = state.actions.values().stream().filter(view -> view.startNanos == 2000 * MS)
                .findFirst().get();
            f.advance(10);
            Accepted restart = f.idle(FAST);
            state = settle(f.engine);
            CHECK.eq(motion.actionId, state.latestLegacyMotionId);
            CHECK.eq(TrackState.ACTIVE, track(state, motion, LED));
            CHECK.eq(TrackState.CANCELLED, state.actions.get(second.actionId).tracks.get(DOG_ELBOW));
            calls(f, 4, f.adapter.parseIdle(FAST).pose(0), 2010);
            next(state, 2150, 1);
            Accepted replacement = get(f.engine.submit(single(DOG_ELBOW, 5000)));
            CHECK.yes(get(f.engine.stopLegacyIdle()));
            CHECK.eq(false, get(f.engine.stopLegacyIdle()));
            state = settle(f.engine);
            CHECK.eq(null, state.nextIdleNanos);
            CHECK.eq(4, state.eventCount);
            CHECK.eq(TrackState.ACTIVE, track(state, replacement, DOG_ELBOW));
            CHECK.eq(TrackState.REPLACED, track(state, restart, DOG_ELBOW));
            CHECK.yes(state.actions.get(restart.actionId).tracks.containsValue(TrackState.CANCELLED));
            f.advance(2000);
            settle(f.engine);
            CHECK.eq(6, f.backend.calls().size());
        }
    }

    private static void stopPose() throws Exception {
        try (Fixture f = new Fixture(RobotType.COMMU)) {
            Accepted idle = f.idle(FAST);
            get(f.engine.stopLegacyPose(f.catalog));
            Snapshot state = settle(f.engine);
            CHECK.yes(state.actions.get(idle.actionId).tracks.values().stream().allMatch(value -> value == TrackState.CANCELLED));
            CHECK.eq(1, state.eventCount);
            next(state, 140, 1);
            int count = f.backend.calls().size();
            f.advance(140);
            next(settle(f.engine), 280, 0);
            CHECK.eq(count + 2, f.backend.calls().size());
            calls(f, count, f.adapter.parseIdle(FAST).pose(1), 140);
        }
    }

    private static void failures() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG)) {
            f.backend.failValue = f.adapter.parseIdle(FAST).pose(0).getTracks().get(0).getSteps().get(0).getValue();
            Accepted other = get(f.engine.submit(single(LED, 1000)));
            Accepted idle = f.idle(FAST);
            Snapshot state = settle(f.engine);
            CHECK.eq(Outcome.FAILED, state.actions.get(idle.actionId).outcome);
            CHECK.eq(TrackState.ACTIVE, track(state, other, LED));
            CHECK.eq(1, f.backend.calls().size());
            next(state, 140, 1);
            f.backend.failValue = null;
            f.advance(140);
            next(settle(f.engine), 280, 0);
            calls(f, 1, f.adapter.parseIdle(FAST).pose(1), 140);
        }
    }

    private static void bounded() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG)) {
            CHECK.eq(false, get(f.engine.stopLegacyIdle()));
            Accepted old = f.idle("{}");
            try { f.engine.startLegacyIdle(f.adapter.parseIdle("{\"Speed\":false}")); throw new AssertionError("Invalid restart"); }
            catch (ActionValidationException ex) { CHECK.eq(ActionValidationException.Code.INVALID_REQUEST, ex.getCode()); }
            Snapshot state = settle(f.engine);
            CHECK.eq(TrackState.ACTIVE, track(state, old, DOG_ELBOW));
            next(state, 2000, 1);
            for (int i = 0; i < 140; i++) {
                f.idle(FAST);
                CHECK.eq(3, settle(f.engine).eventCount);
                CHECK.yes(get(f.engine.stopLegacyIdle()));
                CHECK.eq(0, settle(f.engine).eventCount);
            }
            state = settle(f.engine);
            CHECK.eq(ActionEngine.MAX_HISTORY, state.historyCount);
            CHECK.eq(null, state.nextIdlePose);
            int count = f.backend.calls().size();
            f.advance(60000);
            CHECK.eq(0, settle(f.engine).historyCount);
            CHECK.eq(count, f.backend.calls().size());
        }
    }

    private static void fairness() throws Exception {
        for (boolean requestFirst : new boolean[] {false, true}) {
            try (Fixture f = new Fixture(RobotType.DOG)) {
                f.idle("{}");
                f.advance(1000);
                settle(f.engine);
                FakeBackend.Gate gate = new FakeBackend.Gate();
                try {
                    if (requestFirst) {
                        f.backend.sendGate = gate;
                        get(f.engine.submit(single(EXTRA, 500)));
                        f.advance(500);
                    } else {
                        f.backend.readGate = gate;
                        f.engine.readAxes();
                    }
                    gate.awaitEntered();
                    Future<Boolean> stop = f.engine.stopLegacyIdle();
                    int before = f.backend.calls().size();
                    f.advance(requestFirst ? 500 : 1000);
                    gate.open();
                    CHECK.yes(get(stop));
                    Snapshot state = settle(f.engine);
                    CHECK.eq(null, state.nextIdleNanos);
                    CHECK.eq(requestFirst ? 0L : 1L,
                        state.actions.values().stream().filter(run -> run.startNanos == 2000 * MS).count());
                    CHECK.eq(before, f.backend.calls().size());
                } finally { gate.open(); }
            }
        }
    }

    private static void capacity() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG)) {
            Accepted fill = get(f.engine.submit(filler(OTHER, 4092)));
            CHECK.failure(Code.RESOURCE_LIMIT, f.engine.startLegacyIdle(f.adapter.parseIdle("{}")));
            Snapshot state = settle(f.engine);
            CHECK.eq(null, state.nextIdleNanos);
            CHECK.eq(4092, state.eventCount);
            CHECK.eq(TrackState.ACTIVE, track(state, fill, OTHER));
            get(f.engine.submit(filler(OTHER, 4091)));
            Accepted idle = f.idle("{}");
            CHECK.eq(4094, settle(f.engine).eventCount);
            Accepted extra = get(f.engine.submit(single(EXTRA, 8000)));
            CHECK.eq(4096, settle(f.engine).eventCount);
            CHECK.failure(Code.RESOURCE_LIMIT, f.engine.submit(single(LED, 9000)));
            CHECK.failure(Code.RESOURCE_LIMIT, f.engine.startLegacyIdle(f.adapter.parseIdle(FAST)));
            state = settle(f.engine);
            CHECK.eq(4096, state.eventCount);
            CHECK.eq(TrackState.ACTIVE, track(state, idle, DOG_ELBOW));
            CHECK.eq(TrackState.ACTIVE, track(state, extra, EXTRA));
            CHECK.eq(2, f.backend.calls().size());
            next(state, 2000, 1);
            CHECK.yes(get(f.engine.cancel(extra.actionId)));
            f.idle(FAST);
            state = settle(f.engine);
            CHECK.eq(4094, state.eventCount);
            CHECK.eq(TrackState.CANCELLED, track(state, idle, DOG_ELBOW));
            next(state, 140, 1);
        }
    }

    private static void replacementCapacity() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG)) {
            get(f.engine.submit(filler(OTHER, 4091)));
            Accepted idle = f.idle("{}");
            Accepted ordinary = get(f.engine.submit(filler(DOG_ELBOW, 3)));
            CHECK.eq(4096, settle(f.engine).eventCount);
            Accepted restart = f.idle(FAST);
            Snapshot state = settle(f.engine);
            CHECK.eq(4094, state.eventCount);
            CHECK.eq(TrackState.ACTIVE, track(state, restart, DOG_ELBOW));
            CHECK.eq(TrackState.REPLACED, track(state, idle, DOG_ELBOW));
            CHECK.yes(state.actions.get(idle.actionId).tracks.containsValue(TrackState.CANCELLED));
            CHECK.eq(TrackState.REPLACED, track(state, ordinary, DOG_ELBOW));
            next(state, 140, 1);
        }
    }

    private static void defer() throws Exception {
        try (Fixture f = new Fixture(RobotType.DOG)) {
            f.idle("{}");
            f.advance(1000);
            settle(f.engine);
            Accepted overlapping = get(f.engine.submit(single(DOG_ELBOW, 9000)));
            Accepted fill = get(f.engine.submit(filler(OTHER, 4093)));
            CHECK.eq(4096, settle(f.engine).eventCount);
            f.advance(1300);
            Snapshot state = settle(f.engine);
            CHECK.eq(4096, state.eventCount);
            next(state, 4300, 1);
            CHECK.eq(2, f.backend.calls().size());
            CHECK.eq(TrackState.ACTIVE, track(state, overlapping, DOG_ELBOW));
            CHECK.eq(TrackState.ACTIVE, track(state, fill, OTHER));
            CHECK.yes(get(f.engine.cancel(fill.actionId)));
            f.advance(2000);
            state = settle(f.engine);
            next(state, 6300, 0);
            CHECK.eq(3, state.eventCount);
            CHECK.eq(TrackState.REPLACED, track(state, overlapping, DOG_ELBOW));
            calls(f, 2, f.adapter.parseIdle("{}").pose(1), 4300);
        }
    }

    private static void overflow() throws Exception {
        String options = "{\"Speed\":1000,\"Pause\":10}";
        try (Fixture f = new Fixture(RobotType.DOG)) {
            f.clock.time.advanceNanos(Long.MAX_VALUE - 17 * MS);
            Accepted other = get(f.engine.submit(action(steps(LED, 1, 14, 1, 30))));
            f.idle(options);
            f.advance(11);
            Snapshot state = settle(f.engine);
            CHECK.eq(null, state.nextIdleNanos);
            CHECK.eq(TrackState.ACTIVE, track(state, other, LED));
            CHECK.eq(2, f.backend.calls().size());
            CHECK.failure(Code.RESOURCE_LIMIT, f.engine.startLegacyIdle(f.adapter.parseIdle(options)));
            f.advance(3);
            settle(f.engine);
            CHECK.eq(LED, f.backend.calls().get(2).channel);
        }
        for (String counter : new String[] {"eventOrder", "acceptanceOrder"}) {
            try (Fixture f = new Fixture(RobotType.DOG)) {
                Accepted old = f.idle("{}");
                setCounterWhileBlocked(f, counter, Long.MAX_VALUE);
                CHECK.failure(Code.RESOURCE_LIMIT, f.engine.startLegacyIdle(f.adapter.parseIdle(FAST)));
                Snapshot state = settle(f.engine);
                next(state, 2000, 1);
                CHECK.eq(TrackState.ACTIVE, track(state, old, DOG_ELBOW));
                f.advance(2000);
                CHECK.eq(null, settle(f.engine).nextIdleNanos);
            }
        }
        try (Fixture f = new Fixture(RobotType.DOG)) {
            f.idle("{}");
            f.advance(1000);
            settle(f.engine);
            Accepted fill = get(f.engine.submit(filler(OTHER, 4095)));
            setCounterWhileBlocked(f, "eventOrder", Long.MAX_VALUE);
            f.advance(1000);
            Snapshot state = settle(f.engine);
            CHECK.eq(null, state.nextIdleNanos);
            CHECK.eq(4095, state.eventCount);
            CHECK.eq(TrackState.ACTIVE, track(state, fill, OTHER));
        }
        // Keep every filler event later than the due Idle cycle so deferral
        // is required, then place the next period beyond the clock range.
        try (Fixture f = new Fixture(RobotType.DOG)) {
            f.clock.time.advanceNanos(Long.MAX_VALUE - 8000 * MS);
            f.idle("{\"Speed\":1000,\"Pause\":4999}");
            f.advance(1);
            settle(f.engine);
            Accepted fill = get(f.engine.submit(action(steps(OTHER, 2046, 5000, 1, 12),
                steps(EXTRA, 2047, 5000, 1, 13))));
            CHECK.eq(4096, settle(f.engine).eventCount);
            f.advance(4999);
            Snapshot state = settle(f.engine);
            CHECK.eq(null, state.nextIdleNanos);
            CHECK.eq(4095, state.eventCount);
            CHECK.eq(TrackState.ACTIVE, track(state, fill, OTHER));
            CHECK.eq(2, f.backend.calls().size());
        }
    }

    private static void setCounterWhileBlocked(Fixture f, String counter, long value) throws Exception {
        FakeBackend.Gate gate = new FakeBackend.Gate();
        f.backend.readGate = gate;
        try {
            Future<?> read = f.engine.readAxes();
            gate.awaitEntered();
            setOrder(f.engine, counter, value);
            gate.open();
            get(read);
        } finally { gate.open(); }
    }

    private static void closeRaces() throws Exception {
        for (boolean committed : new boolean[] {false, true}) {
            try (Fixture f = new Fixture(RobotType.DOG)) {
                f.idle("{}");
                f.advance(1000);
                settle(f.engine);
                Pause pause = committed ? f.clock.pause("dispatch", 1, "dispatchIdle")
                    : f.clock.pause("dispatchIdle", 1, "");
                try {
                    f.advance(1000);
                    pause.gate.awaitEntered();
                    Future<?> stop = f.engine.stopLegacyIdle();
                    closeWhileBlocked(f.engine);
                    CHECK.failure(Code.ENGINE_UNAVAILABLE, stop);
                    pause.gate.open();
                    Snapshot state = get(f.engine.termination());
                    CHECK.eq(committed ? 2 : 1, state.actions.size());
                    CHECK.eq(0, state.eventCount);
                    CHECK.eq(null, state.nextIdleNanos);
                    CHECK.eq(2, f.backend.calls().size());
                } finally { pause.gate.open(); }
            }
        }
        for (boolean committed : new boolean[] {false, true}) {
            try (Fixture f = new Fixture(RobotType.DOG)) {
                Accepted old = f.idle("{}");
                FakeBackend.Gate gate = new FakeBackend.Gate();
                try {
                    if (committed) {
                        gate = f.clock.pause("dispatch", 1, "dispatchIdle").gate;
                    } else {
                        f.backend.readGate = gate;
                        f.engine.readAxes();
                        gate.awaitEntered();
                    }
                    Future<Accepted> restart = f.engine.startLegacyIdle(f.adapter.parseIdle(FAST));
                    gate.awaitEntered();
                    Accepted next = committed ? get(restart) : null;
                    closeWhileBlocked(f.engine);
                    if (committed) CHECK.eq(next.actionId, get(restart).actionId);
                    else CHECK.failure(Code.ENGINE_UNAVAILABLE, restart);
                    gate.open();
                    Snapshot state = get(f.engine.termination());
                    CHECK.eq(committed ? 2 : 1, state.actions.size());
                    CHECK.eq(TrackState.CANCELLED, track(state, old, DOG_ELBOW));
                    CHECK.eq(null, state.nextIdleNanos);
                    CHECK.eq(committed ? 2 : 3, f.backend.calls().size());
                } finally { gate.open(); }
            }
        }
    }

    private static void audit() throws Exception {
        Logger logger = Logger.getLogger(ActionEngine.class.getName());
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1), failed = new CountDownLatch(1);
        boolean parents = logger.getUseParentHandlers();
        Handler handler = new Handler() {
            @Override public void publish(LogRecord record) {
                if (!record.getMessage().startsWith("accepted action=")) return;
                entered.countDown();
                try { await(release); }
                catch (Exception ex) { throw new AssertionError(ex); }
                finally { failed.countDown(); }
                throw new IllegalStateException("injected audit failure");
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        logger.setUseParentHandlers(false);
        logger.addHandler(handler);
        logger.setLevel(Level.FINE);
        try (Fixture f = new Fixture(RobotType.DOG)) {
            Future<Accepted> receipt = f.engine.startLegacyIdle(f.adapter.parseIdle("{}"));
            await(entered);
            Accepted accepted = get(receipt);
            CHECK.yes(get(f.engine.stopLegacyIdle()));
            closeWhileBlocked(f.engine);
            CHECK.eq(Outcome.INTERRUPTED, get(f.engine.termination()).actions.get(accepted.actionId).outcome);
            CHECK.eq(accepted.actionId, get(receipt).actionId);
        } finally {
            release.countDown();
            logger.removeHandler(handler);
            logger.setLevel(Level.OFF);
            logger.setUseParentHandlers(parents);
        }
        await(failed);
    }
}
