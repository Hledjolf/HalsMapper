# Hal's Mapper

**Requires [CommandDeck](https://www.curseforge.com/hytale/mods/commanddeck) 1.3.0 or later.**

**Map information for server operators, builders and quest writers.** Find any ore, block, fluid, mob, spawner or prefab around you; find a way on foot through the caves; mark places on the world map; see what players have changed since the world was made; and send players on treasure hunts that end in a real chest.

Most of it is an **operator's and Creative player's tool**. Survival players meet it through what it makes: a treasure hunt, a set of directions, a marker on their map.

## Features

- **Finders.** `/hm find ore copper` lists the nearest copper, by distance and direction, from your own level outward. Also any block (`stone`), fluids, live mobs, spawners and prefabs (ruins, mineshafts, camps). Add `mark` to put the results on your map.
- **The cave network.** In the background, Hal's Mapper surveys the land around players: every chamber, tunnel, dead end and cave mouth, and how they join. Nothing to set up, and a world's survey is kept between restarts.
- **Routes on foot.** `/hm route to <x y z or marker>` finds a way on foot from where you stand to the place you name, through the caves, over open ground, or both: out of a cave by its mouth and across the surface to your camp. It tells you how far each part is and how much climbing it takes. `/hm route show` marks the way on your map. Or right-click a marker on the map and choose "Route here".
- **Describe here.** `/hm describe` tells you what you see from where you stand: the kind of place and which way it runs, what the floor and walls are made of, any ore showing, and what catches the eye. "A long chamber running south to north and sloping down, with a dry mud floor and stone walls, copper ore showing. Two torches on the wall, hanging moss and hanging roots." In or beside a crypt, a mine or a camp, it says so, and at a landmark it starts with the landmark's name.
- **Landmarks.** `/hm landmarks` lists the landmarks near you, such as villages, camps, temples, mineshafts, treasure rooms and great caverns, each with a name ("the old mineshaft", "the East treasure room") and whether you've seen it. Hal's Mapper reads what the world generator placed, so it knows a ruin or a camp from the generator itself. With KnowItAll, the landmarks you've seen are kept in Field Notes; with Proscenium, they and the game's buildings and camps are places in `/pro`.
- **A Treasure Map quest** (with the Quest Generator). Hal's Mapper picks a cave site 48 to 96 blocks away and a route into it, and the chest of treasure waits at the end. It's offered in every player's Quest Log, and an operator can start it for anyone with `/hm treasure`:
  - **Easy:** checkpoints to follow, each marked on the map. With the Quest Generator 1.0.1 or later, the way to each one is lit as well;
  - **Medium:** just the chest's coordinates. Finding the way is up to you.

  With CustomAffordances too, "An Old Map" is a way to stumble on one: search a bookshelf, and a folded map may be tucked behind the books. It's a showcase quest, off until an operator turns on "Showcase quests" in the Quest Generator's settings.

  With Generous Operator too, the treasure is inside the chest. In a new world, or where there's no cave near, the chest is hidden out in the open instead.
- **Map markers.** `/hm mark add <label>` marks where you stand, for you, your operators or everyone. Markers from other mods (quests) show up on the same map.
- **What's changed.** `/hm changes` reports what players have built or dug near you since the world was generated, worked out by regenerating the chunk in memory and comparing. Natural change (plants, leaves, fluids, snow) is left out.
- **Light on the server.** All of its work runs in small slices through CommandDeck's work scheduler and worker threads, to keep the game running smoothly during a survey or a long search.

## Install

1. Install [CommandDeck](https://www.curseforge.com/hytale/mods/commanddeck) **1.3.0 or later**.
2. Put the Hal's Mapper jar in your server's `mods` folder (singleplayer: `%APPDATA%\Hytale\UserData\Mods\`).
3. Start the server and type `/hm`. The survey starts on its own around players.

**Optional:** the Quest Generator (for the Treasure Map quest), Generous Operator (treasure inside the quest's chest), KnowItAll (landmarks remembered in Field Notes), CustomAffordances (An Old Map's bookshelf) and Proscenium (landmarks and the game's buildings as places).

## Commands and permissions

| Command | What it does |
| --- | --- |
| `/hm` | Lists the commands you can use |
| `/hm find <ore, stone, fluid, mob, spawner, prefab> <what or any>` | The nearest matches. Options: `radius`, `up`, `down`, `exposed` or `all`, `mark` |
| `/hm route to <x y z or marker>` | A way on foot, through the caves, over open ground or both, from where you stand; `/hm route show` marks it on your map. "Route here" on a marker's right-click menu does the same as `route to` |
| `/hm describe` | Says what you see from where you stand |
| `/hm landmarks [radius]` | The landmarks near you, and which you've seen |
| `/hm generator status`, `here [radius]` | What the world generator placed near you |
| `/hm mark add <label>`, `list`, `remove`, `share` | Your map markers |
| `/hm changes [radius]` | What players have changed nearby since the world was made |
| `/hm treasure [player] [easy or medium]` | Starts the Treasure Map quest for you or a player (needs the Quest Generator); `/hm hunt` does the same |
| `/hm scan status` | How far the survey has got |
| `/hm network export <radius>` | The cave network as a graph file |

**Permissions:** operators (`halsmapper.op`) have everything. Creative players get the finders, `describe`, `changes` and their own markers, and each of those can be switched off. Survival players get nothing directly: hunts, directions and markers reach them through quests or an operator.

## Settings

In `mods/Hledjolf_HalsMapper/config.json`: which tools Creative players get, whether they see buried ores, how far the survey reaches and how much memory it may use, marker limits per player and per mod, and the default directions style.

## Compatibility

- Hytale server **0.8.1, 0.8.2 and 0.8.3**, dedicated servers and singleplayer.
- Directions and descriptions are in English. The words are data files, so other languages can be added.
- Ores and blocks from other mods are found too. Mods can add their own blocks to what descriptions notice, with a small data file.

## For mod authors

Other mods can ask Hal's Mapper for places through its API, `halsmapper.places`:
- cave sites by kind, depth and distance;
- prefabs and the nearest anything;
- routes with checkpoints;
- descriptions of a site or a route in words;
- map markers under the asking mod's own name.

Every call is asynchronous and never blocks the game. Without Hal's Mapper installed, the API simply isn't there. The Quest Generator's treasure quests use it.

## Coming next

Hard Treasure Maps (words only, with landmarks you have to recognise), landmarks named by other mods, and treasure maps drawn in the game.

## License

MIT. Bundling it in a modpack is fine: keep the license with it.

## Building from source

You need JDK 25 and the Hytale server jar (`HytaleServer.jar` from your Hytale install), which is compile-only and never bundled.

1. Point the build at the server jar: `hytaleServerJar=<path to HytaleServer.jar>` in `gradle.properties` (or `-PhytaleServerJar=...`).
2. `./gradlew check` runs the unit and conformance tests.
3. `./gradlew -PreleaseBuild :adapters:hytale:jar` builds `build/mods/HalsMapper-<version>.jar`.

The `halsmapper.places` API classes are in `api/`, and are merged into the plugin jar, so server owners install a single file.
