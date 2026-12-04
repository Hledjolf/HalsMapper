# Changelog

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
