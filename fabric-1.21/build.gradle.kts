import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.tasks.SourceSetContainer

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.fabric.loom.remap)
}

version = "${rootProject.property("mod_version")}+mc${libs.versions.mc121.get()}"

base {
    archivesName.set(rootProject.property("archives_base_name").toString())
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
    withSourcesJar()
}

kotlin {
    jvmToolchain(21)
}

fabricApi {
    configureTests {
        createSourceSet = true
        modId = "stitchmap-gametest"
        enableGameTests = false
        enableClientGameTests = true
        eula = true
        username = "StitchmapLegacy"
    }
}

repositories {
    mavenCentral()
}

dependencies {
    minecraft(libs.minecraft.v121)
    mappings(loom.officialMojangMappings())
    modImplementation(libs.fabric.loader)
    modImplementation(libs.fabric.api.v121)
    modImplementation(libs.fabric.language.kotlin)
    implementation(project(":core"))
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
    options.encoding = "UTF-8"
}

tasks.processResources {
    val expandProps = mapOf(
        "version" to project.version.toString(),
        "minecraft_version" to libs.versions.mc121.get(),
        "loader_version" to libs.versions.fabric.loader.get(),
        "flk_version" to libs.versions.flk.get()
    )
    inputs.properties(expandProps)
    filesMatching("fabric.mod.json") {
        expand(expandProps)
    }
}

tasks.jar {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(rootProject.file("LICENSE")) {
        rename { "${it}_${base.archivesName.get()}" }
    }
    from(project(":core").extensions.getByType<SourceSetContainer>()["main"].output)
}
