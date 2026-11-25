package action;

import action.ChannelId.Kind;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

/** Converts legacy Pose/Motion JSON to a complete, immutable scheduling definition. */
public final class LegacyMotionAdapter {
    private static final int MAX_POSES = 10_001;
    private static final long NANOS_PER_MSEC = 1_000_000L;
    private static final BigDecimal MIN_INT = BigDecimal.valueOf(Integer.MIN_VALUE);
    private static final BigDecimal MAX_INT = BigDecimal.valueOf(Integer.MAX_VALUE);
    private static final Comparator<ChannelId> CHANNEL_ORDER =
        Comparator.comparing(ChannelId::getKind).thenComparingInt(ChannelId::getId);
    private final ChannelCatalog catalog;

    public LegacyMotionAdapter(ChannelCatalog catalog) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
    }

    public Optional<ActionDefinition> parsePose(String json) {
        LegacyTokener input = input(json);
        try {
            JSONObject pose = new JSONObject(input);
            input.requireEnd();
            return convert(new JSONArray().put(pose), input);
        } catch (JSONException ex) {
            throw invalid(ex.getMessage());
        }
    }

    public Optional<ActionDefinition> parseMotion(String json) {
        LegacyTokener input = input(json);
        try {
            JSONArray poses = new JSONArray(input);
            input.requireEnd();
            return convert(poses, input);
        } catch (JSONException ex) {
            throw invalid(ex.getMessage());
        }
    }

    public LegacyIdleDefinition parseIdle(String json) {
        LegacyTokener input = input(json);
        try {
            JSONObject options = new JSONObject(input);
            input.requireEnd();
            double speed = options.has("Speed") ? options.getDouble("Speed") : 1.0;
            double travel = 1000.0 / speed;
            if (!Double.isFinite(speed) || speed <= 0 || travel < 1 || travel > Integer.MAX_VALUE) {
                throw invalid("Speed must produce a move in 1..Integer.MAX_VALUE milliseconds");
            }
            int moveMsec = (int) travel;
            int pause = options.has("Pause") ? checkedInt(options.get("Pause"), "Pause", false, input) : 1000;
            return new LegacyIdleDefinition(idlePose(0, moveMsec, input), idlePose(1, moveMsec, input),
                Math.addExact((long) moveMsec, pause));
        } catch (JSONException ex) {
            throw invalid(ex.getMessage());
        }
    }

    private ActionDefinition idlePose(int index, int msec, LegacyTokener input) {
        boolean first = index == 0;
        JSONObject axes = new JSONObject();
        switch (catalog.robotType()) {
        case SOTA:
            axes.put("R_SHOU", first ? 80 : 100).put("R_ELBO", first ? 15 : 5)
                .put("L_ELBO", first ? -15 : -5).put("L_SHOU", first ? -80 : -100);
            break;
        case COMMU:
            axes.put("R_SHOU_R", first ? 0 : 10).put("L_SHOU_R", first ? 0 : -10);
            break;
        case DOG:
            axes.put("R_ELBO", first ? 60 : 50).put("L_ELBO", first ? -60 : -50);
            break;
        default: throw new AssertionError(catalog.robotType());
        }
        JSONObject pose = new JSONObject().put("Msec", msec).put("ServoMap", axes);
        return convert(new JSONArray().put(pose), input).get();
    }

    private static LegacyTokener input(String json) {
        if (json == null) throw invalid("Missing legacy JSON");
        return new LegacyTokener(json);
    }

    private Optional<ActionDefinition> convert(JSONArray poses, LegacyTokener input) {
        if (poses.length() > MAX_POSES) throw limit("Legacy motion has too many poses");
        Map<ChannelId, List<ScheduledStep>> tracks = new TreeMap<ChannelId, List<ScheduledStep>>(CHANNEL_ORDER);
        long offset = 0;
        int stepCount = 0;
        for (int i = 0; i < poses.length(); i++) {
            JSONObject pose = poses.getJSONObject(i);
            int msec = checkedInt(pose.get("Msec"), "Msec", false, input);
            Map<ChannelId, Short> targets = new TreeMap<ChannelId, Short>(CHANNEL_ORDER);
            readTargets(pose, Kind.SERVO, "ServoMap", targets, input);
            readTargets(pose, Kind.LED, "LedMap", targets, input);
            if (msec == 0 && !targets.isEmpty()) throw invalid("A pose with channels requires positive Msec");

            long end;
            try {
                end = Math.addExact(offset, msec);
                Math.multiplyExact(end, NANOS_PER_MSEC);
            } catch (ArithmeticException ex) {
                throw limit("Legacy motion duration does not fit in nanoseconds");
            }
            for (Map.Entry<ChannelId, Short> target : targets.entrySet()) {
                List<ScheduledStep> steps = tracks.get(target.getKey());
                boolean newTrack = steps == null;
                if (stepCount + 1 + tracks.size() + (newTrack ? 1 : 0) > ActionEngine.MAX_EVENTS) {
                    throw limit("Legacy motion exceeds event capacity");
                }
                if (newTrack) {
                    steps = new ArrayList<ScheduledStep>();
                    tracks.put(target.getKey(), steps);
                }
                steps.add(new ScheduledStep(offset, msec, target.getValue()));
                stepCount++;
            }
            offset = end;
        }
        if (tracks.isEmpty()) return Optional.empty();

        List<TrackDefinition> definitions = new ArrayList<TrackDefinition>(tracks.size());
        for (Map.Entry<ChannelId, List<ScheduledStep>> entry : tracks.entrySet()) {
            definitions.add(new TrackDefinition(entry.getKey(), entry.getValue(), offset));
        }
        return Optional.of(new ActionDefinition(definitions));
    }

    private void readTargets(JSONObject pose, Kind kind, String field, Map<ChannelId, Short> targets,
            LegacyTokener input) {
        if (!pose.has(field)) return;
        JSONObject values = pose.getJSONObject(field);
        for (String name : values.keySet()) {
            ChannelCatalog.Channel channel = catalog.requireChannel(kind, name);
            int value = checkedInt(values.get(name), field + "." + name, true, input);
            targets.put(channel.getId(), catalog.toLegacyRaw(channel, value));
        }
    }

    private static int checkedInt(Object value, String field, boolean allowNegative, LegacyTokener input) {
        try {
            if (value instanceof String) {
                int parsed = Integer.parseInt((String) value);
                if (!allowNegative && parsed < 0) throw invalid(field + " must not be negative");
                return parsed;
            }
            if (value instanceof Number) {
                String token = value instanceof Double ? input.decimals.get(value) : value.toString();
                BigDecimal exact;
                try {
                    exact = new BigDecimal(token);
                } catch (NumberFormatException ex) {
                    // A decimal exponent can exceed BigDecimal's scale while JSON-java
                    // still reads zero. Its integer value is known without expanding it.
                    int exponent = Math.max(token.indexOf('e'), token.indexOf('E'));
                    if (value instanceof Double && ((Double) value) == 0.0 && exponent > 0) {
                        if (!allowNegative && token.charAt(0) == '-') {
                            for (int i = 1; i < exponent; i++) {
                                if (token.charAt(i) >= '1' && token.charAt(i) <= '9') {
                                    throw invalid(field + " must not be negative");
                                }
                            }
                        }
                        return 0;
                    }
                    throw ex;
                }
                BigDecimal minimum = allowNegative ? MIN_INT : BigDecimal.ZERO;
                if (exact.compareTo(minimum) >= 0 && exact.compareTo(MAX_INT) <= 0) {
                    // Match JSONObject.getInt after validating the original token.
                    return ((Number) value).intValue();
                }
            }
        } catch (NumberFormatException ex) {
            throw invalid(field + " is not a supported finite number or int string");
        }
        throw invalid(field + " is outside the permitted integer range or has an invalid type");
    }

    /** JSON-java still owns the grammar. Record the original decimal token so a
     * rounded Double cannot disguise a value just outside the int boundary.
     */
    private static final class LegacyTokener extends JSONTokener {
        private final String source;
        private final Map<Double, String> decimals = new IdentityHashMap<Double, String>();
        private int position;

        LegacyTokener(String source) {
            super(source);
            this.source = source;
        }

        @Override public char next() {
            char c = super.next();
            if (c != 0) position++;
            return c;
        }

        @Override public void back() {
            super.back();
            position--;
        }

        @Override public Object nextValue() {
            int start = position;
            Object value = super.nextValue();
            if (value instanceof Double) decimals.put((Double) value, source.substring(start, position).trim());
            return value;
        }

        void requireEnd() {
            if (nextClean() != 0 || position != source.length()) throw invalid("Unexpected text after legacy JSON");
        }
    }

    private static ActionValidationException invalid(String message) {
        return new ActionValidationException(ActionValidationException.Code.INVALID_REQUEST, message);
    }

    private static ActionValidationException limit(String message) {
        return new ActionValidationException(ActionValidationException.Code.RESOURCE_LIMIT, message);
    }
}
