// The halsmapper.places API jar (design/contract-places.md): interfaces and value types other mods compile
// against. No game API, no dependency on core. Java 17.
tasks.withType<JavaCompile> { options.release.set(17) }
