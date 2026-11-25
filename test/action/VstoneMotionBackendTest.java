package action;

import action.ChannelCatalog.RobotType;
import action.ChannelId.Kind;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

public final class VstoneMotionBackendTest {
    private interface Check { void run() throws Exception; }
    private static int groups;
    private static int checks;
    private static final ChannelId HEAD = new ChannelId(Kind.SERVO, 6);
    private static final ChannelId MOUTH = new ChannelId(Kind.LED, 14);

    private VstoneMotionBackendTest() { }

    public static void main(String[] args) throws Exception {
        run("all machine keys, startup calls and legacy values", VstoneMotionBackendTest::profiles);
        run("single-channel raw send and vendor play failure", VstoneMotionBackendTest::send);
        run("positional raw axis read and malformed data", VstoneMotionBackendTest::read);
        run("lifecycle guards and catalog ID checks", VstoneMotionBackendTest::guards);
        run("connect, init, ServoOn and lip sync failures", VstoneMotionBackendTest::startupFailures);
        run("partial locks and unlock failure during rollback", VstoneMotionBackendTest::partialLocks);
        run("initial play or wait failure prevents engine publication", VstoneMotionBackendTest::initialFailure);
        run("engine construction failure releases initialized locks", VstoneMotionBackendTest::engineStartFailure);
        run("no engine publication during initial pose wait", VstoneMotionBackendTest::publication);
        run("engine worker I/O, Action failure and fixed locks", VstoneMotionBackendTest::engine);
        run("blocked backend holds keys until termination, including interrupted wait", VstoneMotionBackendTest::shutdown);
        run("normal shutdown attempts every unlock once", VstoneMotionBackendTest::unlockFailure);
        run("shutdown preserves unlock failure despite a broken logger", VstoneMotionBackendTest::unlockFailureWithBrokenLogger);
        run("startup preserves initialization and unlock failures despite a broken logger",
            VstoneMotionBackendTest::startupFailureWithBrokenLogger);
        run("concurrent shutdown observes one unlock sequence and a shared result", VstoneMotionBackendTest::concurrentShutdown);
        System.out.println("ALL VSTONE FAKE TESTS PASSED (" + groups + " groups, " + checks + " checks)");
    }

    private static void run(String name, Check body) throws Exception {
        body.run();
        groups++;
        System.out.println("PASS: " + name);
    }

    private static void yes(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    private static void equal(Object expected, Object actual) {
        yes(expected.equals(actual), "Expected " + expected + ", received " + actual);
    }

    private static <T extends Exception> T fails(Class<T> type, Check body) throws Exception {
        try { body.run(); }
        catch (Exception ex) {
            yes(type.isInstance(ex), "Expected " + type.getName() + ", received " + ex);
            return type.cast(ex);
        }
        throw new AssertionError("Expected " + type.getName());
    }

    private static <T> T get(Future<T> future) throws Exception { return future.get(5, TimeUnit.SECONDS); }

    private static final class Play {
        final String key;
        final Kind kind;
        final Byte[] ids;
        final Short[] values;
        final Short[] torque;
        final int msec;
        Play(String key, Kind kind, Byte[] ids, Short[] values, Short[] torque, int msec) {
            this.key = key; this.kind = kind; this.ids = ids; this.values = values; this.torque = torque; this.msec = msec;
        }
    }

    private static final class FakeApi implements VstoneMotionBackend.Api {
        final List<String> calls = Collections.synchronizedList(new ArrayList<String>());
        final List<String> locks = new ArrayList<String>();
        final List<String> unlocks = new ArrayList<String>();
        final List<Play> plays = new ArrayList<Play>();
        final List<Long> runtimeThreads = new ArrayList<Long>();
        String reject;
        String throwAt;
        String badUnlock;
        Short[] positions = {11, 22, 33, 44, 55, 66, 77, 88};
        IOException fault = new IOException("fake vendor failure");
        volatile FakeBackend.Gate playGate;
        volatile FakeBackend.Gate waitGate;
        volatile FakeBackend.Gate unlockGate;
        volatile boolean ready;
        Future<ActionEngine.Snapshot> terminationRequiredForUnlock;

        private boolean call(String name) throws IOException {
            calls.add(name);
            if (name.equals(throwAt)) throw fault;
            return !name.equals(reject);
        }

        @Override public boolean connect() throws IOException { return call("connect"); }
        @Override public boolean initialize() throws IOException { return call("init"); }
        @Override public void servoOn() throws IOException { call("servoOn"); }
        @Override public void enableLipSync() throws IOException { call("lipSync:true"); }

        private static String checkedKey(String key, Kind kind, Byte[] ids) {
            if (ids.length != 1) throw new AssertionError("Expected a singleton channel");
            int id = Byte.toUnsignedInt(ids[0]);
            String expected = "RC_" + kind + "_" + (id < 10 ? "0" : "") + id;
            if (!key.equals(expected)) throw new AssertionError("Wrong key: " + key);
            return key;
        }

        @Override public boolean lock(String key, Kind kind, Byte[] ids) throws IOException {
            locks.add(checkedKey(key, kind, ids));
            return call("lock:" + key);
        }

        @Override public void unlock(String key, Kind kind, Byte[] ids) throws Exception {
            if (terminationRequiredForUnlock != null && !terminationRequiredForUnlock.isDone()) {
                throw new AssertionError("Unlock before Engine termination");
            }
            unlocks.add(checkedKey(key, kind, ids));
            call("unlock:" + key);
            FakeBackend.Gate gate = unlockGate;
            if (gate != null) {
                unlockGate = null;
                gate.enter();
            }
            if (key.equals(badUnlock)) throw fault;
        }

        @Override public boolean play(String key, Kind kind, Byte[] ids, Short[] values, Short[] torque, int msec)
                throws Exception {
            checkedKey(key, kind, ids);
            if (values.length != 1 || (torque != null && (torque.length != 1 || kind != Kind.SERVO))) {
                throw new AssertionError("Invalid single-channel payload");
            }
            plays.add(new Play(key, kind, ids, values, torque, msec));
            if (ready) runtimeThreads.add(Thread.currentThread().getId());
            FakeBackend.Gate gate = playGate;
            if (gate != null) gate.enter();
            return call("play:" + key);
        }

        @Override public Short[] readPositions() throws IOException {
            runtimeThreads.add(Thread.currentThread().getId());
            call("read");
            return positions;
        }

        @Override public void awaitInitialMotion(int msec) throws Exception {
            call("wait:" + msec);
            if (waitGate != null) waitGate.enter();
            ready = true;
        }
    }

    private static VstoneMotionBackend initialize(RobotType type, FakeApi api) throws Exception {
        VstoneMotionBackend backend = new VstoneMotionBackend(type, api);
        backend.initialize();
        return backend;
    }

    private static String key(Kind kind, int id) {
        return "RC_" + kind + "_" + (id < 10 ? "0" : "") + id;
    }

    private static void profiles() throws Exception {
        profile(RobotType.SOTA, new int[] {1,2,3,4,5,6,7,8}, new int[] {0,-900,0,900,0,0,0,0},
            new int[] {100,100,100,100,100,100,100,100}, new int[] {0,1,2,8,9,10,11,12,13,14},
            new int[] {0,0,0,255,255,255,255,255,255});
        profile(RobotType.COMMU, new int[] {1,2,3,4,5,6,7,8,9,10,11,12,13,14},
            new int[] {0,0,600,0,-600,0,0,0,0,0,0,0,0,0},
            new int[] {100,100,100,100,100,100,100,100,100,100,100,100,50,50},
            new int[] {0,1,2,3,4,5,6,7}, new int[] {0,0,0,0,0,0,0});
        profile(RobotType.DOG, new int[] {1,3,5,7,8}, new int[] {0,0,0,0,0},
            new int[] {100,100,100,100,100}, new int[] {0,1,2}, new int[] {0,0,0});
    }

    private static void profile(RobotType type, int[] ids, int[] poses, int[] torques, int[] leds, int[] ledValues)
            throws Exception {
        FakeApi api = new FakeApi();
        VstoneMotionBackend backend = initialize(type, api);
        List<String> expected = new ArrayList<String>(Arrays.asList("connect", "init", "servoOn"));
        if (type == RobotType.COMMU) expected.add("lipSync:true");
        List<String> keys = new ArrayList<String>();
        for (int id : ids) keys.add(key(Kind.SERVO, id));
        for (int id : leds) keys.add(key(Kind.LED, id));
        equal(keys, api.locks);
        equal(keys.size(), new HashSet<String>(api.locks).size());
        for (String key : keys) expected.add("lock:" + key);
        for (int i = 0; i < ids.length; i++) {
            expected.add("play:" + key(Kind.SERVO, ids[i]));
            verifyPlay(api.plays.get(i), Kind.SERVO, ids[i], poses[i], torques[i], 1500);
        }
        for (int i = 0; i < ledValues.length; i++) {
            expected.add("play:" + key(Kind.LED, leds[i]));
            verifyPlay(api.plays.get(i + ids.length), Kind.LED, leds[i], ledValues[i], null, 1500);
        }
        expected.add("wait:1500");
        equal(expected, api.calls);
        equal(VstoneMotionBackend.State.READY, backend.state());
        api.positions = new Short[ids.length];
        for (short i = 0; i < ids.length; i++) api.positions[i] = (short) (i + 100);
        Map<ChannelId, Short> readings = backend.readAxes();
        equal(ids.length, readings.size());
        for (int i = 0; i < ids.length; i++) equal((short) (i + 100), readings.get(new ChannelId(Kind.SERVO, ids[i])));
        backend.finish();
        Collections.reverse(keys);
        equal(keys, api.unlocks);
        backend.finish();
        equal(keys, api.unlocks);
    }

    private static void verifyPlay(Play play, Kind kind, int id, int raw, Integer torque, int msec) {
        equal(key(kind, id), play.key);
        equal(kind, play.kind);
        equal(id, Byte.toUnsignedInt(play.ids[0]));
        equal((short) raw, play.values[0]);
        if (torque == null) yes(play.torque == null, "Unexpected torque payload");
        else equal(torque.shortValue(), play.torque[0]);
        equal(msec, play.msec);
    }

    private static void send() throws Exception {
        FakeApi api = new FakeApi();
        VstoneMotionBackend backend = initialize(RobotType.SOTA, api);
        try {
            int first = api.plays.size();
            backend.send(HEAD, (short) -1487, 333);
            backend.send(MOUTH, (short) 128, 77);
            equal(first + 2, api.plays.size());
            verifyPlay(api.plays.get(first), Kind.SERVO, 6, -1487, null, 333);
            verifyPlay(api.plays.get(first + 1), Kind.LED, 14, 128, null, 77);
            api.reject = "play:RC_SERVO_06";
            yes(fails(IOException.class, () -> backend.send(HEAD, (short) 1, 5)).getMessage().contains("false"), "Missing false detail");
            api.throwAt = "play:RC_SERVO_06";
            yes(fails(IOException.class, () -> backend.send(HEAD, (short) 1, 5)) == api.fault, "Vendor error identity lost");
            equal(first + 4, api.plays.size());
            equal(18, api.locks.size());
        } finally { backend.finish(); }
    }

    private static void read() throws Exception {
        FakeApi api = new FakeApi();
        VstoneMotionBackend backend = initialize(RobotType.DOG, api);
        try {
            api.positions = new Short[] {-55, 123, 0, 223, 301};
            Map<ChannelId, Short> axes = backend.readAxes();
            equal((short) 123, axes.get(new ChannelId(Kind.SERVO, 3)));
            equal((short) 301, axes.get(new ChannelId(Kind.SERVO, 8)));
            yes(!axes.containsKey(new ChannelId(Kind.SERVO, 2)), "Unexpected contiguous axis mapping");
            fails(UnsupportedOperationException.class, axes::clear);
            for (Short[] invalid : new Short[][] {null, {}, {1,2,3,4}, {1,2,3,4,5,6}, {1,2,null,4,5}}) {
                api.positions = invalid;
                fails(IOException.class, backend::readAxes);
            }
        } finally { backend.finish(); }
    }

    private static void guards() throws Exception {
        FakeApi api = new FakeApi();
        VstoneMotionBackend backend = new VstoneMotionBackend(RobotType.DOG, api);
        fails(IllegalStateException.class, () -> backend.send(HEAD, (short) 0, 1));
        fails(IllegalStateException.class, backend::readAxes);
        yes(api.calls.isEmpty(), "Pre-initialization vendor call");
        backend.initialize();
        int calls = api.calls.size();
        fails(IllegalArgumentException.class, () -> backend.send(HEAD, (short) 0, 1));
        fails(IllegalArgumentException.class, () -> backend.send(MOUTH, (short) 0, 1));
        fails(IllegalStateException.class, backend::initialize);
        equal(calls, api.calls.size());
        backend.finish();
        calls = api.calls.size();
        fails(IllegalStateException.class, () -> backend.send(HEAD, (short) 0, 1));
        fails(IllegalStateException.class, backend::readAxes);
        equal(calls, api.calls.size());
    }

    private static void startupFailures() throws Exception {
        for (String stage : new String[] {"connect", "init", "servoOn", "lipSync:true"}) {
            FakeApi api = new FakeApi();
            if ("connect".equals(stage) || "init".equals(stage)) api.reject = stage;
            else api.throwAt = stage;
            List<String> sequence = Arrays.asList("connect", "init", "servoOn", "lipSync:true");
            fails(IOException.class, () -> VstoneActionLifecycle.start(RobotType.COMMU, new FakeClock(), api));
            equal(sequence.subList(0, sequence.indexOf(stage) + 1), api.calls);
        }
    }

    private static void partialLocks() throws Exception {
        FakeApi api = new FakeApi();
        api.reject = "lock:RC_SERVO_04";
        api.badUnlock = "RC_SERVO_02";
        VstoneMotionBackend backend = new VstoneMotionBackend(RobotType.SOTA, api);
        IOException failure = fails(IOException.class, backend::initialize);
        equal(VstoneMotionBackend.State.START_FAILED, backend.state());
        equal(Arrays.asList("RC_SERVO_01","RC_SERVO_02","RC_SERVO_03","RC_SERVO_04"), api.locks);
        equal(Arrays.asList("RC_SERVO_03","RC_SERVO_02","RC_SERVO_01"), api.unlocks);
        equal(1, failure.getSuppressed().length);
        equal(1, failure.getSuppressed()[0].getSuppressed().length);
        yes(api.plays.isEmpty(), "Unexpected pose after lock failure");
        fails(IllegalStateException.class, backend::readAxes);
        fails(IllegalStateException.class, backend::initialize);
        fails(IllegalStateException.class, backend::finish);
        equal(3, api.unlocks.size());
    }

    private static void initialFailure() throws Exception {
        for (String stage : new String[] {"play:RC_SERVO_02", "wait:1500"}) {
            FakeApi api = new FakeApi();
            if (stage.startsWith("play")) api.reject = stage;
            else api.throwAt = stage;
            fails(IOException.class, () -> VstoneActionLifecycle.start(RobotType.SOTA, new FakeClock(), api));
            equal(18, api.unlocks.size());
            equal(stage.startsWith("play") ? 2 : 17, api.plays.size());
            yes(!api.ready, "Startup was marked complete");
        }
    }

    private static void engineStartFailure() throws Exception {
        FakeApi api = new FakeApi();
        IllegalStateException clockFailure = new IllegalStateException("clock unavailable");
        MonotonicClock clock = () -> { throw clockFailure; };
        yes(fails(IllegalStateException.class, () -> VstoneActionLifecycle.start(RobotType.SOTA, clock, api))
            == clockFailure, "Engine startup error identity lost");
        yes(api.ready, "Backend startup did not reach its normal end");
        equal(18, api.unlocks.size());
    }

    private static void publication() throws Exception {
        FakeApi api = new FakeApi();
        api.waitGate = new FakeBackend.Gate();
        AtomicReference<VstoneActionLifecycle> published = new AtomicReference<VstoneActionLifecycle>();
        AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Thread starter = new Thread(() -> {
            try { published.set(VstoneActionLifecycle.start(RobotType.SOTA, new FakeClock(), api)); }
            catch (Throwable ex) { failure.set(ex); }
        });
        starter.setDaemon(true);
        starter.start();
        try {
            api.waitGate.awaitEntered();
            yes(published.get() == null, "Engine published before startup settled");
        } finally {
            api.waitGate.open();
            starter.join(5000);
            if (published.get() != null) published.get().awaitShutdown();
        }
        yes(!starter.isAlive() && failure.get() == null && published.get() != null, "Startup did not finish");
    }

    private static ActionDefinition definition(ChannelId id, long offset, short value) {
        return new ActionDefinition(Arrays.asList(new TrackDefinition(id,
            Arrays.asList(new ScheduledStep(offset, 100, value)), offset + 100)));
    }

    private static ActionEngine.Snapshot settle(ActionEngine engine) throws Exception {
        for (int i = 0; i <= ActionEngine.MAX_EVENTS + 1; i++) {
            ActionEngine.Snapshot view = get(engine.snapshot());
            if (view.nextEventNanos == null || view.nextEventNanos > view.nowNanos) return view;
        }
        throw new AssertionError("Due events did not drain");
    }

    private static void engine() throws Exception {
        FakeClock clock = new FakeClock();
        FakeApi api = new FakeApi();
        VstoneActionLifecycle lifecycle = VstoneActionLifecycle.start(RobotType.SOTA, clock, api);
        ActionEngine engine = lifecycle.engine();
        try {
            ActionEngine.Accepted first = get(engine.submit(definition(HEAD, 0, (short) -900)));
            settle(engine);
            get(engine.submit(definition(HEAD, 100, (short) 42)));
            equal(ActionEngine.TrackState.REPLACED, settle(engine).actions.get(first.actionId).tracks.get(HEAD));
            ActionEngine.Accepted cancelled = get(engine.submit(definition(MOUTH, 200, (short) 13)));
            yes(get(engine.cancel(cancelled.actionId)), "Expected cancel");
            get(engine.readAxes());
            api.reject = "play:RC_LED_14";
            ActionEngine.Accepted rejected = get(engine.submit(definition(MOUTH, 0, (short) 9)));
            equal(ActionEngine.Outcome.FAILED, settle(engine).actions.get(rejected.actionId).outcome);
            api.throwAt = "play:RC_LED_14";
            ActionEngine.Accepted thrown = get(engine.submit(definition(MOUTH, 0, (short) 9)));
            equal(ActionEngine.Outcome.FAILED, settle(engine).actions.get(thrown.actionId).outcome);
            Set<Long> threads = new HashSet<Long>(api.runtimeThreads);
            equal(1, threads.size());
            yes(!threads.contains(Thread.currentThread().getId()), "Backend ran on test caller");
            equal(18, api.locks.size());
            yes(api.unlocks.isEmpty(), "Action paths unlocked keys");
        } finally { lifecycle.awaitShutdown(); }
        equal(18, api.unlocks.size());
    }

    private static void shutdown() throws Exception {
        FakeApi api = new FakeApi();
        VstoneActionLifecycle lifecycle = VstoneActionLifecycle.start(RobotType.SOTA, new FakeClock(), api);
        ActionEngine engine = lifecycle.engine();
        FakeBackend.Gate gate = new FakeBackend.Gate();
        api.playGate = gate;
        api.terminationRequiredForUnlock = engine.termination();
        try {
            get(engine.submit(definition(HEAD, 0, (short) 3)));
            gate.awaitEntered();
            lifecycle.close();
            lifecycle.close();
            yes(!engine.termination().isDone(), "Termination completed while vendor was blocked");
            yes(api.unlocks.isEmpty(), "Unlock before termination");
            fails(IllegalStateException.class, lifecycle::engine);
            Thread.currentThread().interrupt();
            try { fails(InterruptedException.class, lifecycle::awaitShutdown); }
            finally { Thread.interrupted(); }
            yes(api.unlocks.isEmpty(), "Interrupted wait must not unlock");
        } finally {
            gate.open();
            lifecycle.awaitShutdown();
        }
        yes(engine.termination().isDone(), "Termination required before unlock");
        equal(18, api.unlocks.size());
        int calls = api.calls.size();
        lifecycle.close();
        lifecycle.awaitShutdown();
        fails(ExecutionException.class, () -> get(engine.readAxes()));
        equal(calls, api.calls.size());
    }

    private static void unlockFailure() throws Exception {
        FakeApi api = new FakeApi();
        VstoneActionLifecycle lifecycle = VstoneActionLifecycle.start(RobotType.DOG, new FakeClock(), api);
        api.badUnlock = "RC_LED_01";
        IOException failure = fails(IOException.class, lifecycle::awaitShutdown);
        equal(1, failure.getSuppressed().length);
        equal(8, api.unlocks.size());
        lifecycle.close();
        yes(fails(IOException.class, lifecycle::awaitShutdown) == failure, "Repeated wait lost unlock failure");
        equal(8, api.unlocks.size());
    }

    private static final class BrokenUnlockLogger extends Handler implements AutoCloseable {
        private final Logger logger = Logger.getLogger(VstoneMotionBackend.class.getName());
        private final Level previousLevel = logger.getLevel();
        private final boolean previousParents = logger.getUseParentHandlers();
        int calls;

        BrokenUnlockLogger() {
            logger.setUseParentHandlers(false);
            logger.setLevel(Level.ALL);
            logger.addHandler(this);
        }

        @Override public void publish(LogRecord record) {
            calls++;
            throw new IllegalStateException("broken log handler");
        }

        @Override public void flush() { }

        @Override public void close() {
            logger.removeHandler(this);
            logger.setLevel(previousLevel);
            logger.setUseParentHandlers(previousParents);
        }
    }

    private static void unlockFailureWithBrokenLogger() throws Exception {
        FakeApi api = new FakeApi();
        VstoneActionLifecycle lifecycle = VstoneActionLifecycle.start(RobotType.DOG, new FakeClock(), api);
        api.badUnlock = "RC_LED_01";
        try (BrokenUnlockLogger logger = new BrokenUnlockLogger()) {
            IOException first = fails(IOException.class, lifecycle::awaitShutdown);
            verifyUnlockFailure(api, first);
            for (int i = 0; i < 2; i++) {
                yes(fails(IOException.class, lifecycle::awaitShutdown) == first, "Stored failure was replaced");
            }
            verifyAllUnlocksAttemptedOnce(api);
            equal(0, logger.calls);
        }
    }

    private static void startupFailureWithBrokenLogger() throws Exception {
        FakeApi api = new FakeApi();
        api.reject = "play:RC_SERVO_01";
        api.badUnlock = "RC_LED_01";
        try (BrokenUnlockLogger logger = new BrokenUnlockLogger()) {
            IOException initialFailure =
                fails(IOException.class, () -> VstoneActionLifecycle.start(RobotType.DOG, new FakeClock(), api));
            equal("VSTONE play returned false for SERVO:1 (RC_SERVO_01)", initialFailure.getMessage());
            equal(1, initialFailure.getSuppressed().length);
            verifyUnlockFailure(api, initialFailure.getSuppressed()[0]);
            verifyAllUnlocksAttemptedOnce(api);
            equal(0, logger.calls);
        }
    }

    private static void verifyUnlockFailure(FakeApi api, Throwable failure) {
        yes(failure instanceof IOException, "Unlock failure must be an IOException");
        equal("One or more VSTONE locks could not be released", failure.getMessage());
        equal(1, failure.getSuppressed().length);
        Throwable attempt = failure.getSuppressed()[0];
        equal("VSTONE unlock failed: LED:1 (RC_LED_01)", attempt.getMessage());
        yes(attempt.getCause() == api.fault, "Vendor unlock failure was lost");
    }

    private static void verifyAllUnlocksAttemptedOnce(FakeApi api) {
        equal(8, api.locks.size());
        List<String> expected = new ArrayList<String>(api.locks);
        Collections.reverse(expected);
        equal(expected, api.unlocks);
    }

    private static void concurrentShutdown() throws Exception {
        for (boolean failsToUnlock : new boolean[] {false, true}) {
            FakeApi api = new FakeApi();
            VstoneActionLifecycle lifecycle = VstoneActionLifecycle.start(RobotType.DOG, new FakeClock(), api);
            FakeBackend.Gate firstUnlock = new FakeBackend.Gate();
            api.unlockGate = firstUnlock;
            if (failsToUnlock) api.badUnlock = "RC_LED_01";
            CountDownLatch secondReady = new CountDownLatch(1);
            FutureTask<IOException> first = new FutureTask<IOException>(() -> awaitUnlockResult(lifecycle));
            FutureTask<IOException> second = new FutureTask<IOException>(() -> {
                secondReady.countDown();
                return awaitUnlockResult(lifecycle);
            });
            Thread firstCaller = new Thread(first, "first-shutdown-caller");
            Thread secondCaller = new Thread(second, "second-shutdown-caller");
            firstCaller.setDaemon(true);
            secondCaller.setDaemon(true);
            firstCaller.start();
            try {
                firstUnlock.awaitEntered();
                secondCaller.start();
                yes(secondReady.await(5, TimeUnit.SECONDS), "Second caller did not arrive");
                yes(!first.isDone() && !second.isDone(), "Shutdown completed while unlock was blocked");
            } finally {
                firstUnlock.open();
            }
            IOException firstResult = get(first);
            IOException secondResult = get(second);
            yes(firstResult == secondResult, "Shutdown results differ between callers");
            if (failsToUnlock) verifyUnlockFailure(api, firstResult);
            else yes(firstResult == null, "Shutdown should succeed for both callers");
            verifyAllUnlocksAttemptedOnce(api);
        }
    }

    private static IOException awaitUnlockResult(VstoneActionLifecycle lifecycle) throws Exception {
        try {
            lifecycle.awaitShutdown();
            return null;
        } catch (IOException failure) {
            return failure;
        }
    }
}
