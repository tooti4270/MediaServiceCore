package com.liskovsoft.youtubeapi.app.models.cached;

import androidx.annotation.NonNull;

import com.liskovsoft.sharedutils.helpers.Helpers;
import com.liskovsoft.youtubeapi.app.models.AppInfo;

public class AppInfoCached extends AppInfo {
    private static final String DELIM = "%aic%";
    private final String mPlayerUrl;
    private final String mClientUrl;
    private final String mVisitorData;
    // Fetch time. Lets a cold process reuse the persisted app info while it's still inside the
    // 10h refresh window (mobile fast-start) instead of paying the youtube.com round-trip again.
    // Serialized as an extra trailing field: specs persisted by older builds parse to 0 (= stale).
    private final long mTimestampMs;
    // NEWTUBE(live-pot-phase1): the living room PO-token id of the fetched page, serialized as a
    // trailing field after the timestamp: specs persisted by older builds parse it as null (the
    // TV token provider then re-reads it from a fresh fetch instead of a stale cache entry).
    private final String mLivingRoomPoTokenId;

    private AppInfoCached(String playerUrl, String clientUrl, String visitorData, long timestampMs) {
        this(playerUrl, clientUrl, visitorData, timestampMs, null);
    }

    private AppInfoCached(String playerUrl, String clientUrl, String visitorData, long timestampMs,
                          String livingRoomPoTokenId) {
        mPlayerUrl = playerUrl;
        mClientUrl = clientUrl;
        mVisitorData = visitorData;
        mTimestampMs = timestampMs;
        mLivingRoomPoTokenId = livingRoomPoTokenId;
    }

    public static AppInfoCached fromString(String spec) {
        if (spec == null) {
            return null;
        }

        String[] split = Helpers.split(spec, DELIM);

        String playerUrl = Helpers.parseStr(split, 0);
        String clientUrl = Helpers.parseStr(split, 1);
        String visitorData = Helpers.parseStr(split, 2);
        long timestampMs = Helpers.parseLong(split, 3);
        String livingRoomPoTokenId = Helpers.parseStr(split, 4);

        return new AppInfoCached(playerUrl, clientUrl, visitorData, timestampMs, livingRoomPoTokenId);
    }

    public static AppInfoCached from(AppInfo appInfo) {
        if (appInfo == null) {
            return null;
        }

        return new AppInfoCached(appInfo.getPlayerUrl(), appInfo.getClientUrl(), appInfo.getVisitorData(),
                System.currentTimeMillis(), appInfo.getLivingRoomPoTokenId());
    }

    @NonNull
    @Override
    public String toString() {
        return Helpers.merge(DELIM, mPlayerUrl, mClientUrl, mVisitorData, mTimestampMs, mLivingRoomPoTokenId);
    }

    public long getTimestampMs() {
        return mTimestampMs;
    }

    @Override
    public String getPlayerUrl() {
        return mPlayerUrl;
    }

    @Override
    public String getClientUrl() {
        return mClientUrl;
    }

    @Override
    public String getVisitorData() {
        return mVisitorData;
    }

    @Override
    public String getLivingRoomPoTokenId() {
        return mLivingRoomPoTokenId;
    }

    public boolean validate() {
        return mPlayerUrl != null && mClientUrl != null && mVisitorData != null;
    }
}
