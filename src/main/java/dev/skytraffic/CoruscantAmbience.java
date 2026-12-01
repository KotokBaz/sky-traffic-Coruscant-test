package dev.skytraffic;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.AbstractSoundInstance;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.resources.sounds.TickableSoundInstance;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;

/**
 * Coruscant-wide ambient bed. The sound is non-positional; its gain is driven
 * by the player's distance from the configured rectangular airspace.
 */
public final class CoruscantAmbience {
    private static final double MIN_X = -921.0;
    private static final double MAX_X = 2836.0;
    private static final double MIN_Y = 16.0;
    private static final double MAX_Y = 340.0;
    private static final double MIN_Z = -2128.0;
    private static final double MAX_Z = 1629.0;
    private static final double FADE_DISTANCE = 128.0;

    private static AmbientLoop activeLoop;

    private CoruscantAmbience() { }

    public static void register() {
        ClientTickEvents.END_CLIENT_TICK.register(CoruscantAmbience::tick);
    }

    private static void tick(Minecraft client) {
        if (client.player == null || client.level == null) {
            stopLoop(client);
            return;
        }

        double x = client.player.getX();
        double y = client.player.getY();
        double z = client.player.getZ();
        double dx = distanceOutside(x, MIN_X, MAX_X);
        double dy = distanceOutside(y, MIN_Y, MAX_Y);
        double dz = distanceOutside(z, MIN_Z, MAX_Z);
        double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);

        double targetVolume;
        if (distance <= 0.0) {
            targetVolume = 1.0;
        } else if (distance >= FADE_DISTANCE) {
            targetVolume = 0.0;
        } else {
            double remaining = 1.0 - distance / FADE_DISTANCE;
            targetVolume = remaining * remaining * (3.0 - 2.0 * remaining);
        }

        if (targetVolume > 0.0) {
            if (activeLoop == null || activeLoop.isStopped()) {
                activeLoop = new AmbientLoop();
                client.getSoundManager().play(activeLoop);
            }
            activeLoop.setTargetVolume((float) targetVolume);
        } else {
            stopLoop(client);
        }
    }

    private static double distanceOutside(double value, double min, double max) {
        if (value < min) return min - value;
        if (value > max) return value - max;
        return 0.0;
    }

    private static void stopLoop(Minecraft client) {
        if (activeLoop != null) {
            activeLoop.stopLoop();
            activeLoop = null;
        }
    }

    private static final class AmbientLoop extends AbstractSoundInstance implements TickableSoundInstance {
        private boolean stopped;
        private float targetVolume;

        private AmbientLoop() {
            super(Identifier.fromNamespaceAndPath(SkyTrafficClient.MOD_ID, "coruscant_ambience"),
                    SoundSource.AMBIENT, RandomSource.create());
            this.looping = true;
            this.delay = 0;
            this.volume = 0.0F;
        }

        void setTargetVolume(float volume) {
            this.targetVolume = Math.max(0.0F, Math.min(1.0F, volume));
        }

        @Override
        public void tick() {
            this.volume = this.targetVolume;
        }

        @Override
        public boolean isStopped() {
            return this.stopped;
        }

        @Override
        public float getVolume() {
            return this.volume;
        }

        @Override
        public boolean isLooping() {
            return true;
        }

        @Override
        public boolean isRelative() {
            return true;
        }

        @Override
        public SoundInstance.Attenuation getAttenuation() {
            return SoundInstance.Attenuation.NONE;
        }

        void stopLoop() {
            this.stopped = true;
        }
    }
}
