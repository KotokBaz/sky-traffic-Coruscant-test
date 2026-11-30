package dev.skytraffic;

import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.TextureAtlas;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** Optional integration with Iris' public shadow-render callback API. */
public final class IrisShadowIntegration {
    private static boolean registered;

    private IrisShadowIntegration() { }

    public static void register() {
        if (registered) return;

        try {
            Class<?> apiClass = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            Object api = apiClass.getMethod("getInstance").invoke(null);
            Class<?> callbackClass = Class.forName("net.irisshaders.iris.api.v0.IrisShadowRenderCallback");

            assignShadowPipelines(apiClass, api);

            Object callback = Proxy.newProxyInstance(
                    callbackClass.getClassLoader(),
                    new Class<?>[] { callbackClass },
                    (proxy, method, args) -> {
                        if (method.getName().equals("renderShadow") && args != null && args.length >= 6) {
                            // Iris callback order is modelView, projection, camera XYZ, tickDelta.
                            VoxyLayerRenderer.renderShadow(
                                    (org.joml.Matrix4f) args[0],
                                    ((Number) args[2]).doubleValue(),
                                    ((Number) args[3]).doubleValue(),
                                    ((Number) args[4]).doubleValue(),
                                    ((Number) args[5]).floatValue());
                            return null;
                        }
                        return switch (method.getName()) {
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == args[0];
                            case "toString" -> "Sky Traffic Iris shadow callback";
                            default -> null;
                        };
                    });

            apiClass.getMethod("registerShadowRenderCallback", callbackClass).invoke(api, callback);
            registered = true;
            SkyTrafficClient.LOGGER.info("Sky Traffic: registered Iris shadow render callback");
        } catch (ClassNotFoundException error) {
            SkyTrafficClient.LOGGER.info("Sky Traffic: Iris not detected; shader shadow integration skipped");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            SkyTrafficClient.LOGGER.warn(
                    "Sky Traffic: Iris shadow callback API unavailable; ship rendering remains enabled", error);
        }
    }

    private static void assignShadowPipelines(Class<?> apiClass, Object api) {
        try {
            Class<?> shadowProgramClass = Class.forName("net.irisshaders.iris.api.v0.IrisShadowProgram");
            @SuppressWarnings({"rawtypes", "unchecked"})
            Object shadowEntities = Enum.valueOf((Class<? extends Enum>) shadowProgramClass, "SHADOW_ENTITIES");

            Method assign = null;
            for (Method method : apiClass.getMethods()) {
                if (method.getName().equals("assignPipelineShadow") && method.getParameterCount() == 2) {
                    assign = method;
                    break;
                }
            }
            if (assign == null) {
                SkyTrafficClient.LOGGER.warn("Sky Traffic: installed Iris API has no shadow pipeline assignment");
                return;
            }

            Set<Object> assigned = Collections.newSetFromMap(new IdentityHashMap<>());
            RenderType[] types = {
                    RenderTypes.entitySolid(TextureAtlas.LOCATION_BLOCKS),
                    RenderTypes.entityCutout(TextureAtlas.LOCATION_BLOCKS)
            };
            for (RenderType type : types) {
                Object pipeline = findPipeline(type);
                if (pipeline == null || !assigned.add(pipeline)) continue;
                assign.invoke(api, pipeline, shadowEntities);
            }
            SkyTrafficClient.LOGGER.info("Sky Traffic: assigned entity shadow pipelines to Iris");
        } catch (ClassNotFoundException error) {
            SkyTrafficClient.LOGGER.warn("Sky Traffic: Iris shadow pipeline API is older than 0.4");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            SkyTrafficClient.LOGGER.warn(
                    "Sky Traffic: could not assign Iris entity shadow pipelines; callback will still be registered", error);
        }
    }

    private static Object findPipeline(RenderType renderType) {
        for (Class<?> type = renderType.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (!field.getType().getSimpleName().equals("RenderPipeline")) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(renderType);
                    if (value != null) return value;
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // Try another field or superclass.
                }
            }
            for (Method method : type.getDeclaredMethods()) {
                if (method.getParameterCount() != 0
                        || !method.getReturnType().getSimpleName().equals("RenderPipeline")) continue;
                try {
                    method.setAccessible(true);
                    Object value = method.invoke(renderType);
                    if (value != null) return value;
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // Try another accessor or superclass.
                }
            }
        }
        return null;
    }
}
