package action;

import action.ChannelCatalog.RobotType;
import action.ChannelId.Kind;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

public final class VstoneLifecycleEvidenceTest {
    private static int groups;
    private static int checks;

    public static void main(String[] args) throws Exception {
        for (RobotType type : RobotType.values()) happyPath(type);
        badIds();
        releaseFailure();
        System.out.println("ALL VSTONE EVIDENCE TESTS PASSED (" + groups + " groups, " + checks + " checks)");
    }

    private static void happyPath(RobotType type) throws Exception {
        Api api = new Api(type);
        VstoneLifecycleEvidence evidence = new VstoneLifecycleEvidence();
        VstoneActionLifecycle lifecycle = VstoneActionLifecycle.start(type, new FakeClock(), api, evidence);
        eq(Arrays.asList("connect", "initialize", "ids", "servoOn"), api.calls.subList(0, 4));
        List<String> active = evidence.snapshot();
        try { active.clear(); throw new AssertionError("Mutable evidence"); }
        catch (UnsupportedOperationException expected) { checks++; }
        int count = 1;
        for (Kind kind : Kind.values()) {
            count += new ChannelCatalog(type).getChannels(kind).size();
        }
        eq(count, active.size());
        eq(true, active.get(0).endsWith("result=MATCH"));
        for (String line : active.subList(1, count)) {
            eq(true, line.endsWith("acquire=ACQUIRED release=NOT_ATTEMPTED"));
        }
        lifecycle.close();
        lifecycle.awaitShutdown();
        lifecycle.awaitShutdown();
        eq(count - 1, Collections.frequency(api.calls, "unlock"));
        for (String line : evidence.snapshot().subList(1, count)) {
            eq(true, line.endsWith("acquire=ACQUIRED release=RETURNED"));
        }
        eq(true, active.get(1).endsWith("release=NOT_ATTEMPTED"));
        if (type == RobotType.SOTA) {
            eq(true, evidence.snapshot().stream().anyMatch(line -> line.contains("key=RC_LED_14 ")));
        }
        Api legacy = new Api(type);
        VstoneActionLifecycle nonOptIn = VstoneActionLifecycle.start(type, new FakeClock(), legacy);
        nonOptIn.close();
        nonOptIn.awaitShutdown();
        eq(false, legacy.calls.contains("ids"));
        groups++;
    }

    private static void badIds() throws Exception {
        Api desired = new Api(RobotType.DOG);
        Byte[] reversed = desired.ids.clone();
        Collections.reverse(Arrays.asList(reversed));
        Byte[] duplicate = desired.ids.clone();
        duplicate[1] = duplicate[0];
        Byte[] missing = desired.ids.clone();
        missing[1] = null;
        Byte[] unknown = desired.ids.clone();
        unknown[1] = (byte) 255;
        for (Byte[] value : new Byte[][]{null, reversed, duplicate, missing, unknown, new Byte[]{1}}) {
            Api api = new Api(RobotType.DOG);
            api.ids = value;
            VstoneLifecycleEvidence evidence = new VstoneLifecycleEvidence();
            IOException cause = io(() -> VstoneActionLifecycle.start(RobotType.DOG, new FakeClock(), api, evidence));
            eq(true, cause.getMessage().contains("ID"));
            eq(Arrays.asList("connect", "initialize", "ids"), api.calls);
            eq(false, evidence.snapshot().get(0).endsWith("result=MATCH"));
            eq(true, evidence.snapshot().get(1).endsWith("acquire=NOT_ATTEMPTED release=NOT_ATTEMPTED"));
        }
        groups++;
    }

    private static void releaseFailure() throws Exception {
        Api api = new Api(RobotType.SOTA);
        api.unlockFailure = new IOException("injected unlock");
        VstoneLifecycleEvidence evidence = new VstoneLifecycleEvidence();
        VstoneActionLifecycle lifecycle = VstoneActionLifecycle.start(RobotType.SOTA, new FakeClock(), api, evidence);
        lifecycle.close();
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch run = new CountDownLatch(1);
        List<FutureTask<IOException>> tasks = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            FutureTask<IOException> task = new FutureTask<>(() -> {
                ready.countDown();
                if (!run.await(8, TimeUnit.SECONDS)) throw new AssertionError("Concurrent shutdown start missing");
                return io(lifecycle::awaitShutdown);
            });
            tasks.add(task);
            Thread thread = new Thread(task, "fake-evidence-shutdown");
            thread.setDaemon(true);
            thread.start();
        }
        eq(true, ready.await(8, TimeUnit.SECONDS));
        run.countDown();
        IOException first = tasks.get(0).get(8, TimeUnit.SECONDS);
        eq(first, tasks.get(1).get(8, TimeUnit.SECONDS));
        eq(first, io(lifecycle::awaitShutdown));
        eq(18, Collections.frequency(api.calls, "unlock"));
        eq(1L, evidence.snapshot().stream().filter(x -> x.endsWith("release=FAILED")).count());
        api = new Api(RobotType.SOTA);
        api.lockFailure = true;
        Api partial = api;
        VstoneLifecycleEvidence partialEvidence = new VstoneLifecycleEvidence();
        io(() -> VstoneActionLifecycle.start(RobotType.SOTA, new FakeClock(), partial, partialEvidence));
        eq(1, Collections.frequency(partial.calls, "unlock"));
        eq(1L, partialEvidence.snapshot().stream().filter(x -> x.contains("acquire=FAILED_UNCONFIRMED")).count());
        groups++;
    }

    private interface Test { void run() throws Exception; }

    private static IOException io(Test test) throws Exception {
        try { test.run(); }
        catch (IOException ex) { checks++; return ex; }
        throw new AssertionError("Expected IOException");
    }

    private static void eq(Object expected, Object actual) {
        checks++;
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError("Expected " + expected + ", got " + actual);
        }
    }

    private static final class Api implements VstoneMotionBackend.Api {
        final List<String> calls = new ArrayList<>();
        Byte[] ids;
        IOException unlockFailure;
        boolean lockFailure;
        int locks;

        Api(RobotType type) {
            switch (type) {
            case SOTA: ids = new Byte[]{1,2,3,4,5,6,7,8}; break;
            case COMMU: ids = new Byte[]{1,2,3,4,5,6,7,8,9,10,11,12,13,14}; break;
            case DOG: ids = new Byte[]{1,3,5,7,8}; break;
            default: throw new AssertionError(type);
            }
        }

        @Override public boolean connect() { calls.add("connect"); return true; }
        @Override public boolean initialize() { calls.add("initialize"); return true; }
        @Override public Byte[] defaultIds() { calls.add("ids"); return ids; }
        @Override public void servoOn() { calls.add("servoOn"); }
        @Override public void enableLipSync() { calls.add("lipSync"); }
        @Override public boolean lock(String key, Kind kind, Byte[] channel) {
            calls.add("lock");
            return ++locks != 2 || !lockFailure;
        }
        @Override public void unlock(String key, Kind kind, Byte[] channel) throws IOException {
            calls.add("unlock");
            if (unlockFailure != null && Collections.frequency(calls, "unlock") == 1) throw unlockFailure;
        }
        @Override public boolean play(String key, Kind kind, Byte[] channel, Short[] raw,
                Short[] torque, int msec) { return true; }
        @Override public Short[] readPositions() { throw new AssertionError(); }
        @Override public void awaitInitialMotion(int msec) { }
    }
}
