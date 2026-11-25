package action;

import java.util.Map;

/** Worker-only hardware seam. No VSTONE implementation or lifecycle in P2. */
public interface MotionBackend {
    void send(ChannelId channel, short rawValue, int durationMsec) throws Exception;
    Map<ChannelId, Short> readAxes() throws Exception;
}
