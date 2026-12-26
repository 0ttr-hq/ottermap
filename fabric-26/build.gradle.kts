import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.tasks.SourceSetContainer

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.fabric.loom)
}

version = "${rootProject.property("mod_version")}+mc${libs.versions.mc26.get()}"

base {
    archivesName.set(rootProject.property("archives_base_name").toString())
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
    withSourcesJar()
}

kotlin {
    jvmToolchain(25)
}

fabricApi {
    configureTests {
        createSourceSet = true
        modId = "stitchmap-gametest"
        enableGameTests = false
        enableClientGameTests = true
        eula = true
        username = "Stitchmap"
    }
}

repositories {
    mavenCentral()
}

dependencies {
    minecraft(libs.minecraft.v26)
    implementation(libs.fabric.loader)
    implementation(libs.fabric.api.v26)
    implementation(libs.fabric.language.kotlin)
    implementation(project(":core"))

    val keylookJar = providers.gradleProperty("keylookJar").orNull
    if (!keylookJar.isNullOrBlank()) {
        val jarFile = file(keylookJar)
        if (jarFile.exists()) {
            add("gametestRuntimeOnly", files(jarFile))
        }
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(25)
    options.encoding = "UTF-8"
}

tasks.processResources {
    val expandProps = mapOf(
        "version" to project.version.toString(),
        "minecraft_version" to libs.versions.mc26.get(),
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
