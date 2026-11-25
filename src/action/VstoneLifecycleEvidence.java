package action;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Bounded in-process evidence. No logging or observers run during device calls. */
public final class VstoneLifecycleEvidence {
    private final Map<ChannelId, String> keys = new LinkedHashMap<>();
    private final Map<ChannelId, String> acquisitions = new LinkedHashMap<>();
    private final Map<ChannelId, String> releases = new LinkedHashMap<>();
    private String axes = "AXES NOT_READ";

    synchronized void plan(Map<ChannelId, String> entries) {
        if (!keys.isEmpty()) throw new IllegalStateException("Lifecycle evidence already used");
        keys.putAll(entries);
    }

    synchronized void axes(List<Integer> expected, List<Integer> actual, String result) {
        axes = "AXES expected=" + expected + " vendor=" + actual + " result=" + result;
    }

    synchronized void acquire(ChannelId channel, String result) {
        acquisitions.put(channel, result);
    }

    synchronized void release(ChannelId channel, String result) {
        releases.put(channel, result);
    }

    public synchronized List<String> snapshot() {
        List<String> lines = new ArrayList<>(keys.size() + 1);
        lines.add(axes);
        for (Map.Entry<ChannelId, String> entry : keys.entrySet()) {
            ChannelId channel = entry.getKey();
            lines.add("LOCK " + channel + " key=" + entry.getValue()
                + " acquire=" + acquisitions.getOrDefault(channel, "NOT_ATTEMPTED")
                + " release=" + releases.getOrDefault(channel, "NOT_ATTEMPTED"));
        }
        return Collections.unmodifiableList(lines);
    }
}
