package dev.skytraffic;

/**
 * Shadow callback is deliberately disabled until Sky Traffic can submit a
 * shaderpack-compatible Iris shadow pipeline. Drawing with a standalone GL
 * program into Iris' active shadow target produced camera-dependent shadows.
 */
public final class IrisShadowIntegration {
    private IrisShadowIntegration() { }

    public static void register() {
        SkyTrafficClient.LOGGER.warn(
                "Sky Traffic: custom Iris shadow injection is disabled; waiting for a shaderpack-compatible shadow pipeline");
    }
}
