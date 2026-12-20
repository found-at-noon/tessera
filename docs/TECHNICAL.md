# Tessera technical notes

This document covers how Tessera works inside, for contributors and anyone curious about the
renderer. For installing and using the mod, see the [README](../README.md).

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
settings.gradle.kts, stonecutter.gradle.kts, build.gradle.kts
                                  Gradle + Stonecutter setup and per-version targets (Yarn, Fabric API, Java)
src/main/java/dev/tessera/        shared source; version-specific bits use `//? if ...` conditionals
  TesseraClient.java              entrypoint, registers chunk events
  config/TesseraConfig.java       config/tessera.json
  mixin/                          renderLayer hook, block-entity-only build, dirty tracking
  render/TesseraRenderer.java     section graph, worker dispatch, upload drain, opaque and translucent passes
  render/chunk/                   section meshing, region snapshots, cell arenas, vanilla bridge
  render/gl/                      MeshArena (GPU arena), MeshRange, ShaderProgram
  render/vertex/                  vertex layout constants and CPU mesh buffers (includes the far-LOD filter)
src/main/resources/
  fabric.mod.json, tessera.mixins.json
  tessera.modern.mixins.json      extra config for 1.21.x (SectionBuilderMixin)
  tessera.legacy.mixins.json      extra config for 1.20.4 (RebuildTask and RenderData mixins)
  tessera.1.20.1.mixins.json      extra config for 1.20.1 (as above plus ChunkInfoAccessor)
  assets/tessera/shaders/         terrain.vert, terrain.frag, terrain_cell.vert, terrain_solid.frag
  assets/tessera/icon.png         mod icon
versions/<mc version>/            Stonecutter-generated per-version sources and build output
docs/
  TECHNICAL.md                    this file
  BRAND.md                        colours, icon and tone
  images/                         README artwork
```

## Building

Requires **JDK 21**. A Gradle wrapper is included; Loom downloads Minecraft itself.
[Stonecutter](https://stonecutter.kikugie.dev/) 0.7.11 builds the shared source against
every supported version.

| Minecraft | Yarn mappings | Fabric API | Java |
| --- | --- | --- | --- |
| 1.21.1 | `1.21.1+build.3` | `0.102.0+1.21.1` | 21 |
| 1.21.4 | `1.21.4+build.8` | `0.119.4+1.21.4` | 21 |
| 1.20.1 | `1.20.1+build.10` | `0.92.13+1.20.1` | 17 |
| 1.20.4 | `1.20.4+build.3` | `0.97.3+1.20.4` | 17 |

Fabric Loader `0.16.14` is used for every target. Targets live in `build.gradle.kts`, and the
version list lives in `settings.gradle.kts`. The root property files hold `mod_version`
(currently `0.4.34`). `fabric.mod.json` and the mixin configs are expanded per target:
`${minecraft}`, `${java}`, `${extraMixin}` and `${mixinCompat}` are filled in from the target
table; 1.20.x declares Java 17, with 1.20.4 loading `tessera.legacy.mixins.json` and 1.20.1
loading `tessera.1.20.1.mixins.json`.

```powershell
$env:JAVA_HOME = "C:\path\to\jdk-21"
.\gradlew.bat build                     # builds every target
.\gradlew.bat Set active project to 1.21.4
.\gradlew.bat :1.21.4:build             # -> versions/1.21.4/build/libs/tessera-0.4.34+1.21.4.jar
.\gradlew.bat :1.21.4:runClient         # dev client for that version
```

Run `Set active project` as its own command before building (not in the same Gradle call).
Run `.\gradlew.bat Reset active project` (sets 1.21.1) before making a commit.

### Version-specific source

Differences between Minecraft versions are handled with Stonecutter conditionals inside the
shared `src/` tree, for example:

```java
//? if >=1.21.4 {
/*newApi();
*///?} else {
oldApi();
//?}
```

The active branch is uncommented in the generated file under
`versions/<mc version>/build/generated/stonecutter/`. Notable 1.21.4 differences:

- **Fog uniforms** come from `RenderSystem.getShaderFog()` (a `Fog` object).
- **Profiler** is accessed through `Profilers.get()`.
- **Texture binding:** `RenderSystem.setShaderTexture` only records ids and
  `AbstractTexture.setFilter` skips binding when the filter is unchanged, so `bindPass`
  binds the lightmap (unit 2) and block atlas (unit 0) explicitly.
- **Chunk rebuilds:** vanilla gates `updateChunks` on `BuiltChunk.shouldBuild()` instead of
  the old per-section lighting check; Tessera's override mirrors this.
- **Block occlusion** is queried with `BlockState.isOpaqueFullCube()` (no view/position
  arguments).

Notable 1.20.x differences:

- **No `SectionBuilder`:** before 1.21, `ChunkBuilder$BuiltChunk$RebuildTask.render` builds
  section meshes directly. `TesseraRebuildTaskMixin` cancels that meshing while Tessera owns
  terrain and calls `VanillaChunkBridge.populate(...)` to build only the occlusion graph and
  block-entity data that vanilla still uses. `TesseraRenderDataAccess` exposes the private
  `RenderData` for it.
- **Vertex consumer:** the 1.20 block/fluid pipeline uses `vertex(double, double, double)`
  plus `fixedColor`/`unfixColor`/`next`; 1.21 uses `vertex(float, float, float)`.
- **Block names:** short grass is `Blocks.GRASS` before 1.20.3 and `Blocks.SHORT_GRASS` from
  1.20.3 on.
- **Visible chunk list:** 1.20.1 wraps each visible `BuiltChunk` in a `ChunkInfo` inside
  `chunkInfos`; `ChunkInfoAccessor` unwraps its `chunk` field. 1.20.4 and newer expose a
  flat `BuiltChunk` list.
- **Render layer hook:** 1.20.1 passes a `MatrixStack` to `WorldRenderer.renderLayer`; 1.20.4
  keeps the 1.21-style matrix arguments.
- **Rebuild scheduling:** `WorldRendererMixin` leaves `updateChunks` to vanilla on 1.20.1
  (its layout differs from 1.20.4+); the override is active from 1.20.4 onward.

## Config keys not yet read

- `cullMargin` (default `0.5`) is reserved. The current code does not read it.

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
