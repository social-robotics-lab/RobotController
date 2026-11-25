package action;

import action.ChannelCatalog.RobotType;
import action.ChannelId.Kind;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Runs the real lifecycle and backend with an API that has no vendor objects. */
public final class VstoneLifecycleTestFixture {
    public static final class Gate {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        public void block() throws InterruptedException {
            entered.countDown();
            if (!release.await(8, TimeUnit.SECONDS)) throw new AssertionError("Fake gate was not released");
        }

        public void awaitEntered() throws InterruptedException {
            if (!entered.await(8, TimeUnit.SECONDS)) throw new AssertionError("Fake gate was not entered");
        }

        public void open() { release.countDown(); }
    }

    public static final class Send {
        public final ChannelId id;
        public final short value;
        public final int duration;
        private Send(Kind kind, byte id, short value, int duration) {
            this.id = new ChannelId(kind, id & 0xff);
            this.value = value;
            this.duration = duration;
        }
    }

    public final ChannelCatalog catalog;
    public final AtomicInteger reads = new AtomicInteger();
    public volatile Gate beforeReady;
    public volatile Gate inRead;
    public volatile IOException connectFailure;
    public volatile IOException initialFailure;
    public volatile IOException unlockFailure;
    public volatile IOException terminationFailure;
    public volatile boolean failHold;
    public volatile Short[] values;

    private final RobotType type;
    private final FakeClock clock = new FakeClock();
    private final List<String> heldKeys = Collections.synchronizedList(new ArrayList<>());
    private final List<String> unlocks = Collections.synchronizedList(new ArrayList<>());
    private final List<Send> sends = Collections.synchronizedList(new ArrayList<>());

    public VstoneLifecycleTestFixture(RobotType type) {
        this.type = type;
        catalog = new ChannelCatalog(type);
        int count = catalog.getChannels(Kind.SERVO).size();
        values = new Short[count];
        for (int i = 0; i < count; i++) values[i] = (short) (71 * i - 205);
    }

    public VstoneActionLifecycle start() throws Exception {
        MonotonicClock lifetime = new MonotonicClock() {
            @Override public long nanoTime() { return clock.nanoTime(); }
            @Override public void await(Object monitor, long delay) throws InterruptedException {
                clock.await(monitor, delay);
            }
            @Override public AutoCloseable onAdvance(Runnable wakeup) {
                AutoCloseable registration = clock.onAdvance(wakeup);
                return () -> {
                    registration.close();
                    if (terminationFailure != null) throw terminationFailure;
                };
            }
        };
        return VstoneActionLifecycle.start(type, lifetime, new VstoneMotionBackend.Api() {
            @Override public boolean connect() throws IOException {
                if (connectFailure != null) throw connectFailure;
                return true;
            }
            @Override public boolean initialize() { return true; }
            @Override public void servoOn() { }
            @Override public void enableLipSync() { }
            @Override public boolean lock(String key, Kind kind, Byte[] ids) {
                heldKeys.add(key);
                return true;
            }
            @Override public void unlock(String key, Kind kind, Byte[] ids) throws IOException {
                unlocks.add(key);
                if (unlockFailure != null && key.equals(heldKeys.get(0))) throw unlockFailure;
            }
            @Override public boolean play(String key, Kind kind, Byte[] ids, Short[] raw,
                    Short[] torque, int duration) {
                if (duration != VstoneMotionBackend.INITIAL_MSEC) {
                    sends.add(new Send(kind, ids[0], raw[0], duration));
                }
                return !failHold || duration != 100;
            }
            @Override public Short[] readPositions() throws Exception {
                reads.incrementAndGet();
                Gate gate = inRead;
                if (gate != null) gate.block();
                Short[] snapshot = values;
                return snapshot == null ? null : Arrays.copyOf(snapshot, snapshot.length);
            }
            @Override public void awaitInitialMotion(int duration) throws Exception {
                Gate gate = beforeReady;
                if (gate != null) gate.block();
                if (initialFailure != null) throw initialFailure;
            }
        });
    }

    public void advance(long millis) { clock.advanceMsec(millis); }

    public List<Send> sends() {
        synchronized (sends) { return new ArrayList<>(sends); }
    }
    public List<String> unlocks() {
        synchronized (unlocks) { return new ArrayList<>(unlocks); }
    }

    public static ActionEngine.Snapshot settle(ActionEngine engine) throws Exception {
        for (int i = 0; i <= ActionEngine.MAX_EVENTS; i++) {
            ActionEngine.Snapshot snapshot = get(engine.snapshot());
            if (snapshot.nextEventNanos == null || snapshot.nextEventNanos > snapshot.nowNanos) return snapshot;
        }
        throw new AssertionError("Due events did not settle");
    }

    public static <T> T get(Future<T> future) throws Exception { return future.get(8, TimeUnit.SECONDS); }
}
