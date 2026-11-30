package dev.skytraffic;

import net.fabricmc.api.ClientModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SkyTrafficClient implements ClientModInitializer {
    public static final String MOD_ID = "skytraffic";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitializeClient() {
        TrafficAssets assets = TrafficAssets.load();
        TrafficDiagnostics.start(assets);
        TrafficRenderer.register(assets);
        IrisShadowIntegration.register();
        LOGGER.info("Sky Traffic initialized: {} ship models, {} traffic lanes; renderer registered",
                assets.modelCount(), assets.laneCount());
    }
}
