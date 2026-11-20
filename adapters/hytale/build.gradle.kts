import java.util.zip.ZipFile

// The Hytale plugin. The server jar is the API: compile-only, never bundled. CommandDeck's work slicer API
// (hledjolf.work.api) is compile-only too: CommandDeck 1.3 provides it at run time. The game-agnostic core and the
// halsmapper.places API jar are merged into the plugin jar, so server owners install a single file.
val hytaleServerJar = (findProperty("hytaleServerJar") as String?)
    ?: "${System.getenv("APPDATA")}/Hytale/install/release/package/game/latest/Server/HytaleServer.jar"

extensions.configure<JavaPluginExtension> {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

dependencies {
    "implementation"(project(":core"))
    "implementation"(project(":api"))
    "compileOnly"(project(":workstub"))
    "compileOnly"(files(hytaleServerJar))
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
    from(project(":core").extensions.getByType<SourceSetContainer>()["main"].output)
    from(project(":api").extensions.getByType<SourceSetContainer>()["main"].output)
    if (rootProject.file("LICENSE").exists()) from(rootProject.file("LICENSE"))
}

// Playtest plans (tests/playtest/*.md, private) go into the dev jar under playtest/, where PlaytestGamified finds
// them (MOD-FOLDER-STANDARD.md, "Playtesting"). Only in a -dev version, and not with -PnoPlaytest (a
// release-style check of the jar). A release version never carries them: checkJarContents then refuses playtest/.
val playtestPlans = rootProject.file("tests/playtest")
val withPlaytest = rootProject.version.toString().endsWith("-dev") && !rootProject.hasProperty("noPlaytest")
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
// never tests or sources; playtest plans only in a -dev version (above).
val checkJarContents = tasks.register("checkJarContents") {
    group = "verification"
    description = "Fails if the plugin jar holds anything but Hal's Mapper's classes, resources and manifest."
    dependsOn(pluginJar)
    val jarFile = pluginJar.flatMap { it.archiveFile }
    inputs.file(jarFile)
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
            // The Treasure Hunt quest for QuestGenerator, and its kit for Generous Operator (V1.2 §2.8).
            Regex("""questgenerator/([a-z0-9-]+\.json)?"""),
            Regex("""generousoperator/(catalog\.json)?"""),
        ) + (if (withPlaytest) listOf(Regex("""playtest/([a-z0-9][a-z0-9-]*\.md)?""")) else emptyList())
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
