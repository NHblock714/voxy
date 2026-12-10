package me.cortex.voxy.client.core.model.bakery;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import net.neoforged.neoforge.client.event.TextureAtlasStitchedEvent;

import java.util.concurrent.TimeUnit;

@EventBusSubscriber(modid = "voxy", value = Dist.CLIENT)
public final class BlockAtlasSnapshotCache {
    private static final long IDLE_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static Snapshot snapshot;
    private static long idleSince;

    private BlockAtlasSnapshotCache() {}

    static synchronized void install(TextureAtlas atlas, SoftwareRasterizer rasterizer) {
        int id = atlas.getId();
        AtlasTexture reusable = null;
        if (snapshot != null && snapshot.atlas == atlas && snapshot.id == id) {
            reusable = snapshot.pixels;
        }
        // Publish only complete tiled readbacks. Legacy flat buffers still belong to the bakery.
        AtlasTexture pixels = AtlasReadback.setup(id, rasterizer, reusable);
        snapshot = pixels == null ? null : new Snapshot(atlas, id, pixels);
        idleSince = 0;
    }

    private static synchronized void invalidate() {
        snapshot = null;
        idleSince = 0;
    }

    @SubscribeEvent
    public static void onLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        invalidate();
    }

    @SubscribeEvent
    public static synchronized void onClientTick(ClientTickEvent.Post event) {
        if (snapshot == null) return;
        var client = Minecraft.getInstance();
        if (client.level == null || !VoxyConfig.CONFIG.experimentalSharedAtlasSnapshot) {
            invalidate();
        } else if (IGetVoxyRenderSystem.getNullable() != null) {
            idleSince = 0;
        } else {
            long now = System.nanoTime();
            if (idleSince == 0) {
                idleSince = now;
            } else if (now - idleSince >= IDLE_NANOS) {
                invalidate();
            }
        }
    }

    @EventBusSubscriber(modid = "voxy", value = Dist.CLIENT, bus = EventBusSubscriber.Bus.MOD)
    public static final class ResourceEvents {
        private ResourceEvents() {}

        @SubscribeEvent
        public static void onAtlasStitched(TextureAtlasStitchedEvent event) {
            if (TextureAtlas.LOCATION_BLOCKS.equals(event.getAtlas().location())) {
                invalidate();
            }
        }

        @SubscribeEvent
        public static void onRegisterReloadListeners(RegisterClientReloadListenersEvent event) {
            event.registerReloadListener((ResourceManagerReloadListener) manager -> invalidate());
        }
    }

    private record Snapshot(TextureAtlas atlas, int id, AtlasTexture pixels) {}
}
