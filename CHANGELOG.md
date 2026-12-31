# Changelog

## 1.2.0 (2026-12-30), Hytale 0.8.1 to 0.8.3

- "Route here": right-click a marker on the map and choose it, and Hal's Mapper works out the way there on foot; `/hm route show` then marks it on your map. It's on every marker that shows an exact place, for operators.
- `/hm route show` marks the way between its two ends as well, on short routes too, and each player's route is their own. It says so when the way is still being worked out or is in another world.
- A showcase quest, "An Old Map", with CustomAffordances and the Quest Generator 1.1: search a bookshelf, and a folded map may start the Treasure Map.
- A showcase quest for operators, "What's New: The Way Back": `/quest start Hledjolf:HalsMapper/whats-new-1-2`.
- Fixed: with KnowItAll, most landmarks that aren't also Proscenium places were missing from Field Notes. One you had already seen is added the next time you see it.
- Fixed: with KnowItAll and Proscenium, some places, such as certain treasure rooms, could be in Field Notes twice.
- Fixed: a long mineshaft or Scarak hive could be listed as several places.
- Fixed: a save that another program blocks for a moment is tried again instead of being lost.
- Less work for the server while the survey runs, most of all with Proscenium and several worlds loaded.
- Fixed: once a minute, while Hal's Mapper saved its records, a world could stand still for up to a second. It was worse the more ground had been explored.
- A CommandDeck macro that runs `/hm` waits for its answer.
- For mod authors: a condition, `halsmapper.routed`, true once a player has been given a way, or with `"shown": true` has had it marked on their map. `findRoute` refuses a target in another world with `badArgument`. Landmark ids have dots where they had slashes (`default.cavern.10,40,-20`).
- Known problems: without KnowItAll, nothing on screen says when a landmark is first seen (with it, "New in your Field Notes" does). It can take a minute or two after you arrive before a place is marked.

## 1.1.1 (2026-12-17), Hytale 0.8.1 to 0.8.3

- Fixed: a world could stop for good when a chunk near a player couldn't be loaded, for example when a block in it came from a mod that was since removed, and players were then dropped. Hal's Mapper no longer asks for a chunk the game has failed to load.
- Fixed: with Proscenium, a Kweebec camp's houses, shops and pens are listed as places inside the camp.
- Runs on Hytale 0.8.3 too.

## 1.1.0 (2026-12-16), Hytale 0.8.1 and 0.8.2

- Runs on Hytale 0.8.1 and 0.8.2. It no longer runs on 0.7.7: keep 1.0.2 there.
- Landmarks: `/hm landmarks` lists the landmarks near you, such as villages, camps, temples, mineshafts, treasure rooms and great caverns, by name ("the old mineshaft", "the East treasure room"), with which ones you've already seen. Standing on one, or seeing it clearly, counts as seeing it. Treasure rooms are always landmarks.
- Hal's Mapper reads what the world generator placed, so `/hm describe`, `/hm find prefab` and landmarks name ruins, camps, mines and buildings from the generator itself. `/hm generator status` and `/hm generator here` show what it has read.
- `/hm describe`:
  - starts with a landmark's name when you're at one;
  - says how much of a thing there is ("a few torches", "thick with cobwebs");
  - names ore by the faces you can see, and iron in cracked basalt as iron ore;
  - no longer leaves out hanging moss or torches because the caves next door have them too;
  - names the floor and walls from what's within a few steps of you and in view, not from what most of the area is made of;
  - works on rooftops and other high places;
  - mentions signs of life: creatures you've met by name, others as "something lives here".
- With KnowItAll: the landmarks you've seen are kept in Field Notes, each under the name you know it by. With Proscenium too, a landmark that is one of Proscenium's places is listed once.
- With Proscenium: the game's buildings, camps, treasure rooms and landmarks are places in `/pro`.
- A showcase quest, "What You Remember", for Hal's Mapper with KnowItAll.
- `/hm find spawner` says when a spawner is suppressed.
- For operators: `/hm census <radius>` writes what each chunk around you holds to files.
- For mod authors: the events `halsmapper.described` and `halsmapper.landmark_seen`, with conditions for quests, and the placements the generator put down in the halsmapper.places API (`placements`, `placementsNear`).
- Known problems: a Kweebec camp's houses, shops and pens may not be listed as places inside it in Proscenium. Nothing on screen says when a landmark is first seen, and it can take a minute or two after you arrive before a place is marked.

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
