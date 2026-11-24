package action;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

public final class TrackDefinition {
    private final ChannelId channel;
    private final List<ScheduledStep> steps;
    private final long logicalEndOffsetMsec;

    public TrackDefinition(ChannelId channel, List<ScheduledStep> steps, long logicalEndOffsetMsec) {
        this.channel = Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(steps, "steps");
        if (steps.isEmpty()) throw new IllegalArgumentException("Empty track");
        List<ScheduledStep> copy = new ArrayList<ScheduledStep>(steps);
        long previousEnd = 0;
        for (ScheduledStep step : copy) {
            Objects.requireNonNull(step, "step");
            if (step.getStartOffsetMsec() < previousEnd) {
                throw new IllegalArgumentException("Overlapping or unordered steps");
            }
            previousEnd = step.getEndOffsetMsec();
        }
        if (logicalEndOffsetMsec < previousEnd) {
            throw new IllegalArgumentException("Logical end precedes final interpolation end");
        }
        this.steps = Collections.unmodifiableList(copy);
        this.logicalEndOffsetMsec = logicalEndOffsetMsec;
    }
    public ChannelId getChannel() { return channel; }
    public List<ScheduledStep> getSteps() { return steps; }
    public long getLogicalEndOffsetMsec() { return logicalEndOffsetMsec; }
}
