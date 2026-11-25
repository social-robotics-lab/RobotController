package action;

import java.util.Arrays;
import java.util.UUID;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Baseline probes and shutdown regression tests; all waits are latch controlled. */
public final class ActionEngineShutdownTest {
    private static final ChannelId A = new ChannelId(ChannelId.Kind.SERVO, 1);
    private static int groups, checks;
    private interface Check { void run() throws Exception; }
    private ActionEngineShutdownTest() { }
    private static <T> T get(Future<T> future) throws Exception { return future.get(5, TimeUnit.SECONDS); }
    private static ActionDefinition one(long offset) {
        return new ActionDefinition(Arrays.asList(new TrackDefinition(A,
            Arrays.asList(new ScheduledStep(offset, 100, (short) 1)), offset + 100)));
    }
    private static void await(CountDownLatch latch) throws Exception {
        if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("Synchronization timeout");
    }
    private static final class Block extends Handler {
        final CountDownLatch entered = new CountDownLatch(1), released = new CountDownLatch(1), exited = new CountDownLatch(1);
        final AtomicBoolean once = new AtomicBoolean();
        final String prefix;
        Block() { this("accepted action="); }
        Block(String prefix) { this.prefix = prefix; }
        @Override public void publish(LogRecord record) {
            if (!record.getMessage().startsWith(prefix) || !once.compareAndSet(false, true)) return;
            entered.countDown();
            try { ActionEngineShutdownTest.await(released); } catch (Exception ex) { throw new AssertionError(ex); }
            finally { exited.countDown(); }
        }
        @Override public void flush() { }
        @Override public void close() { released.countDown(); }
    }
    private static final class PausingClock implements MonotonicClock {
        final FakeClock clock = new FakeClock();
        final CountDownLatch entered = new CountDownLatch(1), released = new CountDownLatch(1);
        volatile boolean armed;
        final boolean readSite;
        PausingClock() { this(false); }
        PausingClock(boolean readSite) { this.readSite = readSite; }
        @Override public long nanoTime() {
            if (armed) for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
                                boolean selected = !readSite && frame.getClassName().equals(ActionEngine.class.getName())
                    && frame.getMethodName().equals("dispatch");
                if (readSite && frame.getClassName().startsWith(ActionEngine.class.getName() + "$")
                        && frame.getMethodName().equals("execute")) {
                    selected = true;
                    for (StackTraceElement caller : Thread.currentThread().getStackTrace()) {
                        if (caller.getMethodName().equals("view") || caller.getMethodName().equals("accept")) selected = false;
                    }
                }
                if (selected) {
                    armed = false; entered.countDown();
                    try { ActionEngineShutdownTest.await(released); } catch (Exception ex) { throw new AssertionError(ex); }
                    break;
                }
            }
            return clock.nanoTime();
        }
        @Override public void await(Object monitor, long delay) throws InterruptedException { clock.await(monitor, delay); }
        @Override public AutoCloseable onAdvance(Runnable wakeup) { return clock.onAdvance(wakeup); }
    }
    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--reproduce")) {
            acceptedThenClose(); selectedThenClose(); return;
        }
        Logger.getLogger(ActionEngine.class.getName()).setLevel(Level.OFF);
        run("close before acceptance preserves old ownership until shutdown", () -> beforeAccept());
        run("committed acceptance survives close and blocked diagnostics", () -> afterAccept());
        run("committed cancel survives close and blocked diagnostics", () -> afterCancel());
        run("selected Step loses permission to close, including expired Step", () -> beforeSend());
        run("permitted send may enter backend after close request", () -> afterPermit());
        run("in-progress send is not forced; pending callers are released", () -> duringSend());
        run("read before permit loses to close", () -> beforeRead());
        run("in-progress read is awaited, its pending caller released", () -> duringRead());
        run("repeated close and no backend access after termination", () -> repeatedClose());
        run("Future completion cannot execute caller callbacks on worker", () -> callerProcessing());
        run("caller-held Future monitor cannot block worker or close", () -> futureMonitor());
        run("fatal in-flight request releases its caller and queued callers", () -> fatalRequest());
        run("completion/requests/close preserve terminal states", () -> completionRace());
        run("blocked diagnostic handler has bounded backlog and cannot stall worker", () -> diagnosticBacklog());
        System.out.println("ALL SHUTDOWN TESTS PASSED (" + groups + " groups, " + checks + " checks)");
    }
    private static void run(String name, Check test) throws Exception { test.run(); groups++; System.out.println("PASS: " + name); }
    private static void yes(boolean condition, String reason) { checks++; if (!condition) throw new AssertionError(reason); }
    private static void eq(long expected, long actual) { yes(expected == actual, expected + " != " + actual); }
    private static void unavailable(Future<?> future) throws Exception {
        try { get(future); throw new AssertionError("Expected ENGINE_UNAVAILABLE"); }
        catch (ExecutionException ex) {
            yes(ex.getCause() instanceof ActionEngine.EngineException
                && ((ActionEngine.EngineException) ex.getCause()).getCode() == ActionEngine.Code.ENGINE_UNAVAILABLE, "Wrong failure");
        }
    }
    private static void stop(ActionEngine engine) throws Exception {
        // A bounded helper detects close holding a backend/logger lock without
        // letting the test runner itself hang inside close().
        CountDownLatch returned = new CountDownLatch(1);
        Thread closer = new Thread(() -> { try { engine.close(); } finally { returned.countDown(); } }, "shutdown-test-closer");
        closer.setDaemon(true); closer.start(); await(returned);
    }
    private static ActionEngine.Snapshot settle(ActionEngine engine) throws Exception {
        for (int i = 0; i <= ActionEngine.MAX_EVENTS + 1; i++) {
            ActionEngine.Snapshot snapshot = get(engine.snapshot());
            if (snapshot.nextEventNanos == null || snapshot.nextEventNanos > snapshot.nowNanos) return snapshot;
        }
        throw new AssertionError("Due events not drained");
    }
    private static void terminal(ActionEngine.Snapshot snapshot, UUID id, ActionEngine.Outcome outcome) {
        ActionEngine.ActionView view = snapshot.actions.get(id);
        yes(view != null && view.state == ActionEngine.State.FINISHED && view.outcome == outcome, "Wrong terminal Action");
    }
    private static final class Logging implements AutoCloseable {
        final Logger logger = Logger.getLogger(ActionEngine.class.getName());
        final Level previous = logger.getLevel();
        final boolean parents = logger.getUseParentHandlers();
        final Block block;
        Logging(String prefix) {
            block = new Block(prefix); logger.setUseParentHandlers(false); logger.addHandler(block); logger.setLevel(Level.FINE);
        }
        @Override public void close() {
            block.released.countDown(); logger.removeHandler(block); logger.setLevel(previous); logger.setUseParentHandlers(parents);
        }
    }
    private static void beforeAccept() throws Exception {
        FakeClock clock = new FakeClock(); FakeBackend backend = new FakeBackend(clock);
        ActionEngine engine = new ActionEngine(backend, clock); FakeBackend.Gate read = new FakeBackend.Gate();
        try {
            ActionEngine.Accepted old = get(engine.submit(one(1000))); settle(engine);
            backend.readGate = read; Future<?> pendingRead = engine.readAxes(); read.awaitEntered();
            Future<?> receipt = engine.submit(one(2000)); stop(engine);
            unavailable(receipt); unavailable(pendingRead); read.open();
            ActionEngine.Snapshot stopped = get(engine.termination()); eq(1, stopped.actions.size());
            terminal(stopped, old.actionId, ActionEngine.Outcome.INTERRUPTED);
            yes(stopped.actions.get(old.actionId).tracks.get(A) == ActionEngine.TrackState.CANCELLED, "Close must not register replacement");
            eq(1, stopped.actions.get(old.actionId).acceptanceOrder); eq(1, backend.calls().size());
        } finally { read.open(); engine.close(); get(engine.termination()); }
    }
    private static void afterAccept() throws Exception {
        FakeClock clock = new FakeClock(); FakeBackend backend = new FakeBackend(clock);
        ActionEngine engine = new ActionEngine(backend, clock);
        try (Logging logging = new Logging("accepted action=")) {
            Future<ActionEngine.Accepted> receipt = engine.submit(one(1000)); await(logging.block.entered);
            ActionEngine.Accepted accepted = get(receipt);
            yes(receipt.isDone(), "Result sealed at acceptance commit");
            yes(settle(engine).actions.containsKey(accepted.actionId), "Blocked logger must not stall worker diagnostics");
            stop(engine); ActionEngine.Snapshot stopped = get(engine.termination());
            terminal(stopped, accepted.actionId, ActionEngine.Outcome.INTERRUPTED);
            yes(get(receipt).actionId.equals(accepted.actionId), "Close must preserve accepted receipt");
            eq(1, stopped.actions.get(accepted.actionId).acceptanceOrder); eq(0, backend.calls().size());
        } finally { engine.close(); get(engine.termination()); }
    }
    private static void afterCancel() throws Exception {
        FakeClock clock = new FakeClock(); FakeBackend backend = new FakeBackend(clock);
        ActionEngine engine = new ActionEngine(backend, clock);
        try {
            ActionEngine.Accepted accepted = get(engine.submit(one(1000))); settle(engine);
            try (Logging logging = new Logging("finished action=")) {
                Future<Boolean> cancel = engine.cancel(accepted.actionId); await(logging.block.entered);
                yes(get(cancel), "Committed cancel must report true");
                yes(!get(engine.cancel(accepted.actionId)), "Committed no-op cancel");
                stop(engine); ActionEngine.Snapshot stopped = get(engine.termination());
                yes(get(cancel), "Close cannot replace true with failure");
                terminal(stopped, accepted.actionId, ActionEngine.Outcome.INTERRUPTED);
                yes(stopped.actions.get(accepted.actionId).tracks.get(A) == ActionEngine.TrackState.CANCELLED, "Cancel terminal state");
            }
        } finally { engine.close(); get(engine.termination()); }
    }
    private static void beforeSend() throws Exception {
        for (boolean expired : new boolean[] { false, true }) {
            PausingClock clock = new PausingClock(); FakeBackend backend = new FakeBackend(clock);
            ActionEngine engine = new ActionEngine(backend, clock);
            try {
                ActionEngine.Accepted accepted = get(engine.submit(one(10))); settle(engine);
                clock.armed = true; clock.clock.advanceMsec(10); await(clock.entered);
                Future<?> inspection = engine.snapshot();
                if (expired) clock.clock.advanceMsec(100);
                stop(engine); unavailable(inspection); eq(0, backend.calls().size());
                clock.released.countDown(); ActionEngine.Snapshot stopped = get(engine.termination());
                eq(0, backend.calls().size()); eq(0, stopped.eventCount);
                terminal(stopped, accepted.actionId, ActionEngine.Outcome.INTERRUPTED);
                yes(stopped.actions.get(accepted.actionId).tracks.get(A) == ActionEngine.TrackState.CANCELLED, "Stop wins before deadline failure");
            } finally { clock.released.countDown(); engine.close(); get(engine.termination()); }
        }
    }
    private static void afterPermit() throws Exception {
        FakeClock clock = new FakeClock(); FakeBackend delegate = new FakeBackend(clock); FakeBackend.Gate entry = new FakeBackend.Gate();
        MotionBackend backend = new MotionBackend() {
            @Override public void send(ChannelId channel, short value, int msec) throws Exception { entry.enter(); delegate.send(channel, value, msec); }
            @Override public Map<ChannelId, Short> readAxes() throws Exception { return delegate.readAxes(); }
        };
        ActionEngine engine = new ActionEngine(backend, clock);
        try {
            ActionEngine.Accepted accepted = get(engine.submit(one(0))); entry.awaitEntered();
            stop(engine); eq(0, delegate.calls().size()); yes(!engine.termination().isDone(), "Permitted call still in progress");
            entry.open(); ActionEngine.Snapshot stopped = get(engine.termination()); eq(1, delegate.calls().size());
            terminal(stopped, accepted.actionId, ActionEngine.Outcome.INTERRUPTED);
            clock.advanceMsec(1000); unavailable(engine.readAxes()); eq(1, delegate.calls().size());
        } finally { entry.open(); engine.close(); get(engine.termination()); }
    }
    private static void duringSend() throws Exception {
        for (boolean fails : new boolean[] { false, true }) {
            FakeClock clock = new FakeClock(); FakeBackend backend = new FakeBackend(clock); FakeBackend.Gate send = new FakeBackend.Gate();
            ActionEngine engine = new ActionEngine(backend, clock);
            try {
                backend.sendGate = send; if (fails) backend.failValue = (short) 1;
                ActionEngine.Accepted accepted = get(engine.submit(one(0))); send.awaitEntered();
                Future<?> queued = engine.submit(one(1000)); stop(engine); unavailable(queued);
                yes(!engine.termination().isDone(), "No forced backend stop"); eq(1, backend.calls().size());
                send.open(); ActionEngine.Snapshot stopped = get(engine.termination());
                terminal(stopped, accepted.actionId, fails ? ActionEngine.Outcome.FAILED : ActionEngine.Outcome.INTERRUPTED);
                eq(1, stopped.actions.size()); eq(1, backend.calls().size());
            } finally { send.open(); engine.close(); get(engine.termination()); }
        }
    }
    private static void beforeRead() throws Exception {
        PausingClock clock = new PausingClock(true); FakeBackend backend = new FakeBackend(clock);
        ActionEngine engine = new ActionEngine(backend, clock);
        try {
            settle(engine); clock.armed = true; Future<?> read = engine.readAxes(); await(clock.entered);
            stop(engine); unavailable(read); eq(0, backend.calls().size());
            clock.released.countDown(); get(engine.termination()); eq(0, backend.calls().size());
        } finally { clock.released.countDown(); engine.close(); get(engine.termination()); }
    }
    private static void duringRead() throws Exception {
        FakeClock clock = new FakeClock(); FakeBackend backend = new FakeBackend(clock); FakeBackend.Gate gate = new FakeBackend.Gate();
        ActionEngine engine = new ActionEngine(backend, clock);
        try {
            backend.readGate = gate; Future<?> read = engine.readAxes(); gate.awaitEntered();
            Future<?> waiting = engine.submit(one(0)); stop(engine); unavailable(read); unavailable(waiting);
            yes(!engine.termination().isDone(), "Read call not forced to terminate"); gate.open();
            eq(0, get(engine.termination()).actions.size()); eq(1, backend.calls().size());
        } finally { gate.open(); engine.close(); get(engine.termination()); }
    }
    private static void repeatedClose() throws Exception {
        FakeClock clock = new FakeClock(); FakeBackend backend = new FakeBackend(clock); ActionEngine engine = new ActionEngine(backend, clock);
        get(engine.submit(one(1000))); settle(engine); stop(engine); stop(engine); get(engine.termination()); stop(engine);
        unavailable(engine.submit(one(0))); unavailable(engine.cancel(UUID.randomUUID())); unavailable(engine.readAxes()); unavailable(engine.snapshot());
        clock.advanceMsec(100000); eq(0, backend.calls().size()); yes(engine.termination().isDone(), "Stable termination");
    }
    private static void callerProcessing() throws Exception {
        FakeClock clock = new FakeClock(); FakeBackend backend = new FakeBackend(clock); ActionEngine engine = new ActionEngine(backend, clock);
        CountDownLatch processing = new CountDownLatch(1), release = new CountDownLatch(1), returned = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        try {
            Future<ActionEngine.Accepted> receipt = engine.submit(one(1000));
            yes(!(receipt instanceof CompletableFuture<?>), "No externally attachable completion callbacks");
            yes(!receipt.cancel(true) && !receipt.isCancelled(), "Receipt waiting cannot cancel an Action");
            Thread caller = new Thread(() -> {
                try { get(receipt); processing.countDown(); await(release); }
                catch (Throwable ex) { failure.set(ex); }
                finally { returned.countDown(); }
            }, "caller-processing"); caller.setDaemon(true); caller.start(); await(processing);
            eq(123, get(engine.readAxes()).get(A));
            yes(!(engine.snapshot() instanceof CompletableFuture<?>), "Diagnostics use callback-free Result");
            yes(!(engine.termination() instanceof CompletableFuture<?>), "Termination uses callback-free Result");
            stop(engine); get(engine.termination()); eq(1, backend.calls().size());
        } finally { release.countDown(); await(returned); engine.close(); get(engine.termination()); }
        yes(failure.get() == null, "Caller processing failure");
    }
    private static void futureMonitor() throws Exception {
        FakeClock clock = new FakeClock(); FakeBackend backend = new FakeBackend(clock); ActionEngine engine = new ActionEngine(backend, clock);
        FakeBackend.Gate read = new FakeBackend.Gate(); CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1), returned = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        try {
            backend.readGate = read; Future<?> reading = engine.readAxes(); read.awaitEntered();
            Future<ActionEngine.Accepted> receipt = engine.submit(one(1000));
            Thread caller = new Thread(() -> {
                try { synchronized (receipt) { held.countDown(); await(release); } }
                catch (Throwable ex) { failure.set(ex); }
                finally { returned.countDown(); }
            }, "future-monitor-owner"); caller.setDaemon(true); caller.start(); await(held); read.open();
            get(reading); ActionEngine.Accepted accepted = get(receipt);
            yes(settle(engine).actions.containsKey(accepted.actionId), "Private completion lock must not be caller-owned");
            stop(engine); get(engine.termination()); eq(1, backend.calls().size());
        } finally { read.open(); release.countDown(); await(returned); engine.close(); get(engine.termination()); }
        yes(failure.get() == null, "Monitor holder failure");
    }
    private static void fatalRequest() throws Exception {
        FakeClock clock = new FakeClock(); FakeBackend.Gate read = new FakeBackend.Gate();
        MotionBackend backend = new MotionBackend() {
            @Override public void send(ChannelId channel, short value, int msec) { throw new AssertionError("Unexpected send"); }
            @Override public Map<ChannelId, Short> readAxes() throws Exception {
                read.enter(); throw new AssertionError("injected fatal read");
            }
        };
        ActionEngine engine = new ActionEngine(backend, clock);
        try {
            Future<?> reading = engine.readAxes(); read.awaitEntered(); Future<?> queued = engine.submit(one(0)); read.open();
            try { get(reading); throw new AssertionError("Expected fatal request failure"); }
            catch (ExecutionException ex) { yes(ex.getCause() instanceof AssertionError, "Actual request error must be delivered"); }
            unavailable(queued); eq(0, get(engine.termination()).actions.size());
        } finally { read.open(); engine.close(); get(engine.termination()); }
    }
    private static void completionRace() throws Exception {
        FakeClock clock = new FakeClock(); FakeBackend backend = new FakeBackend(clock); FakeBackend.Gate read = new FakeBackend.Gate();
        ActionEngine engine = new ActionEngine(backend, clock);
        try {
            ActionEngine.Accepted accepted = get(engine.submit(one(0))); settle(engine);
            backend.readGate = read; Future<?> reading = engine.readAxes(); read.awaitEntered();
            Future<?> cancel = engine.cancel(accepted.actionId), replacement = engine.submit(one(0));
            clock.advanceMsec(100); stop(engine); unavailable(reading); unavailable(cancel); unavailable(replacement);
            read.open(); ActionEngine.Snapshot stopped = get(engine.termination());
            terminal(stopped, accepted.actionId, ActionEngine.Outcome.INTERRUPTED); eq(1, stopped.actions.size());
            yes(stopped.actions.get(accepted.actionId).tracks.get(A) == ActionEngine.TrackState.CANCELLED, "Stop wins over queued completion");
        } finally { read.open(); engine.close(); get(engine.termination()); }
        clock = new FakeClock(); backend = new FakeBackend(clock); engine = new ActionEngine(backend, clock);
        try {
            ActionEngine.Accepted accepted = get(engine.submit(one(0))); settle(engine); clock.advanceMsec(100); settle(engine);
            stop(engine); terminal(get(engine.termination()), accepted.actionId, ActionEngine.Outcome.COMPLETED);
        } finally { engine.close(); get(engine.termination()); }
    }
    private static void diagnosticBacklog() throws Exception {
        FakeClock clock = new FakeClock(); FakeBackend backend = new FakeBackend(clock); ActionEngine engine = new ActionEngine(backend, clock);
        CountDownLatch overflow = new CountDownLatch(1);
        Handler handler = new Handler() {
            @Override public void publish(LogRecord record) {
                if (record.getMessage().contains("audit backlog overflow; dropped records=")) overflow.countDown();
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        try (Logging logging = new Logging("accepted action=")) {
            logging.logger.addHandler(handler);
            try {
                get(engine.submit(one(1000))); await(logging.block.entered);
                for (int i = 0; i < 1500; i++) get(engine.submit(one(1000)));
                eq(2, settle(engine).eventCount); stop(engine); eq(0, get(engine.termination()).eventCount);
                eq(0, backend.calls().size()); logging.block.released.countDown(); await(overflow);
                yes(true, "Overflow is reported after blocked Handler resumes");
            } finally { logging.block.released.countDown(); logging.logger.removeHandler(handler); }
        } finally { engine.close(); get(engine.termination()); }
    }
    private static void acceptedThenClose() throws Exception {
        Logger logger = Logger.getLogger(ActionEngine.class.getName());
        Level previous = logger.getLevel(); boolean parents = logger.getUseParentHandlers();
        Block block = new Block(); logger.addHandler(block); logger.setUseParentHandlers(false); logger.setLevel(Level.FINE);
        FakeClock clock = new FakeClock(); FakeBackend backend = new FakeBackend(clock);
        ActionEngine engine = new ActionEngine(backend, clock);
        try {
            Future<ActionEngine.Accepted> receipt = engine.submit(one(1000)); await(block.entered);
            engine.close();
            String result;
            try { get(receipt); result = "accepted"; }
            catch (ExecutionException ex) { result = ((ActionEngine.EngineException) ex.getCause()).getCode().toString(); }
            block.released.countDown(); ActionEngine.Snapshot stopped = get(engine.termination());
            ActionEngine.ActionView view = stopped.actions.values().iterator().next();
            System.out.println("PROBE 1: receipt=" + result + " history=" + stopped.historyCount
                + " state=" + view.state + "/" + view.outcome + " acceptanceOrder=" + view.acceptanceOrder);
            if (!result.equals("ENGINE_UNAVAILABLE") || stopped.historyCount != 1) throw new AssertionError("Baseline race not reproduced");
        } finally {
            block.released.countDown(); engine.close(); get(engine.termination());
            logger.removeHandler(block); logger.setLevel(previous); logger.setUseParentHandlers(parents);
        }
    }
    private static void selectedThenClose() throws Exception {
        PausingClock clock = new PausingClock(); FakeBackend backend = new FakeBackend(clock);
        ActionEngine engine = new ActionEngine(backend, clock);
        try {
            get(engine.submit(one(10))); clock.armed = true; clock.clock.advanceMsec(10); await(clock.entered);
            engine.close(); int before = backend.calls().size(); clock.released.countDown(); get(engine.termination());
            int after = backend.calls().size();
            System.out.println("PROBE 2: sendsAtClose=" + before + " sendsAtTermination=" + after);
            if (before != 0 || after != 1) throw new AssertionError("Baseline race not reproduced");
        } finally { clock.released.countDown(); engine.close(); get(engine.termination()); }
    }
}
