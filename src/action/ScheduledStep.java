package action;

/** An immutable target in backend units (servo raw units or LED 0..255).
 * Offsets and logical ends are explicit so legacy Motion gaps need no fake play.
 * New-wire limits are enforced by ActionParser, not these legacy-capable models.
 */
public final class ScheduledStep {
    private final long startOffsetMsec;
    private final int durationMsec;
    private final short value;
    private final long endOffsetMsec;

    public ScheduledStep(long startOffsetMsec, int durationMsec, short value) {
        if (startOffsetMsec < 0 || durationMsec <= 0) {
            throw new IllegalArgumentException("Negative offset or nonpositive duration");
        }
        try { this.endOffsetMsec = Math.addExact(startOffsetMsec, (long) durationMsec); }
        catch (ArithmeticException ex) { throw new IllegalArgumentException("Step time overflow", ex); }
        this.startOffsetMsec = startOffsetMsec;
        this.durationMsec = durationMsec;
        this.value = value;
    }
    public long getStartOffsetMsec() { return startOffsetMsec; }
    public int getDurationMsec() { return durationMsec; }
    public short getValue() { return value; }
    public long getEndOffsetMsec() { return endOffsetMsec; }
}
