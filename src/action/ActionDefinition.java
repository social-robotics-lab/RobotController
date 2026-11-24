package action;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

public final class ActionDefinition {
    private final List<TrackDefinition> tracks;
    private final long durationMsec;
    private final int stepCount;

    public ActionDefinition(List<TrackDefinition> tracks) {
        Objects.requireNonNull(tracks, "tracks");
        if (tracks.isEmpty()) throw new IllegalArgumentException("Empty action");
        List<TrackDefinition> copy = new ArrayList<TrackDefinition>(tracks);
        Set<ChannelId> channels = new HashSet<ChannelId>();
        long duration = 0;
        int count = 0;
        for (TrackDefinition track : copy) {
            Objects.requireNonNull(track, "track");
            if (!channels.add(track.getChannel())) throw new IllegalArgumentException("Duplicate channel");
            duration = Math.max(duration, track.getLogicalEndOffsetMsec());
            try { count = Math.addExact(count, track.getSteps().size()); }
            catch (ArithmeticException ex) { throw new IllegalArgumentException("Step count overflow", ex); }
        }
        this.tracks = Collections.unmodifiableList(copy);
        this.durationMsec = duration;
        this.stepCount = count;
    }
    public List<TrackDefinition> getTracks() { return tracks; }
    public long getDurationMsec() { return durationMsec; }
    public int getStepCount() { return stepCount; }
}
