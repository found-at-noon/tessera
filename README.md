<p align="center">
  <img src="docs/images/banner.png" alt="Tessera: a terrain renderer for Minecraft on Fabric" width="800">
</p>

# Tessera

Tessera is a terrain renderer for **Minecraft on Fabric** (currently **1.21.4**, **1.21.1**,
**1.20.4** and **1.20.1**). It draws the ground, water, and plants with its own pipeline, in
place of Sodium's chunk renderer.

**Status: finished for 1.21.1; 1.21.4 tested in game.** 1.20.4 and 1.20.1 build from the
same source with [Stonecutter](https://stonecutter.kikugie.dev/) and are being tested.

## What it does

- **Draws the terrain itself.** Solid blocks and plants are drawn in one pass, and water,
  ice and glass in a second, transparent pass.
- **Builds terrain in the background.** New terrain is prepared on worker threads, so
  the game doesn't stall while you move through the world.
- **Keeps the rest of the world working.** Chests, signs and banners still render the
  normal way.
- **Changes one thing on purpose.** Distant seagrass, kelp, grass and ferns use a lighter
  mesh beyond 96 blocks. Everything else looks the same as the full renderer.

## Performance

Measured in a live client at the same camera position, with full visuals, frozen noon,
and the FPS cap off. Hardware: Ryzen 7 9800X3D, RTX 4070 SUPER, 2560 x 1440.

| Renderer | FPS (uncapped) | Notes |
| --- | --- | --- |
| Sodium 0.8.15 | about 983 | Chunk renderer only |
| OneClient | about 936 | Sodium plus other client mods |
| Tessera 0.4.34 | about 1009 | 33 five-second windows, range 863 to 1089 |

These are single-session averages at one position, so treat the three as roughly equal.
At full visuals, Tessera is at parity with Sodium and OneClient.

## Requirements

- **Minecraft 1.21.4, 1.21.1, 1.20.4 or 1.20.1.** Use the jar and Fabric API build that
  match your game version. Tessera is pinned to those exact versions and won't load on
  other releases.
- **Fabric Loader 0.16.14 or newer.**
- **Fabric API:** `0.119.4+1.21.4` for 1.21.4, `0.102.0+1.21.1` for 1.21.1,
  `0.97.3+1.20.4` for 1.20.4, or `0.92.13+1.20.1` for 1.20.1.
- **Java 21** for 1.21.x, or **Java 17** for 1.20.x.
- **Client only.** Install it on your game client. Servers don't need it.

## Incompatibilities

- **Sodium and other chunk renderers.** Tessera replaces the chunk renderer, so it can't
  run alongside Sodium or any other chunk renderer. Remove them before installing.
- **Shader packs (Iris).** Shader packs don't change Tessera's terrain. Other parts of the
  game can still be affected by them.

## Installation

1. Install [Fabric Loader](https://fabricmc.net/use/) for your Minecraft version.
2. Put the matching Fabric API in your `mods/` folder (`0.119.4+1.21.4`,
   `0.102.0+1.21.1`, `0.97.3+1.20.4` or `0.92.13+1.20.1`).
3. Put the matching Tessera jar in your `mods/` folder
   (`tessera-0.4.34+1.21.4.jar`, `tessera-0.4.34+1.21.1.jar`, `tessera-0.4.34+1.20.4.jar` or
   `tessera-0.4.34+1.20.1.jar`).
4. Remove Sodium and any other chunk renderer from `mods/`.
5. Launch the game.

Tessera creates its settings file, `config/tessera.json`, on first launch.

## Settings

Edit `config/tessera.json` and restart the game. Most changes need a restart, and a few
take effect straight away (see the last column).

| Setting | Default | What it does | Live? |
| --- | --- | --- | --- |
| `enabled` | `true` | Turns Tessera on or off. `false` leaves vanilla rendering alone. | Yes |
| `replaceVanillaTerrain` | `true` | Tessera draws all terrain. `false` falls back to vanilla terrain, which is useful for comparing. | Yes |
| `maxSectionBuildsPerFrame` | `24` | How many areas can be rebuilt each frame, nearest first. Lower it to keep frame times steady while flying. | No |
| `workerThreads` | `0` | Background threads for building terrain. `0` picks cores minus two, with a minimum of two. | No |
| `threadedMeshing` | `true` | Builds terrain on background threads. `false` builds on the main thread, for debugging. | No |
| `sectionBuildDistance` | `0` | How far out terrain is built, in chunk sections. `0` follows your render distance. | No |
| `cutoutDistance` | `0` | Limits how far plants are drawn, in blocks. `0` or negative means no limit. A value like `192` gives more FPS, but distant seagrass disappears and bare seabed shows. | No |
| `cutoutLodDistance` | `96` | Distance where plants switch to the lighter mesh. `0` or negative keeps the full mesh everywhere. | No |
| `logFrameStats` | `false` | Writes performance numbers to the log about every five seconds. | Yes |

## FAQ

**Does it change how the world looks?**
Only the far vegetation mesh, beyond 96 blocks. Everything else is drawn in full.

**Why is `cutoutDistance` set to `0`?**
At a limited distance, seagrass and kelp stop hiding the seabed's stepped contours, so bare
ridges show underwater. The default keeps full visuals.

**Will it work with my shader pack?**
Not for terrain. Iris shader packs don't affect Tessera's terrain.

**Does it work on servers?**
It's a client-side mod, so only players need to install it.

**Which Minecraft versions are supported?**
Currently 1.21.4, 1.21.1, 1.20.4 and 1.20.1. The renderer is built against each version's
internal rendering code, so each supported version gets its own jar. More versions are
planned.

**Something looks wrong.**
Set `replaceVanillaTerrain` to `false` to compare with vanilla terrain. If the problem
goes away, report it on the GitHub issues page with your Minecraft version, your Fabric
Loader version, and your mod list.

## Known limitations

- **Tiny rounding in block positions.** Positions are stored on a fine grid, which isn't
  visible in normal play.
- **Tripwire may lose its back faces.** The tripwire is drawn with back-face culling, so
  some models may look thin from behind.
- **The far vegetation mesh was checked at one camera position.** It's a visual
  approximation.

The full technical list is in [docs/TECHNICAL.md](docs/TECHNICAL.md).

## For developers

- [docs/TECHNICAL.md](docs/TECHNICAL.md): how the renderer works, the project layout, and the
  build steps.
- [docs/BRAND.md](docs/BRAND.md): the palette, icon and tone used in the project.

Build with JDK 21. The project uses [Stonecutter](https://stonecutter.kikugie.dev/) to build
the same source for each supported Minecraft version:

```powershell
.\gradlew.bat build                       # builds every version
.\gradlew.bat Set active project to 1.21.4
.\gradlew.bat :1.21.4:build               # -> versions/1.21.4/build/libs/tessera-0.4.34+1.21.4.jar
```

Built jars are under `versions/<minecraft version>/build/libs/`. Run `Set active project`
as its own command before building, and use `:1.21.1:build`, `:1.21.4:build`,
`:1.20.4:build` or `:1.20.1:build` for a single version. `.\gradlew.bat :1.21.4:runClient`
(or any other version) launches that version's dev client (needs a GPU and display).

Source: https://github.com/found-at-noon/tessera

## License

MIT. See [LICENSE](LICENSE).
