plugins {
    id("fabric-loom") version "1.9.2"
    id("maven-publish")
}

version = property("mod_version").toString()
group = property("maven_group").toString()

base {
    archivesName.set(property("archives_base_name").toString())
}

repositories {
    maven("https://maven.terraformersmc.com/") {
        name = "TerraformersMC"
    }
}

dependencies {
    minecraft("com.mojang:minecraft:${property("minecraft_version")}")
    mappings("net.fabricmc:yarn:${property("yarn_mappings")}:v2")
    modImplementation("net.fabricmc:fabric-loader:${property("loader_version")}")
    modImplementation("net.fabricmc.fabric-api:fabric-api:${property("fabric_version")}")
    modCompileOnly("com.terraformersmc:modmenu:${property("modmenu_version")}")

    // Zstd decompression for CivModern importer (bundled in mod jar).
    include(implementation("com.github.luben:zstd-jni:1.5.6-8")!!)
    // SQLite JDBC driver for CivModern importer (bundled in mod jar).
    include(implementation("org.xerial:sqlite-jdbc:3.47.2.0")!!)

    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
    withSourcesJar()
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
    options.encoding = "UTF-8"
}

tasks.test {
    useJUnitPlatform()
}

tasks.processResources {
    val expandProps = mapOf(
        "version" to project.version.toString(),
        "minecraft_version" to property("minecraft_version").toString(),
        "loader_version" to property("loader_version").toString(),
        "fabric_version" to property("fabric_version").toString()
    )
    inputs.properties(expandProps)
    filesMatching("fabric.mod.json") {
        expand(expandProps)
    }
}

tasks.jar {
    from("LICENSE") {
        rename { "${it}_${base.archivesName.get()}" }
    }
}
