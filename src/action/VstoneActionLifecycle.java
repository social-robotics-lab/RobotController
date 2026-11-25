package action;

import action.ChannelCatalog.RobotType;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.ExecutionException;

/** P3 composition root. The caller owns transport admission and must invoke both
 * close and awaitShutdown. No JVM shutdown hook or physical stop is installed.
 */
public final class VstoneActionLifecycle {
    private final VstoneMotionBackend backend;
    private final ActionEngine engine;
    private boolean stopping;

    private VstoneActionLifecycle(VstoneMotionBackend backend, ActionEngine engine) {
        this.backend = backend;
        this.engine = engine;
    }

    /** Explicit production entry point with optional operator evidence. */
    public static VstoneActionLifecycle start(RobotType type, MonotonicClock clock) throws Exception {
        return start(type, clock, (VstoneLifecycleEvidence) null);
    }

    public static VstoneActionLifecycle start(RobotType type, MonotonicClock clock, VstoneLifecycleEvidence evidence)
            throws Exception {
        return start(type, clock, new VstonePublicApi(type), evidence);
    }

    static VstoneActionLifecycle start(RobotType type, MonotonicClock clock, VstoneMotionBackend.Api api) throws Exception {
        return start(type, clock, api, null);
    }

    static VstoneActionLifecycle start(RobotType type, MonotonicClock clock, VstoneMotionBackend.Api api,
            VstoneLifecycleEvidence evidence) throws Exception {
        Objects.requireNonNull(clock, "clock");
        VstoneMotionBackend backend = new VstoneMotionBackend(type, api, evidence);
        backend.initialize();
        try {
            return new VstoneActionLifecycle(backend, new ActionEngine(backend, clock));
        } catch (RuntimeException | Error failure) {
            try { backend.finish(); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    public synchronized ActionEngine engine() {
        if (stopping) throw new IllegalStateException("VSTONE lifecycle is stopping");
        return engine;
    }

    /** Stop Engine admission without waiting for an in-flight vendor operation. */
    public synchronized void close() {
        if (stopping) return;
        engine.close();
        stopping = true;
    }

    /** Wait for the Engine's Backend cutoff before unlocking. A failed or interrupted
     * wait leaves the keys held. An interrupted caller may retry this method.
     */
    public void awaitShutdown() throws InterruptedException, ExecutionException, IOException {
        close();
        engine.termination().get();
        backend.finish();
    }
}
