package action;

import action.ChannelCatalog.RobotType;
import action.ChannelId.Kind;
import java.util.Map;
import org.json.JSONObject;
import servo.ServoConverter_CommU;
import servo.ServoConverter_Dog;
import servo.ServoConverter_Sota;
import static action.LegacyEngineTestSupport.*;

public final class LegacyIdleDefinitionTest {
    private static final Checks CHECK = new Checks();

    public static void main(String[] args) throws Exception {
        CHECK.group("exact legacy raw targets for both poses on all robots", LegacyIdleDefinitionTest::poses);
        CHECK.group("defaults, ignored keys, normal numeric and string options", LegacyIdleDefinitionTest::settings);
        CHECK.group("milliseconds, long period and Pause rounding boundaries", LegacyIdleDefinitionTest::bounds);
        CHECK.group("invalid JSON, type, sign, nonfinite number and overflow rejection", LegacyIdleDefinitionTest::invalid);
        CHECK.done("LEGACY IDLE DEFINITION TESTS");
    }

    private static void poses() {
        verify(RobotType.SOTA, "{\"R_SHOU\":80,\"R_ELBO\":15,\"L_ELBO\":-15,\"L_SHOU\":-80}",
            "{\"R_SHOU\":100,\"R_ELBO\":5,\"L_ELBO\":-5,\"L_SHOU\":-100}");
        verify(RobotType.COMMU, "{\"R_SHOU_R\":0,\"L_SHOU_R\":0}", "{\"R_SHOU_R\":10,\"L_SHOU_R\":-10}");
        verify(RobotType.DOG, "{\"R_ELBO\":60,\"L_ELBO\":-60}", "{\"R_ELBO\":50,\"L_ELBO\":-50}");
    }

    private static void verify(RobotType type, String first, String second) {
        ChannelCatalog catalog = new ChannelCatalog(type);
        LegacyIdleDefinition idle = new LegacyMotionAdapter(catalog).parseIdle("{}");
        for (int pose = 0; pose < 2; pose++) {
            JSONObject input = new JSONObject(pose == 0 ? first : second);
            Map<Byte, Short> expected;
            switch (type) {
            case SOTA: expected = ServoConverter_Sota.jsonToMap(input); break;
            case COMMU: expected = ServoConverter_CommU.jsonToMap(input); break;
            default: expected = ServoConverter_Dog.jsonToMap(input); break;
            }
            ActionDefinition action = idle.pose(pose);
            CHECK.eq(expected.size(), action.getStepCount());
            int previous = -1;
            for (TrackDefinition track : action.getTracks()) {
                ChannelId id = track.getChannel();
                ScheduledStep step = track.getSteps().get(0);
                CHECK.eq(Kind.SERVO, id.getKind());
                CHECK.yes(id.getId() > previous);
                CHECK.eq(expected.get((byte) id.getId()), step.getValue());
                CHECK.eq(0L, step.getStartOffsetMsec());
                CHECK.eq(1000, step.getDurationMsec());
                CHECK.eq(1000L, track.getLogicalEndOffsetMsec());
                previous = id.getId();
            }
        }
    }

    private static LegacyIdleDefinition parse(String json) {
        return new LegacyMotionAdapter(new ChannelCatalog(RobotType.DOG)).parseIdle(json);
    }

    private static void timing(String json, int move, long period) {
        LegacyIdleDefinition idle = parse(json);
        CHECK.eq((long) move, idle.pose(0).getDurationMsec());
        CHECK.eq((long) move, idle.pose(1).getDurationMsec());
        CHECK.eq(period, idle.periodMsec);
    }

    private static void settings() {
        timing("{}", 1000, 2000);
        timing("{\"ignored\":[true,null],\"Pause\":\"0\"}", 1000, 1000);
        timing("{\"Speed\":2,\"Pause\":10.7}", 500, 510);
        timing("{\"Speed\":\"3\",\"Pause\":\"123\"}", 333, 456);
        timing("{\"Speed\":\" 2.5 \"}", 400, 1400);
    }

    private static void bounds() {
        timing("{\"Speed\":1000,\"Pause\":0}", 1, 1);
        timing("{\"Speed\":\"" + (1000.0 / Integer.MAX_VALUE) + "\",\"Pause\":2147483647}",
            Integer.MAX_VALUE, 4294967294L);
        timing("{\"Speed\":1000,\"Pause\":2147483646.999999999}", 1, 2147483648L);
        timing("{\"Speed\":1000,\"Pause\":0.9999999999999999999}", 1, 2);
        timing("{\"Speed\":1000,\"Pause\":1e-300}", 1, 1);
    }

    private static void invalid() {
        for (String json : new String[] {null, "[]", "{}{}", "{\"Speed\":}",
                "{\"Speed\":false}", "{\"Speed\":null}", "{\"Speed\":[]}", "{\"Speed\":\"\"}",
                "{\"Speed\":\"NaN\"}", "{\"Speed\":\"Infinity\"}", "{\"Speed\":1e400}",
                "{\"Speed\":0}", "{\"Speed\":-1}", "{\"Speed\":1000.01}", "{\"Speed\":1e-10}",
                "{\"Speed\":\"-Infinity\"}", "{\"Pause\":-1}", "{\"Pause\":-0.01}",
                "{\"Pause\":-1e-400}", "{\"Pause\":2147483647.0000000001}", "{\"Pause\":\"2147483648\"}",
                "{\"Pause\":2147483648}", "{\"Pause\":1e300}", "{\"Pause\":\"0.0\"}",
                "{\"Pause\":\"NaN\"}", "{\"Pause\":null}", "{\"Pause\":true}", "{\"Pause\":[]}"}) {
            try { parse(json); throw new AssertionError("Unexpected accepted options: " + json); }
            catch (ActionValidationException ex) { CHECK.eq(ActionValidationException.Code.INVALID_REQUEST, ex.getCode()); }
        }
    }
}
