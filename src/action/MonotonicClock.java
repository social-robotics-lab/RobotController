package action;

import java.util.concurrent.TimeUnit;

/** nanoTime-style clock. Differences must be monotonic within the engine lifetime. */
public interface MonotonicClock {
    long nanoTime();
    /** Called with monitor held; wakeups may be spurious. */
    default void await(Object monitor, long delayNanos) throws InterruptedException {
        if (delayNanos == Long.MAX_VALUE) monitor.wait();
        else TimeUnit.NANOSECONDS.timedWait(monitor, delayNanos);
    }
    /** Fake clocks wake the worker on explicit advances; production needs no hook. */
    default AutoCloseable onAdvance(Runnable wakeup) { return () -> { }; }
    static MonotonicClock system() { return System::nanoTime; }
}
