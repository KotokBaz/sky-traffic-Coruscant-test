package dev.skytraffic.mixin;

import dev.skytraffic.VoxyLayerRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Optional Voxy integration. The hook runs after Voxy has composited colour
 * and transformed its depth into the destination framebuffer.
 */
@Mixin(targets = "me.cortex.voxy.client.core.VoxyRenderSystem", remap = false)
public abstract class VoxyRenderSystemMixin {
    @Inject(method = "renderOpaque", at = @At("TAIL"), remap = false, require = 0)
    private void skytraffic$renderTrafficAfterVoxy(@Coerce Object viewport,
                                                    int sourceDepthTexture,
                                                    int sourceColourTexture,
                                                    CallbackInfo ci) {
        VoxyLayerRenderer.render(this, viewport, sourceDepthTexture);
    }
}
