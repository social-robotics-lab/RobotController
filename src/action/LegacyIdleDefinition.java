package action;

/** Immutable pair of converted legacy poses and their start-to-start period. */
public final class LegacyIdleDefinition {
    private final ActionDefinition first;
    private final ActionDefinition second;
    final long periodMsec;

    LegacyIdleDefinition(ActionDefinition first, ActionDefinition second, long periodMsec) {
        this.first = first;
        this.second = second;
        this.periodMsec = periodMsec;
    }

    ActionDefinition pose(int index) { return index == 0 ? first : second; }
}
