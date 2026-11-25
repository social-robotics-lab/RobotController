package action;

import action.ActionEngine.Accepted;
import action.ActionEngine.Code;
import action.ActionEngine.Outcome;
import action.ActionEngine.Snapshot;
import action.ActionEngine.TrackState;
import action.ChannelCatalog.RobotType;
import action.ChannelId.Kind;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

public final class LegacyMotionEngineTest {
    private static final ChannelId HEAD = new ChannelId(Kind.SERVO, 6);
    private static final ChannelId SHOULDER = new ChannelId(Kind.SERVO, 4);
    private static final ChannelId GREEN = new ChannelId(Kind.LED, 1);
    private static final LegacyMotionAdapter ADAPTER = new LegacyMotionAdapter(new ChannelCatalog(RobotType.SOTA));
    private static int groups;
    private static int checks;

    private interface Check { void run() throws Exception; }

    private static final class Fixture implements AutoCloseable {
        final FakeClock clock = new FakeClock();
        final FakeBackend backend = new FakeBackend(clock);
        final ActionEngine engine = new ActionEngine(backend, clock);

        Accepted motion(String json) throws Exception { return get(engine.submitLegacyMotion(ADAPTER.parseMotion(json))).get(); }
        Accepted pose(String json) throws Exception { return get(engine.submitLegacyPose(ADAPTER.parsePose(json))).get(); }
        Snapshot view() throws Exception {
            // Use the worker's own view of time after each snapshot and drain due work.
            for (int i = 0; i <= ActionEngine.MAX_EVENTS + 1; i++) {
                Snapshot snapshot = get(engine.snapshot());
                if (snapshot.nextEventNanos == null || snapshot.nextEventNanos > snapshot.nowNanos) return snapshot;
            }
            throw new AssertionError("Due events did not drain");
        }

        @Override public void close() {
            engine.close();
            try { get(engine.termination()); }
            catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Shutdown interrupted", ex);
            } catch (Exception ex) {
                throw new AssertionError("Worker did not terminate", ex);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        run("Pose and Motion share dispatch, gaps, logical and actual completion", LegacyMotionEngineTest::timeline);
        run("new Action and legacy Pose replace only their reserved Motion tracks", LegacyMotionEngineTest::partialReplacement);
        run("legacy Motion replaces new and old actions and suppresses their future steps", LegacyMotionEngineTest::motionReplaces);
        run("exact event capacity, atomic rejection and replacement credit", LegacyMotionEngineTest::capacity);
        run("absolute, relative and delayed-dispatch overflow leaves ownership unchanged", LegacyMotionEngineTest::overflow);
        run("latest Motion ID changes only on acceptance and survives history expiry", LegacyMotionEngineTest::latest);
        run("parallel submitters and reversed Future reads preserve commit order", LegacyMotionEngineTest::concurrent);
        run("full shared FIFO and close reject pending legacy requests", LegacyMotionEngineTest::fullAndClose);
        run("close preserves an already committed legacy receipt and stops future sends", LegacyMotionEngineTest::closeAfterCommit);
        System.out.println("ALL LEGACY ENGINE TESTS PASSED (" + groups + " groups, " + checks + " checks)");
    }

    private static void run(String name, Check test) throws Exception {
        test.run();
        groups++;
        System.out.println("PASS: " + name);
    }

    private static void equal(Object expected, Object actual) {
        checks++;
        if (!Objects.equals(expected, actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
    }

    private static <T> T get(Future<T> result) throws Exception { return result.get(5, TimeUnit.SECONDS); }

    private static void rejects(Code expected, Future<?> result) throws Exception {
        checks++;
        try { get(result); }
        catch (ExecutionException ex) {
            if (!(ex.getCause() instanceof ActionEngine.EngineException)
                    || ((ActionEngine.EngineException) ex.getCause()).getCode() != expected) {
                throw new AssertionError("Expected " + expected, ex);
            }
            return;
        }
        throw new AssertionError("Missing " + expected);
    }

    private static void rejectsInput(ActionValidationException.Code expected, Check invocation) throws Exception {
        checks++;
        try { invocation.run(); }
        catch (ActionValidationException ex) {
            if (ex.getCode() != expected) throw new AssertionError("Expected " + expected, ex);
            return;
        }
        throw new AssertionError("Missing " + expected);
    }

    private static String pose(int msec, String name, int value) {
        return "{\"Msec\":" + msec + ",\"ServoMap\":{\"" + name + "\":" + value + "}}";
    }

    private static String led(int msec, int value) {
        return "{\"Msec\":" + msec + ",\"LedMap\":{\"PWR_BTN_G\":" + value + "}}";
    }

    private static String gap(int msec) { return "{\"Msec\":" + msec + "}"; }
    private static String motion(String... poses) { return "[" + String.join(",", poses) + "]"; }

    private static ActionDefinition action(ChannelId channel, long offset, int msec, short raw) {
        TrackDefinition track = new TrackDefinition(channel,
            Collections.singletonList(new ScheduledStep(offset, msec, raw)), offset + msec);
        return new ActionDefinition(Collections.singletonList(track));
    }

    private static void send(Fixture f, int index, ChannelId channel, short raw, int msec, long millis) {
        FakeBackend.Call call = f.backend.calls().get(index);
        equal(channel, call.channel);
        equal(raw, call.value);
        equal(msec, call.msec);
        equal(millis * 1_000_000L, call.time);
    }

    private static void unchanged(Snapshot before, Snapshot after) {
        equal(before.latestLegacyMotionId, after.latestLegacyMotionId);
        equal(before.eventCount, after.eventCount);
        equal(before.nextEventNanos, after.nextEventNanos);
        equal(before.actions.keySet(), after.actions.keySet());
        for (ActionEngine.ActionView view : before.actions.values()) {
            ActionEngine.ActionView current = after.actions.get(view.actionId);
            equal(view.tracks, current.tracks);
            equal(view.state, current.state);
            equal(view.outcome, current.outcome);
        }
    }

    private static void timeline() throws Exception {
        try (Fixture f = new Fixture()) {
            Accepted pose = f.pose("{\"Msec\":10,\"ServoMap\":{\"HEAD_Y\":2},\"LedMap\":{\"PWR_BTN_G\":1}}");
            Snapshot snapshot = f.view();
            equal(0L, pose.startNanos);
            equal(2, f.backend.calls().size());
            send(f, 0, HEAD, (short) 35, 10, 0);
            send(f, 1, GREEN, (short) 1, 10, 0);
            equal(null, snapshot.latestLegacyMotionId);
            f.clock.advanceMsec(10);
            equal(Outcome.COMPLETED, f.view().actions.get(pose.actionId).outcome);

            Accepted motion = f.motion(motion(gap(5), pose(10, "HEAD_Y", -2), gap(5), led(10, 2), gap(20)));
            equal(10_000_000L, motion.startNanos);
            equal(2, f.view().actions.get(motion.actionId).tracks.size());
            equal(2, f.backend.calls().size());
            f.clock.advanceMsec(5);
            f.view();
            send(f, 2, HEAD, (short) -35, 10, 15);
            f.clock.advanceMsec(14);
            equal(TrackState.ACTIVE, f.view().actions.get(motion.actionId).tracks.get(HEAD));
            equal(3, f.backend.calls().size());
            f.clock.advanceMsec(1);
            f.view();
            send(f, 3, GREEN, (short) 2, 10, 30);
            f.clock.advanceMsec(29);
            equal(2L, f.view().actions.get(motion.actionId).tracks.values().stream()
                .filter(state -> state == TrackState.ACTIVE).count());
            equal(4, f.backend.calls().size());
            f.clock.advanceMsec(1);
            equal(Outcome.COMPLETED, f.view().actions.get(motion.actionId).outcome);

            Accepted late = f.motion(motion(gap(5), pose(10, "HEAD_Y", 1)));
            f.clock.advanceMsec(12);
            f.view();
            send(f, 4, HEAD, (short) 17, 10, 72);
            f.clock.advanceMsec(3);
            equal(TrackState.ACTIVE, f.view().actions.get(late.actionId).tracks.get(HEAD));
            f.clock.advanceMsec(7);
            equal(Outcome.COMPLETED, f.view().actions.get(late.actionId).outcome);
        }
    }

    private static void partialReplacement() throws Exception {
        try (Fixture f = new Fixture()) {
            Accepted old = f.motion(motion(pose(10, "HEAD_Y", 1), pose(10, "R_SHOU", 5),
                pose(10, "HEAD_Y", 3), led(10, 20)));
            Snapshot initial = f.view();
            equal(TrackState.ACTIVE, initial.actions.get(old.actionId).tracks.get(SHOULDER));
            equal(TrackState.ACTIVE, initial.actions.get(old.actionId).tracks.get(GREEN));
            equal(1, f.backend.calls().size());
            Accepted fresh = get(f.engine.submit(action(SHOULDER, 0, 20, (short) 9)));
            f.pose(pose(20, "HEAD_Y", -3));
            Snapshot replaced = f.view();
            equal(TrackState.REPLACED, replaced.actions.get(old.actionId).tracks.get(HEAD));
            equal(TrackState.REPLACED, replaced.actions.get(old.actionId).tracks.get(SHOULDER));
            equal(TrackState.ACTIVE, replaced.actions.get(old.actionId).tracks.get(GREEN));
            equal(old.actionId, replaced.latestLegacyMotionId);
            equal(3, f.backend.calls().size());
            f.clock.advanceMsec(10);
            equal(TrackState.ACTIVE, f.view().actions.get(fresh.actionId).tracks.get(SHOULDER));
            f.clock.advanceMsec(10);
            equal(Outcome.COMPLETED, f.view().actions.get(fresh.actionId).outcome);
            equal(3, f.backend.calls().size());
            f.clock.advanceMsec(10);
            f.view();
            send(f, 3, GREEN, (short) 20, 10, 30);
            f.clock.advanceMsec(10);
            equal(Outcome.PARTIALLY_COMPLETED, f.view().actions.get(old.actionId).outcome);
            equal(4, f.backend.calls().size());
        }
    }

    private static void motionReplaces() throws Exception {
        try (Fixture f = new Fixture()) {
            Accepted initial = get(f.engine.submit(action(HEAD, 20, 100, (short) 1)));
            Accepted other = get(f.engine.submit(action(GREEN, 20, 100, (short) 2)));
            Accepted first = f.motion(motion(gap(20), pose(100, "HEAD_Y", 10)));
            equal(Outcome.INTERRUPTED, f.view().actions.get(initial.actionId).outcome);
            Accepted latest = f.motion(motion(gap(20), pose(100, "HEAD_Y", -10)));
            Snapshot before = f.view();
            equal(first.acceptanceOrder + 1, latest.acceptanceOrder);
            equal(latest.actionId, before.latestLegacyMotionId);
            equal(Outcome.INTERRUPTED, before.actions.get(first.actionId).outcome);
            equal(TrackState.ACTIVE, before.actions.get(other.actionId).tracks.get(GREEN));
            f.clock.advanceMsec(20);
            f.view();
            equal(2, f.backend.calls().size());
            send(f, 0, GREEN, (short) 2, 100, 20);
            send(f, 1, HEAD, (short) -175, 100, 20);
        }
    }

    private static void capacity() throws Exception {
        try (Fixture f = new Fixture()) {
            String body = LegacyMotionAdapterTest.repeated(pose(1, "HEAD_Y", 1), 4095);
            f.motion("[" + gap(100) + "," + body.substring(1));
            equal(4096, f.view().eventCount);
        }
        try (Fixture f = new Fixture()) {
            String body = LegacyMotionAdapterTest.repeated(pose(1, "HEAD_Y", 1), 4093);
            Accepted bulk = f.motion("[" + gap(100) + "," + body.substring(1));
            Accepted arm = f.motion(motion(gap(100), pose(10, "R_SHOU", 4)));
            Snapshot full = f.view();
            equal(4096, full.eventCount);
            rejects(Code.RESOURCE_LIMIT, f.engine.submitLegacyMotion(
                ADAPTER.parseMotion(motion(gap(100), pose(10, "R_SHOU", 5), led(10, 4)))));
            unchanged(full, f.view());
            Accepted replaced = f.motion(motion(gap(100), pose(10, "R_SHOU", 3)));
            Snapshot after = f.view();
            equal(4096, after.eventCount);
            equal(replaced.actionId, after.latestLegacyMotionId);
            equal(arm.acceptanceOrder + 1, replaced.acceptanceOrder);
            equal(Outcome.INTERRUPTED, after.actions.get(arm.actionId).outcome);
            equal(TrackState.ACTIVE, after.actions.get(bulk.actionId).tracks.get(HEAD));
        }
    }

    private static void overflow() throws Exception {
        try (Fixture f = new Fixture()) {
            f.motion(motion(gap(5), pose(10, "HEAD_Y", 1)));
            Snapshot before = f.view();
            long max = Long.MAX_VALUE / 1_000_000L;
            rejectsInput(ActionValidationException.Code.RESOURCE_LIMIT, () ->
                f.engine.submitLegacyMotion(ADAPTER.parseMotion(LegacyMotionAdapterTest.gapsUntil(max + 1))));
            unchanged(before, f.view());
            String gaps = LegacyMotionAdapterTest.gapsUntil(max - 1);
            String finalStep = gaps.substring(0, gaps.length() - 1) + "," + pose(1, "HEAD_Y", 2) + "]";
            // Its logical end fits; the existing scheduler rejects an unrepresentable late interpolation end.
            equal(max, ADAPTER.parseMotion(finalStep).get().getDurationMsec());
            rejects(Code.RESOURCE_LIMIT, f.engine.submitLegacyMotion(ADAPTER.parseMotion(finalStep)));
            unchanged(before, f.view());
        }
        try (Fixture f = new Fixture()) {
            f.clock.advanceNanos(Long.MAX_VALUE - 10_000_000L);
            f.motion(motion(gap(4), pose(1, "HEAD_Y", 1)));
            Snapshot before = f.view();
            rejects(Code.RESOURCE_LIMIT, f.engine.submitLegacyMotion(
                ADAPTER.parseMotion(motion(gap(4), pose(8, "HEAD_Y", 2)))));
            unchanged(before, f.view());
            equal(0, f.backend.calls().size());
        }
    }

    private static void latest() throws Exception {
        try (Fixture f = new Fixture()) {
            Snapshot blank = f.view();
            equal(null, blank.latestLegacyMotionId);
            equal(Optional.empty(), get(f.engine.submitLegacyMotion(ADAPTER.parseMotion("[]"))));
            equal(Optional.empty(), get(f.engine.submitLegacyPose(ADAPTER.parsePose(gap(0)))));
            unchanged(blank, f.view());
            Accepted first = f.motion(motion(pose(5, "HEAD_Y", 1)));
            equal(first.actionId, f.view().latestLegacyMotionId);
            Accepted second = f.motion(motion(pose(5, "HEAD_Y", 2)));
            f.view();
            f.pose(led(5, 30));
            get(f.engine.submit(action(SHOULDER, 0, 5, (short) 3)));
            Snapshot before = f.view();
            equal(second.actionId, before.latestLegacyMotionId);
            equal(Optional.empty(), get(f.engine.submitLegacyMotion(ADAPTER.parseMotion(motion(gap(10), gap(0))))));
            rejectsInput(ActionValidationException.Code.INVALID_REQUEST, () ->
                f.engine.submitLegacyMotion(ADAPTER.parseMotion(motion(pose(10, "HEAD_Y", 1), pose(0, "HEAD_Y", 2)))));
            unchanged(before, f.view());
            f.clock.advanceMsec(5);
            Snapshot completed = f.view();
            equal(Outcome.COMPLETED, completed.actions.get(second.actionId).outcome);
            equal(second.actionId, completed.latestLegacyMotionId);
            f.clock.advanceNanos(ActionEngine.HISTORY_NANOS);
            Snapshot expired = f.view();
            equal(0, expired.actions.size());
            equal(0, expired.historyCount);
            equal(second.actionId, expired.latestLegacyMotionId);
            equal(false, get(f.engine.cancel(second.actionId)));
        }
    }

    private static void concurrent() throws Exception {
        try (Fixture f = new Fixture()) {
            FakeBackend.Gate readGate = new FakeBackend.Gate();
            f.backend.readGate = readGate;
            Future<?> reading = f.engine.readAxes();
            readGate.awaitEntered();
            try {
                CountDownLatch firstEnqueued = new CountDownLatch(1);
                FutureTask<Future<Optional<Accepted>>> first = new FutureTask<>(() -> {
                    Future<Optional<Accepted>> receipt = f.engine.submitLegacyMotion(
                        ADAPTER.parseMotion(motion(gap(100), pose(100, "HEAD_Y", 1))));
                    firstEnqueued.countDown();
                    return receipt;
                });
                FutureTask<Future<Optional<Accepted>>> second = new FutureTask<>(() -> {
                    if (!firstEnqueued.await(5, TimeUnit.SECONDS)) throw new AssertionError("First caller did not enqueue");
                    return f.engine.submitLegacyMotion(ADAPTER.parseMotion(motion(gap(100), pose(100, "HEAD_Y", 2))));
                });
                start(second);
                start(first);
                Future<Optional<Accepted>> firstReceipt = get(first);
                Future<Optional<Accepted>> secondReceipt = get(second);
                equal(2, f.engine.pendingRequests());
                f.clock.advanceMsec(1);
                readGate.open();
                Accepted secondResult = get(secondReceipt).get();
                Accepted firstResult = get(firstReceipt).get();
                get(reading);
                equal(firstResult.acceptanceOrder + 1, secondResult.acceptanceOrder);
                equal(1_000_000L, firstResult.startNanos);
                equal(firstResult.startNanos, secondResult.startNanos);
                Snapshot snapshot = f.view();
                equal(secondResult.actionId, snapshot.latestLegacyMotionId);
                equal(Outcome.INTERRUPTED, snapshot.actions.get(firstResult.actionId).outcome);
            } finally {
                readGate.open();
            }
        }
    }

    private static void start(FutureTask<?> submission) {
        Thread caller = new Thread(submission, "legacy-motion-caller");
        caller.setDaemon(true);
        caller.start();
    }

    private static void fullAndClose() throws Exception {
        try (Fixture f = new Fixture()) {
            Accepted old = f.motion(motion(gap(5), pose(100, "HEAD_Y", 1)));
            FakeBackend.Gate readGate = new FakeBackend.Gate();
            f.backend.readGate = readGate;
            Future<?> reading = f.engine.readAxes();
            readGate.awaitEntered();
            Optional<ActionDefinition> pose = ADAPTER.parsePose(pose(10, "HEAD_Y", 2));
            Optional<ActionDefinition> motion = ADAPTER.parseMotion(motion(pose(10, "HEAD_Y", 3)));
            try {
                List<Future<?>> waiting = new ArrayList<Future<?>>();
                for (int i = 0; i < 8; i++) {
                    waiting.add(f.engine.submitLegacyMotion(motion));
                    waiting.add(f.engine.submitLegacyPose(pose));
                }
                equal(16, f.engine.pendingRequests());
                rejects(Code.RESOURCE_LIMIT, f.engine.submitLegacyMotion(motion));
                rejects(Code.RESOURCE_LIMIT, f.engine.submitLegacyPose(pose));
                rejects(Code.RESOURCE_LIMIT, f.engine.submitLegacyMotion(Optional.empty()));
                f.engine.close();
                equal(false, f.engine.termination().isDone());
                rejects(Code.ENGINE_UNAVAILABLE, reading);
                for (Future<?> receipt : waiting) rejects(Code.ENGINE_UNAVAILABLE, receipt);
                rejects(Code.ENGINE_UNAVAILABLE, f.engine.submitLegacyPose(Optional.empty()));
                equal(0, f.engine.pendingRequests());
            } finally {
                readGate.open();
            }
            Snapshot terminated = get(f.engine.termination());
            equal(old.actionId, terminated.latestLegacyMotionId);
            equal(1, terminated.actions.size());
            equal(TrackState.CANCELLED, terminated.actions.get(old.actionId).tracks.get(HEAD));
            equal(1, f.backend.calls().size());
            equal(null, f.backend.calls().get(0).channel);
        }
    }

    private static void closeAfterCommit() throws Exception {
        try (Fixture f = new Fixture()) {
            FakeBackend.Gate sendGate = new FakeBackend.Gate();
            f.backend.sendGate = sendGate;
            Future<Optional<Accepted>> committed = f.engine.submitLegacyMotion(
                ADAPTER.parseMotion(motion(pose(10, "HEAD_Y", 1), pose(10, "HEAD_Y", 2))));
            sendGate.awaitEntered();
            Accepted accepted;
            try {
                f.engine.close();
                equal(false, f.engine.termination().isDone());
                // Read the receipt for the first time after close.
                accepted = get(committed).get();
                f.clock.advanceMsec(20);
            } finally {
                sendGate.open();
            }
            Snapshot terminated = get(f.engine.termination());
            equal(accepted.actionId, terminated.latestLegacyMotionId);
            equal(TrackState.CANCELLED, terminated.actions.get(accepted.actionId).tracks.get(HEAD));
            equal(1, f.backend.calls().size());
            rejects(Code.ENGINE_UNAVAILABLE, f.engine.submitLegacyMotion(ADAPTER.parseMotion("[]")));
            f.clock.advanceMsec(20);
            equal(1, f.backend.calls().size());
        }
    }
}
