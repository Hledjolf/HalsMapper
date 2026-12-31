// Hal's Mapper: a game-agnostic core plus one adapter per game (MOD-FOLDER-STANDARD.md, "The core and adapter split").
// core/ and api/ are plain Java compiled for Java 17; adapters/hytale/ is the Hytale plugin on Java 25.
plugins { base }

val releaseVersion = "1.2.0"

// ---- Dev build version (MOD-FOLDER-STANDARD.md 1.28, "Dev builds"), after CommandDeck's and SpellCrafter's.
// An unreleased build is <releaseVersion>+dev.<commit count>, worked out from git when the build runs; nothing is
// stored. The commit, whether it's dirty, and the build time go in build.json inside the jar. Outside a git
// checkout the version is <releaseVersion>+dev.
// Dirty means uncommitted changes to tracked files under the code (core, api, adapters, workstub, the build
// scripts, tests); design, comms and notes don't count.
val isReleaseBuild = hasProperty("releaseBuild")
fun git(vararg args: String): String? = try {
    val p = ProcessBuilder("git", *args).directory(rootDir).redirectErrorStream(false).start()
    val out = p.inputStream.bufferedReader().readText().trim()
    if (p.waitFor() == 0) out else null
} catch (e: Exception) { null }
val devCount = git("rev-list", "--count", "HEAD")
val devCommit = git("rev-parse", "--short", "HEAD")
val devDirty = git("status", "--porcelain", "--untracked-files=no", "--", "core", "api", "adapters", "workstub", "tests",
    "build.gradle.kts", "settings.gradle.kts", "gradle.properties")?.isNotEmpty() ?: false
// A side branch's build is a held one: its version ends in the branch's name, and it never becomes the ready build.
val devBranch = git("rev-parse", "--abbrev-ref", "HEAD")
val heldBranch = devBranch?.takeIf { it != "HEAD" && it != "master" && !it.startsWith("release-") && !it.startsWith("hytale-") }
version = if (isReleaseBuild) releaseVersion else if (devCount == null) "$releaseVersion+dev" else "$releaseVersion+dev.$devCount" +
    (heldBranch?.let { "." + it.replace(Regex("[^A-Za-z0-9-]"), "-") } ?: "")
fun jsonText(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
// The build record without its tests; markReady adds them to the frozen copy.
fun buildRecordText(tests: String?) = "{\"version\": ${jsonText(version.toString())}, \"commit\": ${jsonText(devCommit ?: "unknown")}, " +
    "\"dirty\": $devDirty, \"built\": ${jsonText(java.time.OffsetDateTime.now().withNano(0).toString())}" +
    (if (tests != null) ", \"tests\": $tests" else "") + "}\n"
val buildRecord = tasks.register("buildRecord") {
    description = "Writes build.json (version, commit, dirty, built) for the dev jar."
    val out = layout.buildDirectory.dir("build-record")
    inputs.property("version", version.toString())
    inputs.property("commit", devCommit ?: "unknown")
    inputs.property("dirty", devDirty)
    outputs.dir(out)
    onlyIf { !isReleaseBuild }
    doLast { out.get().file("build.json").asFile.writeText(buildRecordText(null)) }
}
// ---- end of the dev build version block

subprojects {
    version = rootProject.version
    apply(plugin = "java")
    repositories { mavenCentral() }

    extensions.configure<JavaPluginExtension> {
        toolchain.languageVersion.set(JavaLanguageVersion.of(21))
    }

    tasks.withType<JavaCompile> {
        options.encoding = "UTF-8"
        options.compilerArgs.addAll(listOf("-Xlint:all,-serial", "-Werror"))
    }

    dependencies {
        "testImplementation"("org.junit.jupiter:junit-jupiter:5.11.4")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher:1.11.4")
    }
    tasks.withType<Test> {
        useJUnitPlatform()
        systemProperty("halsmapper.tests", rootProject.file("tests").absolutePath)
        inputs.dir(rootProject.file("tests")).withPropertyName("testCases")
        testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    }
}

// ---------------------------------------------------------------------------------------------------------
// checkAdapterBoundary: core/ is game-agnostic and keeps to the portable subset (MOD-FOLDER-STANDARD.md):
// no game API, no reflection; main code imports only halsmapper.*, java.lang and java.util (not
// java.util.concurrent, java.util.regex or java.util.Random), and makes no hidden regex calls.
// ---------------------------------------------------------------------------------------------------------
val checkAdapterBoundary = tasks.register("checkAdapterBoundary") {
    group = "verification"
    description = "Fails if any file under core/ uses a game API, reflection or a class off the allow-list."
    val sources = fileTree("core") { include("**/*.java"); exclude("build/**") }
    inputs.files(sources)
    doLast {
        val banned = listOf("com.hypixel", "java.lang.reflect", "getDeclaredField", "getDeclaredMethod", "Class.forName")
        val offenders = sources.files.flatMap { f ->
            f.readLines().withIndex().filter { (_, l) -> banned.any { l.contains(it) } }
                .map { (i, l) -> " - ${f.relativeTo(projectDir)}:${i + 1}: ${l.trim()}" }
        }
        val main = fileTree("core/src/main") { include("**/*.java") }.files
        val outside = Regex("""\bjava\.(?!util\.|lang\.)[a-z]+|\bjavax?\.util\.(concurrent|regex)\b|\bjava\.util\.(Random|Scanner)\b""")
        val importLine = Regex("""^import\s+(static\s+)?([\w.]+)""")
        val regexCalls = Regex("""\.(matches|split|replaceAll|replaceFirst)\(|\bPattern\.""")
        val allowed = main.flatMap { f ->
            f.readLines().withIndex().filter { (_, l) ->
                val imp = importLine.find(l.trim())?.groupValues?.get(2)
                (imp != null && !imp.startsWith("halsmapper.") && !imp.startsWith("java.util.") && !imp.startsWith("java.lang."))
                    || outside.containsMatchIn(l) || regexCalls.containsMatchIn(l)
            }.map { (i, l) -> " - ${f.relativeTo(projectDir)}:${i + 1}: ${l.trim()}" }
        }
        val all = offenders + allowed
        if (all.isNotEmpty()) throw GradleException("Game API, reflection or a class off the allow-list in core:\n" + all.joinToString("\n"))
    }
}
tasks.named("check") { dependsOn(checkAdapterBoundary) }
project(":core").tasks.named("check") { dependsOn(checkAdapterBoundary) }

// ---------------------------------------------------------------------------------------------------------
// publishDev (design/contract-places.md §2): the halsmapper.places API jar and the conformance cases, for
// consumers to copy from release/<version>/ (never from build/). Byte-stable archives, so the SHA-256 only
// changes when the content does. The files stay out of git (.gitignore: release/*/*).
// ---------------------------------------------------------------------------------------------------------
val devRelease = layout.projectDirectory.dir("release/${version}")
val apiDevJar = tasks.register<Jar>("apiDevJar") {
    group = "publishing"
    description = "The halsmapper.places API classes only, as HalsMapper-api-<version>.jar."
    dependsOn(":api:classes")
    archiveFileName.set("HalsMapper-api-${project.version}.jar")
    destinationDirectory.set(devRelease)
    from(project(":api").layout.buildDirectory.dir("classes/java/main"))
    if (file("LICENSE").exists()) from(file("LICENSE"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
val conformanceDevZip = tasks.register<Zip>("conformanceDevZip") {
    group = "publishing"
    description = "tests/conformance/places as conformance-places-<version>.zip."
    archiveFileName.set("conformance-places-${project.version}.zip")
    destinationDirectory.set(devRelease)
    from(file("tests/conformance/places")) { into("places") }
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
tasks.register("publishDev") {
    group = "publishing"
    description = "Builds the API jar and the conformance zip into release/<version>/ and prints their SHA-256."
    dependsOn(apiDevJar, conformanceDevZip)
    val files = listOf(apiDevJar.flatMap { it.archiveFile }, conformanceDevZip.flatMap { it.archiveFile })
    doLast {
        for (f in files) {
            val file = f.get().asFile
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            println("${file.name}  SHA-256 ${digest.joinToString("") { "%02x".format(it) }}")
        }
    }
}

// ---------------------------------------------------------------------------------------------------------
// releaseCandidate (MOD-FOLDER-STANDARD.md, "Test, build, release", step 3): with -PreleaseBuild, after every
// check passes, release/<version>/ gets the plugin jar, the Nexus zip (jar, README, LICENSE, CHANGELOG), the API jar
// and conformance zip, CHANGES.md and release.json. It stops there: uploads are never this build's.
// Refuses while the places contract is a draft (Places.VERSION 0.x: nothing is released against a draft) or while
// the code has uncommitted changes. -PdryRun writes to build/rc-dry/ instead and skips the draft refusal.
// -Pplaytest, -Pscenarios and -Plinkcheck (pass|needed, default needed) record those results; linkcheck is
// WhatJustBroke's tools/linkcheck.py on the release jar, against the game's server jar and CommandDeck's work API.
// ---------------------------------------------------------------------------------------------------------
val dryRun = hasProperty("dryRun")
val rcDir = if (dryRun) layout.buildDirectory.dir("rc-dry/${version}").get() else layout.projectDirectory.dir("release/${version}")
val rcApiJar = tasks.register<Jar>("rcApiJar") {
    dependsOn(":api:classes")
    archiveFileName.set("HalsMapper-api-${project.version}.jar")
    destinationDirectory.set(rcDir)
    from(project(":api").layout.buildDirectory.dir("classes/java/main"))
    from(file("LICENSE"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
val rcConformance = tasks.register<Zip>("rcConformance") {
    archiveFileName.set("conformance-places-${project.version}.zip")
    destinationDirectory.set(rcDir)
    from(file("tests/conformance/places")) { into("places") }
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
val rcPluginJar = tasks.register<Copy>("rcPluginJar") {
    dependsOn(":adapters:hytale:jar", ":adapters:hytale:checkJarContents")
    from(layout.buildDirectory.file("mods/HalsMapper-${project.version}.jar"))
    into(rcDir)
}
val rcZip = tasks.register<Zip>("rcZip") {
    dependsOn(rcPluginJar)
    archiveFileName.set("HalsMapper-${project.version}.zip")
    destinationDirectory.set(rcDir)
    from(rcDir.file("HalsMapper-${project.version}.jar"))
    from(file("docs/public/README.md"))
    from(file("LICENSE"))
    from(file("CHANGELOG.md"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
tasks.register("releaseCandidate") {
    group = "publishing"
    description = "With -PreleaseBuild: checks, then the release candidate in release/<version>/ (or build/rc-dry/ with -PdryRun)."
    val v = version.toString()
    val dry = dryRun
    val apiSrc = file("api/src/main/java/hledjolf/halsmapper/api/Places.java")
    val root = projectDir
    val out = rcDir.asFile
    val playtest = (findProperty("playtest") as String?) ?: "needed"
    val scenarios = (findProperty("scenarios") as String?) ?: "needed"
    val linkcheck = (findProperty("linkcheck") as String?) ?: "needed"
    // -Pquality=<file>: the release-quality answers, copied into release.json as its "quality" field.
    val quality = (findProperty("quality") as String?)?.let { "\n  \"quality\": " + file(it).readText().trim().replace("\r\n", "\n").replace("\n", "\n  ") + "," } ?: ""
    doFirst {
        if (v.contains("+dev")) throw GradleException("releaseCandidate needs -PreleaseBuild (version $v)")
        val contract = Regex("String VERSION = \"([^\"]+)\"").find(apiSrc.readText())?.groupValues?.get(1) ?: "?"
        if (!dry && contract.startsWith("0.")) throw GradleException("The places contract is still draft $contract: nothing is released against a draft")
        val dirty = ProcessBuilder("git", "status", "--porcelain", "--", "core", "api", "adapters", "workstub",
            "build.gradle.kts", "settings.gradle.kts", "gradle.properties", "tests/conformance", "LICENSE", "CHANGELOG.md", "docs/public")
            .directory(root).redirectErrorStream(true).start().inputStream.bufferedReader().readText().trim()
        if (!dry && dirty.isNotEmpty()) throw GradleException("Uncommitted changes; commit before a release candidate:\n$dirty")
    }
    dependsOn("check", rcPluginJar, rcZip, rcApiJar, rcConformance)
    doLast {
        fun sha(f: File) = java.security.MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
        val commit = ProcessBuilder("git", "rev-parse", "--short", "HEAD").directory(root).start().inputStream.bufferedReader().readText().trim()
        // CHANGES.md: this version's section of CHANGELOG.md.
        val log = root.resolve("CHANGELOG.md").readText()
        val section = log.substringAfter("## ").let { "## " + it.substringBefore("\n## ") }.trim()
        out.resolve("CHANGES.md").writeText("# Hal's Mapper $v\n\n" + section.substringAfter("\n").trim() + "\n")
        val jar = "HalsMapper-$v.jar"
        val zip = "HalsMapper-$v.zip"
        val api = "HalsMapper-api-$v.jar"
        val conf = "conformance-places-$v.zip"
        val files = listOf(jar, zip, api, conf)
        val shas = files.joinToString(",\n") { "    \"$it\": \"${sha(out.resolve(it))}\"" }
        val built = java.time.OffsetDateTime.now().withNano(0).toString()
        val contract = Regex("String VERSION = \"([^\"]+)\"").find(apiSrc.readText())?.groupValues?.get(1) ?: "?"
        out.resolve("release.json").writeText("""
            |{
            |  "mod": "HalsMapper",
            |  "version": "$v",
            |  "game": "hytale",
            |  "game_versions": ["0.8.1", "0.8.2", "0.8.3"],
            |  "kind": "feature",
            |  "built": "$built",
            |  "commit": "$commit",
            |  "tests": {"unit": "pass", "scenarios": "$scenarios", "playtest": "$playtest", "linkcheck": "$linkcheck"},
            |  "changelog": "CHANGES.md",
            |  "implements": {"halsmapper.places": "$contract"},
            |  "requires": {"CommandDeck": ">=1.3.0", "commanddeck.work": ">=1.0"},
            |  "optional": {"QuestGenerator": ">=1.0.0", "questgenerator.quests": ">=1.0", "GenerousOperator": ">=1.1.0",
            |    "KnowItAll": "*", "CustomAffordances": "*", "Proscenium": "*"},$quality
            |  "artifacts": {
            |    "github": ["$jar", "$zip", "$api", "$conf"],
            |    "curseforge": "$jar",
            |    "nexus": "$zip"
            |  },
            |  "sha256": {
            |$shas
            |  }
            |}
            |""".trimMargin())
        for (f in files) println("$f  SHA-256 ${sha(out.resolve(f))}")
        println("release candidate in $out")
    }
}

// ---------------------------------------------------------------------------------------------------------
// The published set (MOD-FOLDER-STANDARD.md, "Public repositories"): what builds and installs the mod. Everything
// else here (design, messages, tools, tests, fixtures, probes, playtest material, session files) stays private.
// The public README is docs/public/README.md, published as README.md (this folder's README.md is for the work).
// ---------------------------------------------------------------------------------------------------------
val publishedRoots = listOf("core/src/main", "api/src/main", "workstub/src/main", "adapters/hytale/src/main", "gradle")
val publishedFiles = listOf("build.gradle.kts", "settings.gradle.kts", "gradle.properties", "gradlew", "gradlew.bat",
    "core/build.gradle.kts", "api/build.gradle.kts", "workstub/build.gradle.kts", "adapters/hytale/build.gradle.kts",
    "LICENSE", "CHANGELOG.md", ".gitattributes")
val publicReadme = "docs/public/README.md"

fun publishedSet(): List<File> =
    (publishedFiles + publicReadme).map { File(projectDir, it) }.filter { it.isFile } +
        publishedRoots.flatMap { r -> File(projectDir, r).walkTopDown().filter { it.isFile }.toList() }

// checkNoPrivateRefs: no published file names the author, a path on the build machine, the session files or the
// decision process.
// The words are assembled from parts so this file does not match itself.
val checkNoPrivateRefs = tasks.register("checkNoPrivateRefs") {
    group = "verification"
    description = "Fails if a published file names the author, a local path or the private session files."
    val root = projectDir
    doLast {
        val words = listOf(Regex("""\b""" + "J" + """im\b""", RegexOption.IGNORE_CASE), Regex("lue" + "bke", RegexOption.IGNORE_CASE),
            Regex("""[A-Z]:[\\/](Tools|Users|GitHubRepos)""", RegexOption.IGNORE_CASE), Regex("""\b""" + "com" + """ms[\\/](inbox|outbox|archive)"""),
            Regex("CLA" + """UDE\.md"""), Regex("PLAY" + """TEST\.md"""), Regex("@" + """gmail\.com""", RegexOption.IGNORE_CASE),
            // How the mod is made, never in it: the uploader's pattern for the decision process.
            Regex("rat" + "if", RegexOption.IGNORE_CASE), Regex("DECISIONS" + """\.jsonl""", RegexOption.IGNORE_CASE),
            Regex("""\b[A-Z]{2,4}-D?""" + """C[0-9]{3}\b""", RegexOption.IGNORE_CASE))
        val textExt = setOf("java", "json", "md", "txt", "kts", "properties", "lang", "bat", "")
        val hits = publishedSet().filter { it.extension.lowercase() in textExt }.flatMap { f ->
            f.readLines(Charsets.UTF_8).withIndex().filter { (_, l) -> words.any { it.containsMatchIn(l) } }
                .map { (i, l) -> " - ${f.relativeTo(root).invariantSeparatorsPath}:${i + 1}: ${l.trim().take(160)}" }
        }
        if (hits.isNotEmpty()) throw GradleException("Published files name private material:\n" + hits.joinToString("\n"))
    }
}
tasks.named("check") { dependsOn(checkNoPrivateRefs) }

// exportPublic: copies the published set to build/public/, the tree the public repository is made from. Never
// pushed from here: the upload checklist says how.
tasks.register<Sync>("exportPublic") {
    group = "distribution"
    description = "Copies only the published files to build/public/ (the public repository's tree)."
    dependsOn(checkNoPrivateRefs)
    into(layout.buildDirectory.dir("public"))
    from(projectDir) {
        include(publishedFiles)
        publishedRoots.forEach { include("$it/**") }
    }
    from(projectDir) {
        include(publicReadme)
        eachFile { path = "README.md" }
        includeEmptyDirs = false
    }
    from(projectDir) {
        include(".gitignore-public")
        rename { ".gitignore" }
    }
    // Gradle leaves .gitattributes out of copies by default, so it's copied by hand.
    val target = layout.buildDirectory.dir("public")
    val attrs = File(projectDir, ".gitattributes")
    doLast { attrs.copyTo(target.get().file(".gitattributes").asFile, overwrite = true) }
}

// ---- Ready builds (MOD-FOLDER-STANDARD.md 1.28, "Ready builds"), after CommandDeck's and SpellCrafter's.
// When check passes on a clean tree, markReady copies the dev jar to playtest/jars/ (its build.json now with the
// test counts), writes the same record beside it as <jar name>.json, deletes older frozen dev jars (1.39), and sets
// the playtest status file's third line to "ready: <version>". A dirty build, a release build, or a run whose tests failed or
// didn't run is never ready: its jar stays in build/mods/ only. Runs after every check (gradlew check, build).
evaluationDependsOn(":adapters:hytale")
val readyJar = project(":adapters:hytale").tasks.named<Jar>("jar")
val markReady = tasks.register("markReady") {
    group = "verification"
    description = "Freezes a clean, tested dev jar in playtest/jars/ and writes ready: <version> in the playtest status file."
    dependsOn(readyJar, buildRecord)
    // Wait for every project's tests, so their reports are this run's and not an earlier one's, and for the jar's
    // contents check, so a jar that fails it is never frozen as ready.
    dependsOn(allprojects.map { p -> p.tasks.withType<Test>() })
    dependsOn(":adapters:hytale:checkJarContents")
    onlyIf { !isReleaseBuild }
    doLast {
        // A ready build that's waiting to be played (status: ready) isn't replaced by the next version's.
        val waiting = file("PLAY" + "TEST.md").takeIf { it.isFile }?.readLines()?.let { l ->
            val ready = l.firstOrNull { it.startsWith("ready: ") }?.removePrefix("ready: ")?.trim()
            if (l.firstOrNull()?.trim() == "status: ready" && ready != null && ready != "none" && ready.substringBefore('+') != releaseVersion) ready else null
        }
        val testTasks = allprojects.flatMap { it.tasks.withType<Test>().toList() }
        val notRun = testTasks.filter { !gradle.taskGraph.hasTask(it) }
        val why = when {
            devDirty -> "uncommitted changes"
            devCommit == null -> "not a git checkout"
            heldBranch != null -> "a held build, on branch $heldBranch"
            testTasks.isEmpty() -> "no tests"
            waiting != null -> "$waiting is waiting to be played, and it's another version's"
            notRun.isNotEmpty() -> "tests didn't run: " + notRun.joinToString(", ") { it.path }
            else -> null
        }
        if (why != null) { logger.lifecycle("markReady: not ready ($why)"); return@doLast }
        var passed = 0; var failed = 0
        for (t in testTasks) {
            val dir = t.reports.junitXml.outputLocation.get().asFile
            dir.listFiles { f -> f.name.startsWith("TEST-") && f.name.endsWith(".xml") }?.forEach { f ->
                val head = Regex("<testsuite [^>]*>").find(f.readText())?.value ?: return@forEach
                fun attr(n: String) = Regex("""\b$n="(\d+)"""").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                failed += attr("failures") + attr("errors")
                passed += attr("tests") - attr("failures") - attr("errors") - attr("skipped")
            }
        }
        if (failed > 0 || passed == 0) { logger.lifecycle("markReady: not ready ($passed passed, $failed failed)"); return@doLast }
        val record = buildRecordText("{\"passed\": $passed, \"failed\": 0}")
        val jar = readyJar.get().archiveFile.get().asFile
        val jarsDir = file("playtest/jars").apply { mkdirs() }
        jarsDir.listFiles { f -> f.name.startsWith("HalsMapper-") && (f.name.endsWith(".jar") || f.name.endsWith(".jar.json")) }
            ?.forEach { it.delete() }
        val frozen = File(jarsDir, jar.name)
        java.util.zip.ZipFile(jar).use { zin ->
            java.util.zip.ZipOutputStream(frozen.outputStream()).use { zout ->
                for (e in zin.entries()) {
                    zout.putNextEntry(java.util.zip.ZipEntry(e.name).apply { time = e.time })
                    if (e.name == "build.json") zout.write(record.toByteArray()) else zin.getInputStream(e).use { it.copyTo(zout) }
                    zout.closeEntry()
                }
            }
        }
        File(jarsDir, jar.name + ".json").writeText(record)
        val playtest = file("PLAY" + "TEST.md")
        if (playtest.isFile) {
            val lines = playtest.readLines().toMutableList()
            val line = "ready: $version"
            if (lines.size >= 3 && lines[2].startsWith("ready:")) lines[2] = line else lines.add(minOf(2, lines.size), line)
            playtest.writeText(lines.joinToString("\n") + "\n")
        }
        logger.lifecycle("markReady: $version is ready ($passed tests passed): playtest/jars/${jar.name}")
    }
}
tasks.named("check") { finalizedBy(markReady) }
gradle.projectsEvaluated {
    markReady.configure {
        mustRunAfter(allprojects.flatMap { it.tasks.withType<Test>().toList() })
        mustRunAfter(subprojects.mapNotNull { it.tasks.findByName("check") })
    }
}
// ---- end of the ready builds block
