package action;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Pure play_action_v2 payload parser. No registration, TCP, clock or hardware.
 * The byte[] entry point enforces the boundary even before P5 framing exists.
 * Cancellation/framing/engine quotas remain the responsibility of later phases.
 */
public final class ActionParser {
    public static final int MAX_JSON_BYTES = 65536;
    public static final int MAX_JSON_DEPTH = 8;
    public static final int MAX_STEP_MSEC = 60000;
    public static final int MAX_TRACK_STEPS = 256;
    public static final int MAX_ACTION_STEPS = 1024;
    public static final long MAX_ACTION_MSEC = 300000L;
    private final ChannelCatalog catalog;

    public ActionParser(ChannelCatalog.RobotType robotType) {
        catalog = new ChannelCatalog(Objects.requireNonNull(robotType, "robotType"));
    }
    public ActionDefinition parse(byte[] utf8) {
        if (utf8 == null) throw invalid("Missing JSON body");
        if (utf8.length > MAX_JSON_BYTES) throw limit("JSON body exceeds byte limit");
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(utf8)).toString();
        } catch (CharacterCodingException ex) { throw invalid("Invalid UTF-8"); }
        Map<?, ?> root = object(StrictJson.parse(text), "Action");
        for (Object key : root.keySet()) {
            if (!"ServoTracks".equals(key) && !"LedTracks".equals(key)) throw invalid("Unknown Action field: " + key);
        }
        List<TrackDefinition> tracks = new ArrayList<TrackDefinition>();
        int totalSteps = 0;
        for (ChannelId.Kind kind : ChannelId.Kind.values()) {
            String field = kind == ChannelId.Kind.SERVO ? "ServoTracks" : "LedTracks";
            if (!root.containsKey(field)) continue;
            Map<?, ?> definitions = object(root.get(field), field);
            for (Map.Entry<?, ?> entry : definitions.entrySet()) {
                String name = (String) entry.getKey();
                ChannelCatalog.Channel channel = catalog.requireChannel(kind, name);
                Object sequence = entry.getValue();
                if (!(sequence instanceof List<?>)) throw invalid("Track must be an array: " + name);
                List<?> inputs = (List<?>) sequence;
                if (inputs.isEmpty()) throw invalid("Empty track: " + name);
                if (inputs.size() > MAX_TRACK_STEPS) throw limit("Track step count exceeds limit");
                if (inputs.size() > MAX_ACTION_STEPS - totalSteps) throw limit("Action step count exceeds limit");
                totalSteps += inputs.size();
                List<ScheduledStep> steps = new ArrayList<ScheduledStep>(inputs.size());
                long offset = 0;
                for (Object input : inputs) {
                    Map<?, ?> step = object(input, "Step");
                    if (step.size() != 2 || !step.containsKey("Msec") || !step.containsKey("Value")) {
                        throw invalid("Step requires exactly Msec and Value");
                    }
                    long msec = integer(step.get("Msec"), "Msec");
                    long value = integer(step.get("Value"), "Value");
                    if (msec <= 0) throw invalid("Msec must be positive");
                    if (msec > MAX_STEP_MSEC) throw limit("Step duration exceeds limit");
                    if (value < channel.getMinValue() || value > channel.getMaxValue()) {
                        throw invalid("Value out of range for " + name);
                    }
                    // Subtraction before addition avoids overflow even if limits grow.
                    if (msec > MAX_ACTION_MSEC - offset) throw limit("Action duration exceeds limit");
                    short raw = catalog.toRaw(kind, name, (int) value);
                    steps.add(new ScheduledStep(offset, (int) msec, raw));
                    offset += msec;
                }
                tracks.add(new TrackDefinition(channel.getId(), steps, offset));
                if (tracks.size() > catalog.getChannelCount()) throw limit("Track count exceeds machine channels");
            }
        }
        if (tracks.isEmpty()) throw invalid("Empty Action");
        return new ActionDefinition(tracks);
    }
    private static Map<?, ?> object(Object value, String name) {
        if (!(value instanceof Map<?, ?>)) throw invalid(name + " must be an object");
        return (Map<?, ?>) value;
    }
    private static long integer(Object value, String name) {
        if (!(value instanceof Long)) throw invalid(name + " must be an integer token");
        return ((Long) value).longValue();
    }
    static ActionValidationException invalid(String message) {
        return new ActionValidationException(ActionValidationException.Code.INVALID_REQUEST, message);
    }
    static ActionValidationException limit(String message) {
        return new ActionValidationException(ActionValidationException.Code.RESOURCE_LIMIT, message);
    }
}
