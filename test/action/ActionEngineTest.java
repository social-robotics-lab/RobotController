package action;

import action.ActionEngine.Accepted;
import action.ActionEngine.ActionView;
import action.ActionEngine.Code;
import action.ActionEngine.Outcome;
import action.ActionEngine.Snapshot;
import action.ActionEngine.State;
import action.ActionEngine.TrackState;
import action.ChannelId.Kind;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Deterministic FakeClock tests. Real-time timeouts detect deadlocks only. */
public final class ActionEngineTest {
    private interface Check { void run() throws Exception; }
    private static int groups;
    private static int checks;
    private static final ChannelId A = new ChannelId(Kind.SERVO, 1);
    private static final ChannelId B = new ChannelId(Kind.SERVO, 2);
    private static final ChannelId C = new ChannelId(Kind.LED, 1);
    private ActionEngineTest() { }
    private static final class Fixture implements AutoCloseable {
        final FakeClock clock;
        final FakeBackend backend;
        final ActionEngine engine;
        Fixture() { this(new FakeClock()); }
        Fixture(FakeClock clock) { this.clock = clock; backend = new FakeBackend(clock); engine = new ActionEngine(backend, clock); }
        @Override public void close() {
            engine.close();
            try { get(engine.termination()); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new AssertionError("Interrupted shutdown", ex); }
            catch (Exception ex) { throw new AssertionError("Worker did not terminate", ex); }
        }
    }
    public static void main(String[] args) throws Exception {
        Logger.getLogger(ActionEngine.class.getName()).setLevel(Level.OFF);
        run("single Step remains ACTIVE through interpolation interval", () -> basic());
        run("independent mixed channels and different Step times", () -> independent());
        run("legacy gaps and logical trailing lifetime", () -> legacy());
        run("on-time, late, just-before-deadline, exact and past deadline", () -> delays());
        run("late Step preserves Msec and later absolute schedule", () -> laterSchedule());
        run("partial replacement keeps other channels and old terminal states", () -> partial());
        run("full replacement, stale expiry/completion, old-ID cancel", () -> replacement());
        run("cancel after final send and idempotent cancellation", () -> cancellation());
        run("late-final cancellation keeps terminal state past extended end", () -> lateCancel());
        run("same immutable definition receives distinct ActionIds", () -> duplicateDefinition());
        run("COMPLETED/PARTIALLY_COMPLETED/INTERRUPTED aggregation", () -> outcomes());
        run("backend failure affects one Action; completed/replaced tracks survive", () -> backendFailure());
        run("expiry fails siblings without catch-up burst", () -> expiryFailure());
        run("event capacity rejects atomically and credits removed events", () -> capacity());
        run("time overflow rejects before replacement", () -> overflow());
        run("repeated replacement keeps real queue bounded", () -> churn());
        run("history count and exact 60-second expiry", () -> history());
        run("blocked backend prevents acceptance; FIFO queue limit sixteen", () -> requestCapacity());
        run("due-Step/replacement collision uses deterministic selection", () -> collision());
        run("request/event alternation prevents starvation both ways", () -> fairness());
        run("event-first collision follows alternation after a read request", () -> eventFirstCollision());
        run("concurrent admission has one consistent acceptance order", () -> concurrent());
        run("stop releases queued and in-flight callers despite blocked backend", () -> stopBlocked());
        run("final backend return is required for completion", () -> finalReturn());
        run("stop cancels active schedules without extra backend commands", () -> stopActive());
        run("read/send share worker and snapshots are immutable", () -> reading());
        run("signed clock origin and no early dispatch", () -> signedOrigin());
        run("expiry audit includes Action/channel/scheduled/actual/lateness", () -> expiryLog());
        System.out.println("ALL ENGINE TESTS PASSED (" + groups + " groups, " + checks + " checks)");
    }
    private static void run(String name, Check test) throws Exception { test.run(); groups++; System.out.println("PASS: " + name); }
    private static void yes(boolean condition, String message) { checks++; if (!condition) throw new AssertionError(message); }
    private static void eq(long expected, long actual) { yes(expected == actual, expected + " != " + actual); }
    private static <T> T get(Future<T> future) throws Exception { return future.get(5, TimeUnit.SECONDS); }
    private static void failure(Code code, Future<?> future) throws Exception {
        checks++;
        try { get(future); }
        catch (ExecutionException ex) {
            if (ex.getCause() instanceof ActionEngine.EngineException
                    && ((ActionEngine.EngineException) ex.getCause()).getCode() == code) return;
            throw new AssertionError("Wrong failure", ex);
        }
        throw new AssertionError("Expected " + code);
    }
    private static TrackDefinition track(ChannelId channel, long end, long... triples) {
        List<ScheduledStep> steps = new ArrayList<ScheduledStep>();
        for (int i = 0; i < triples.length; i += 3) steps.add(new ScheduledStep(triples[i], (int) triples[i + 1], (short) triples[i + 2]));
        return new TrackDefinition(channel, steps, end);
    }
    private static ActionDefinition action(TrackDefinition... tracks) { return new ActionDefinition(Arrays.asList(tracks)); }
    private static ActionDefinition one(ChannelId channel, long offset, int duration, int value) {
        return action(track(channel, offset + duration, offset, duration, value));
    }
    private static Snapshot settle(ActionEngine engine) throws Exception {
        // Each queued snapshot permits a due event to progress under alternation.
        for (int i = 0; i <= ActionEngine.MAX_EVENTS + 1; i++) {
            Snapshot view = get(engine.snapshot());
            if (view.nextEventNanos == null || view.nextEventNanos > view.nowNanos) return view;
        }
        throw new AssertionError("Due events did not drain");
    }
    private static ActionView view(Snapshot snapshot, Accepted accepted) {
        ActionView view = snapshot.actions.get(accepted.actionId);
        yes(view != null, "Expected retained Action");
        yes((view.state == State.RUNNING) == (view.outcome == null), "RUNNING/null invariant");
        return view;
    }
    private static void state(ActionView view, State state, Outcome outcome) {
        yes(view.state == state && view.outcome == outcome, "State/Outcome mismatch");
    }
    private static void basic() throws Exception {
        try (Fixture f = new Fixture()) {
            Accepted run = get(f.engine.submit(one(A, 0, 10, 3)));
            yes(UUID.fromString(run.actionId.toString()).equals(run.actionId), "UUID format");
            eq(0, run.startNanos); eq(1, run.acceptanceOrder);
            state(view(settle(f.engine), run), State.RUNNING, null); eq(1, f.backend.calls().size());
            f.clock.advanceNanos(9999999); state(view(settle(f.engine), run), State.RUNNING, null);
            f.clock.advanceNanos(1); state(view(settle(f.engine), run), State.FINISHED, Outcome.COMPLETED);
            eq(1, f.backend.calls().size());
        }
    }
    private static void independent() throws Exception {
        try (Fixture f = new Fixture()) {
            Accepted run = get(f.engine.submit(action(track(A, 30, 0, 10, 1, 10, 20, 2), track(C, 20, 0, 20, 255))));
            settle(f.engine); eq(2, f.backend.calls().size());
            f.clock.advanceMsec(10); settle(f.engine); eq(3, f.backend.calls().size());
            eq(10, f.backend.calls().get(0).msec); eq(20, f.backend.calls().get(2).msec);
            f.clock.advanceMsec(10); ActionView v = view(settle(f.engine), run);
            yes(v.tracks.get(C) == TrackState.COMPLETED && v.tracks.get(A) == TrackState.ACTIVE, "Independent completion");
            f.clock.advanceMsec(10); state(view(settle(f.engine), run), State.FINISHED, Outcome.COMPLETED);
        }
    }
    private static void legacy() throws Exception {
        try (Fixture f = new Fixture()) {
            Accepted run = get(f.engine.submit(action(track(A, 400, 100, 20, 1, 250, 30, 2))));
            settle(f.engine); eq(0, f.backend.calls().size());
            f.clock.advanceMsec(99); settle(f.engine); eq(0, f.backend.calls().size());
            f.clock.advanceMsec(1); settle(f.engine); eq(1, f.backend.calls().size());
            f.clock.advanceMsec(150); settle(f.engine); eq(2, f.backend.calls().size());
            f.clock.advanceMsec(149); state(view(settle(f.engine), run), State.RUNNING, null);
            f.clock.advanceMsec(1); state(view(settle(f.engine), run), State.FINISHED, Outcome.COMPLETED);
            eq(2, f.backend.calls().size());
        }
    }
    private static void delays() throws Exception {
        for (long delay : new long[] { 0, 5000000, 9999999, 10000000, 11000000, 100000000 }) {
            try (Fixture f = new Fixture()) {
                Accepted run = get(f.engine.submit(one(A, 100, 10, 1)));
                settle(f.engine); f.clock.advanceNanos(100000000 + delay);
                Snapshot snapshot = settle(f.engine);
                if (delay >= 10000000) {
                    state(view(snapshot, run), State.FINISHED, Outcome.FAILED); eq(0, f.backend.calls().size());
                    yes(view(snapshot, run).tracks.get(A) == TrackState.FAILED, "Expired Track");
                } else {
                    state(view(snapshot, run), State.RUNNING, null); eq(1, f.backend.calls().size());
                    eq(10, f.backend.calls().get(0).msec); eq(110000000 + delay, snapshot.nextEventNanos);
                    f.clock.advanceNanos(9999999); state(view(settle(f.engine), run), State.RUNNING, null);
                    f.clock.advanceNanos(1); state(view(settle(f.engine), run), State.FINISHED, Outcome.COMPLETED);
                }
            }
        }
        try (Fixture f = new Fixture()) {
            Accepted run = get(f.engine.submit(action(track(A, 200, 100, 10, 1))));
            settle(f.engine); f.clock.advanceMsec(105); settle(f.engine);
            f.clock.advanceMsec(10); state(view(settle(f.engine), run), State.RUNNING, null);
            f.clock.advanceMsec(85); state(view(settle(f.engine), run), State.FINISHED, Outcome.COMPLETED);
        }
    }
    private static void laterSchedule() throws Exception {
        try (Fixture f = new Fixture()) {
            Accepted run = get(f.engine.submit(action(track(A, 130, 100, 10, 1, 110, 20, 2))));
            settle(f.engine); f.clock.advanceMsec(105); settle(f.engine);
            f.clock.advanceMsec(5); settle(f.engine);
            eq(2, f.backend.calls().size()); eq(105000000, f.backend.calls().get(0).time);
            eq(110000000, f.backend.calls().get(1).time); eq(10, f.backend.calls().get(0).msec);
            eq(20, f.backend.calls().get(1).msec);
            f.clock.advanceMsec(20); state(view(settle(f.engine), run), State.FINISHED, Outcome.COMPLETED);
        }
    }
    private static void partial() throws Exception {
        try (Fixture f = new Fixture()) {
            Accepted old = get(f.engine.submit(action(track(A, 100, 0, 100, 1), track(C, 100, 0, 100, 2))));
            settle(f.engine);
            Accepted replacement = get(f.engine.submit(one(A, 0, 200, 3))); settle(f.engine);
            ActionView v = view(settle(f.engine), old); state(v, State.RUNNING, null);
            yes(v.tracks.get(A) == TrackState.REPLACED && v.tracks.get(C) == TrackState.ACTIVE, "Partial ownership");
            f.clock.advanceMsec(100); state(view(settle(f.engine), old), State.FINISHED, Outcome.PARTIALLY_COMPLETED);
            yes(!get(f.engine.cancel(old.actionId)), "Finished cancel no-op");
            state(view(settle(f.engine), replacement), State.RUNNING, null);
            f.clock.advanceMsec(100); state(view(settle(f.engine), replacement), State.FINISHED, Outcome.COMPLETED);
            yes(view(settle(f.engine), old).tracks.get(A) == TrackState.REPLACED, "Terminal replacement immutable");
        }
    }
    private static void replacement() throws Exception {
        try (Fixture f = new Fixture()) {
            Accepted old = get(f.engine.submit(action(track(A, 20, 0, 10, 1, 10, 10, 2), track(C, 20, 0, 20, 4))));
            settle(f.engine);
            Accepted newer = get(f.engine.submit(action(track(A, 500, 100, 400, 3), track(C, 500, 100, 400, 5))));
            Snapshot snapshot = settle(f.engine); eq(4, snapshot.eventCount);
            state(view(snapshot, old), State.FINISHED, Outcome.INTERRUPTED);
            yes(!get(f.engine.cancel(old.actionId)), "Old ID no-op");
            f.clock.advanceMsec(100); settle(f.engine);
            for (FakeBackend.Call call : f.backend.calls()) yes(call.value != 2, "Old future Step never sent");
            state(view(settle(f.engine), newer), State.RUNNING, null);
            f.clock.advanceMsec(400); state(view(settle(f.engine), newer), State.FINISHED, Outcome.COMPLETED);
            state(view(settle(f.engine), old), State.FINISHED, Outcome.INTERRUPTED);
        }
    }
    private static void cancellation() throws Exception {
        try (Fixture f = new Fixture()) {
            Accepted run = get(f.engine.submit(one(A, 0, 100, 1))); settle(f.engine);
            yes(get(f.engine.cancel(run.actionId)), "Active cancel");
            yes(!get(f.engine.cancel(run.actionId)), "Repeated cancel");
            yes(!get(f.engine.cancel(UUID.randomUUID())), "Unknown cancel");
            eq(0, settle(f.engine).eventCount);
            f.clock.advanceMsec(1000); ActionView v = view(settle(f.engine), run);
            state(v, State.FINISHED, Outcome.INTERRUPTED); yes(v.tracks.get(A) == TrackState.CANCELLED, "Not later completed");
            eq(1, f.backend.calls().size());
        }
    }
    private static void lateCancel() throws Exception {
        try (Fixture f = new Fixture()) {
            Accepted run = get(f.engine.submit(one(A, 100, 10, 1)));
            settle(f.engine); f.clock.advanceMsec(105); eq(1, settle(f.engine).eventCount);
            f.clock.advanceMsec(5); state(view(settle(f.engine), run), State.RUNNING, null);
            yes(get(f.engine.cancel(run.actionId)), "Cancel before extended completion");
            f.clock.advanceMsec(5); ActionView v = view(settle(f.engine), run);
            state(v, State.FINISHED, Outcome.INTERRUPTED); yes(v.tracks.get(A) == TrackState.CANCELLED, "No stale completion");
            eq(0, settle(f.engine).eventCount); eq(1, f.backend.calls().size());
        }
    }
    private static void duplicateDefinition() throws Exception {
        try (Fixture f = new Fixture()) {
            ActionDefinition definition = one(A, 100, 100, 1);
            Accepted first = get(f.engine.submit(definition)), second = get(f.engine.submit(definition));
            yes(!first.actionId.equals(second.actionId), "Each submission has a new server UUID");
            state(view(settle(f.engine), first), State.FINISHED, Outcome.INTERRUPTED);
            state(view(settle(f.engine), second), State.RUNNING, null);
        }
    }
    private static void eventFirstCollision() throws Exception {
        try (Fixture f = new Fixture()) {
            Accepted old = get(f.engine.submit(one(A, 10, 100, 1))); settle(f.engine);
            FakeBackend.Gate gate = new FakeBackend.Gate(); f.backend.readGate = gate;
            Future<?> read = f.engine.readAxes(); gate.awaitEntered();
            Future<Accepted> request = f.engine.submit(one(A, 0, 100, 2));
            f.clock.advanceMsec(10); gate.open(); get(read); Accepted newer = get(request); settle(f.engine);
            List<FakeBackend.Call> calls = f.backend.calls(); eq(3, calls.size());
            yes(calls.get(0).channel == null, "Read came first"); eq(1, calls.get(1).value); eq(2, calls.get(2).value);
            state(view(settle(f.engine), old), State.FINISHED, Outcome.INTERRUPTED);
            state(view(settle(f.engine), newer), State.RUNNING, null);
        }
    }
    private static void outcomes() throws Exception {
        try (Fixture f = new Fixture()) {
            Accepted run = get(f.engine.submit(action(track(A, 10, 0, 10, 1), track(C, 100, 0, 100, 2), track(B, 100, 0, 100, 3))));
            settle(f.engine); f.clock.advanceMsec(10); settle(f.engine);
            get(f.engine.submit(one(C, 100, 10, 4))); yes(get(f.engine.cancel(run.actionId)), "Cancel remaining Track");
            ActionView v = view(settle(f.engine), run); state(v, State.FINISHED, Outcome.PARTIALLY_COMPLETED);
            yes(v.tracks.get(A) == TrackState.COMPLETED && v.tracks.get(C) == TrackState.REPLACED
                && v.tracks.get(B) == TrackState.CANCELLED, "Mixed terminal reasons");
        }
    }
    private static void backendFailure() throws Exception {
        try (Fixture f = new Fixture()) {
            f.backend.failValue = (short) 99;
            Accepted run = get(f.engine.submit(action(track(A, 10, 0, 10, 1), track(B, 30, 20, 10, 99), track(C, 100, 50, 50, 3))));
            ChannelId other = new ChannelId(Kind.LED, 2);
            Accepted independent = get(f.engine.submit(one(other, 30, 100, 4)));
            settle(f.engine); f.clock.advanceMsec(10); settle(f.engine);
            f.clock.advanceMsec(10); ActionView v = view(settle(f.engine), run);
            state(v, State.FINISHED, Outcome.FAILED);
            yes(v.tracks.get(A) == TrackState.COMPLETED && v.tracks.get(B) == TrackState.FAILED
                && v.tracks.get(C) == TrackState.CANCELLED, "Action failure states");
            f.clock.advanceMsec(10); state(view(settle(f.engine), independent), State.RUNNING, null);
            eq(3, f.backend.calls().size());
        }
        try (Fixture f = new Fixture()) {
            Accepted run = get(f.engine.submit(action(track(A, 200, 100, 100, 1), track(B, 20, 10, 10, 99))));
            Accepted newer = get(f.engine.submit(one(A, 100, 200, 5))); f.backend.failValue = (short) 99;
            f.clock.advanceMsec(10); state(view(settle(f.engine), run), State.FINISHED, Outcome.FAILED);
            state(view(settle(f.engine), newer), State.RUNNING, null);
            yes(view(settle(f.engine), run).tracks.get(A) == TrackState.REPLACED, "Failure must not overwrite REPLACED");
        }
    }
    private static void expiryFailure() throws Exception {
        try (Fixture f = new Fixture()) {
            Accepted run = get(f.engine.submit(action(track(A, 130, 100, 10, 1, 110, 10, 2, 120, 10, 3), track(C, 200, 100, 100, 4))));
            Accepted other = get(f.engine.submit(one(B, 200, 100, 5)));
            settle(f.engine); f.clock.advanceMsec(150);
            ActionView v = view(settle(f.engine), run); state(v, State.FINISHED, Outcome.FAILED);
            yes(v.tracks.get(C) == TrackState.CANCELLED, "Expired sibling cancelled"); eq(0, f.backend.calls().size());
            state(view(settle(f.engine), other), State.RUNNING, null);
        }
    }
    private static ActionDefinition manySteps(ChannelId channel, int count) {
        List<ScheduledStep> steps = new ArrayList<ScheduledStep>();
        for (int i = 0; i < count; i++) steps.add(new ScheduledStep(100000L + i, 1, (short) 1));
        return action(new TrackDefinition(channel, steps, 100000L + count));
    }
    private static void capacity() throws Exception {
        try (Fixture f = new Fixture()) {
            Accepted old = get(f.engine.submit(manySteps(A, 4095))); eq(4096, settle(f.engine).eventCount);
            failure(Code.RESOURCE_LIMIT, f.engine.submit(one(B, 100000, 1, 2)));
            failure(Code.RESOURCE_LIMIT, f.engine.submit(manySteps(A, 4096)));
            state(view(settle(f.engine), old), State.RUNNING, null); eq(4096, settle(f.engine).eventCount);
            Accepted next = get(f.engine.submit(one(A, 100000, 1, 3)));
            eq(2, settle(f.engine).eventCount); state(view(settle(f.engine), old), State.FINISHED, Outcome.INTERRUPTED);
            state(view(settle(f.engine), next), State.RUNNING, null);
        }
    }
    private static void overflow() throws Exception {
        try (Fixture f = new Fixture()) {
            Accepted old = get(f.engine.submit(one(A, 100, 1, 1)));
            ActionDefinition huge = action(track(A, Long.MAX_VALUE, Long.MAX_VALUE - 1, 1, 2));
            failure(Code.RESOURCE_LIMIT, f.engine.submit(huge));
            state(view(settle(f.engine), old), State.RUNNING, null); eq(2, settle(f.engine).eventCount);
        }
    }
    private static void churn() throws Exception {
        try (Fixture f = new Fixture()) {
            Accepted last = null;
            for (int i = 0; i < 1000; i++) {
                last = get(f.engine.submit(one(A, 100000, 1, i)));
                Snapshot snapshot = get(f.engine.snapshot()); eq(2, snapshot.eventCount);
                yes(snapshot.historyCount <= 128, "Bounded actual history");
            }
            yes(get(f.engine.cancel(last.actionId)), "Churn cancel"); eq(0, settle(f.engine).eventCount);
        }
    }
    private static void history() throws Exception {
        try (Fixture f = new Fixture()) {
            UUID first = null, last = null;
            for (int i = 0; i < 130; i++) {
                Accepted run = get(f.engine.submit(one(A, 100000, 1, i)));
                if (first == null) first = run.actionId;
                last = run.actionId; get(f.engine.cancel(last));
            }
            Snapshot snapshot = settle(f.engine); eq(128, snapshot.historyCount);
            yes(!snapshot.actions.containsKey(first), "Count evicts oldest"); yes(snapshot.actions.containsKey(last), "Newest retained");
            f.clock.advanceNanos(ActionEngine.HISTORY_NANOS - 1); eq(128, settle(f.engine).historyCount);
            f.clock.advanceNanos(1); eq(0, settle(f.engine).historyCount); yes(!get(f.engine.cancel(last)), "Expired ID no-op");
        }
    }
    private static void requestCapacity() throws Exception {
        try (Fixture f = new Fixture()) {
            FakeBackend.Gate gate = new FakeBackend.Gate(); f.backend.sendGate = gate;
            get(f.engine.submit(one(A, 0, 1000, 1))); gate.awaitEntered();
            List<Future<Accepted>> pending = new ArrayList<Future<Accepted>>();
            for (int i = 0; i < 16; i++) pending.add(f.engine.submit(one(B, 100, 100, i)));
            eq(16, f.engine.pendingRequests()); yes(!pending.get(0).isDone(), "No acceptance inside backend call");
            failure(Code.RESOURCE_LIMIT, f.engine.submit(one(C, 100, 100, 2)));
            f.clock.advanceMsec(10); gate.open();
            long previous = 1;
            for (Future<Accepted> receipt : pending) {
                Accepted accepted = get(receipt); yes(accepted.acceptanceOrder > previous, "FIFO acceptance");
                eq(10000000, accepted.startNanos); previous = accepted.acceptanceOrder;
            }
            eq(0, f.engine.pendingRequests());
        }
    }
    private static void collision() throws Exception {
        try (Fixture f = new Fixture()) {
            FakeBackend.Gate gate = new FakeBackend.Gate(); f.backend.sendGate = gate;
            Accepted old = get(f.engine.submit(action(track(A, 20, 0, 10, 1, 10, 10, 2)))); gate.awaitEntered();
            Future<Accepted> request = f.engine.submit(one(A, 0, 100, 3));
            f.clock.advanceMsec(10); gate.open(); Accepted replacement = get(request);
            settle(f.engine); eq(2, f.backend.calls().size()); eq(3, f.backend.calls().get(1).value);
            state(view(settle(f.engine), old), State.FINISHED, Outcome.INTERRUPTED);
            f.clock.advanceMsec(100); state(view(settle(f.engine), replacement), State.FINISHED, Outcome.COMPLETED);
        }
    }
    private static void fairness() throws Exception {
        try (Fixture f = new Fixture()) {
            List<TrackDefinition> tracks = new ArrayList<TrackDefinition>();
            for (int i = 1; i <= 20; i++) tracks.add(track(new ChannelId(Kind.SERVO, i), 1000, 0, 1000, i));
            FakeBackend.Gate gate = new FakeBackend.Gate(); f.backend.sendGate = gate;
            get(f.engine.submit(new ActionDefinition(tracks))); gate.awaitEntered();
            List<Future<Map<ChannelId, Short>>> reads = new ArrayList<Future<Map<ChannelId, Short>>>();
            for (int i = 0; i < 16; i++) reads.add(f.engine.readAxes());
            gate.open(); for (Future<?> read : reads) get(read); settle(f.engine);
            List<FakeBackend.Call> calls = f.backend.calls(); eq(36, calls.size());
            for (int i = 1; i <= 32; i++) yes((calls.get(i).channel == null) == ((i & 1) == 1), "One request/one due event");
        }
    }
    private static void concurrent() throws Exception {
        try (Fixture f = new Fixture()) {
            CountDownLatch ready = new CountDownLatch(8), start = new CountDownLatch(1), done = new CountDownLatch(8);
            List<Accepted> receipts = Collections.synchronizedList(new ArrayList<Accepted>());
            Map<UUID, Integer> values = Collections.synchronizedMap(new HashMap<UUID, Integer>());
            AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
            for (int i = 0; i < 8; i++) {
                final int value = i + 1;
                new Thread(() -> {
                    try {
                        ready.countDown(); yesAwait(start);
                        Accepted receipt = get(f.engine.submit(one(A, 0, 1000, value)));
                        receipts.add(receipt); values.put(receipt.actionId, value);
                    } catch (Throwable ex) { failure.compareAndSet(null, ex); }
                    finally { done.countDown(); }
                }, "concurrent-submit-" + i).start();
            }
            yesAwait(ready); start.countDown(); yesAwait(done);
            if (failure.get() != null) throw new AssertionError("Concurrent sender failed", failure.get());
            eq(8, receipts.size()); receipts.sort(Comparator.comparingLong(a -> a.acceptanceOrder));
            Set<UUID> ids = new HashSet<UUID>(); Map<Integer, Long> orders = new HashMap<Integer, Long>();
            for (int i = 0; i < receipts.size(); i++) {
                Accepted accepted = receipts.get(i); eq(i + 1, accepted.acceptanceOrder); ids.add(accepted.actionId);
                orders.put(values.get(accepted.actionId), accepted.acceptanceOrder);
            }
            eq(8, ids.size()); Snapshot snapshot = settle(f.engine);
            for (int i = 0; i < receipts.size(); i++) state(view(snapshot, receipts.get(i)),
                i == 7 ? State.RUNNING : State.FINISHED, i == 7 ? null : Outcome.INTERRUPTED);
            long previous = 0;
            boolean ordered = true;
            for (FakeBackend.Call call : f.backend.calls()) {
                long order = orders.get((int) call.value); ordered &= order >= previous; previous = order;
            }
            yes(ordered, "No stale send after newer acceptance");
            Set<Long> workers = new HashSet<Long>(); for (FakeBackend.Call call : f.backend.calls()) workers.add(call.thread);
            eq(1, workers.size());
        }
    }
    private static void yesAwait(CountDownLatch latch) throws Exception {
        if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("Thread synchronization timeout");
    }
    private static void stopBlocked() throws Exception {
        Fixture f = new Fixture();
        FakeBackend.Gate gate = new FakeBackend.Gate(); f.backend.readGate = gate;
        Future<?> read = f.engine.readAxes(); gate.awaitEntered();
        List<Future<Accepted>> queued = new ArrayList<Future<Accepted>>();
        for (int i = 0; i < 16; i++) queued.add(f.engine.submit(one(A, 0, 1, i)));
        try {
            f.engine.close(); failure(Code.ENGINE_UNAVAILABLE, read);
            for (Future<?> request : queued) failure(Code.ENGINE_UNAVAILABLE, request);
            failure(Code.ENGINE_UNAVAILABLE, f.engine.submit(one(A, 0, 1, 9)));
            eq(0, f.engine.pendingRequests()); yes(!f.engine.termination().isDone(), "No forced backend termination");
        } finally { gate.open(); f.close(); }
        eq(1, f.backend.calls().size()); eq(0, get(f.engine.termination()).eventCount);
    }
    private static void finalReturn() throws Exception {
        try (Fixture f = new Fixture()) {
            FakeBackend.Gate gate = new FakeBackend.Gate(); f.backend.sendGate = gate;
            Accepted run = get(f.engine.submit(one(A, 0, 100, 1))); gate.awaitEntered();
            f.clock.advanceMsec(200);
            Future<Snapshot> inspection = f.engine.snapshot();
            yes(!inspection.isDone(), "Final call has not returned, so no completion can be published");
            gate.open();
            get(inspection); state(view(settle(f.engine), run), State.FINISHED, Outcome.COMPLETED);
            eq(1, f.backend.calls().size());
        }
    }
    private static void stopActive() throws Exception {
        Fixture f = new Fixture(); Accepted run = get(f.engine.submit(one(A, 0, 100, 1))); settle(f.engine);
        f.close(); ActionView v = view(get(f.engine.termination()), run);
        state(v, State.FINISHED, Outcome.INTERRUPTED); yes(v.tracks.get(A) == TrackState.CANCELLED, "Stop invalidates schedules");
        eq(1, f.backend.calls().size()); eq(0, f.clock.listeners()); failure(Code.ENGINE_UNAVAILABLE, f.engine.cancel(run.actionId));
    }
    private static void reading() throws Exception {
        try (Fixture f = new Fixture()) {
            Accepted run = get(f.engine.submit(one(A, 0, 100, 1))); settle(f.engine);
            Map<ChannelId, Short> axes = get(f.engine.readAxes()); eq(123, axes.get(A));
            try { axes.clear(); throw new AssertionError("Mutable axes"); } catch (UnsupportedOperationException expected) { checks++; }
            Snapshot snapshot = settle(f.engine);
            try { snapshot.actions.clear(); throw new AssertionError("Mutable snapshot"); } catch (UnsupportedOperationException expected) { checks++; }
            try { view(snapshot, run).tracks.clear(); throw new AssertionError("Mutable tracks"); } catch (UnsupportedOperationException expected) { checks++; }
            Set<Long> threads = new HashSet<Long>(); for (FakeBackend.Call call : f.backend.calls()) threads.add(call.thread);
            eq(1, threads.size()); f.backend.failRead = true; failure(Code.INTERNAL_ERROR, f.engine.readAxes());
            state(view(settle(f.engine), run), State.RUNNING, null);
        }
    }
    private static void signedOrigin() throws Exception {
        try (Fixture f = new Fixture(new FakeClock(-100000000))) {
            Accepted run = get(f.engine.submit(one(A, 10, 10, 1))); eq(0, run.startNanos);
            f.clock.advanceMsec(9); settle(f.engine); eq(0, f.backend.calls().size());
            f.clock.advanceMsec(1); settle(f.engine); eq(1, f.backend.calls().size());
        }
    }
    private static void expiryLog() throws Exception {
        Logger log = Logger.getLogger(ActionEngine.class.getName()); List<String> records = Collections.synchronizedList(new ArrayList<String>());
        CountDownLatch delivered = new CountDownLatch(1);
        Handler capture = new Handler() {
            @Override public void publish(LogRecord record) { records.add(record.getMessage()); delivered.countDown(); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        log.setUseParentHandlers(false); log.addHandler(capture); log.setLevel(Level.WARNING);
        try (Fixture f = new Fixture()) {
            Accepted run = get(f.engine.submit(one(A, 100, 10, 1))); settle(f.engine);
            f.clock.advanceMsec(110); settle(f.engine); yesAwait(delivered); eq(1, records.size()); String message = records.get(0);
            yes(message.contains(run.actionId.toString()) && message.contains("channel=SERVO:1")
                && message.contains("scheduled=100000000") && message.contains("actual=110000000")
                && message.contains("lateness=10000000"), "Complete expiry audit");
        } finally { log.removeHandler(capture); log.setLevel(Level.OFF); log.setUseParentHandlers(true); }
    }
}
