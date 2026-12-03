package com.liskovsoft.youtubeapi.videoinfo.models;

import com.liskovsoft.youtubeapi.videoinfo.SabrLiveHead;

/**
 * Opt-in SABR live head capability, the live sibling of {@link SabrVodCapability}: MSC has no SABR
 * client of its own, so an answer whose formats carry no URLs can only get its dash info from the
 * SABR stream's head (see {@link SabrLiveHead}) when the app registered a source for it.
 *
 * <p>NEWTUBE(live-sabr-phase2): upstream gates the same paths on a persisted user preference
 * (MediaServiceData.isSabrLiveEnabled, a settings toggle in the SmartTube app). This fork has no
 * such preference and no settings surface for it in MeeTube; the capability flag is the fork's
 * established substitute (as with SABR VOD): the app enables it when it installs its
 * {@link SabrLiveHead.Source}, so "enabled" means exactly "a head can actually be asked".
 */
public final class SabrLiveCapability {
    private static volatile boolean enabled;
    private SabrLiveCapability() {}

    public static void setEnabled(boolean supported) { enabled = supported; }
    public static boolean isEnabled() { return enabled; }
    public static boolean accepts(VideoInfo info) { return enabled && isEligible(info); }

    /**
     * Whether this answer's live head can be asked from its SABR stream: a permitted live answer
     * (not a bot wall - a LOGIN_REQUIRED answer has no formats to ask about anyway) that carries
     * everything the head request is built from. Deliberately not gated on the client: the SABR
     * URL and the PO token are the answer's own, and upstream's head probe runs for whichever
     * client's answer is being probed.
     */
    public static boolean isEligible(VideoInfo info) {
        return info != null && "OK".equals(info.getRawPlayabilityStatus()) && !info.isBotCheckRequired()
                && info.isLive() && info.getClient() != null
                && info.getAdaptiveFormats() != null && !info.getAdaptiveFormats().isEmpty()
                && info.getServerAbrStreamingUrl() != null && !info.getServerAbrStreamingUrl().isEmpty()
                && info.getVideoPlaybackUstreamerConfig() != null && !info.getVideoPlaybackUstreamerConfig().isEmpty();
    }
}
