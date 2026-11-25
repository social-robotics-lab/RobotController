package action;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.concurrent.Future;
import java.util.logging.Logger;
import org.json.JSONObject;

/** Single-worker Action runtime. All mutable Run/event/backend state is worker-owned.
 * The gate protects only request publication, stop and wait/wakeup, never backend I/O.
 * Futures report acceptance, not playback completion. Receipt Futures are not
 * cancellable; explicit cancel(ActionId) is required. Result
 * publication only wakes get() waiters and never invokes caller callbacks.
 */
public final class ActionEngine implements AutoCloseable {
    public static final int MAX_PENDING_REQUESTS = 16;
    public static final int MAX_EVENTS = 4096;
    public static final int MAX_HISTORY = 128;
    public static final long HISTORY_NANOS = 60000000000L;
    private static final long NANOS_PER_MSEC = 1000000L;
    private static final Logger LOG = Logger.getLogger(ActionEngine.class.getName());
    public enum State { RUNNING, FINISHED }
    public enum Outcome { COMPLETED, PARTIALLY_COMPLETED, INTERRUPTED, FAILED }
    public enum TrackState { ACTIVE, COMPLETED, REPLACED, CANCELLED, FAILED }
    public enum Code { INVALID_REQUEST, RESOURCE_LIMIT, ENGINE_UNAVAILABLE, INTERNAL_ERROR }
    public static final class EngineException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final Code code;
        EngineException(Code code, String message) { super(message); this.code = code; }
        public Code getCode() { return code; }
    }
    public static final class Accepted {
        public final UUID actionId;
        /** Nanoseconds relative to the engine clock origin. */
        public final long startNanos;
        public final long acceptanceOrder;
        private Accepted(UUID id, long start, long order) { actionId = id; startNanos = start; acceptanceOrder = order; }
    }
    public static final class ActionView {
        public final UUID actionId;
        public final long startNanos;
        public final long acceptanceOrder;
        public final State state;
        public final Outcome outcome;
        public final Map<ChannelId, TrackState> tracks;
        private ActionView(Run run) {
            actionId = run.id; startNanos = run.start; acceptanceOrder = run.acceptanceOrder;
            state = run.state; outcome = run.outcome;
            Map<ChannelId, TrackState> copy = new LinkedHashMap<ChannelId, TrackState>();
            for (Track track : run.tracks) copy.put(track.definition.getChannel(), track.state);
            tracks = Collections.unmodifiableMap(copy);
        }
    }
    /** Internal diagnostics only, not a TCP status API. */
    public static final class Snapshot {
        public final long nowNanos;
        public final Long nextEventNanos;
        public final int eventCount;
        public final int historyCount;
        public final Map<UUID, ActionView> actions;
        final UUID latestLegacyMotionId;
        final Long nextIdleNanos;
        final Integer nextIdlePose;
        private Snapshot(long now, PriorityQueue<Event> events, Map<UUID, Run> active,
                Map<UUID, Run> history, UUID latestLegacyMotionId, Idle idle) {
            this.latestLegacyMotionId = latestLegacyMotionId;
            nextIdleNanos = idle == null ? null : idle.next.due;
            nextIdlePose = idle == null ? null : idle.index;
            nowNanos = now; eventCount = events.size(); historyCount = history.size();
            nextEventNanos = events.isEmpty() ? null : events.peek().due;
            Map<UUID, ActionView> copy = new LinkedHashMap<UUID, ActionView>();
            for (Run run : history.values()) copy.put(run.id, new ActionView(run));
            for (Run run : active.values()) copy.put(run.id, new ActionView(run));
            actions = Collections.unmodifiableMap(copy);
        }
    }
    private static final class Run {
        final UUID id = UUID.randomUUID();
        long start;
        final long acceptanceOrder;
        final boolean legacyIdle;
        final List<Track> tracks = new ArrayList<Track>();
        State state = State.RUNNING;
        Outcome outcome;
        long finished;
        Run(long order, boolean legacyIdle) {
            acceptanceOrder = order;
            this.legacyIdle = legacyIdle;
        }
    }
    private static final class Track {
        final Run run;
        final TrackDefinition definition;
        long logicalEnd;
        TrackState state = TrackState.ACTIVE;
        int sent;
        Event completion;
        Track(Run run, TrackDefinition definition, long end) {
            this.run = run; this.definition = definition; logicalEnd = end;
        }
    }
    private static final class Idle {
        final LegacyIdleDefinition definition;
        int index;
        Event next;
        Idle(LegacyIdleDefinition definition) { this.definition = definition; }
    }
    private static final class Event {
        final Track track;
        final ScheduledStep step;
        final Idle idle;
        final long order;
        long due;

        Event(Track track, ScheduledStep step, long due, long order) {
            this(track, step, null, due, order);
        }
        Event(Idle idle, long due, long order) {
            this(null, null, idle, due, order);
        }
        private Event(Track track, ScheduledStep step, Idle idle, long due, long order) {
            this.track = track; this.step = step; this.idle = idle; this.due = due; this.order = order;
        }
    }
    private static final class Admission {
        final Set<Track> cancelledIdle;
        final Set<Track> replaced;
        final Event discardedCycle;
        final Run run;
        final List<Event> events;
        long maxOffset;

        Admission(Set<Track> cancelledIdle, Set<Track> replaced, Event discardedCycle, Run run, int added) {
            this.cancelledIdle = cancelledIdle;
            this.replaced = replaced;
            this.discardedCycle = discardedCycle;
            this.run = run;
            events = new ArrayList<Event>(added);
        }
    }
    /** Deliberately exposes only Future: completion cannot run arbitrary callbacks
     * on the worker or under gate. Receipt/termination waits are not cancellable.
     */
    private static final class Result<T> implements Future<T> {
        private final CountDownLatch ready = new CountDownLatch(1);
        private final Object completionLock = new Object();
        private T value;
        private Throwable failure;
        void complete(T value) {
            synchronized (completionLock) {
                if (isDone()) return;
                this.value = value; ready.countDown();
            }
        }
        void completeExceptionally(Throwable failure) {
            synchronized (completionLock) {
                if (isDone()) return;
                this.failure = failure; ready.countDown();
            }
        }
        @Override public boolean cancel(boolean mayInterruptIfRunning) { return false; }
        @Override public boolean isCancelled() { return false; }
        @Override public boolean isDone() { return ready.getCount() == 0; }
        @Override public T get() throws InterruptedException, ExecutionException {
            ready.await(); return resolved();
        }
        @Override public T get(long timeout, TimeUnit unit)
                throws InterruptedException, ExecutionException, TimeoutException {
            if (!ready.await(timeout, unit)) throw new TimeoutException();
            return resolved();
        }
        private T resolved() throws ExecutionException {
            if (failure != null) throw new ExecutionException(failure);
            return value;
        }
    }
    private abstract static class Request<T> {
        final Result<T> result = new Result<T>();
        boolean committed; // gate-owned; close releases only uncommitted requests
        final void commit(T value) { committed = true; result.complete(value); }
        abstract T execute();
    }
    /** External logging handlers must not run on the scheduling worker or gate.
     * One JVM-wide daemon, bounded backlog, and an explicit overflow diagnostic.
     * A stalled handler cannot stall motion or termination; it may delay audit
     * delivery. Overflow never changes Action state or silently allocates memory.
     */
    private static final class Audit {
        private static final ArrayBlockingQueue<LogRecord> QUEUE = new ArrayBlockingQueue<LogRecord>(MAX_EVENTS);
        private static final AtomicLong DROPPED = new AtomicLong();
        static {
            Thread logger = new Thread(() -> {
                while (true) {
                    try {
                        LogRecord record = QUEUE.take();
                        long dropped = DROPPED.getAndSet(0);
                        if (dropped != 0) LOG.warning("Action audit backlog overflow; dropped records=" + dropped);
                        LOG.log(record);
                    } catch (InterruptedException ex) { Thread.currentThread().interrupt(); return; }
                    catch (RuntimeException ex) { DROPPED.incrementAndGet(); }
                }
            }, "action-audit");
            logger.setDaemon(true); logger.start();
        }
        static void offer(Level level, String message) {
            if (LOG.isLoggable(level) && !QUEUE.offer(new LogRecord(level, message))) DROPPED.incrementAndGet();
        }
    }
    private static void audit(Level level, String message) { Audit.offer(level, message); }
    private final MotionBackend backend;
    private final MonotonicClock clock;
    private final long origin;
    private final Object gate = new Object();
    private final Deque<Request<?>> requests = new ArrayDeque<Request<?>>();
    private final Map<UUID, Run> active = new LinkedHashMap<UUID, Run>();
    private final Map<UUID, Run> history = new LinkedHashMap<UUID, Run>();
    private final Map<ChannelId, Track> channels = new HashMap<ChannelId, Track>();
    private final PriorityQueue<Event> events = new PriorityQueue<Event>(11,
        Comparator.comparingLong((Event e) -> e.due).thenComparingLong(e -> e.order));
    private final Result<Snapshot> terminated = new Result<Snapshot>();
    private final AutoCloseable clockRegistration;
    private boolean accepting = true;
    private Request<?> inFlight;
    private long lastNow;
    private long eventOrder;
    private long acceptanceOrder;
    private UUID latestLegacyMotionId;
    private Idle idle;
    private boolean preferRequest;

    public ActionEngine(MotionBackend backend, MonotonicClock clock) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.clock = Objects.requireNonNull(clock, "clock");
        origin = clock.nanoTime();
        clockRegistration = clock.onAdvance(() -> { synchronized (gate) { gate.notifyAll(); } });
        Thread worker = new Thread(this::work, "action-engine-" + UUID.randomUUID());
        worker.setDaemon(true);
        worker.start();
    }
    public Future<Accepted> submit(ActionDefinition definition) {
        return submitDefinition(definition, false, Function.identity());
    }

    /** Internal admission for the legacy adapter. An empty definition has no Action ID. */
    public Future<Optional<Accepted>> submitLegacyPose(Optional<ActionDefinition> definition) {
        return submitLegacy(definition, false);
    }

    public Future<Optional<Accepted>> submitLegacyMotion(Optional<ActionDefinition> definition) {
        return submitLegacy(definition, true);
    }

    private Future<Optional<Accepted>> submitLegacy(Optional<ActionDefinition> definition, boolean legacyMotion) {
        Objects.requireNonNull(definition, "definition");
        if (definition.isPresent()) return submitDefinition(definition.get(), legacyMotion, Optional::of);
        return enqueue(new Request<Optional<Accepted>>() {
            @Override Optional<Accepted> execute() { return Optional.empty(); }
        });
    }

    private <T> Future<T> submitDefinition(ActionDefinition definition, boolean legacyMotion,
            Function<Accepted, T> receipt) {
        Objects.requireNonNull(definition, "definition");
        if ((long) definition.getStepCount() + definition.getTracks().size() > MAX_EVENTS) {
            Result<T> rejected = new Result<T>();
            rejected.completeExceptionally(error(Code.RESOURCE_LIMIT, "Definition exceeds event capacity"));
            return rejected;
        }
        return enqueue(new Request<T>() {
            @Override T execute() {
                return accept(prepareAdmission(definition, null, false), legacyMotion, this, receipt);
            }
        });
    }
    public Future<Boolean> cancel(final UUID actionId) {
        Objects.requireNonNull(actionId, "actionId");
        return enqueue(new Request<Boolean>() {
            @Override Boolean execute() {
                return cancelRun(actionId, this);
            }
        });
    }
    public Future<Boolean> stopLegacyMotion() {
        return enqueue(new Request<Boolean>() {
            @Override Boolean execute() { return cancelRun(latestLegacyMotionId, this); }
        });
    }
    private boolean cancelRun(UUID actionId, Request<Boolean> request) {
        synchronized (gate) {
            requireAccepting("cancel");
            Run run = active.get(actionId);
            if (run != null) retire(run.tracks, TrackState.CANCELLED, "cancel", now());
            boolean changed = run != null;
            request.commit(changed);
            return changed;
        }
    }

    public Future<Void> stopLegacyPose(ChannelCatalog catalog) {
        Objects.requireNonNull(catalog, "catalog");
        return enqueue(new Request<Void>() {
            @Override Void execute() {
                synchronized (gate) {
                    requireAccepting("stop_pose cancellation");
                    List<Track> servos = new ArrayList<Track>();
                    for (Run run : active.values()) {
                        for (Track track : run.tracks) {
                            if (track.definition.getChannel().getKind() == ChannelId.Kind.SERVO && valid(track)) {
                                servos.add(track);
                            }
                        }
                    }
                    retire(servos, TrackState.CANCELLED, "stop_pose", now());
                }
                holdLegacyServos(catalog, this);
                return null;
            }
        });
    }
    private void holdLegacyServos(ChannelCatalog catalog, Request<Void> request) {
        Map<ChannelId, Short> axes = readCompleteAxes(catalog, "stop_pose");
        List<ChannelId> sent = new ArrayList<ChannelId>(axes.size());
        for (Map.Entry<ChannelId, Short> axis : axes.entrySet()) {
            ChannelId channel = axis.getKey();
            try {
                permitBackend("stop_pose hold");
                try { backend.send(channel, axis.getValue(), 100); }
                catch (Exception ex) {
                    throw error(Code.INTERNAL_ERROR, "Hold send failed: " + ex);
                }
            } catch (EngineException ex) {
                audit(Level.WARNING, "stop_pose hold aborted sent=" + sent + " axis=" + channel + " error=" + ex);
                throw ex;
            }
            sent.add(channel);
        }
        long completedAt = now();
        synchronized (gate) {
            requireAccepting("stop_pose result");
            request.commit(null);
        }
        audit(Level.FINE, "stop_pose holds sent=" + sent + " actual=" + completedAt);
    }

    public Future<JSONObject> readLegacyAxes(ChannelCatalog catalog) {
        Objects.requireNonNull(catalog, "catalog");
        return enqueue(new Request<JSONObject>() {
            @Override JSONObject execute() {
                return catalog.toLegacyAxesJson(readCompleteAxes(catalog, "read_axes"));
            }
        });
    }
    private Map<ChannelId, Short> readCompleteAxes(ChannelCatalog catalog, String command) {
        try { permitBackend(command + " read"); }
        catch (EngineException ex) {
            audit(Level.WARNING, command + " axis read aborted: " + ex);
            throw ex;
        }
        try { return catalog.completeServoAxes(backend.readAxes()); }
        catch (Exception ex) {
            audit(Level.WARNING, command + " axis read failed: " + ex);
            throw error(Code.INTERNAL_ERROR, "Axis read failed: " + ex);
        }
    }
    private void permitBackend(String operation) {
        // Observe time outside gate, as for scheduled backend I/O.
        now();
        synchronized (gate) {
            requireAccepting(operation + " permit");
        }
    }
    private void requireAccepting(String operation) {
        if (!accepting) throw error(Code.ENGINE_UNAVAILABLE, "Engine stopped before " + operation);
    }

    public Future<Accepted> startLegacyIdle(LegacyIdleDefinition definition) {
        Objects.requireNonNull(definition, "definition");
        return enqueue(new Request<Accepted>() {
            @Override Accepted execute() {
                Idle next = new Idle(definition);
                return accept(prepareAdmission(definition.pose(0), next, true), false, this, Function.identity());
            }
        });
    }
    public Future<Boolean> stopLegacyIdle() {
        return enqueue(new Request<Boolean>() {
            @Override Boolean execute() {
                synchronized (gate) {
                    requireAccepting("stop_idle_motion");
                    Set<Track> cancelled = activeIdleTracks();
                    boolean changed = idle != null || !cancelled.isEmpty();
                    long time = now();
                    if (idle != null) {
                        events.remove(idle.next);
                        idle = null;
                    }
                    retire(cancelled, TrackState.CANCELLED, "stop_idle_motion", time);
                    commit(changed);
                    return changed;
                }
            }
        });
    }
    public Future<Map<ChannelId, Short>> readAxes() {
        return enqueue(new Request<Map<ChannelId, Short>>() {
            @Override Map<ChannelId, Short> execute() {
                permitBackend("read");
                try { return Collections.unmodifiableMap(new LinkedHashMap<ChannelId, Short>(backend.readAxes())); }
                catch (Exception ex) { throw error(Code.INTERNAL_ERROR, "Axis read failed: " + ex); }
            }
        });
    }
    public Future<Snapshot> snapshot() {
        return enqueue(new Request<Snapshot>() {
            @Override Snapshot execute() { return view(); }
        });
    }
    public int pendingRequests() { synchronized (gate) { return requests.size(); } }
    public Future<Snapshot> termination() { return terminated; }
    private <T> Future<T> enqueue(Request<T> request) {
        synchronized (gate) {
            if (!accepting) request.result.completeExceptionally(error(Code.ENGINE_UNAVAILABLE, "Engine stopped"));
            else if (requests.size() >= MAX_PENDING_REQUESTS) {
                request.result.completeExceptionally(error(Code.RESOURCE_LIMIT, "Request queue full"));
            } else { requests.addLast(request); gate.notifyAll(); }
        }
        return request.result;
    }
    /** Nonblocking: releases queued callers even if a backend call cannot return.
     * termination() completes only after the worker/backend call actually returns.
     */
    @Override public void close() {
        synchronized (gate) {
            accepting = false;
            failWaiters();
            gate.notifyAll();
        }
    }
    private void failWaiters() {
        EngineException failure = error(Code.ENGINE_UNAVAILABLE, "Engine stopped");
        for (Request<?> request : requests) request.result.completeExceptionally(failure);
        requests.clear();
        if (inFlight != null && !inFlight.committed) inFlight.result.completeExceptionally(failure);
    }
    private long now() {
        // nanoTime subtraction intentionally supports signed origin/wraparound.
        long elapsed = clock.nanoTime() - origin;
        if (elapsed < lastNow) throw new IllegalStateException("Clock moved backwards or lifetime overflowed");
        lastNow = elapsed;
        return elapsed;
    }
    private static long at(long start, long offsetMsec) {
        return Math.addExact(start, Math.multiplyExact(offsetMsec, NANOS_PER_MSEC));
    }
    /** Prepare without changing ownership. A null plan means only capacity was exceeded. */
    private Admission prepareAdmission(ActionDefinition definition, Idle cycle, boolean restart) {
        Set<Track> cancelledIdle = restart ? activeIdleTracks() : Collections.<Track>emptySet();
        Event discardedCycle = restart && idle != null ? idle.next : null;
        Set<Track> replaced = new LinkedHashSet<Track>();
        for (TrackDefinition track : definition.getTracks()) {
            Track old = channels.get(track.getChannel());
            if (old != null && !cancelledIdle.contains(old)) replaced.add(old);
        }
        long removed = 0;
        for (Event event : events) {
            if (event == discardedCycle || replaced.contains(event.track) || cancelledIdle.contains(event.track)) {
                removed++;
            }
        }
        long added = (long) definition.getStepCount() + definition.getTracks().size() + (cycle == null ? 0 : 1);
        if (events.size() - removed + added > MAX_EVENTS) return null;

        try {
            Run run = new Run(Math.incrementExact(acceptanceOrder), cycle != null);
            Admission plan = new Admission(cancelledIdle, replaced, discardedCycle, run, (int) added);
            long order = eventOrder;
            for (TrackDefinition trackDefinition : definition.getTracks()) {
                Track track = new Track(run, trackDefinition, at(0, trackDefinition.getLogicalEndOffsetMsec()));
                run.tracks.add(track);
                plan.maxOffset = Math.max(plan.maxOffset, track.logicalEnd);
                for (ScheduledStep step : trackDefinition.getSteps()) {
                    long due = at(0, step.getStartOffsetMsec());
                    // A late dispatch may extend completion by almost its duration.
                    plan.maxOffset = Math.max(plan.maxOffset, at(due, 2L * step.getDurationMsec()));
                    order = Math.incrementExact(order);
                    plan.events.add(new Event(track, step, due, order));
                }
                order = Math.incrementExact(order);
                track.completion = new Event(track, null, track.logicalEnd, order);
                plan.events.add(track.completion);
            }
            if (cycle != null) {
                long due = at(0, cycle.definition.periodMsec);
                plan.maxOffset = Math.max(plan.maxOffset, due);
                plan.events.add(new Event(cycle, due, Math.incrementExact(order)));
            }
            return plan;
        } catch (ArithmeticException ex) {
            throw error(Code.RESOURCE_LIMIT, "Schedule time/order overflow");
        }
    }

    private <T> T accept(Admission plan, boolean legacyMotion, Request<T> request, Function<Accepted, T> receipt) {
        if (plan == null) throw error(Code.RESOURCE_LIMIT, "Event capacity exceeded");
        Run run = plan.run;
        T result;
        synchronized (gate) {
            requireAccepting("commit");
            long start = now();
            if (plan.maxOffset > Long.MAX_VALUE - start) throw error(Code.RESOURCE_LIMIT, "Absolute schedule overflow");
            result = receipt.apply(new Accepted(run.id, start, run.acceptanceOrder));
            // The Action, displaced ownership, successor cycle and receipt commit as one.
            run.start = start;
            for (Track track : run.tracks) track.logicalEnd += start;
            for (Event event : plan.events) event.due += start;
            if (plan.discardedCycle != null) events.remove(plan.discardedCycle);
            retire(plan.cancelledIdle, TrackState.CANCELLED, "idle restart", start);
            retire(plan.replaced, TrackState.REPLACED, "replacement=" + run.id, start);
            for (Track track : run.tracks) channels.put(track.definition.getChannel(), track);
            active.put(run.id, run);
            events.addAll(plan.events);
            Event last = plan.events.get(plan.events.size() - 1);
            eventOrder = last.order;
            if (last.idle != null) {
                idle = last.idle;
                idle.next = last;
                idle.index = 1 - idle.index;
            }
            acceptanceOrder = run.acceptanceOrder;
            if (legacyMotion) latestLegacyMotionId = run.id;
            if (request != null) request.commit(result);
        }
        audit(Level.FINE, "accepted action=" + run.id + " start=" + run.start + " order=" + run.acceptanceOrder);
        return result;
    }

    private Set<Track> activeIdleTracks() {
        Set<Track> tracks = new LinkedHashSet<Track>();
        for (Run run : active.values()) {
            if (!run.legacyIdle) continue;
            for (Track track : run.tracks) if (valid(track)) tracks.add(track);
        }
        return tracks;
    }

    private void retire(Iterable<Track> tracks, TrackState state, String reason, long time) {
        Set<Run> affected = new LinkedHashSet<Run>();
        for (Track track : tracks) {
            if (valid(track)) {
                end(track, state, reason, time);
                affected.add(track.run);
            }
        }
        for (Run run : affected) aggregate(run, false, time);
    }

    private void dispatchIdle(Event event) {
        Idle cycle = event.idle;
        if (idle != cycle || cycle.next != event) return;
        long selectedAt = now();
        try {
            Admission plan = prepareAdmission(cycle.definition.pose(cycle.index), cycle, false);
            if (plan != null) {
                accept(plan, false, null, Function.identity());
                return;
            }
            synchronized (gate) {
                if (!accepting) return;
                // The worker removed this cycle event and has not run another operation.
                // Reuse its slot, preserving ownership and the pending pose index.
                try {
                    cycle.next = new Event(cycle, at(now(), cycle.definition.periodMsec),
                        Math.incrementExact(eventOrder));
                } catch (ArithmeticException ex) {
                    throw error(Code.RESOURCE_LIMIT, "Idle retry time/order overflow");
                }
                events.add(cycle.next);
                eventOrder = cycle.next.order;
            }
            audit(Level.WARNING, "idle deferred by event capacity at=" + selectedAt + " pose=" + cycle.index);
        } catch (EngineException ex) {
            if (ex.getCode() == Code.ENGINE_UNAVAILABLE) return;
            if (ex.getCode() != Code.RESOURCE_LIMIT) throw ex;
            synchronized (gate) {
                if (!accepting) return;
                idle = null;
            }
            audit(Level.WARNING, "idle generation stopped at=" + selectedAt + " error=" + ex);
        }
    }
    private boolean valid(Track track) {
        return track.state == TrackState.ACTIVE && channels.get(track.definition.getChannel()) == track;
    }
    private void dispatch(Event event) {
        if (event.idle != null) {
            dispatchIdle(event);
            return;
        }
        Track track = event.track;
        if (event.step == null) {
            synchronized (gate) {
                if (!accepting || !valid(track)) return;
                if (track.sent == track.definition.getSteps().size()) {
                    long time = now();
                    end(track, TrackState.COMPLETED, "logical/interpolation end", time);
                    aggregate(track.run, false, time);
                }
            }
            return;
        }
        ScheduledStep step = event.step;
        long actual = now(); // Sample outside gate; close may win while this is paused.
        synchronized (gate) {
            if (!accepting || !valid(track)) return; // Ownership precedes deadline evaluation.
            long deadline = at(track.run.start, step.getEndOffsetMsec());
            if (actual >= deadline) {
                fail(track, "expired scheduled=" + event.due + " actual=" + actual
                    + " lateness=" + (actual - event.due));
                return;
            }
            if (actual < event.due) throw new IllegalStateException("Dispatch before scheduled time");
            // SEND PERMIT commits here, serialized with close. Queue removal alone
            // is not permission. A granted call may enter/return after close,
            // but the single worker must finish it before termination completes.
        }
        try {
            backend.send(track.definition.getChannel(), step.getValue(), step.getDurationMsec());
            audit(Level.FINE, "send action=" + track.run.id + " channel=" + track.definition.getChannel()
                + " generation=" + track.completion.order + " event=" + event.order + " scheduled=" + event.due + " actual=" + actual);
            track.sent++;
            if (track.sent == track.definition.getSteps().size()) {
                long completeAt = Math.max(track.logicalEnd, at(actual, step.getDurationMsec()));
                events.remove(track.completion);
                track.completion.due = completeAt;
                events.add(track.completion);
            }
        } catch (Exception ex) { fail(track, "backend/dispatch failure actual=" + actual + " error=" + ex); }
    }
    private void end(Track track, TrackState state, String reason, long time) {
        if (!valid(track)) return;
        track.state = state;
        channels.remove(track.definition.getChannel());
        events.removeIf(event -> event.track == track);
        audit(Level.FINE, "track action=" + track.run.id + " channel=" + track.definition.getChannel()
            + " generation=" + track.completion.order + " actual=" + time + " state=" + state + " reason=" + reason);
    }
    private void fail(Track track, String reason) {
        audit(Level.WARNING, "action=" + track.run.id + " channel=" + track.definition.getChannel() + " " + reason);
        long time = now();
        end(track, TrackState.FAILED, reason, time);
        for (Track sibling : track.run.tracks) {
            if (valid(sibling)) end(sibling, TrackState.CANCELLED, "action_failure", time);
        }
        aggregate(track.run, true, time);
    }
    private void aggregate(Run run, boolean failed, long time) {
        if (run.state == State.FINISHED) return;
        int complete = 0;
        for (Track track : run.tracks) {
            if (track.state == TrackState.ACTIVE) return;
            if (track.state == TrackState.COMPLETED) complete++;
        }
        run.state = State.FINISHED;
        run.outcome = failed ? Outcome.FAILED : complete == run.tracks.size() ? Outcome.COMPLETED
            : complete > 0 ? Outcome.PARTIALLY_COMPLETED : Outcome.INTERRUPTED;
        run.finished = time;
        active.remove(run.id);
        history.put(run.id, run);
        prune(run.finished);
        audit(Level.FINE, "finished action=" + run.id + " outcome=" + run.outcome);
    }
    private void prune(long time) {
        Iterator<Run> iterator = history.values().iterator();
        while (iterator.hasNext()) {
            Run run = iterator.next();
            if (history.size() > MAX_HISTORY || time - run.finished >= HISTORY_NANOS) iterator.remove();
            else break;
        }
    }
    private long historyDelay(long time) {
        if (history.isEmpty()) return Long.MAX_VALUE;
        return HISTORY_NANOS - (time - history.values().iterator().next().finished);
    }
    private Snapshot view() { return new Snapshot(now(), events, active, history, latestLegacyMotionId, idle); }
    private <T> void execute(Request<T> request) {
        try {
            synchronized (gate) {
                if (!accepting) throw error(Code.ENGINE_UNAVAILABLE, "Engine stopped before request");
            }
            T value = request.execute();
            synchronized (gate) {
                if (!request.committed && !request.result.isDone()) request.commit(value);
            }
        }
        catch (Exception ex) { request.result.completeExceptionally(ex); }
        catch (Error ex) {
            // Publish failure before inFlight is cleared; the outer worker
            // cleanup must not lose the caller of a fatally failed request.
            request.result.completeExceptionally(ex);
            throw ex;
        }
        finally { synchronized (gate) { inFlight = null; } }
    }
    private void work() {
        try {
            while (true) {
                Request<?> request = null;
                Event event = null;
                synchronized (gate) {
                    if (!accepting) break;
                    long time = now();
                    prune(time);
                    boolean due = !events.isEmpty() && events.peek().due <= time;
                    // FIFO requests; due events ordered by (time, insertion order).
                    // When both exist, alternate one request and one due event.
                    if (!requests.isEmpty() && (!due || preferRequest)) {
                        request = requests.removeFirst(); inFlight = request; preferRequest = false;
                    } else if (due) { event = events.remove(); preferRequest = true; }
                    else {
                        long delay = events.isEmpty() ? Long.MAX_VALUE : events.peek().due - time;
                        clock.await(gate, Math.min(delay, historyDelay(time)));
                        continue;
                    }
                }
                if (request != null) execute(request);
                else dispatch(event);
            }
        } catch (Throwable failure) { audit(Level.SEVERE, "Action worker failed: " + failure); }
        finally {
            synchronized (gate) { accepting = false; failWaiters(); }
            try {
                long time = now();
                for (Run run : new ArrayList<Run>(active.values())) {
                    retire(run.tracks, TrackState.CANCELLED, "engine_stop", time);
                }
                idle = null;
                events.clear(); channels.clear();
                Snapshot finalView = view();
                clockRegistration.close();
                terminated.complete(finalView);
            } catch (Throwable failure) { terminated.completeExceptionally(failure); }

        }
    }
    private static EngineException error(Code code, String message) { return new EngineException(code, message); }
}
