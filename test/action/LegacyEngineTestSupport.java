package action;

import action.ActionEngine.Code;
import action.ActionEngine.EngineException;
import action.ActionEngine.Snapshot;
import action.ChannelCatalog.RobotType;
import action.ChannelId.Kind;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class LegacyEngineTestSupport {
    static final ChannelId OTHER = new ChannelId(Kind.SERVO, 200);
    static final ChannelId LED = new ChannelId(Kind.LED, 8);
    static final ChannelId DOG_ELBOW = new ChannelCatalog(RobotType.DOG).requireChannel(Kind.SERVO, "R_ELBO").getId();
    static final long MS = 1000000L;

    interface Test { void run() throws Exception; }

    static final class Checks {
        private int groups;
        private int count;

        void group(String name, Test test) throws Exception {
            test.run();
            groups++;
            System.out.println("PASS " + name);
        }

        void eq(Object expected, Object actual) {
            count++;
            if (!java.util.Objects.equals(expected, actual)) {
                throw new AssertionError("Expected " + expected + ", got " + actual);
            }
        }

        void yes(boolean value) { eq(true, value); }

        void failure(Code code, Future<?> result) throws Exception {
            try {
                get(result);
                throw new AssertionError("Expected " + code);
            } catch (ExecutionException ex) {
                eq(code, ((EngineException) ex.getCause()).getCode());
            }
        }

        void done(String name) {
            System.out.println("ALL " + name + " PASSED (" + groups + " groups, " + count + " checks)");
        }
    }

    static final class Fixture implements AutoCloseable {
        final ChannelCatalog catalog;
        final LegacyMotionAdapter adapter;
        final TestClock clock = new TestClock();
        final FakeBackend backend = new FakeBackend(clock.time);
        final ActionEngine engine;
        volatile Map<ChannelId, Short> axes;

        Fixture(RobotType robot) {
            catalog = new ChannelCatalog(robot);
            adapter = new LegacyMotionAdapter(catalog);
            axes = completeAxes(catalog);
            engine = new ActionEngine(new MotionBackend() {
                @Override public void send(ChannelId channel, short value, int msec) throws Exception {
                    backend.send(channel, value, msec);
                }
                @Override public Map<ChannelId, Short> readAxes() throws Exception {
                    backend.readAxes();
                    return axes;
                }
            }, clock);
        }

        ActionEngine.Accepted idle(String options) throws Exception {
            ActionEngine.Accepted accepted = get(engine.startLegacyIdle(adapter.parseIdle(options)));
            settle(engine);
            return accepted;
        }

        void advance(long msec) { clock.time.advanceMsec(msec); }

        @Override public void close() {
            clock.release();
            engine.close();
            try { get(engine.termination()); }
            catch (Exception ex) { throw new AssertionError("Engine failed to terminate", ex); }
        }
    }

    /** Pauses only at clock observations outside the engine monitor. */
    static final class TestClock implements MonotonicClock {
        final FakeClock time = new FakeClock();
        private volatile Pause pause;

        Pause pause(String method, int observation, String excluded) {
            Pause next = new Pause(method, observation, excluded);
            pause = next;
            return next;
        }

        void release() {
            Pause current = pause;
            if (current != null) current.gate.open();
        }

        @Override public long nanoTime() {
            Pause current = pause;
            if (current != null && current.matches() && --current.remaining == 0) {
                try { current.gate.enter(); }
                catch (Exception ex) { throw new AssertionError(ex); }
            }
            return time.nanoTime();
        }

        @Override public void await(Object monitor, long delay) throws InterruptedException { time.await(monitor, delay); }
        @Override public AutoCloseable onAdvance(Runnable wakeup) { return time.onAdvance(wakeup); }
    }

    static final class Pause {
        final FakeBackend.Gate gate = new FakeBackend.Gate();
        final String method;
        final String excluded;
        int remaining;

        Pause(String method, int remaining, String excluded) {
            this.method = method;
            this.remaining = remaining;
            this.excluded = excluded;
        }

        boolean matches() {
            if (remaining <= 0) return false;
            boolean matched = false;
            for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
                if (!frame.getClassName().equals(ActionEngine.class.getName())) continue;
                if (frame.getMethodName().equals(excluded)) return false;
                if (frame.getMethodName().equals(method)) matched = true;
            }
            return matched;
        }
    }

    static Map<ChannelId, Short> completeAxes(ChannelCatalog catalog) {
        List<ChannelId> ids = new ArrayList<ChannelId>();
        for (ChannelCatalog.Channel entry : catalog.getChannels(Kind.SERVO).values()) ids.add(entry.getId());
        ids.sort((a, b) -> Integer.compare(b.getId(), a.getId()));
        Map<ChannelId, Short> result = new LinkedHashMap<ChannelId, Short>();
        for (ChannelId id : ids) result.put(id, (short) (id.getId() * 37 - 211));
        return result;
    }

    static <T> T get(Future<T> future) throws Exception { return future.get(5, TimeUnit.SECONDS); }

    static Snapshot settle(ActionEngine engine) throws Exception {
        for (int i = 0; i <= ActionEngine.MAX_EVENTS + 1; i++) {
            Snapshot snapshot = get(engine.snapshot());
            if (snapshot.nextEventNanos == null || snapshot.nextEventNanos > snapshot.nowNanos) return snapshot;
        }
        throw new AssertionError("Due events did not drain");
    }

    static TrackDefinition steps(ChannelId id, int count, long offset, int duration, int value) {
        List<ScheduledStep> steps = new ArrayList<ScheduledStep>(count);
        for (int i = 0; i < count; i++) steps.add(new ScheduledStep(offset + (long) i * duration, duration, (short) value));
        return new TrackDefinition(id, steps, offset + (long) count * duration);
    }

    static ActionDefinition action(TrackDefinition... tracks) {
        return new ActionDefinition(java.util.Arrays.asList(tracks));
    }

    static ActionDefinition single(ChannelId id, long offset) {
        return action(steps(id, 1, offset, 11, 41));
    }

    static ActionDefinition filler(ChannelId id, int events) {
        return action(steps(id, events - 1, 100000, 1, 12));
    }

    static void setOrder(ActionEngine engine, String name, long value) throws Exception {
        Field field = ActionEngine.class.getDeclaredField(name);
        field.setAccessible(true);
        field.setLong(engine, value);
    }

    static void await(CountDownLatch latch) throws Exception {
        if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("Latch timeout");
    }

    static void closeWhileBlocked(ActionEngine engine) throws Exception {
        CountDownLatch returned = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Thread closer = new Thread(() -> {
            try { engine.close(); }
            catch (Throwable ex) { failure.set(ex); }
            finally { returned.countDown(); }
        });
        closer.setDaemon(true);
        closer.start();
        await(returned);
        if (failure.get() != null) throw new AssertionError(failure.get());
    }
}
