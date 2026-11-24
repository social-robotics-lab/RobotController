package action;

/** Validation only; TCP response construction belongs to P5. */
public final class ActionValidationException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;
    public enum Code { INVALID_REQUEST, RESOURCE_LIMIT }
    private final Code code;
    ActionValidationException(Code code, String message) { super(message); this.code = code; }
    public Code getCode() { return code; }
}
