package action;

import java.util.Objects;

/** Hardware channel identity. Servo and LED IDs belong to separate namespaces. */
public final class ChannelId {
    public enum Kind { SERVO, LED }
    private final Kind kind;
    private final int id;

    public ChannelId(Kind kind, int id) {
        this.kind = Objects.requireNonNull(kind, "kind");
        if (id < 0 || id > 255) throw new IllegalArgumentException("Channel ID must be 0..255");
        this.id = id;
    }
    public Kind getKind() { return kind; }
    public int getId() { return id; }
    @Override public boolean equals(Object other) {
        if (!(other instanceof ChannelId)) return false;
        ChannelId channel = (ChannelId) other;
        return kind == channel.kind && id == channel.id;
    }
    @Override public int hashCode() { return 31 * kind.hashCode() + id; }
    @Override public String toString() { return kind + ":" + id; }
}
