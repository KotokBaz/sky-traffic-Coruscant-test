package dev.skytraffic;

import org.joml.Matrix4f;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * Optional Iris integration loaded reflectively so Iris remains an optional
 * dependency. The callback draws traffic into Iris' active shadow depth pass.
 */
public final class IrisShadowIntegration {
    private static volatile Object callbackReference;
    private static boolean registrationAttempted;

    private IrisShadowIntegration() { }

    public static synchronized void register() {
        if (registrationAttempted) return;
        registrationAttempted = true;

        try {
            ClassLoader loader = IrisShadowIntegration.class.getClassLoader();
            Class<?> apiClass = Class.forName("net.irisshaders.iris.api.v0.IrisApi", false, loader);
            Class<?> callbackClass = Class.forName(
                    "net.irisshaders.iris.api.v0.IrisShadowRenderCallback", false, loader);
            Object api = apiClass.getMethod("getInstance").invoke(null);

            Object callback = Proxy.newProxyInstance(callbackClass.getClassLoader(),
                    new Class<?>[]{callbackClass}, (proxy, method, args) -> {
                        if (method.getDeclaringClass() == Object.class) {
                            return switch (method.getName()) {
                                case "toString" -> "SkyTrafficIrisShadowCallback";
                                case "hashCode" -> System.identityHashCode(proxy);
                                case "equals" -> proxy == (args == null ? null : args[0]);
                                default -> null;
                            };
                        }
                        if ("renderShadow".equals(method.getName()) && args != null && args.length >= 6) {
                            // Iris callback order is model-view first, projection second.
                            VoxyLayerRenderer.renderShadow(
                                    (Matrix4f) args[1],
                                    (Matrix4f) args[0],
                                    ((Number) args[2]).doubleValue(),
                                    ((Number) args[3]).doubleValue(),
                                    ((Number) args[4]).doubleValue());
                        }
                        return null;
                    });

            Method register = apiClass.getMethod("registerShadowRenderCallback", callbackClass);
            register.invoke(api, callback);
            callbackReference = callback;
            SkyTrafficClient.LOGGER.info("Sky Traffic: registered Iris shadow render callback");
        } catch (ClassNotFoundException missingIris) {
            SkyTrafficClient.LOGGER.info("Sky Traffic: Iris not detected; shader shadow integration is inactive");
        } catch (Throwable error) {
            SkyTrafficClient.LOGGER.warn(
                    "Sky Traffic: could not register Iris shadow callback; normal traffic rendering remains available",
                    error);
        }
    }
}
