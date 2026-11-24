package action;

import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;
import action.ActionValidationException.Code;
import action.ChannelCatalog.RobotType;
import action.ChannelId.Kind;
import led.LedConverter_CommU;
import led.LedConverter_Dog;
import led.LedConverter_Sota;
import servo.ServoConverter_CommU;
import servo.ServoConverter_Dog;
import servo.ServoConverter_Sota;

/** Java 8 test runner; JSON JAR only, no VSTONE/JNI/TCP/App dependency. */
public final class ActionParserTest {
    private interface Check { void run() throws Exception; }
    private static final ActionParser SOTA = new ActionParser(RobotType.SOTA);
    private static int groups;
    private static int checks;
    private ActionParserTest() { }

    public static void main(String[] args) throws Exception {
        run("one/many tracks and steps, mixed namespaces", () -> shapes());
        run("all machine channels, bounds and legacy raw conversion parity", () -> machines());
        run("strict JSON grammar, types, fields and duplicate keys", () -> invalidJson());
        run("UTF-8 and Unicode boundaries", () -> unicode());
        run("payload byte and nesting limits", () -> structureLimits());
        run("step count and duration limits", () -> scheduleLimits());
        run("legacy gaps, logical ends and overflow", () -> modelTimes());
        run("deep immutability and identity", () -> immutability());
        run("rejection is stateless and does not mutate definitions", () -> atomicValidation());
        System.out.println("ALL ACTION TESTS PASSED (" + groups + " groups, " + checks + " checks)");
    }
    private static void run(String name, Check test) throws Exception {
        test.run(); groups++; System.out.println("PASS: " + name);
    }
    private static String q(String text) { return text.replace((char) 39, (char) 34); }
    private static byte[] utf8(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static String step(long msec, long value) { return "{'Msec':" + msec + ",'Value':" + value + "}"; }
    private static String track(String field, String name, String sequence) {
        return "{'" + field + "':{'" + name + "':[" + sequence + "]}}";
    }
    private static ActionDefinition parse(String text) { return SOTA.parse(utf8(q(text))); }
    private static void assertTrue(boolean condition, String message) {
        checks++; if (!condition) throw new AssertionError(message);
    }
    private static void equal(long expected, long actual) { assertTrue(expected == actual, expected + " != " + actual); }
    private static void fails(Class<? extends Throwable> type, Check operation) throws Exception {
        checks++;
        try { operation.run(); }
        catch (Throwable ex) { if (type.isInstance(ex)) return; throw new AssertionError("Wrong failure", ex); }
        throw new AssertionError("Expected " + type.getSimpleName());
    }
    private static void rejects(Code code, Check operation) throws Exception {
        checks++;
        try { operation.run(); }
        catch (ActionValidationException ex) {
            if (ex.getCode() == code) return;
            throw new AssertionError("Expected " + code + ", got " + ex.getCode() + ": " + ex.getMessage());
        }
        throw new AssertionError("Expected rejection " + code);
    }
    private static void bad(String json) throws Exception { rejects(Code.INVALID_REQUEST, () -> parse(json)); }
    private static ScheduledStep first(ActionDefinition action) { return action.getTracks().get(0).getSteps().get(0); }

    private static void shapes() {
        for (int tracks = 1; tracks <= 2; tracks++) {
            for (int steps = 1; steps <= 3; steps += 2) {
                String sequence = repeatedSteps(steps, 17);
                String json = "{'ServoTracks':{'HEAD_Y':[" + sequence + "]";
                if (tracks == 2) json += ",'R_SHOU':[" + sequence + "]";
                ActionDefinition action = parse(json + "}}");
                equal(tracks, action.getTracks().size()); equal(tracks * steps, action.getStepCount());
                equal(steps * 17, action.getDurationMsec());
                for (TrackDefinition track : action.getTracks()) {
                    for (int i = 0; i < steps; i++) {
                        equal(i * 17, track.getSteps().get(i).getStartOffsetMsec());
                        equal(17, track.getSteps().get(i).getDurationMsec());
                    }
                    equal(steps * 17, track.getLogicalEndOffsetMsec());
                }
            }
        }
        ActionDefinition mixed = parse("{'ServoTracks':{'BODY_Y':[" + step(10, 10) + "]},"
            + "'LedTracks':{'PWR_BTN_G':[" + step(20, 255) + "],'MOUTH':[" + step(1, 0) + "]}}");
        equal(3, mixed.getTracks().size()); equal(20, mixed.getDurationMsec());
        equal(242, first(mixed).getValue());
        ChannelId servo = mixed.getTracks().get(0).getChannel();
        ChannelId led = mixed.getTracks().get(1).getChannel();
        equal(1, servo.getId()); equal(1, led.getId());
        assertTrue(!servo.equals(led), "Servo/LED namespaces must differ");
        equal(1, parse("{'ServoTracks':{},'LedTracks':{'MOUTH':[" + step(1, 1) + "]}}").getStepCount());
    }
    private static void machines() throws Exception {
        int[] servoCounts = { 8, 14, 5 };
        int[] ledCounts = { 10, 8, 3 };
        int machine = 0;
        for (RobotType robot : RobotType.values()) {
            ChannelCatalog catalog = new ChannelCatalog(robot);
            ActionParser parser = new ActionParser(robot);
            equal(servoCounts[machine], catalog.getChannels(Kind.SERVO).size());
            equal(ledCounts[machine], catalog.getChannels(Kind.LED).size());
            StringBuilder all = new StringBuilder("{");
            for (Kind kind : Kind.values()) {
                if (kind == Kind.LED) all.append(',');
                String field = kind == Kind.SERVO ? "ServoTracks" : "LedTracks";
                all.append("'").append(field).append("':{");
                boolean comma = false;
                for (ChannelCatalog.Channel channel : catalog.getChannels(kind).values()) {
                    String name = channel.getName();
                    if (comma) all.append(','); comma = true;
                    all.append("'").append(name).append("':[").append(step(1, channel.getMinValue())).append(']');
                    int min = channel.getMinValue(), max = channel.getMaxValue();
                    // Exhaustive in-range raw parity uses the accepted converter as oracle.
                    for (int value = min; value <= max; value++) {
                        final int target = value;
                        String body = track(field, name, step(1, target));
                        ActionDefinition parsed = parser.parse(utf8(q(body)));
                        Map<Byte, Short> expected = legacy(robot, kind, name, target);
                        equal(expected.get((byte) channel.getId().getId()), first(parsed).getValue());
                        assertTrue(channel.getId().equals(parsed.getTracks().get(0).getChannel()), "Channel ID parity");
                    }
                    String below = track(field, name, step(1, (long) min - 1));
                    String above = track(field, name, step(1, (long) max + 1));
                    rejects(Code.INVALID_REQUEST, () -> parser.parse(utf8(q(below))));
                    rejects(Code.INVALID_REQUEST, () -> parser.parse(utf8(q(above))));
                    // A wrong declared bound would disagree with the legacy clamp plateau.
                    equal(catalog.toRaw(kind, name, min), legacy(robot, kind, name, min - 1).get((byte) channel.getId().getId()));
                    equal(catalog.toRaw(kind, name, max), legacy(robot, kind, name, max + 1).get((byte) channel.getId().getId()));
                }
                all.append('}');
            }
            all.append('}');
            equal(catalog.getChannelCount(), parser.parse(utf8(q(all.toString()))).getTracks().size());
            String invalidExtra = all.substring(0, all.length() - 2) + ",'UNKNOWN':[" + step(1, 0) + "]}}";
            rejects(Code.INVALID_REQUEST, () -> parser.parse(utf8(q(invalidExtra))));
            machine++;
        }
        bad(track("ServoTracks", "MOUTH", step(1, 0)));
        rejects(Code.INVALID_REQUEST, () -> new ActionParser(RobotType.DOG).parse(utf8(q(track("LedTracks", "MOUTH", step(1, 0))))));
        rejects(Code.INVALID_REQUEST, () -> new ActionParser(RobotType.COMMU).parse(utf8(q(track("ServoTracks", "HEAD_R", step(1, 16))))));
        equal(14, new ChannelCatalog(RobotType.COMMU).requireChannel(Kind.SERVO, "MOUTH").getId().getId());
        equal(7, new ChannelCatalog(RobotType.COMMU).requireChannel(Kind.LED, "R_CHEEK").getId().getId());
        equal(14, new ChannelCatalog(RobotType.SOTA).requireChannel(Kind.LED, "MOUTH").getId().getId());
    }
    private static Map<Byte, Short> legacy(RobotType robot, Kind kind, String name, int value) {
        JSONObject json = new JSONObject().put(name, value);
        if (kind == Kind.SERVO) {
            switch (robot) {
            case SOTA: return ServoConverter_Sota.jsonToMap(json);
            case COMMU: return ServoConverter_CommU.jsonToMap(json);
            default: return ServoConverter_Dog.jsonToMap(json);
            }
        }
        switch (robot) {
        case SOTA: return LedConverter_Sota.jsonToMap(json);
        case COMMU: return LedConverter_CommU.jsonToMap(json);
        default: return LedConverter_Dog.jsonToMap(json);
        }
    }
    private static void invalidJson() throws Exception {
        String valid = track("ServoTracks", "HEAD_Y", step(1, 0));
        for (String json : Arrays.asList("", " ", "{}", "[]", "null", "true", "1", "{'ServoTracks':{}}",
                "{'LedTracks':{}}", "{'ServoTracks':{},'LedTracks':{}}", "{'ServoTracks':null}",
                "{'ServoTracks':[]}", "{'ServoTracks':{'HEAD_Y':[]}}", "{'ServoTracks':{'HEAD_Y':{}}}",
                "{'ServoTracks':{'HEAD_Y':[null]}}", "{'ServoTracks':{'head_y':[" + step(1, 0) + "]}}",
                "{'ServoTracks':{'HEAD_Y':[{}]}}", "{'ServoTracks':{'HEAD_Y':[{'Msec':1}]}}",
                "{'ServoTracks':{'HEAD_Y':[{'Msec':1,'Value':0,'Extra':1}]}}",
                valid + "{}", valid + " true", valid + "x", valid + (char) 0,
                valid.substring(0, valid.length() - 1) + ",}", valid.replace(":", "="),
                valid.replace("'ServoTracks'", "ServoTracks"), "/*comment*/" + valid,
                valid.replace("[", "[/*comment*/"), valid.replace("]", ",]"),
                valid.replace("'Msec'", "'Value'"),
                "{'ServoTracks':{},'ServoTracks':{'HEAD_Y':[" + step(1, 0) + "]}}",
                "{'ServoTracks':{'HEAD_Y':[" + step(1, 0) + "],'HEAD_Y':[" + step(1, 0) + "]}}",
                "{'ServoTracks':{'HEAD_Y':[{'Msec':1,'Value':0,'Msec':2}]}}")) bad(json);
        // Bypass q() deliberately: single quotes themselves are nonstandard JSON.
        rejects(Code.INVALID_REQUEST, () -> SOTA.parse(utf8(valid)));
        for (String extra : Arrays.asList("ActionId", "Name", "Loop", "OnConflict", "ControlId", "Control",
                "StartDelayMsec", "HoldMsec", "Sequence", "Unknown")) {
            bad(valid.substring(0, valid.length() - 1) + ",'" + extra + "':1}");
        }
        for (String token : Arrays.asList("1.0", "1e0", "1E+0", "'1'", "true", "false", "null", "[]", "{}",
                "NaN", "Infinity", "-Infinity", "+1", "01", "-01", "0x1", ".1", "-", "--1",
                "9223372036854775808", "-9223372036854775809", "１")) {
            bad(track("ServoTracks", "HEAD_Y", "{'Msec':" + token + ",'Value':0}"));
            bad(track("ServoTracks", "HEAD_Y", "{'Msec':1,'Value':" + token + "}"));
        }
        rejects(Code.INVALID_REQUEST, () -> SOTA.parse(null));
        bad(track("ServoTracks", "HEAD_Y", step(0, 0)));
        bad(track("ServoTracks", "HEAD_Y", step(-1, 0)));
        bad(track("ServoTracks", "HEAD_Y", step(1, Long.MIN_VALUE)));
        bad(track("ServoTracks", "HEAD_Y", step(1, Long.MAX_VALUE)));
        String escape = Character.toString((char) 92);
        bad(valid.replace("'Value':0", "'Value':0,'Val" + escape + "u0075e':1"));
        bad(valid.replace("'ServoTracks':", "'ServoTracks':{},'Servo" + escape + "u0054racks':"));
        bad(valid.replace("'HEAD_Y':", "'HEAD_Y':[], 'HEAD" + escape + "u005fY':"));
    }
    private static void unicode() throws Exception {
        String valid = q(track("ServoTracks", "HEAD_Y", step(1, 0)));
        String slash = Character.toString((char) 92);
        equal(1, SOTA.parse(utf8(" \r\n\t" + valid.replace("HEAD_Y", "HEAD" + slash + "u005fY") + "\t ")).getStepCount());
        for (String key : Arrays.asList(slash + "uD800", slash + "uDC00", slash + "uD800a",
                slash + "uD800" + slash + "u0041", slash + "uZZZZ", slash + "u12", slash + "x41", "a\nb")) {
            rejects(Code.INVALID_REQUEST, () -> SOTA.parse(utf8(valid.replace("HEAD_Y", key))));
        }
        rejects(Code.INVALID_REQUEST, () -> SOTA.parse(utf8("\uFEFF" + valid)));
        rejects(Code.INVALID_REQUEST, () -> SOTA.parse(utf8("\u00a0" + valid)));
        for (byte[] malformed : new byte[][] { { (byte) 0xc0, (byte) 0xaf }, { (byte) 0xc3 },
                { (byte) 0xed, (byte) 0xa0, (byte) 0x80 }, { (byte) 0x80 },
                { (byte) 0xf4, (byte) 0x90, (byte) 0x80, (byte) 0x80 } }) {
            byte[] body = utf8(valid);
            byte[] badBytes = Arrays.copyOf(body, body.length + malformed.length);
            System.arraycopy(malformed, 0, badBytes, body.length, malformed.length);
            rejects(Code.INVALID_REQUEST, () -> SOTA.parse(badBytes));
        }
        // Valid surrogate pairs and every standard escape are accepted by syntax,
        // then unknown channel names are rejected by schema rather than normalized.
        Object decoded = StrictJson.parse("[\"" + slash + "uD83D" + slash + "uDE00\"]");
        assertTrue(decoded instanceof List<?>, "Valid surrogate pair");
        for (String escaped : Arrays.asList("\"", slash, "/", "b", "f", "n", "r", "t")) {
            assertTrue(StrictJson.parse("[\"" + slash + escaped + "\"]") instanceof List<?>, "JSON escape");
        }
    }
    private static void structureLimits() throws Exception {
        byte[] valid = utf8(q(track("LedTracks", "MOUTH", step(1, 1))));
        byte[] maximum = new byte[ActionParser.MAX_JSON_BYTES];
        Arrays.fill(maximum, (byte) ' '); System.arraycopy(valid, 0, maximum, 0, valid.length);
        equal(1, SOTA.parse(maximum).getStepCount());
        rejects(Code.RESOURCE_LIMIT, () -> SOTA.parse(Arrays.copyOf(maximum, maximum.length + 1)));
        char[] multibyte = new char[23000]; Arrays.fill(multibyte, 'あ');
        byte[] encoded = utf8(new String(multibyte));
        assertTrue(multibyte.length < ActionParser.MAX_JSON_BYTES && encoded.length > ActionParser.MAX_JSON_BYTES, "Byte counting");
        rejects(Code.RESOURCE_LIMIT, () -> SOTA.parse(encoded));
        assertTrue(StrictJson.parse(nested(8)) instanceof List<?>, "Depth eight accepted by syntax");
        rejects(Code.RESOURCE_LIMIT, () -> StrictJson.parse(nested(9)));
        rejects(Code.RESOURCE_LIMIT, () -> parse("{'Unknown':" + nested(8) + "}"));
        String objects = "0"; for (int i = 0; i < 8; i++) objects = "{\"x\":" + objects + "}";
        assertTrue(StrictJson.parse(objects) instanceof Map<?, ?>, "Object depth eight");
        final String tooDeep = "{\"x\":" + objects + "}";
        rejects(Code.RESOURCE_LIMIT, () -> StrictJson.parse(tooDeep));
        rejects(Code.RESOURCE_LIMIT, () -> StrictJson.parse(nested(5000)));
    }
    private static String nested(int depth) {
        StringBuilder b = new StringBuilder(); for (int i = 0; i < depth; i++) b.append('[');
        b.append('0'); for (int i = 0; i < depth; i++) b.append(']'); return b.toString();
    }
    private static String repeatedSteps(int count, int msec) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < count; i++) { if (i > 0) b.append(','); b.append(step(msec, 0)); }
        return b.toString();
    }
    private static String manyTracks(int count, boolean extra) {
        String[] names = { "PWR_BTN_R", "PWR_BTN_G", "PWR_BTN_B", "MOUTH", "R_EYE_R" };
        StringBuilder b = new StringBuilder("{'LedTracks':{");
        for (int i = 0; i < count; i++) {
            if (i > 0) b.append(','); b.append("'").append(names[i]).append("':[").append(repeatedSteps(256, 1)).append(']');
        }
        if (extra) b.append(",'R_EYE_R':[").append(step(1, 0)).append(']');
        return b.append("}}").toString();
    }
    private static void scheduleLimits() throws Exception {
        equal(1, first(parse(track("ServoTracks", "HEAD_Y", step(1, 0)))).getDurationMsec());
        equal(60000, first(parse(track("ServoTracks", "HEAD_Y", step(60000, 0)))).getDurationMsec());
        rejects(Code.RESOURCE_LIMIT, () -> parse(track("ServoTracks", "HEAD_Y", step(60001, 0))));
        rejects(Code.RESOURCE_LIMIT, () -> parse(track("ServoTracks", "HEAD_Y", step(Long.MAX_VALUE, 0))));
        equal(256, parse(track("ServoTracks", "HEAD_Y", repeatedSteps(256, 1))).getStepCount());
        rejects(Code.RESOURCE_LIMIT, () -> parse(track("ServoTracks", "HEAD_Y", repeatedSteps(257, 1))));
        equal(1024, parse(manyTracks(4, false)).getStepCount());
        rejects(Code.RESOURCE_LIMIT, () -> parse(manyTracks(4, true)));
        equal(300000, parse(track("ServoTracks", "HEAD_Y", repeatedSteps(5, 60000))).getDurationMsec());
        rejects(Code.RESOURCE_LIMIT, () -> parse(track("ServoTracks", "HEAD_Y", repeatedSteps(5, 60000) + "," + step(1, 0))));
        rejects(Code.RESOURCE_LIMIT, () -> parse(track("ServoTracks", "HEAD_Y", repeatedSteps(256, 60000))));
    }
    private static void modelTimes() throws Exception {
        ChannelId channel = new ChannelId(Kind.SERVO, 6);
        TrackDefinition track = new TrackDefinition(channel, Arrays.asList(
            new ScheduledStep(100, 20, (short) 10), new ScheduledStep(250, 30, (short) 20)), 400);
        equal(100, track.getSteps().get(0).getStartOffsetMsec());
        equal(250, track.getSteps().get(1).getStartOffsetMsec());
        equal(280, track.getSteps().get(1).getEndOffsetMsec());
        equal(400, new ActionDefinition(Arrays.asList(track)).getDurationMsec());
        equal(2, track.getSteps().size()); // No fabricated plays for gaps/tail.
        equal(Long.MAX_VALUE, new ScheduledStep(Long.MAX_VALUE - 1, 1, (short) 0).getEndOffsetMsec());
        fails(IllegalArgumentException.class, () -> new ScheduledStep(Long.MAX_VALUE, 1, (short) 0));
        fails(IllegalArgumentException.class, () -> new ScheduledStep(-1, 1, (short) 0));
        fails(IllegalArgumentException.class, () -> new ScheduledStep(0, 0, (short) 0));
        fails(IllegalArgumentException.class, () -> new ScheduledStep(0, -1, (short) 0));
        fails(IllegalArgumentException.class, () -> new TrackDefinition(channel, track.getSteps(), 279));
        fails(IllegalArgumentException.class, () -> new TrackDefinition(channel, Arrays.asList(
            new ScheduledStep(100, 20, (short) 0), new ScheduledStep(110, 20, (short) 0)), 200));
        fails(IllegalArgumentException.class, () -> new TrackDefinition(channel, Collections.<ScheduledStep>emptyList(), 0));
        fails(IllegalArgumentException.class, () -> new ActionDefinition(Collections.<TrackDefinition>emptyList()));
        fails(IllegalArgumentException.class, () -> new ActionDefinition(Arrays.asList(track, track)));
        fails(NullPointerException.class, () -> new TrackDefinition(channel, Arrays.asList((ScheduledStep) null), 1));
        fails(NullPointerException.class, () -> new ActionDefinition(Arrays.asList((TrackDefinition) null)));
        // Legacy policy is not silently constrained by the new-wire duration cap.
        equal(400000, new TrackDefinition(channel, Arrays.asList(new ScheduledStep(0, 1, (short) 0)), 400000).getLogicalEndOffsetMsec());
    }
    private static void immutability() throws Exception {
        ChannelId channel = new ChannelId(Kind.LED, 14);
        List<ScheduledStep> steps = new ArrayList<ScheduledStep>(); steps.add(new ScheduledStep(0, 10, (short) 2));
        TrackDefinition track = new TrackDefinition(channel, steps, 20); steps.clear();
        equal(1, track.getSteps().size());
        List<TrackDefinition> tracks = new ArrayList<TrackDefinition>(); tracks.add(track);
        ActionDefinition action = new ActionDefinition(tracks); tracks.clear(); equal(1, action.getTracks().size());
        fails(UnsupportedOperationException.class, () -> action.getTracks().clear());
        fails(UnsupportedOperationException.class, () -> track.getSteps().clear());
        fails(UnsupportedOperationException.class, () -> track.getSteps().set(0, new ScheduledStep(0, 1, (short) 5)));
        fails(UnsupportedOperationException.class, () -> new ChannelCatalog(RobotType.SOTA).getChannels(Kind.LED).clear());
        byte[] body = utf8(q(track("LedTracks", "MOUTH", step(10, 2))));
        ActionDefinition parsed = SOTA.parse(body); Arrays.fill(body, (byte) 0); equal(2, first(parsed).getValue());
        Set<ChannelId> identities = new HashSet<ChannelId>(); identities.add(channel);
        assertTrue(identities.contains(new ChannelId(Kind.LED, 14)), "Channel equality/hashCode");
        assertTrue(!channel.equals(null) && !channel.equals("LED:14"), "Channel equality types");
        fails(IllegalArgumentException.class, () -> new ChannelId(Kind.LED, -1));
        fails(IllegalArgumentException.class, () -> new ChannelId(Kind.LED, 256));
        fails(NullPointerException.class, () -> new ChannelId(null, 1));
        for (Class<?> model : Arrays.asList(ChannelId.class, ScheduledStep.class, TrackDefinition.class, ActionDefinition.class)) {
            assertTrue(Modifier.isFinal(model.getModifiers()), "Final model class");
            for (java.lang.reflect.Field field : model.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())) assertTrue(Modifier.isPrivate(field.getModifiers())
                    && Modifier.isFinal(field.getModifiers()), "Private final model state");
            }
        }
    }
    private static void atomicValidation() throws Exception {
        String valid = track("ServoTracks", "HEAD_Y", step(123, 10));
        ActionDefinition original = parse(valid);
        bad("{'ServoTracks':{'HEAD_Y':[" + step(1, 20) + "]},'LedTracks':{'MOUTH':[" + step(1, 256) + "]}}");
        equal(123, original.getDurationMsec()); equal(175, first(original).getValue());
        equal(123, parse(valid).getDurationMsec());
        equal(1, parse(track("LedTracks", "MOUTH", step(1, 3))).getStepCount());
    }
}
