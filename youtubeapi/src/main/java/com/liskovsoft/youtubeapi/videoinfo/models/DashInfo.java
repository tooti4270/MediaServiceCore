package com.liskovsoft.youtubeapi.videoinfo.models;

public interface DashInfo {
    int getSegmentDurationUs();
    long getStartTimeMs();
    int getStartSegmentNum();
    /**
     * NEWTUBE(live-sabr-phase2): the start segment's media time in microseconds, measured rather
     * than estimated: the segment number times the (rounded) segment duration drifts on long
     * streams. -1 when the source cannot measure it (e.g. parsed from an MPD), meaning callers
     * keep the estimate. Ported from upstream's DashInfo.
     */
    long getStartSegmentTimeUs();
    boolean isSeekable();
}
