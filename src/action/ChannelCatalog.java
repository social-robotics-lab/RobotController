package action;

import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.json.JSONObject;
import led.LedConverter_CommU;
import led.LedConverter_Dog;
import led.LedConverter_Sota;
import servo.ServoConverter_CommU;
import servo.ServoConverter_Dog;
import servo.ServoConverter_Sota;

/** Pure metadata/conversion: never uses Params, RobotSys or a VSTONE instance.
 * Names and IDs are discovered via existing public converters; raw conversion
 * stays there too. Only public angle bounds must be restated, since the legacy
 * converters expose clamping rather than validation metadata. Boundary parity
 * tests guard this small table without changing the accepted legacy sources.
 */
public final class ChannelCatalog {
    public enum RobotType { SOTA, COMMU, DOG }
    public static final class Channel {
        private final ChannelId id;
        private final String name;
        private final int min;
        private final int max;
        private Channel(ChannelId id, String name, int min, int max) {
            this.id = id; this.name = name; this.min = min; this.max = max;
        }
        public ChannelId getId() { return id; }
        public String getName() { return name; }
        public int getMinValue() { return min; }
        public int getMaxValue() { return max; }
    }
    private final RobotType robotType;
    private final Map<String, Channel> servos;
    private final Map<String, Channel> leds;

    public ChannelCatalog(RobotType robotType) {
        this.robotType = Objects.requireNonNull(robotType, "robotType");
        Map<String, int[]> bounds = new HashMap<String, int[]>();
        if (robotType == RobotType.SOTA) {
            bound(bounds, "BODY_Y", -61, 61); bound(bounds, "L_SHOU", -180, 60);
            bound(bounds, "L_ELBO", -90, 65); bound(bounds, "R_SHOU", -60, 180);
            bound(bounds, "R_ELBO", -65, 90); bound(bounds, "HEAD_Y", -85, 85);
            bound(bounds, "HEAD_P", -27, 5); bound(bounds, "HEAD_R", -30, 30);
        } else if (robotType == RobotType.COMMU) {
            bound(bounds, "BODY_P", -15, 15); bound(bounds, "BODY_Y", -67, 67);
            bound(bounds, "L_SHOU_P", -108, 108); bound(bounds, "L_SHOU_R", -45, 30);
            bound(bounds, "R_SHOU_P", -108, 108); bound(bounds, "R_SHOU_R", -30, 45);
            bound(bounds, "HEAD_P", -20, 25); bound(bounds, "HEAD_R", -15, 15);
            bound(bounds, "HEAD_Y", -85, 85); bound(bounds, "EYES_P", -22, 22);
            bound(bounds, "L_EYE_Y", -35, 20); bound(bounds, "R_EYE_Y", -20, 35);
            bound(bounds, "EYELID", -65, 3); bound(bounds, "MOUTH", -3, 55);
        } else {
            bound(bounds, "BODY_Y", -80, 80); bound(bounds, "L_ELBO", -70, 70);
            bound(bounds, "R_ELBO", -70, 70); bound(bounds, "HEAD_P", -70, 70);
            bound(bounds, "HEAD_R", -50, 50);
        }
        servos = discover(ChannelId.Kind.SERVO, bounds);
        leds = discover(ChannelId.Kind.LED, Collections.<String, int[]>emptyMap());
    }
    private static void bound(Map<String, int[]> bounds, String name, int min, int max) {
        bounds.put(name, new int[] { min, max });
    }
    private Map<String, Channel> discover(ChannelId.Kind kind, Map<String, int[]> bounds) {
        Map<Byte, Short> candidates = new HashMap<Byte, Short>();
        for (int id = 0; id <= 255; id++) candidates.put((byte) id, (short) 0);
        JSONObject names;
        if (kind == ChannelId.Kind.SERVO) {
            names = servoJson(candidates);
        } else {
            switch (robotType) {
            case SOTA: names = LedConverter_Sota.mapToJson(candidates); break;
            case COMMU: names = LedConverter_CommU.mapToJson(candidates); break;
            default: names = LedConverter_Dog.mapToJson(candidates); break;
            }
        }
        if (kind == ChannelId.Kind.SERVO && !names.keySet().equals(bounds.keySet())) {
            throw new IllegalStateException("Converter channel names and validation bounds differ");
        }
        Map<String, Channel> result = new TreeMap<String, Channel>();
        for (String name : names.keySet()) {
            Map<Byte, Short> converted = convert(kind, new JSONObject().put(name, 0));
            if (converted.size() != 1) throw new IllegalStateException("Non-single-channel converter");
            int id = converted.keySet().iterator().next() & 0xff;
            int[] range = kind == ChannelId.Kind.SERVO ? bounds.get(name) : new int[] { 0, 255 };
            result.put(name, new Channel(new ChannelId(kind, id), name, range[0], range[1]));
        }
        return Collections.unmodifiableMap(result);
    }
    public Map<String, Channel> getChannels(ChannelId.Kind kind) {
        Objects.requireNonNull(kind, "kind");
        return kind == ChannelId.Kind.SERVO ? servos : leds;
    }
    public int getChannelCount() { return servos.size() + leds.size(); }
    public Channel requireChannel(ChannelId.Kind kind, String name) {
        Channel channel = getChannels(kind).get(name);
        if (channel == null) throw ActionParser.invalid("Unknown " + kind + " channel: " + name);
        return channel;
    }
    public short toRaw(ChannelId.Kind kind, String name, int value) {
        Channel channel = requireChannel(kind, name);
        if (value < channel.min || value > channel.max) {
            throw ActionParser.invalid("Value out of range for " + name);
        }
        return toLegacyRaw(channel, value);
    }

    /** Convert a validated legacy integer using the existing converter's clamp. */
    short toLegacyRaw(Channel channel, int value) {
        return convert(channel.id.getKind(), new JSONObject().put(channel.name, value))
            .get((byte) channel.id.getId());
    }
    /** Take a stable, ID-sorted snapshot and require the exact servo inventory. */
    Map<ChannelId, Short> completeServoAxes(Map<ChannelId, Short> raw) {
        if (raw == null) throw new IllegalArgumentException("Missing axis map");
        Map<ChannelId, Short> snapshot = new HashMap<ChannelId, Short>(raw);
        if (snapshot.size() != servos.size()) throw new IllegalArgumentException("Wrong axis count");
        Map<ChannelId, Short> ordered = new TreeMap<ChannelId, Short>(Comparator.comparingInt(ChannelId::getId));
        for (Channel servo : servos.values()) {
            Short value = snapshot.get(servo.id);
            if (value == null) throw new IllegalArgumentException("Missing value for " + servo.id);
            ordered.put(servo.id, value);
        }
        return ordered;
    }

    JSONObject toLegacyAxesJson(Map<ChannelId, Short> completeAxes) {
        Map<Byte, Short> byId = new LinkedHashMap<Byte, Short>();
        for (Map.Entry<ChannelId, Short> axis : completeAxes.entrySet()) {
            byId.put((byte) axis.getKey().getId(), axis.getValue());
        }
        return servoJson(byId);
    }

    private JSONObject servoJson(Map<Byte, Short> byId) {
        switch (robotType) {
        case SOTA: return ServoConverter_Sota.mapToJson(byId);
        case COMMU: return ServoConverter_CommU.mapToJson(byId);
        default: return ServoConverter_Dog.mapToJson(byId);
        }
    }

    RobotType robotType() { return robotType; }

    private Map<Byte, Short> convert(ChannelId.Kind kind, JSONObject json) {
        if (kind == ChannelId.Kind.SERVO) {
            switch (robotType) {
            case SOTA: return ServoConverter_Sota.jsonToMap(json);
            case COMMU: return ServoConverter_CommU.jsonToMap(json);
            default: return ServoConverter_Dog.jsonToMap(json);
            }
        }
        switch (robotType) {
        case SOTA: return LedConverter_Sota.jsonToMap(json);
        case COMMU: return LedConverter_CommU.jsonToMap(json);
        default: return LedConverter_Dog.jsonToMap(json);
        }
    }
}
