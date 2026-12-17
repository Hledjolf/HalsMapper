# A world census

Made by Hal's Mapper's `/hm census`. Three files:

- `census.jsonl`: one JSON object a line, one line a chunk (32 x 32 blocks, the world's whole height).
- `world.json`: the seed, the area, how many chunks were counted, and `uniquePrefabs`, the generator's one-of-a-kind prefabs for the whole world, with positions (empty when the generator can't say).
- `README.md`: this.

Keys are the game's own (block types, items, prefab paths). Positions are `[x, y, z]` in blocks.

## Each line

| Field | What it is |
| --- | --- |
| `cx`, `cz` | The chunk. Its first block is at `cx * 32`, `cz * 32` |
| `zone`, `biome` | At the chunk's middle, from the generator |
| `zones`, `biomes` | The same at 16 points (4 x 4, 8 blocks apart), counted |
| `caveTypes` | The generator's caves that reach into the chunk, by type. Types named for a metal (`Copper`, `Iron`) are ore veins, and hollow nothing out. A cave is counted in every chunk it reaches |
| `cavePrefabs` | Prefabs the generator placed inside caves here: `prefab` and `pos`. Each is in one chunk's line only. Placed by the plan: one may have been built over or masked out |
| `generatorWhy` | Instead of the five above, when the generator couldn't be asked |
| `ground` | `lowest`, `highest` and `mean` height of the natural ground |
| `environments` | `surface`: each column's environment just above the ground. `cave`: open cells below the ground, by environment |
| `caveCells` | Open cells below the ground |
| `terrain` | Exposed stone, soil, sand and snow blocks, by type. Exposed: a side touches an open cell |
| `ores` | `cells` (all of them) and `exposed`, by block type. The rock it sits in is the end of the type's name: `Ore_Copper_Shale`. Crystals and gems are here too |
| `trunks` | Tree trunk blocks: `cells`, and `bases`, trunk blocks standing on the ground. A thick tree has several bases |
| `flora` | Plants and crops: `cells`, `clusters` (cells within 2 blocks of each other, inside this chunk) and `underground` cells |
| `things` | Loose and made things (clutter, lights), the same way |
| `fluids` | `cells` and `underground` |
| `prefabs` | Prefabs recognised by their blocks, at a match of 60% or more: `prefab`, `family`, `match`, `min` and `max` corners, `rotation`. Each is in the line of the chunk its first recognised block is in, and may reach into others. Trees, plants and rock formations aren't looked for |
| `containers` | Blocks with an inventory: `block`, `pos`, `contents` (`item` and `count`, summed). `spawner`: the block spawner that made it (`Server/Item/Block/Spawners/<spawner>.json`), which names its drop list. `prefab`: the smallest recognised prefab around it. `droplist`: only if it hasn't been rolled yet. `contents` is null, with a `why`, when it couldn't be read |
| `containersWithoutInventory` | Barrels, pots and other blocks of the container class that only break into drops, counted |
| `spawnMarkers` | Where creatures spawn: `marker` (the marker's type) and `pos` |

## Good to know

- Chests are filled when their chunk first wakes, and then saved. What you see is what a player would find, rolled once.
- In a world people have played in, the counts include what they built, dug and took.
- A chunk nobody has generated is left out, unless the census was started with `new`.
