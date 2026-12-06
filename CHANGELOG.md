# Changelog

## 1.0.2 (2026-12-05), Hytale 0.7.7

- `/hm route` from inside a cave to a place on the surface goes out of a cave mouth and over the ground to it, instead of ending in the rock underneath. The same the other way round, and between two caves that aren't joined.
- `/hm route` uses the ground already surveyed, so it answers much sooner, and its distances count the walk across each chamber.
- `/hm route` says when a target is inside rock, and how near the way gets to it.
- `/hm describe` says what you can see from where you stand: what the floor and walls are made of, any ore showing, and up to three things that catch the eye, such as torches, glowing mushrooms, hanging moss or a coffin. Things the next cave has too come last.
- `/hm describe` names the crypt, mine, camp or ruin you're in or beside.
- For mod authors: a mod can add its own blocks to what descriptions notice, with `halsmapper/eyecatch/*.json` in its jar, and to what floors and walls are called, with `halsmapper/materials/*.json`.
- For mod authors: `findPrefabs` answers `notMappedYet`, not `nothingMatched`, while the list of prefabs is still being built after the server starts.
- For mod authors: `findNearest` with `kind: spawner` reads the spawn markers near the place asked about. Before, it found only those an operator's `/hm find spawner` had read in. `capabilities()` says `"spawners": "live"`.
- Known problems: `/hm describe` can leave out something plain to see, such as hanging moss when the caves next door have it too, or count only one of several torches. It doesn't say how much of a thing there is. Iron showing in cracked basalt isn't named as iron ore. Fixes are planned for the next version.

## 1.0.1 (2026-12-04), Hytale 0.7.7

- The Treasure Hunt is now the Treasure Map, and `/hm treasure` starts it (`/hm hunt` still works).
- `/hm route` finds a way over open ground when both places are on the surface and no cave joins them.
- Place descriptions vary from place to place: a chamber is described by what sets it apart from the places next to it, so the same two things no longer come up everywhere.
- A long chamber's description says which way it runs.
- Ores are named plainly: "copper ore", not "copper ore - stone".
- The Treasure Map's chest is placed near where the way enters the cave, where it's easier to reach.
- With the Quest Generator 1.0.1, the Treasure Map's way is lit along its whole length on Easy, and the Treasure Map is in the Quest Generator's quest constructor.
- For mod authors: the halsmapper.places API 1.1. Routes carry a trail of points no more than 6 blocks apart, and a quest mod can register itself to start the Treasure Map.
- Known problem: `/hm route` from inside a cave to a place on the surface can end in the rock under that place. Routes within the caves, and over open ground, are fine. The fix is planned for the next version.

## 1.0.0 (2026-11-18), Hytale 0.7.7

First release.
- Finders for ores, any block, fluids, live mobs, spawners and prefabs, nearest first from your own level, with map markers for the results.
- A background survey of the caves around players: chambers, tunnels, dead ends and cave mouths, kept with the world.
- Routes on foot through the caves, from where you stand to a place or a marker, marked on your map with `/hm route show`.
- "Describe here": what kind of place you're standing in.
- Map markers for yourself, your operators or everyone, and from other mods.
- "What's changed": what players have built or dug since the world was generated.
- A Treasure Hunt quest for the Quest Generator, on Easy (checkpoints) or Medium (coordinates only), offered in the Quest Log and started for a player with `/hm hunt`, with Generous Operator filling the chest. Where no cave is near, the chest is hidden in the open.
- The halsmapper.places API for other mods: sites, prefabs, routes, descriptions in words and markers.
