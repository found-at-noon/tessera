package dev.tessera;

import dev.tessera.config.TesseraConfig;
import dev.tessera.render.TesseraRenderer;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class TesseraClient implements ClientModInitializer {
    public static final String MOD_ID = "tessera";
    public static final Logger LOG = LoggerFactory.getLogger("Tessera");

    @Override
    public void onInitializeClient() {
        TesseraConfig config = TesseraConfig.get();
        LOG.info("Tessera initializing (workers={}, buildDistance={}, threaded={})",
                config.workerThreads > 0 ? config.workerThreads
                        : Math.max(2, Runtime.getRuntime().availableProcessors() - 2),
                config.sectionBuildDistance > 0 ? config.sectionBuildDistance + " sections" : "render distance",
                config.threadedMeshing);

        TesseraRenderer renderer = TesseraRenderer.get();
        ClientChunkEvents.CHUNK_LOAD.register(renderer::onChunkLoad);
        ClientChunkEvents.CHUNK_UNLOAD.register(renderer::onChunkUnload);
    }
}
