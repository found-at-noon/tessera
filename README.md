# Tessera

A from-scratch Minecraft terrain renderer for **Fabric 1.21.1**, in the spirit of Sodium.
Version 0.4.34 takes over all chunk-layer drawing and switches off vanilla's chunk mesher.
It is not a finished Sodium replacement; see *Status* below.

## What it does right now

Tessera intercepts `WorldRenderer.renderLayer` and draws the chunk layers itself:

- **Opaque pass** at the solid layer's call site: solid and cutout-mipped geometry drawn
  with the mipmapped atlas and alpha cutoff 0.5 (matching vanilla's `cutout_mipped`
  shader), followed by cutout geometry (grass tufts, flowers, saplings, torches) drawn
  from the non-mipmapped atlas with alpha cutoff 0.1 (matching vanilla's `cutout`).
  The two vanilla cutout layers are cancelled.
- **Translucent pass** at the translucent layer's call site: water, ice, glass and
  tripwire, sampled with mipmaps and no alpha discard. The mixin keeps vanilla's
  `startDrawing()`/`endDrawing()` brackets around our draw so blend state, depth mask
  and (with Fabulous graphics) the translucent framebuffer are set up exactly as vanilla
  expects.

Vanilla's chunk mesher is switched off in the same pass: a mixin on
`SectionBuilder.build` replaces vanilla's meshing with a block-entity-only build
(`VanillaChunkBridge`), so chests, signs, banners and other block entities keep rendering
from vanilla's own pipeline without vanilla building any geometry.

| Area | Implementation |
| --- | --- |
| Vertex format | **14 bytes** for opaque/cutout/water (cell-local layout): 3 x int16 position relative to a 128-block cell centre (1/511 block precision), 2 x uint16 UV, one packed light byte (4-bit block and 4-bit sky nibbles), 3 x uint8 RGB. A cell shader uniform adds the cell centre. Translucent geometry uses **20 bytes**: 3 x int32 world-fixed position (1/64 block), uint16 UV, packed light, RGB. Vanilla's captured vertex colour (AO, tint, directional shade, brightness) is stored as-is, so normals are dropped. |
| Batched draws | Opaque, cutout and water geometry live in per-cell shared arenas (`MeshCell`, 128 x 128 x 128 blocks, coalescing free list, device-side growth and compaction). Each visible cell is drawn with one `glMultiDrawElementsBaseVertex` call. Non-water translucent meshes stay in one global arena so sections can be drawn in global far-to-near order with a single multi-draw call. |
| Indexed geometry | Cell arenas use **no per-mesh index storage**: all quads share one static 16-bit index pattern (`0,1,2,0,2,3` per quad, about 192 KB total), so only base vertices and counts differ per section. Meshes over 65,532 vertices are split into segments. Water-only translucent sections are stored in the cell arenas too, since all their quads share the same material and need no per-quad sorting. Only sections containing glass, ice or tripwire (or water mixed with those) use the world-fixed 20-byte layout and per-range 16-bit indices, sorted far-to-near. |
| Far vegetation LOD | Cutout vegetation (seagrass, tall seagrass, kelp, grass, tall grass, fern, large fern) gets a second cutout mesh per section with one of its planes removed: grass and kelp lose one of their two crossed diagonal planes, seagrass loses the two planes on the lower half of its block. Beyond `cutoutLodDistance` (default 96 blocks) sections draw that mesh, roughly halving the cutout cost at range while keeping the carpet and seabed cover. |
| Three meshes per section | Solid, cutout-mipped, cutout (plus the far-LOD copy for vegetation), and translucent geometry are meshed into separate `MeshBuffer`s in the same worker task, so each group can use its own atlas filtering and alpha cutoff. |
| Off-thread meshing | `SectionMesher` runs on a daemon worker pool (cores minus two, at least 2). World reads go through vanilla's `ChunkRendererRegion` snapshot (copied palettes), so workers never touch live chunk storage. `ChunkRegionCache` keeps an LRU cache (max 512 columns) of per-column snapshots, built on the render thread and shared by every section in that column, by concurrent workers, and by vanilla's block-entity and occlusion rebuild task. Snapshots are dropped when a block changes in the column or a neighbouring chunk loads or unloads, and are evicted oldest-first. Buried opaque full cubes skip the model pipeline entirely. |
| Upload batching | Workers hand finished `MeshBuffer`s back through a queue. The render thread drains it once per frame and uploads them into the shared arena (`MeshArena`) as sub-allocated slices. |
| Frame budgeting | At most `maxSectionBuildsPerFrame` nearest dirty sections are dispatched per frame, sorted by distance, for flat frame times when flying into new terrain. |
| Culling | Vanilla's `ChunkRenderingDataPreparer` runs the occlusion-graph traversal and frustum culling asynchronously and incrementally, using the real occlusion graphs Tessera supplies through `VanillaChunkBridge`. Each frame Tessera maps vanilla's visible `builtChunks` list to its own sections through a per-built-chunk cache (origin key and section reference), avoiding hash-map lookups, and applies its build-distance cap. Opaque and cutout sections sort front-to-back for early-z; translucent sections sort back-to-front. |
| Translucent quad sorting | Within each translucent section, quads are sorted back-to-front by centroid distance to the camera and the index buffer is re-uploaded. Re-sorting happens after a rebuild and whenever the camera has moved a block since that section's last sort. |
| Dirty tracking | `ClientChunkEvents` for load and unload, a `World#setBlockState` mixin for block changes (marks the section and its six neighbours), and a dedicated dirty queue so idle frames never scan the section map. Chunk load and unload also invalidates neighbouring region snapshots and marks built sections in adjacent columns dirty, since their meshes read blocks just across the chunk border (fluid corner heights, face culling, AO). |
| Vanilla bridge | `SectionBuilderMixin` returns a `RenderData` with no GL buffers, block entity lists (culled and no-culling split) and the real occlusion graph for the section (built from opaque full cubes), so vanilla's visibility traversal culls hidden block entities and its BFS only explores visible sections. |
| Custom shader | GLSL 150 (`assets/tessera/shaders/terrain.vert`, `terrain_cell.vert`, `terrain.frag`, `terrain_solid.frag`). Fog distance is computed per vertex and interpolated using vanilla's `fog_distance` rule for the active `FogShape` (spherical length, or cylindrical `max(length(xz), abs(y))`). The fragment shader fades with vanilla's `smoothstep(fogStart, fogEnd, d)` and fog colour alpha, so render-distance terrain fades smoothly into the sky instead of leaving a hard horizon crease. **The lightmap is sampled per vertex** with `texelFetch` on the 16 x 16 lightmap texture, exactly as vanilla's terrain vertex shaders do, using the packed block and sky nibbles as texel coordinates, and folded into the vertex colour. The fragment shader therefore does one atlas fetch and no lightmap work. That is worth about 10% FPS over per-fragment lightmap sampling, and it automatically matches all vanilla lightmap states (time of day, flicker, gamma, night vision, darkness, conduit). Solid-only geometry uses a discard-free fragment shader; cutout-mipped uses cutoff 0.5, cutout cutoff 0.1, and translucent cutoff 0. |
| CPU-side cuts | Section distance sorting is done once inside the cached visible-section classification instead of every frame in the draw path. Solid, mipped and cutout cell ordering and translucent far-to-near order reuse the sorted list. Vanilla's `WorldRenderer.updateChunks` is reimplemented in the mixin to avoid allocating a `ChunkSectionPos` for every visible chunk every frame when nothing needs rebuilding. |
| GPU stats | When `logFrameStats` is on, ARB_timer_query timestamp counters sample the solid, cutout-mipped, cutout and translucent passes on 1 frame in 20. They use timestamp queries, so they do not conflict with vanilla `GlTimer`'s frame-wide `GL_TIME_ELAPSED` query. The stats line reports average GPU ms per pass and submitted quads per pass. |

## Project layout

```
src/main/java/dev/tessera/
  TesseraClient.java              entrypoint, registers chunk events
  config/TesseraConfig.java       config/tessera.json
  mixin/WorldRendererMixin.java   renderLayer hook (opaque, cutout, translucent), setWorld reset, reload
  mixin/WorldRendererAccessor.java builtChunks accessor
  mixin/WorldMixin.java           setBlockState -> mark sections dirty
  mixin/SectionBuilderMixin.java  replaces vanilla meshing with block-entity-only build
  mixin/BuiltChunkMixin.java      caches section/origin mapping per built chunk
  render/TesseraRenderer.java     section graph, worker dispatch, upload drain, opaque and translucent passes
  render/chunk/SectionMesher.java builds one section's opaque, cutout, far-LOD cutout and translucent meshes on a worker
  render/chunk/ChunkRegionCache.java  per-column ChunkRendererRegion snapshots (render thread)
  render/chunk/MeshCell.java      128-block cell owning a 14-byte-vertex opaque, cutout and water arena
  render/chunk/VanillaChunkBridge.java  block-entity-only RenderData for vanilla's rebuild task
  render/chunk/CapturingVertexConsumer.java  vanilla vertex stream -> 14/20-byte vertices
  render/chunk/RenderSection.java per-section state (scratch buffers, meshes, flags)
  render/chunk/SectionPos.java    section coordinate packing
  render/chunk/BuiltChunkAccess.java  per-built-chunk section cache interface
  render/gl/MeshArena.java        shared GPU vertex/index arena and multi-draw submission
  render/gl/MeshRange.java        per-mesh slice (offsets and counts) inside the arena
  render/gl/ShaderProgram.java    shader compile/link and uniform cache
  render/vertex/VertexFormat.java vertex layout constants and packing helpers
  render/vertex/MeshBuffer.java   growable CPU vertex and index buffers, far-LOD vegetation filter
src/main/resources/
  fabric.mod.json, tessera.mixins.json
  assets/tessera/shaders/terrain.{vert,frag}, terrain_cell.vert, terrain_solid.frag
```

## Building and running

Requires **JDK 21**. A Gradle wrapper is checked in; Loom downloads Minecraft itself.

```powershell
$env:JAVA_HOME = "C:\Users\noon\.jdks\temurin-21\jdk-21.0.13.1+2"
.\gradlew.bat build          # -> build/libs/tessera-0.4.34.jar
.\gradlew.bat runClient      # launches a dev client (needs a GPU and display)
```

Install on a normal Fabric 1.21.1 profile by dropping `build/libs/tessera-0.4.34.jar` into
`mods/` alongside Fabric API for 1.21.1 (`0.102.0+1.21.1`). The mod is pinned to Minecraft
`1.21.1` exactly; it will not load on 1.21.11 or other 1.21.x releases.

## Config (`config/tessera.json`)

| Key | Default | Meaning |
| --- | --- | --- |
| `enabled` | `true` | Master switch. `false` leaves vanilla completely untouched. |
| `replaceVanillaTerrain` | `true` | Tessera draws all chunk layers and vanilla skips its own meshing. `false` is a vanilla-only escape hatch. |
| `maxSectionBuildsPerFrame` | `24` | Dispatch budget per frame (nearest first). |
| `workerThreads` | `0` | `0` = `max(2, cores - 2)`. Restart required. |
| `threadedMeshing` | `true` | `false` runs builds inline; for debugging. |
| `sectionBuildDistance` | `0` | `0` follows the vanilla render distance; otherwise capped to it. |
| `cutoutDistance` | `0` | Cutout vegetation culling radius in blocks: cutout geometry beyond this distance is not drawn at all. `0` or negative = unlimited (default). A limited radius (e.g. `192`) raises FPS substantially but removes the distant seagrass and exposes bare underwater seabed ridges at range. |
| `cutoutLodDistance` | `96` | Far vegetation LOD radius in blocks. Beyond it, seagrass, kelp, grass and ferns draw with about half their geometry (one plane removed), keeping the carpet and seabed cover. `0` or negative = full geometry. Restart required. |
| `cullMargin` | `0.5` | Reserved for the culling pass; not read yet. |
| `logFrameStats` | `false` | When true, logs FPS and average per-phase CPU timings (upload, submit, collect, opaque, translucent) and GPU timings per pass every ~5 seconds. |

## Status and known limitations

Runtime-verified in a live Fabric 1.21.1 client through 0.4.34 (Prism instance, Ryzen 7
9800X3D, RTX 4070 SUPER, 2560 x 1440). At full visuals and the same camera position,
Tessera measured about parity with Sodium 0.8.15 and OneClient: roughly 950 to 1010 FPS
uncapped, with the GPU at about 1 ms per frame. With `cutoutLodDistance` at 96 the cutout
pass drops from about 0.22 ms to about 0.11 ms, which adds roughly 5 to 7% FPS.

Known limitations, in rough priority order:

1. **Positions are quantized** (1/511 block for opaque, cutout and water; 1/64 for
   translucent). Vanilla model coordinates (1/16 block) are exact. Fluid 0.001-block insets
   are rounded to the nearest unit, which is harmless with LEQUAL depth testing but worth
   remembering for exotic packs.
2. **Tripwire is drawn in the translucent pass with back-face culling on.** Vanilla's
   tripwire layer disables culling, so cross-plane models may lose their back faces.
3. **Vanilla's rebuild task still scans all 4096 blocks of a section** in
   `VanillaChunkBridge` to collect block entities and the occlusion graph. It reuses
   Tessera's cached region snapshot rather than building its own 3 x 3 snapshot per section.
4. **Config is read at startup** except for the `enabled`, `replaceVanillaTerrain` and
   `logFrameStats` toggles. Worker count, `cutoutDistance` and `cutoutLodDistance` need a restart.
5. **The far vegetation LOD is a visual approximation.** It is verified against screenshots
   at one camera position, not against a full set of views.

## Suggested next steps

- A far-LOD path for solid terrain would be the only remaining change with a meaningful
  FPS gain. It would change the distant ocean floor and hills, so it needs a visual check first.
- Sky, cloud and HUD timing: about 0.2 ms of each frame is spent outside the terrain passes.
- Replace vanilla's block-entity rebuild task so it no longer scans every block per section.
