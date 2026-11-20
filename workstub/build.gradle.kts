// Compile-only stub of CommandDeck's work slicer API (hledjolf.work.api, commanddeck.work 1.0 draft).
// The adapter compiles against it; CommandDeck 1.3.0 provides the real classes at run time. Never bundled.
tasks.withType<JavaCompile> { options.release.set(17) }
