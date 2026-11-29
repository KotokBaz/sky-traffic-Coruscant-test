package dev.skytraffic.mixin;

import dev.skytraffic.VoxyLayerRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Soft integration: this target exists only when Voxy is installed.
 * Voxy has already composited its LOD depth into the active terrain target
 * when renderOpaque returns, so the traffic layer can use normal depth testing.
 */
@Mixin(targets = "me.cortex.voxy.client.core.VoxyRenderSystem", remap = false)
public abstract class VoxyRenderSystemMixin {
    @Inject(method = "renderOpaque", at = @At("TAIL"), remap = false, require = 0)
    private void skytraffic$renderTrafficAfterVoxy(@Coerce Object viewport,
                                                    int sourceDepthTexture,
                                                    int sourceColourTexture,
                                                    CallbackInfo ci) {
        VoxyLayerRenderer.render(viewport);
    }
}
