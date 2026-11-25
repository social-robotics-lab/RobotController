package action;

import action.ChannelCatalog.RobotType;
import action.ChannelId.Kind;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Owns fixed keys and raw channel I/O. The injected API contains no vendor types. */
public final class VstoneMotionBackend implements MotionBackend {
    static final int INITIAL_MSEC = 1500;

    interface Api {
        boolean connect() throws Exception;
        boolean initialize() throws Exception;
        void servoOn() throws Exception;
        default Byte[] defaultIds() throws Exception { throw new IOException("Axis ID diagnostic unavailable"); }
        void enableLipSync() throws Exception;
        boolean lock(String key, Kind kind, Byte[] ids) throws Exception;
        void unlock(String key, Kind kind, Byte[] ids) throws Exception;
        boolean play(String key, Kind kind, Byte[] ids, Short[] values, Short[] torque, int msec) throws Exception;
        Short[] readPositions() throws Exception;
        void awaitInitialMotion(int msec) throws Exception;
    }

    enum State { NEW, INITIALIZING, READY, START_FAILED, RELEASING, CLOSED }

    private final RobotType type;
    private final Api api;
    private final VstoneLifecycleEvidence evidence;
    private final Map<ChannelId, String> keys;
    private final List<ChannelId> axes = new ArrayList<ChannelId>();
    private final Map<ChannelId, Short> initialLeds = new LinkedHashMap<ChannelId, Short>();
    private final List<ChannelId> acquired = new ArrayList<ChannelId>();
    private volatile State state = State.NEW;
    private IOException shutdownFailure;

    VstoneMotionBackend(RobotType type, Api api) { this(type, api, null); }

    VstoneMotionBackend(RobotType type, Api api, VstoneLifecycleEvidence evidence) {
        this.evidence = evidence;
        this.type = Objects.requireNonNull(type, "type");
        this.api = Objects.requireNonNull(api, "api");
        ChannelCatalog catalog = new ChannelCatalog(type);
        Map<ChannelId, String> defined = new LinkedHashMap<ChannelId, String>();
        for (Kind kind : Kind.values()) {
            List<ChannelCatalog.Channel> channels = new ArrayList<ChannelCatalog.Channel>(catalog.getChannels(kind).values());
            channels.sort(Comparator.comparingInt(channel -> channel.getId().getId()));
            for (ChannelCatalog.Channel channel : channels) {
                ChannelId id = channel.getId();
                String key = String.format(Locale.ROOT, "RC_%s_%02d", kind.name(), id.getId());
                if (defined.put(id, key) != null) throw new IllegalStateException("Duplicate catalog ID: " + id);
            }
        }
        keys = Collections.unmodifiableMap(defined);
        if (evidence != null) evidence.plan(keys);

        // AxisReader's positional mapping, also the order used by RobotSys for its initial poses.
        int[] axisIds;
        switch (type) {
        case SOTA: axisIds = new int[] {1, 2, 3, 4, 5, 6, 7, 8}; break;
        case COMMU: axisIds = new int[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14}; break;
        case DOG: axisIds = new int[] {1, 3, 5, 7, 8}; break;
        default: throw new IllegalArgumentException("Unknown robot type: " + type);
        }
        for (int id : axisIds) axes.add(new ChannelId(Kind.SERVO, id));
        for (ChannelId channel : keys.keySet()) {
            if (channel.getKind() == Kind.SERVO && !axes.contains(channel)) {
                throw new IllegalStateException("Missing positional mapping for " + channel);
            }
        }
        for (ChannelId axis : axes) requireKey(axis);

        // Preserve RobotSys startup writes. Sota MOUTH and CommU R_CHEEK are locked but not written.
        addInitialLed(0, 0);
        addInitialLed(1, 0);
        addInitialLed(2, 0);
        if (type == RobotType.SOTA) for (int id = 8; id <= 13; id++) addInitialLed(id, 255);
        if (type == RobotType.COMMU) for (int id = 3; id <= 6; id++) addInitialLed(id, 0);
    }

    State state() { return state; }

    private void addInitialLed(int id, int value) {
        ChannelId channel = new ChannelId(Kind.LED, id);
        requireKey(channel);
        initialLeds.put(channel, (short) value);
    }

    // Lifecycle methods run only before the Engine starts or after it is finished.
    synchronized void initialize() throws Exception {
        if (state != State.NEW) throw new IllegalStateException("Cannot initialize from " + state);
        state = State.INITIALIZING;
        try {
            if (!api.connect()) throw new IOException("VSTONE Connect returned false");
            if (!api.initialize()) throw new IOException("VSTONE InitRobot returned false for " + type);
            if (evidence != null) compareAxisIds();
            api.servoOn();
            if (type == RobotType.COMMU) api.enableLipSync();
            for (Map.Entry<ChannelId, String> entry : keys.entrySet()) {
                ChannelId channel = entry.getKey();
                try {
                    if (!api.lock(entry.getValue(), channel.getKind(), singletonId(channel))) {
                        throw new IOException("VSTONE lock returned false for " + channel);
                    }
                } catch (Exception | Error ex) {
                    if (evidence != null) evidence.acquire(channel, "FAILED_UNCONFIRMED");
                    throw ex;
                }
                acquired.add(channel);
                if (evidence != null) evidence.acquire(channel, "ACQUIRED");
            }
            for (ChannelId axis : axes) {
                int id = axis.getId();
                short value = 0;
                if (type == RobotType.SOTA) {
                    if (id == 2) value = -900;
                    if (id == 4) value = 900;
                } else if (type == RobotType.COMMU) {
                    if (id == 3) value = 600;
                    if (id == 5) value = -600;
                }
                short torque = (short) (type == RobotType.COMMU && id >= 13 ? 50 : 100);
                play(axis, value, torque, INITIAL_MSEC);
            }
            for (Map.Entry<ChannelId, Short> led : initialLeds.entrySet()) {
                play(led.getKey(), led.getValue(), null, INITIAL_MSEC);
            }
            api.awaitInitialMotion(INITIAL_MSEC);
            state = State.READY;
        } catch (Exception | Error failure) {
            state = State.START_FAILED;
            IOException cleanup = releaseLocks();
            if (cleanup != null) failure.addSuppressed(cleanup);
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw failure;
        }
    }

    private void compareAxisIds() throws Exception {
        List<Integer> expected = new ArrayList<>();
        for (ChannelId axis : axes) expected.add(axis.getId());
        Byte[] returned;
        try {
            returned = api.defaultIds();
        } catch (Exception | Error ex) {
            evidence.axes(expected, null, "READ_FAILED");
            throw ex;
        }
        List<Integer> actual = null;
        if (returned != null) {
            int count = Math.min(returned.length, expected.size());
            actual = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                Byte id = returned[i];
                actual.add(id == null ? null : Byte.toUnsignedInt(id));
            }
        }
        boolean match = returned != null && returned.length == expected.size() && expected.equals(actual);
        String result = match ? "MATCH" : returned == null ? "MISMATCH_NULL" : "MISMATCH_COUNT_OR_ORDER:" + returned.length;
        evidence.axes(expected, actual, result);
        if (!match) throw new IOException("VSTONE default servo ID order does not match catalog mapping");
    }

    synchronized void finish() throws IOException {
        if (state == State.CLOSED) {
            if (shutdownFailure != null) throw shutdownFailure;
            return;
        }
        if (state != State.READY) throw new IllegalStateException("Cannot finish from " + state);
        state = State.RELEASING;
        try {
            shutdownFailure = releaseLocks();
            if (shutdownFailure != null) throw shutdownFailure;
        } finally {
            state = State.CLOSED;
        }
    }

    // Return the full failure for the caller to retain and report.
    private IOException releaseLocks() {
        IOException failure = null;
        boolean interrupted = false;
        for (int i = acquired.size() - 1; i >= 0; i--) {
            ChannelId channel = acquired.get(i);
            try {
                api.unlock(keys.get(channel), channel.getKind(), singletonId(channel));
                if (evidence != null) evidence.release(channel, "RETURNED");
            } catch (Exception | LinkageError ex) {
                if (evidence != null) evidence.release(channel, "FAILED");
                interrupted |= ex instanceof InterruptedException;
                IOException attempt = new IOException("VSTONE unlock failed: " + channel + " (" + keys.get(channel) + ")", ex);
                if (failure == null) failure = new IOException("One or more VSTONE locks could not be released");
                failure.addSuppressed(attempt);
            }
        }
        acquired.clear();
        if (interrupted) Thread.currentThread().interrupt();
        return failure;
    }

    @Override public void send(ChannelId channel, short rawValue, int durationMsec) throws Exception {
        requireReady();
        play(channel, rawValue, null, durationMsec);
    }

    private void play(ChannelId channel, short rawValue, Short torque, int durationMsec) throws Exception {
        String key = requireKey(channel);
        Short[] torques = torque == null ? null : new Short[] {torque};
        if (!api.play(key, channel.getKind(), singletonId(channel), new Short[] {rawValue}, torques, durationMsec)) {
            throw new IOException("VSTONE play returned false for " + channel + " (" + key + ")");
        }
    }

    @Override public Map<ChannelId, Short> readAxes() throws Exception {
        requireReady();
        Short[] values = api.readPositions();
        if (values == null || values.length != axes.size()) {
            throw new IOException("VSTONE axis count mismatch: expected " + axes.size() + ", received "
                + (values == null ? "null" : values.length));
        }
        Map<ChannelId, Short> result = new LinkedHashMap<ChannelId, Short>();
        for (int i = 0; i < values.length; i++) {
            if (values[i] == null) throw new IOException("Missing VSTONE raw value for " + axes.get(i));
            result.put(axes.get(i), values[i]);
        }
        return Collections.unmodifiableMap(result);
    }

    private void requireReady() {
        if (state != State.READY) throw new IllegalStateException("VSTONE backend is " + state);
    }

    private String requireKey(ChannelId channel) {
        String key = keys.get(channel);
        if (key == null) throw new IllegalArgumentException("Channel absent from " + type + ": " + channel);
        return key;
    }

    private static Byte[] singletonId(ChannelId channel) { return new Byte[] {(byte) channel.getId()}; }
}
