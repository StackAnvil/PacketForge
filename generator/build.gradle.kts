plugins { application }
val palantirJavaFormatVersion = providers.gradleProperty("palantirJavaFormatVersion").get()
dependencies {
    implementation("com.github.javaparser:javaparser-core:3.28.2")
    implementation("com.google.code.gson:gson:2.13.2")
    implementation("com.palantir.javaformat:palantir-java-format:$palantirJavaFormatVersion")
    runtimeOnly("org.vineflower:vineflower:1.12.0")
}
application { mainClass.set("org.stackanvil.packetforge.generator.Main") }
tasks.run { workingDir(rootProject.projectDir) }
dependencies { testImplementation(project(":commons")) }
tasks.processResources {
    val version = providers.gradleProperty("minecraftVersion").get()
    inputs.property("minecraftVersion", version)
    filesMatching("minecraft-version.txt") { expand("minecraftVersion" to version) }
}

// Give the import resolver the runtime type names without loading runtime classes.
val commonsSources = project(":commons").layout.projectDirectory.dir("src/main/java/org/stackanvil/packetforge/commons")
tasks.processResources {
    val types = commonsSources.asFileTree.matching { include("*.java") }
        .map { it.nameWithoutExtension }.sorted().joinToString("\n")
    inputs.property("commonsTypes", types)
    filesMatching("commons-types.txt") { expand("commonsTypes" to types) }
}
