package action;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/** Logical time only: worker waits for advances/requests, never real-time polling. */
final class FakeClock implements MonotonicClock {
    private final AtomicLong time;
    private final CopyOnWriteArrayList<Runnable> wakeups = new CopyOnWriteArrayList<Runnable>();
    FakeClock() { this(0); }
    FakeClock(long origin) { time = new AtomicLong(origin); }
    @Override public long nanoTime() { return time.get(); }
    void advanceMsec(long delta) { advanceNanos(Math.multiplyExact(delta, 1000000L)); }
    void advanceNanos(long delta) {
        if (delta < 0) throw new IllegalArgumentException("Backwards advance");
        time.updateAndGet(current -> Math.addExact(current, delta));
        for (Runnable wakeup : wakeups) wakeup.run();
    }
    @Override public void await(Object monitor, long ignored) throws InterruptedException { monitor.wait(); }
    @Override public AutoCloseable onAdvance(Runnable wakeup) {
        wakeups.add(wakeup); return () -> wakeups.remove(wakeup);
    }
    int listeners() { return wakeups.size(); }
}
