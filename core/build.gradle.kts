// Game-agnostic plain Java: scanner, inventory, finders, markers, Detect New Construction, the network analyzer,
// words. No game API is ever on this project's classpath. Compiled for Java 17 (the portable subset).
tasks.withType<JavaCompile> { options.release.set(17) }
