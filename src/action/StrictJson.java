package action;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Bounded, strict JSON reader for the integer-only Action schema.
 * Object keys are decoded before duplicate detection. Only JSON whitespace is
 * accepted. No comments, coercion, fractional/exponent numbers or trailing data.
 * Container depth counts the root object as one.
 */
final class StrictJson {
    private final String text;
    private int position;
    private StrictJson(String text) { this.text = text; }

    static Object parseUtf8(byte[] utf8, int maxBytes) {
        if (utf8 == null) throw ActionParser.invalid("Missing JSON body");
        if (utf8.length > maxBytes) throw ActionParser.limit("JSON body exceeds byte limit");
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(utf8)).toString();
        } catch (CharacterCodingException ex) { throw ActionParser.invalid("Invalid UTF-8"); }
        return parse(text);
    }

    static Object parse(String text) {
        StrictJson reader = new StrictJson(text);
        Object result = reader.value(0);
        reader.space();
        if (reader.position != text.length()) throw reader.error("Trailing data");
        return result;
    }
    private Object value(int depth) {
        space();
        if (position == text.length()) throw error("Missing value");
        char c = text.charAt(position);
        if (c == '{' || c == '[') {
            if (depth >= ActionParser.MAX_JSON_DEPTH) throw ActionParser.limit("JSON depth exceeds limit");
            return c == '{' ? object(depth + 1) : array(depth + 1);
        }
        if (c == '"') return string();
        if (c == '-' || digit(c)) return integer();
        if (text.startsWith("true", position)) { position += 4; return Boolean.TRUE; }
        if (text.startsWith("false", position)) { position += 5; return Boolean.FALSE; }
        if (text.startsWith("null", position)) { position += 4; return null; }
        throw error("Invalid value");
    }
    private Map<String, Object> object(int depth) {
        position++;
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        space();
        if (take('}')) return result;
        while (true) {
            space();
            if (position == text.length() || text.charAt(position) != '"') throw error("Expected quoted key");
            String key = string();
            if (result.containsKey(key)) throw error("Duplicate key: " + key);
            space();
            require(':');
            result.put(key, value(depth));
            space();
            if (take('}')) return result;
            require(',');
        }
    }
    private List<Object> array(int depth) {
        position++;
        List<Object> result = new ArrayList<Object>();
        space();
        if (take(']')) return result;
        while (true) {
            result.add(value(depth));
            space();
            if (take(']')) return result;
            require(',');
        }
    }
    private Long integer() {
        int start = position;
        take('-');
        if (position == text.length()) throw error("Missing integer digits");
        if (take('0')) {
            if (position < text.length() && digit(text.charAt(position))) throw error("Leading zero");
        } else {
            if (text.charAt(position) < '1' || text.charAt(position) > '9') throw error("Invalid integer");
            while (position < text.length() && digit(text.charAt(position))) position++;
        }
        if (position < text.length()) {
            char c = text.charAt(position);
            if (c == '.' || c == 'e' || c == 'E') throw error("Action numbers must be integer tokens");
        }
        try { return Long.valueOf(text.substring(start, position)); }
        catch (NumberFormatException ex) { throw error("Integer outside signed 64-bit range"); }
    }
    private String string() {
        require('"');
        StringBuilder result = new StringBuilder();
        while (position < text.length()) {
            char c = text.charAt(position++);
            if (c == '"') {
                for (int i = 0; i < result.length(); i++) {
                    char unit = result.charAt(i);
                    if (Character.isHighSurrogate(unit)) {
                        if (++i >= result.length() || !Character.isLowSurrogate(result.charAt(i))) {
                            throw error("Unpaired Unicode surrogate");
                        }
                    } else if (Character.isLowSurrogate(unit)) throw error("Unpaired Unicode surrogate");
                }
                return result.toString();
            }
            if (c < 0x20) throw error("Unescaped control in string");
            if (c == '\\') {
                if (position == text.length()) throw error("Incomplete escape");
                char escaped = text.charAt(position++);
                switch (escaped) {
                case '"': c = '"'; break;
                case '\\': c = '\\'; break;
                case '/': c = '/'; break;
                case 'b': c = '\b'; break;
                case 'f': c = '\f'; break;
                case 'n': c = '\n'; break;
                case 'r': c = '\r'; break;
                case 't': c = '\t'; break;
                case 'u':
                    int code = 0;
                    for (int i = 0; i < 4; i++) {
                        if (position == text.length()) throw error("Incomplete Unicode escape");
                        char hex = text.charAt(position++);
                        int nibble = hex >= '0' && hex <= '9' ? hex - '0'
                            : hex >= 'a' && hex <= 'f' ? hex - 'a' + 10
                            : hex >= 'A' && hex <= 'F' ? hex - 'A' + 10 : -1;
                        if (nibble < 0) throw error("Invalid Unicode escape");
                        code = (code << 4) | nibble;
                    }
                    c = (char) code;
                    break;
                default: throw error("Invalid escape");
                }
            }
            result.append(c);
        }
        throw error("Unterminated string");
    }
    private static boolean digit(char c) { return c >= '0' && c <= '9'; }
    private void space() {
        while (position < text.length()) {
            char c = text.charAt(position);
            if (c != ' ' && c != '\t' && c != '\r' && c != '\n') break;
            position++;
        }
    }
    private boolean take(char c) {
        if (position < text.length() && text.charAt(position) == c) { position++; return true; }
        return false;
    }
    private void require(char c) { if (!take(c)) throw error("Expected '" + c + "'"); }
    private ActionValidationException error(String message) {
        return ActionParser.invalid(message + " at character " + position);
    }
}
