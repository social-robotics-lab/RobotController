package action;

import action.ActionValidationException.Code;
import action.ChannelCatalog.RobotType;
import action.ChannelId.Kind;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import led.LedConverter_CommU;
import led.LedConverter_Dog;
import led.LedConverter_Sota;
import org.json.JSONObject;
import servo.ServoConverter_CommU;
import servo.ServoConverter_Dog;
import servo.ServoConverter_Sota;

public final class LegacyMotionAdapterTest {
    private static final LegacyMotionAdapter SOTA = new LegacyMotionAdapter(new ChannelCatalog(RobotType.SOTA));
    private static final ChannelId BODY = new ChannelId(Kind.SERVO, 1);
    private static final ChannelId GREEN = new ChannelId(Kind.LED, 1);
    private static final ChannelId HEAD = new ChannelId(Kind.SERVO, 6);
    private static int groups;
    private static int checks;

    public static void main(String[] args) {
        run("all three catalogs, identical numeric IDs, and converter parity", LegacyMotionAdapterTest::catalogs);
        run("legacy rounding at integer boundaries", LegacyMotionAdapterTest::legacyRounding);
        run("legacy time and value coercion with exact signed-int boundaries", LegacyMotionAdapterTest::numbers);
        run("invalid shapes, keys, and trailing text reject the whole request", LegacyMotionAdapterTest::invalidInputs);
        run("empty Pose and Motion, including validation of the final element", LegacyMotionAdapterTest::emptyInputs);
        run("Motion offsets, gaps, raw values, and common logical end", LegacyMotionAdapterTest::gaps);
        run("Pose and event limits without new-wire limits", LegacyMotionAdapterTest::capacity);
        run("relative nanosecond limit on empty and nonempty Motion", LegacyMotionAdapterTest::timeRange);
        System.out.println("ALL LEGACY ADAPTER TESTS PASSED (" + groups + " groups, " + checks + " checks)");
    }

    private static void run(String name, Runnable test) {
        test.run();
        groups++;
        System.out.println("PASS: " + name);
    }

    private static void equal(Object expected, Object actual) {
        checks++;
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
    }

    private static void rejects(Code expected, Runnable test) {
        checks++;
        try { test.run(); }
        catch (ActionValidationException ex) {
            if (ex.getCode() != expected) throw new AssertionError("Expected " + expected + ", got " + ex.getCode(), ex);
            return;
        }
        throw new AssertionError("Missing " + expected);
    }

    private static void catalogs() {
        for (RobotType type : RobotType.values()) {
            ChannelCatalog catalog = new ChannelCatalog(type);
            LegacyMotionAdapter adapter = new LegacyMotionAdapter(catalog);
            for (Kind kind : Kind.values()) {
                String field = kind == Kind.SERVO ? "ServoMap" : "LedMap";
                for (ChannelCatalog.Channel channel : catalog.getChannels(kind).values()) {
                    String name = channel.getName();
                    for (String token : Arrays.asList("0", Integer.toString(channel.getMinValue()),
                            Integer.toString(channel.getMaxValue()), "2147483647", "-2147483648",
                            "12.75", "-12.75", "\"+12\"", "\"-12\"")) {
                        JSONObject legacy = new JSONObject("{\"" + name + "\":" + token + "}");
                        Map<Byte, Short> expected = convert(type, kind, legacy);
                        ActionDefinition action = adapter.parsePose("{\"Msec\":12,\"" + field + "\":" + legacy + "}").get();
                        TrackDefinition track = action.getTracks().get(0);
                        equal(expected.keySet().iterator().next().intValue() & 0xff, track.getChannel().getId());
                        equal(channel.getId(), track.getChannel());
                        equal(expected.values().iterator().next(), track.getSteps().get(0).getValue());
                    }
                }
            }
        }
        ActionDefinition mixed = SOTA.parsePose("{\"Msec\":12,\"LedMap\":{\"PWR_BTN_G\":2},"
            + "\"ServoMap\":{\"HEAD_Y\":1,\"BODY_Y\":5}}").get();
        equal(Arrays.asList(BODY, HEAD, GREEN),
            mixed.getTracks().stream().map(TrackDefinition::getChannel).collect(Collectors.toList()));
        for (TrackDefinition track : mixed.getTracks()) {
            equal(0L, track.getSteps().get(0).getStartOffsetMsec());
            equal(12, track.getSteps().get(0).getDurationMsec());
            equal(12L, track.getLogicalEndOffsetMsec());
        }
        LegacyMotionAdapter dog = new LegacyMotionAdapter(new ChannelCatalog(RobotType.DOG));
        ActionDefinition noncontiguous = dog.parsePose("{\"Msec\":12,\"ServoMap\":{\"HEAD_R\":0,\"HEAD_P\":0,"
            + "\"R_ELBO\":0,\"L_ELBO\":0,\"BODY_Y\":0}}").get();
        equal(Arrays.asList(1, 3, 5, 7, 8),
            noncontiguous.getTracks().stream().map(track -> track.getChannel().getId()).collect(Collectors.toList()));
    }

    private static Map<Byte, Short> convert(RobotType type, Kind kind, JSONObject input) {
        if (kind == Kind.SERVO) {
            switch (type) {
            case SOTA: return ServoConverter_Sota.jsonToMap(input);
            case COMMU: return ServoConverter_CommU.jsonToMap(input);
            case DOG: return ServoConverter_Dog.jsonToMap(input);
            default: throw new AssertionError(type);
            }
        }
        switch (type) {
        case SOTA: return LedConverter_Sota.jsonToMap(input);
        case COMMU: return LedConverter_CommU.jsonToMap(input);
        case DOG: return LedConverter_Dog.jsonToMap(input);
        default: throw new AssertionError(type);
        }
    }

    private static String pose(String time, String target) {
        return "{\"Msec\":" + time + ",\"ServoMap\":{\"HEAD_Y\":" + target + "}}";
    }

    private static void numbers() {
        for (String time : Arrays.asList("0", "0.5", "-1", "-0.1", "0.9999999999999999", "1e-400", "-1e-400",
                "2147483647.000000001", "2147483648", "4294967297", "1e309", "\"2147483648\"",
                "null", "true", "\"NaN\"", "\"1.0\"", "\" 12\"")) {
            rejects(Code.INVALID_REQUEST, () -> SOTA.parsePose(pose(time, "1")));
        }
        for (String value : Arrays.asList("2147483647.000000001", "-2147483648.000000001", "4294967297",
                "9223372036854775809", "1e309", "null", "false", "\"NaN\"", "\"2.0\"", "\"2147483648\"")) {
            rejects(Code.INVALID_REQUEST, () -> SOTA.parsePose(pose("1", value)));
            rejects(Code.INVALID_REQUEST, () -> SOTA.parsePose("{\"Msec\":1,\"LedMap\":{\"MOUTH\":" + value + "}}"));
        }
        equal(2147483647, SOTA.parsePose(pose("2147483647.0", "0")).get().getTracks().get(0).getSteps().get(0).getDurationMsec());
        equal(2147483647L, SOTA.parsePose(pose("2147483646.999999999", "0")).get().getDurationMsec());
        equal(32768L, SOTA.parsePose(pose("\"32768\"", "0")).get().getDurationMsec());
        equal(12L, SOTA.parsePose(pose("1.29e1", "0")).get().getDurationMsec());
        equal((short) -35, SOTA.parsePose(pose("12.8", "-2.9")).get().getTracks().get(0).getSteps().get(0).getValue());
        equal(12L, SOTA.parsePose("{'\\u004dsec': 12.9, ServoMap: { HEAD_Y: '+2', }, }").get().getDurationMsec());
        equal(false, SOTA.parsePose("{\"Msec\":-0.0}").isPresent());
        rejects(Code.INVALID_REQUEST, () -> SOTA.parsePose("{\"Msec\":-1e-400}"));
        rejects(Code.INVALID_REQUEST, () -> SOTA.parsePose("{\"Msec\":-1e-2147483649}"));
        equal(Optional.empty(), SOTA.parsePose("{\"Msec\":1e-2147483649}"));
        equal((short) 0, SOTA.parsePose(pose("1", "1e-100000000")).get().getTracks().get(0).getSteps().get(0).getValue());
    }

    private static void legacyRounding() {
        for (String token : Arrays.asList("1.9999999999999999", "-1.9999999999999999")) {
            JSONObject input = new JSONObject(pose("1", token));
            JSONObject servo = input.getJSONObject("ServoMap");
            int legacy = servo.getInt("HEAD_Y");
            equal(token.startsWith("-") ? -2 : 2, legacy);
            short expected = ServoConverter_Sota.jsonToMap(servo).get((byte) HEAD.getId());
            equal((short) (token.startsWith("-") ? -35 : 35), expected);
            equal(expected, SOTA.parsePose(pose("1", token)).get()
                .getTracks().get(0).getSteps().get(0).getValue());
        }

        String led = "{\"Msec\":2,\"LedMap\":{\"PWR_BTN_G\":125.9999999999999999}}";
        JSONObject ledMap = new JSONObject(led).getJSONObject("LedMap");
        equal(126, ledMap.getInt("PWR_BTN_G"));
        short expectedLed = LedConverter_Sota.jsonToMap(ledMap).get((byte) GREEN.getId());
        equal((short) 126, expectedLed);
        equal(expectedLed, SOTA.parsePose(led).get().getTracks().get(0).getSteps().get(0).getValue());

        String one = pose("0.9999999999999999999", "1");
        String max = pose("2147483646.999999999", "2");
        int oneMsec = new JSONObject(one).getInt("Msec");
        int maxMsec = new JSONObject(max).getInt("Msec");
        equal(1, oneMsec);
        equal(Integer.MAX_VALUE, maxMsec);
        equal((long) oneMsec, SOTA.parsePose(one).get().getDurationMsec());

        ActionDefinition motion = SOTA.parseMotion("[" + one + "," + max + "," + led + "]").get();
        long ledOffset = (long) oneMsec + maxMsec;
        long end = ledOffset + new JSONObject(led).getInt("Msec");
        equal(end, motion.getDurationMsec());
        TrackDefinition head = motion.getTracks().get(0);
        TrackDefinition green = motion.getTracks().get(1);
        step(head.getSteps().get(0), 0, oneMsec, (short) 17);
        step(head.getSteps().get(1), oneMsec, maxMsec, (short) 35);
        step(green.getSteps().get(0), ledOffset, 2, expectedLed);
        equal(end, head.getLogicalEndOffsetMsec());
        equal(end, green.getLogicalEndOffsetMsec());
    }

    private static void invalidInputs() {
        for (String json : Arrays.asList(null, "", "[]", "{", "{\"ServoMap\":{}}", "{\"Msec\":1,\"ServoMap\":null}",
                "{\"Msec\":1,\"LedMap\":[]}", "{\"Msec\":1,\"LedMap\":1}",
                "{\"Msec\":1,\"ServoMap\":{\"HEAD_Y\":0,\"bogus\":0}}",
                "{\"Msec\":1,\"LedMap\":{\"HEAD_Y\":0}}", "{\"Msec\":1,\"Msec\":2}", "{\"Msec\":1}x",
                "{\"Msec\":1}" + (char) 0 + "x")) {
            rejects(Code.INVALID_REQUEST, () -> SOTA.parsePose(json));
        }
        for (String json : Arrays.asList(null, "{}", "[", "[null]", "[0]", "[[]]", "[{\"Msec\":100},false]",
                "[" + pose("12", "1") + ",{\"Msec\":0,\"LedMap\":null}]", "[] {}")) {
            rejects(Code.INVALID_REQUEST, () -> SOTA.parseMotion(json));
        }
        equal(12L, SOTA.parsePose("{\"Msec\":12,\"Other\":{\"ignored\":false},\"ServoMap\":{\"HEAD_Y\":0}}")
            .get().getDurationMsec());
    }

    private static void emptyInputs() {
        for (String json : Arrays.asList("{\"Msec\":0}", "{\"Msec\":0.5,\"ServoMap\":{}}", "{\"Msec\":2147483647}",
                "{\"Msec\":\"0\",\"ServoMap\":{},\"LedMap\":{}}")) {
            equal(Optional.empty(), SOTA.parsePose(json));
        }
        equal(Optional.empty(), SOTA.parseMotion("[]"));
        equal(Optional.empty(), SOTA.parseMotion("[{\"Msec\":10},{\"Msec\":0,\"LedMap\":{}}]"));
        rejects(Code.INVALID_REQUEST, () -> SOTA.parseMotion("[{\"Msec\":10},{\"LedMap\":{}}]"));
        rejects(Code.INVALID_REQUEST, () -> SOTA.parseMotion("[{\"Msec\":10},{\"Msec\":-1}]"));
    }

    private static void gaps() {
        ActionDefinition action = SOTA.parseMotion("[{\"Msec\":8}," + pose("12", "3")
            + ",{\"Msec\":7,\"ServoMap\":{}},{\"Msec\":15,\"LedMap\":{\"PWR_BTN_G\":7}},"
            + pose("20", "-2") + ",{\"Msec\":18}]").get();
        equal(80L, action.getDurationMsec());
        equal(3, action.getStepCount());
        List<TrackDefinition> tracks = action.getTracks();
        equal(2, tracks.size());
        equal(HEAD, tracks.get(0).getChannel());
        equal(GREEN, tracks.get(1).getChannel());
        equal(80L, tracks.get(0).getLogicalEndOffsetMsec());
        equal(80L, tracks.get(1).getLogicalEndOffsetMsec());
        step(tracks.get(0).getSteps().get(0), 8, 12, (short) 52);
        step(tracks.get(0).getSteps().get(1), 42, 20, (short) -35);
        step(tracks.get(1).getSteps().get(0), 27, 15, (short) 7);
    }

    private static void step(ScheduledStep step, long offset, int duration, short raw) {
        equal(offset, step.getStartOffsetMsec());
        equal(duration, step.getDurationMsec());
        equal(raw, step.getValue());
    }

    static String repeated(String pose, int count) {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < count; i++) {
            if (i > 0) json.append(',');
            json.append(pose);
        }
        return json.append(']').toString();
    }

    private static void capacity() {
        equal(Optional.empty(), SOTA.parseMotion(repeated("{\"Msec\":1}", 10_001)));
        rejects(Code.RESOURCE_LIMIT, () -> SOTA.parseMotion(repeated("{\"Msec\":1}", 10_002)));
        ActionDefinition limit = SOTA.parseMotion(repeated(pose("1000", "1"), 4095)).get();
        equal(4095, limit.getStepCount());
        equal(4_095_000L, limit.getDurationMsec());
        rejects(Code.RESOURCE_LIMIT, () -> SOTA.parseMotion(repeated(pose("1", "1"), 4096)));
        equal(60_001L, SOTA.parsePose(pose("60001", "1")).get().getDurationMsec());
    }

    static String gapsUntil(long total) {
        StringBuilder json = new StringBuilder("[");
        while (total > 0) {
            int msec = (int) Math.min(total, Integer.MAX_VALUE);
            json.append("{\"Msec\":").append(msec).append("},");
            total -= msec;
        }
        return json.deleteCharAt(json.length() - 1).append(']').toString();
    }

    private static void timeRange() {
        long max = Long.MAX_VALUE / 1_000_000L;
        equal(Optional.empty(), SOTA.parseMotion(gapsUntil(max)));
        rejects(Code.RESOURCE_LIMIT, () -> SOTA.parseMotion(gapsUntil(max + 1)));
        String gaps = gapsUntil(max);
        String impossible = gaps.substring(0, gaps.length() - 1) + "," + pose("1", "0") + "]";
        rejects(Code.RESOURCE_LIMIT, () -> SOTA.parseMotion(impossible));
    }
}
