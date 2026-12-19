package dev.tessera.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.tessera.TesseraClient;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Minimal config. Written once on first launch, reloaded with F3+T style refresh.
 */
public final class TesseraConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static TesseraConfig instance;

    /** Master switch; when false vanilla terrain rendering is left completely alone. */
    public boolean enabled = true;

    /** Cancel vanilla solid/cutout layers once our renderer has produced geometry. */
    public boolean replaceVanillaTerrain = true;

    /** Hard cap on sections meshed per frame, keeps frame times flat while flying. */
    public int maxSectionBuildsPerFrame = 24;

    /** Worker threads used for meshing; 0 = one per available core, minus two. */
    public int workerThreads = 0;

    /** Build meshes off-thread. Disable for debugging. */
    public boolean threadedMeshing = true;

    /** Max distance in sections to build geometry at; 0 follows the vanilla render distance. */
    public int sectionBuildDistance = 0;

    /** Extra margin in blocks before a section is culled, hides popping at screen edges. */
    public double cullMargin = 0.5;

    /**
     * Cutout vegetation LOD distance in blocks. Cutout-layer geometry (seagrass, kelp,
     * grass, flowers, torches, ...) is only drawn for sections within this distance of
     * the camera; 0 or negative disables the limit (draw cutout everywhere in view).
     *
     * <p>Default is 0 (full vanilla-parity visuals): a limited radius exposes bare
     * underwater seabed ridges at a distance because seagrass/kelp no longer masks the
     * stepped terrain contours. Set e.g. 128 for ~+25% FPS at the cost of that look.
     */
    public int cutoutDistance = 0;

    /**
     * Distance in blocks beyond which vegetation (seagrass, kelp, grass, ferns) is drawn
     * with half its planes: each crossed plane pair loses one plane, halving its geometry
     * while keeping the carpet and seabed cover. 0 or negative disables it (full geometry).
     */
    public int cutoutLodDistance = 96;

    /** Log average CPU timings for Tessera's per-frame phases every ~5 seconds. */
    public boolean logFrameStats = false;

    public static TesseraConfig get() {
        if (instance == null) {
            instance = load();
        }
        return instance;
    }

    private static Path path() {
        return FabricLoader.getInstance().getConfigDir().resolve("tessera.json");
    }

    private static TesseraConfig load() {
        Path path = path();
        if (Files.exists(path)) {
            try (Reader reader = Files.newBufferedReader(path)) {
                TesseraConfig cfg = GSON.fromJson(reader, TesseraConfig.class);
                if (cfg != null) {
                    return cfg;
                }
            } catch (Exception e) {
                TesseraClient.LOG.warn("Failed to read tessera.json, using defaults", e);
            }
        }
        TesseraConfig cfg = new TesseraConfig();
        cfg.save();
        return cfg;
    }

    public void save() {
        try {
            Files.createDirectories(path().getParent());
            try (Writer writer = Files.newBufferedWriter(path())) {
                GSON.toJson(this, writer);
            }
        } catch (IOException e) {
            TesseraClient.LOG.warn("Failed to write tessera.json", e);
        }
    }
}
