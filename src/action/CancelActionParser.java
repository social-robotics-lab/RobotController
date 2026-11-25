package action;

import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** Pure parser for the cancel_action_v2 body. */
public final class CancelActionParser {
    public static final int MAX_JSON_BYTES = 1024;
    private static final Pattern UUID_TEXT =
        Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private CancelActionParser() { }

    public static UUID parse(byte[] utf8) {
        Object decoded = StrictJson.parseUtf8(utf8, MAX_JSON_BYTES);
        if (!(decoded instanceof Map<?, ?>)) throw ActionParser.invalid("Cancel request must be an object");
        Map<?, ?> object = (Map<?, ?>) decoded;
        Object id = object.get("ActionId");
        if (object.size() != 1 || !(id instanceof String) || !UUID_TEXT.matcher((String) id).matches()) {
            throw ActionParser.invalid("Cancel request requires exactly one standard UUID ActionId string");
        }
        return UUID.fromString((String) id);
    }
}
