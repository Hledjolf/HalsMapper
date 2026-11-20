rootProject.name = "HalsMapper"

// core/: game-agnostic plain Java (the portable subset). api/: the halsmapper.places API jar other mods compile
// against. The Hytale adapter joins once it has code.
include("core")
include("api")
if (file("adapters/hytale/build.gradle.kts").exists()) include("adapters:hytale")
include("workstub")
// Headless probes (Hytale/README.md §3): a throwaway server plugin, never shipped.
if (file("probe/build.gradle.kts").exists()) include("probe")
