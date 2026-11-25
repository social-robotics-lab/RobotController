package action;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

final class FakeBackend implements MotionBackend {
    static final class Call {
        final ChannelId channel;
        final short value;
        final int msec;
        final long time;
        final long thread;
        Call(ChannelId channel, short value, int msec, long time) {
            this.channel = channel; this.value = value; this.msec = msec;
            this.time = time; thread = Thread.currentThread().getId();
        }
    }
    static final class Gate {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        void enter() throws Exception { entered.countDown(); await(release); }
        void awaitEntered() throws Exception { await(entered); }
        void open() { release.countDown(); }
        private static void await(CountDownLatch latch) throws Exception {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("Fake backend gate timeout");
        }
    }
    private final MonotonicClock clock;
    private final List<Call> calls = Collections.synchronizedList(new ArrayList<Call>());
    volatile Gate sendGate;
    volatile Gate readGate;
    volatile Short failValue;
    volatile boolean failRead;
    FakeBackend(MonotonicClock clock) { this.clock = clock; }
    @Override public void send(ChannelId channel, short value, int msec) throws Exception {
        calls.add(new Call(channel, value, msec, clock.nanoTime()));
        Gate gate = sendGate; sendGate = null;
        if (gate != null) gate.enter();
        if (failValue != null && failValue.shortValue() == value) throw new IOException("injected send failure");
    }
    @Override public Map<ChannelId, Short> readAxes() throws Exception {
        calls.add(new Call(null, (short) 0, 0, clock.nanoTime()));
        Gate gate = readGate; readGate = null;
        if (gate != null) gate.enter();
        if (failRead) throw new IOException("injected read failure");
        Map<ChannelId, Short> result = new LinkedHashMap<ChannelId, Short>();
        result.put(new ChannelId(ChannelId.Kind.SERVO, 1), (short) 123);
        return result;
    }
    List<Call> calls() { synchronized (calls) { return new ArrayList<Call>(calls); } }
}
