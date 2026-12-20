# Tessera brand

Tessera is named after a *tessera*, one small tile of a mosaic. The idea carries through
the whole identity: the terrain is built from many small square pieces, and the renderer
assembles them into one picture.

## Palette

Colours are taken from Minecraft's own terrain so the mod feels at home next to the game.

| Name | Hex | Use |
| --- | --- | --- |
| Slate | `#264653` | Primary background, banner |
| Night slate | `#1B2B33` | Icon background |
| Sky slate | `#2C4A57` | Dark tile, sky |
| Teal | `#2A9D8F` | Water, accents |
| Ochre | `#E9C46A` | Sand, highlights, the sun |
| Sun yellow | `#F4D35E` | Sun tile only |
| Grass | `#5BA843` | Surface grass |
| Dirt | `#8B5E3C` | Subsurface |
| Stone | `#7D8590` | Deep terrain |
| Cream | `#F4EBD9` | Text on dark backgrounds |

## Icon

`src/main/resources/assets/tessera/icon.png` (512 × 512) is the mod icon shown in Fabric's
mod list. It is an 8 × 8 mosaic of terrain tiles: sky at the top, grass hills at the
edges, a teal water strip and ochre sand in the middle, and stone and dirt below.

- Keep the tile grid, one tile per square, with even gaps.
- Keep the background behind the grid. Don't add text or outlines to the icon.
- Pixel edges stay crisp. Don't blur or round the tiles.

## Banner

`docs/images/banner.png` (1600 × 900) is the README header: the wordmark on the left, the
mosaic on the right. Use the same palette and the same tile grid.

## Tone

- Plain and friendly. Say what the mod does for the player first, then how it works.
- Be honest about limits. State the Minecraft version and the mods it can't run with.
- Don't claim a speed-up without a number, and give that number with its test conditions.
