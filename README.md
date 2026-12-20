# Tessera

<img src="assets/icon.svg" width="128" align="right" alt="Tessera icon">

A from-scratch terrain renderer for **Minecraft 1.21.1 on Fabric**, in the spirit of Sodium.
Tessera takes over all chunk-layer drawing and replaces vanilla's chunk mesher.

**Status: finished.** Final version 0.4.34.

## Results

Measured in a live client at the same camera position, with full visuals, frozen noon,
and the FPS cap off. Hardware: Ryzen 7 9800X3D, RTX 4070 SUPER, 2560 x 1440.

| Renderer | FPS (uncapped) | Notes |
| --- | --- | --- |
| Sodium 0.8.15 | about 983 | Chunk renderer only |
| OneClient | about 936 | Sodium plus other client mods |
| Tessera 0.4.34 | about 1009 | 33 five-second windows, range 863 to 1089 |

These are single-session averages at one position, so treat the three as roughly equal.
At full visuals Tessera is at parity with Sodium and OneClient. The only deliberate visual
change is the far vegetation LOD (on by default at 96 blocks, see below).

## How it works

Tessera intercepts `WorldRenderer.renderLayer` and draws the chunk layers itself:

- **Opaque pass:** solid and cutout-mipped geometry with the mipmapped atlas (alpha cutoff
  0.5, matching vanilla's `cutout_mipped`), then cutout geometry such as grass, flowers,
  saplings and torches from the non-mipmapped atlas (alpha cutoff 0.1, matching vanilla's
  `cutout`). Both vanilla cutout layers are cancelled.
- **Translucent pass:** water, ice, glass and tripwire, with mipmaps and no alpha discard.
  Vanilla's `startDrawing()`/`endDrawing()` brackets stay in place so blend state, depth
  mask and Fabulous framebuffer handling match vanilla.
- **Block entities:** a mixin on `SectionBuilder.build` makes vanilla build only block
  entities. Chests, signs and banners keep rendering through vanilla's own pipeline.

| Area | Implementation |
| --- | --- |
| Vertex format | 14 bytes for opaque, cutout and water (cell-local int16 position, uint16 UV, packed block and sky light, RGB). 20 bytes for translucent (world-fixed int32 position, UV, light, RGB). Vanilla's captured vertex colour (AO, tint, shade) is stored as-is. |
| Batched draws | Opaque, cutout and water geometry live in 128-block cell arenas with a coalescing free list. Each visible cell is one `glMultiDrawElementsBaseVertex` call. Indices use one shared static pattern, so sections store no index data. |
| Far vegetation LOD | Seagrass, kelp, grass and ferns get a second cutout mesh with one plane removed. Beyond `cutoutLodDistance` (default 96 blocks) sections draw that mesh, which roughly halves the cutout cost at range. |
| Off-thread meshing | `SectionMesher` runs on a daemon worker pool (cores minus two, at least 2). Workers read from per-column region snapshots, so they never touch live chunk storage. |
| Upload batching | Finished meshes are uploaded once per frame into shared arenas (`MeshArena`). |
| Frame budgeting | At most `maxSectionBuildsPerFrame` nearest dirty sections are dispatched per frame. |
| Culling | Vanilla's occlusion-graph traversal and frustum culling run asynchronously, fed with occlusion graphs Tessera supplies. Opaque sections sort front to back; translucent sections sort back to front. |
| Translucent sorting | Translucent quads inside each section are sorted back to front by centroid distance and re-uploaded after a rebuild or when the camera moves a block. |
| Dirty tracking | Chunk load and unload events, a `World#setBlockState` mixin, and a dirty queue, so idle frames never scan the section map. |
| Custom shaders | GLSL 150. Fog follows vanilla's `fog_distance` rule per vertex. The lightmap is sampled per vertex with `texelFetch`, so all vanilla lightmap states match. |
| GPU stats | With `logFrameStats` on, ARB_timer_query samples each pass on 1 frame in 20 and logs the GPU time and submitted quads per pass. |

## Project layout

```
src/main/java/dev/tessera/
  TesseraClient.java              entrypoint, registers chunk events
  config/TesseraConfig.java       config/tessera.json
  mixin/                          renderLayer hook, block-entity-only build, dirty tracking
  render/TesseraRenderer.java     section graph, worker dispatch, upload drain, opaque and translucent passes
  render/chunk/                   section meshing, region snapshots, cell arenas, vanilla bridge
  render/gl/                      MeshArena (GPU arena), MeshRange, ShaderProgram
  render/vertex/                  vertex layout constants and CPU mesh buffers (includes the far-LOD filter)
src/main/resources/
  fabric.mod.json, tessera.mixins.json
  assets/tessera/shaders/         terrain.vert, terrain.frag, terrain_cell.vert, terrain_solid.frag
```

## Building

Requires **JDK 21**. A Gradle wrapper is included; Loom downloads Minecraft itself.

```powershell
$env:JAVA_HOME = "C:\path\to\jdk-21"
.\gradlew.bat build          # -> build/libs/tessera-0.4.34.jar
.\gradlew.bat runClient      # launches a dev client (needs a GPU and display)
```

To install, put `tessera-0.4.34.jar` in `mods/` next to Fabric API for 1.21.1
(`0.102.0+1.21.1`). The mod is pinned to Minecraft `1.21.1` exactly and will not load on
other 1.21.x releases.

Tessera replaces the chunk renderer, so it can't run alongside Sodium or other chunk
renderers, and shader packs (Iris) don't affect its terrain.

## Config (`config/tessera.json`)

| Key | Default | Meaning |
| --- | --- | --- |
| `enabled` | `true` | Master switch. `false` leaves vanilla completely untouched. |
| `replaceVanillaTerrain` | `true` | Tessera draws all chunk layers. `false` is a vanilla-only escape hatch. |
| `maxSectionBuildsPerFrame` | `24` | Dispatch budget per frame (nearest first). |
| `workerThreads` | `0` | `0` = `max(2, cores - 2)`. Restart required. |
| `threadedMeshing` | `true` | `false` runs builds inline, for debugging. |
| `sectionBuildDistance` | `0` | `0` follows the vanilla render distance; otherwise capped to it. |
| `cutoutDistance` | `0` | Cutout vegetation culling radius in blocks. `0` or negative = unlimited. A limited radius (e.g. `192`) raises FPS but removes distant seagrass and exposes bare seabed at range. |
| `cutoutLodDistance` | `96` | Far vegetation LOD radius in blocks. `0` or negative = full geometry everywhere. Restart required. |
| `cullMargin` | `0.5` | Reserved. Not read by the current code. |
| `logFrameStats` | `false` | When true, logs FPS, per-phase CPU timings and per-pass GPU timings about every 5 seconds. |

## Known limitations

1. **Positions are quantized:** 1/511 block for opaque, cutout and water; 1/64 for
   translucent. Vanilla model coordinates (1/16 block) are exact. Fluid insets of 0.001
   block are rounded, which is harmless with LEQUAL depth testing.
2. **Tripwire is drawn in the translucent pass with back-face culling on.** Vanilla's
   tripwire layer disables culling, so cross-plane models may lose their back faces.
3. **Vanilla's block-entity rebuild still scans all 4096 blocks of a section** to collect
   block entities and the occlusion graph.
4. **Config is read at startup,** except for `enabled`, `replaceVanillaTerrain` and
   `logFrameStats`.
5. **The far vegetation LOD is a visual approximation,** checked against screenshots at
   one camera position.

## License

No license has been chosen yet.
