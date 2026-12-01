package dev.skytraffic;

/**
 * Iris shadow integration is intentionally suspended.
 *
 * The previous callback opened a render pass against Minecraft's main render
 * target while using Iris shadow-camera coordinates. That mixed the world
 * framebuffer with the shadow-camera transform and could leave oversized,
 * camera-relative shadows in the world. Traffic models continue to render
 * normally; their custom Iris shadow casting is disabled until it can be
 * integrated through Iris' actual shadow render target.
 */
public final class IrisShadowIntegration {
    private static boolean reported;

    private IrisShadowIntegration() { }

    public static void register() {
        if (reported) return;
        reported = true;
        SkyTrafficClient.LOGGER.warn(
                "Sky Traffic: custom Iris ship shadows are temporarily disabled to protect world shadows");
    }
}
