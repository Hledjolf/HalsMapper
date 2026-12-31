import java.util.zip.ZipFile

// The Hytale plugin. The server jar is the API: compile-only, never bundled. CommandDeck's work slicer API
// (hledjolf.work.api) is compile-only too: CommandDeck 1.3 provides it at run time. The game-agnostic core and the
// halsmapper.places API jar are merged into the plugin jar, so server owners install a single file.
val hytaleServerJar = (findProperty("hytaleServerJar") as String?)
    ?: "${System.getenv("APPDATA")}/Hytale/install/release/package/game/latest/Server/HytaleServer.jar"

extensions.configure<JavaPluginExtension> {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

// Other mods' APIs, compile-only and never bundled: each is an optional dependency, used only from one bridge class that is
// touched once that mod is loaded. CommandDeck's events and conditions (1.4.1), KnowItAll's api (its newest build),
// CustomAffordances' (its frozen playtest jars, inside the mod jar) and Proscenium's. A property overrides each path.
fun newest(dir: String, prefix: String): String =
    rootProject.file(dir).listFiles { f -> f.name.startsWith(prefix) && f.name.endsWith(".jar") }?.maxByOrNull { it.lastModified() }?.path
        ?: rootProject.file(dir).resolve("$prefix-missing.jar").path
val commandDeckJar = (findProperty("commandDeckJar") as String?) ?: rootProject.file("../CommandDeck/release/1.4.1/CommandDeck-1.4.1.jar").path
val knowItAllApiJar = (findProperty("knowItAllApiJar") as String?) ?: newest("../KnowItAll/api/build/libs", "api-1.0.0+dev")
val customAffordancesJar = (findProperty("customAffordancesJar") as String?) ?: newest("../CustomAffordances/playtest/jars", "CustomAffordances-")
val prosceniumApiJar = (findProperty("prosceniumApiJar") as String?) ?: newest("../Proscenium/api/build/libs", "api-1.0.0+dev")
val otherMods = files(commandDeckJar, knowItAllApiJar, customAffordancesJar, prosceniumApiJar)

dependencies {
    "implementation"(project(":core"))
    "implementation"(project(":api"))
    "compileOnly"(project(":workstub"))
    "compileOnly"(files(hytaleServerJar))
    "compileOnly"(otherMods)
    "testImplementation"(project(":workstub"))
    "testImplementation"(files(hytaleServerJar))
}

tasks.named<ProcessResources>("processResources") {
    inputs.property("version", rootProject.version.toString())
    filesMatching("manifest.json") { expand("version" to rootProject.version.toString()) }
}

val pluginJar = tasks.named<Jar>("jar") {
    archiveBaseName.set("HalsMapper")
    destinationDirectory.set(rootProject.layout.buildDirectory.dir("mods"))
    // Dev jars are named by commit count (1.0.1+dev.65): clear the older ones (and any release-version jar), so a
    // headless run loads one Hal's Mapper.
    doFirst {
        destinationDirectory.get().asFile.listFiles { f -> f.name.startsWith("HalsMapper-") && f.name.endsWith(".jar") }
            ?.forEach { it.delete() }
    }
    // The dev build's record (build.json: version, commit, dirty, built; MOD-FOLDER-STANDARD.md, "Dev builds").
    // Never in a release: the skipped task's last output would go in, a dev build's record.
    if (rootProject.version.toString().contains("+dev")) from(rootProject.tasks.named("buildRecord"))
    from(project(":core").extensions.getByType<SourceSetContainer>()["main"].output)
    from(project(":api").extensions.getByType<SourceSetContainer>()["main"].output)
    if (rootProject.file("LICENSE").exists()) from(rootProject.file("LICENSE"))
}

// Playtest plans (tests/playtest/*.md, private) go into the dev jar under playtest/, where PlaytestGamified finds
// them (MOD-FOLDER-STANDARD.md, "Playtesting"). Only in a +dev version, and not with -PnoPlaytest (a
// release-style check of the jar). A release version never carries them: checkJarContents then refuses playtest/.
val playtestPlans = rootProject.file("tests/playtest")
val withPlaytest = rootProject.version.toString().contains("+dev") && !rootProject.hasProperty("noPlaytest")
if (withPlaytest && playtestPlans.isDirectory) {
    pluginJar.configure {
        inputs.dir(playtestPlans)
        from(playtestPlans) {
            include("*.md")
            into("playtest")
        }
    }
}

// checkJarContents: the plugin jar holds only Hal's Mapper's own classes (halsmapper.*, hledjolf.halsmapper.*),
// its resources and the manifest. Never Hytale classes, never CommandDeck's work API (CommandDeck provides it),
// never tests or sources; playtest plans only in a +dev version (above); build.json only in a +dev version.
val checkJarContents = tasks.register("checkJarContents") {
    group = "verification"
    description = "Fails if the plugin jar holds anything but Hal's Mapper's classes, resources and manifest."
    dependsOn(pluginJar)
    val jarFile = pluginJar.flatMap { it.archiveFile }
    inputs.file(jarFile)
    val rootVersion = rootProject.version.toString()
    doLast {
        val allowed = listOf(
            Regex("""META-INF/(MANIFEST\.MF)?"""),
            Regex("""manifest\.json"""),
            Regex("""LICENSE"""),
            Regex("""halsmapper/.*"""),
            Regex("""hledjolf/""" ),
            Regex("""hledjolf/halsmapper/.*"""),
            // The asset pack: the hunt note item (HM-006 P11).
            Regex("""Server/(Item/(Items/(HalsMapper/(HalsMapper_[A-Za-z]+.json)?)?)?)?"""),
            // Language files for the asset pack (the Treasure Hunt quest's text).
            Regex("""Server/(Languages/([A-Za-z-]+/(halsmapper\.lang)?)?)?"""),
            // Map marker images the client draws, sent with the asset pack; ours are named HalsMapper_*.
            Regex("""Common/(UI/(WorldMap/(MapMarkers/(HalsMapper_[A-Za-z0-9]+\.png)?)?)?)?"""),
            // The Treasure Hunt quest for QuestGenerator, and its kit for Generous Operator (V1.2 §2.8).
            Regex("""questgenerator/([a-z0-9-]+\.json)?"""),
            // QuestGenerator 1.0.1's template for the Treasure Map (QG-D102).
            Regex("""questgenerator/templates/([a-z0-9-]+\.json)?"""),
            // Hal's Mapper 1.1's showcase quests (V1.2 §2.10).
            Regex("""questgenerator/quests/([a-z0-9-]+\.json)?"""),
            Regex("""generousoperator/(catalog\.json)?"""),
            // CustomAffordances' bound rule for "An Old Map" (CA-D061), loaded by CommandDeck 1.4.2's content loader.
            Regex("""sidecars/(customaffordances\.rules/(old-map\.json)?)?"""),
        ) + (if (withPlaytest) listOf(Regex("""playtest/([a-z0-9][a-z0-9-]*\.md)?""")) else emptyList()) +
            (if (rootVersion.contains("+dev")) listOf(Regex("""build\.json""")) else emptyList())
        val bad = mutableListOf<String>()
        ZipFile(jarFile.get().asFile).use { z ->
            for (e in z.entries()) {
                if (allowed.none { it.matches(e.name) }) bad.add(e.name)
            }
        }
        if (bad.isNotEmpty()) throw GradleException("Unexpected entries in the plugin jar:\n" + bad.joinToString("\n") { " - $it" })
    }
}
tasks.named("check") { dependsOn(checkJarContents) }

// checkSectionLoads: Hytale's own section load can stop a world when the column has failed to load (CD-364), so only
// HytaleChunks.loadSection calls it: it loads the column first. A line that calls the game on purpose (the self-test
// showing the game's call still hangs) says "section-load-check: allowed" on the line before it.
val checkSectionLoads = tasks.register("checkSectionLoads") {
    group = "verification"
    description = "Fails if anything but HytaleChunks.loadSection asks the game for a section."
    val sources = fileTree("src") { include("**/*.java") }
    inputs.files(sources)
    doLast {
        val call = ".getChunkSectionReferenceAsync("
        val bad = sources.files.filter { it.name != "HytaleChunks.java" }.flatMap { f ->
            val lines = f.readLines()
            lines.withIndex().filter { (i, l) ->
                l.contains(call) && !(i > 0 && lines[i - 1].contains("section-load-check: allowed"))
            }.map { (i, l) -> " - ${f.relativeTo(projectDir)}:${i + 1}: ${l.trim()}" }
        }
        if (bad.isNotEmpty()) throw GradleException(
            "Ask for a section only through HytaleChunks.loadSection (it loads the column first; CD-364):\n" + bad.joinToString("\n"))
    }
}
tasks.named("check") { dependsOn(checkSectionLoads) }
tasks.named("compileJava") { dependsOn(checkSectionLoads) }
