plugins {
    id("fabric-loom") version "1.7-SNAPSHOT"
}

data class McTarget(val yarn: String, val fabricApi: String, val java: Int)

val mcVersion = project.name

val targets = mapOf(
    "1.21.1" to McTarget("1.21.1+build.3", "0.102.0+1.21.1", 21),
    "1.21.4" to McTarget("1.21.4+build.8", "0.119.4+1.21.4", 21),
    "1.20.1" to McTarget("1.20.1+build.10", "0.92.13+1.20.1", 17),
    "1.20.4" to McTarget("1.20.4+build.3", "0.97.3+1.20.4", 17),
)

val target = targets.getValue(mcVersion)
val modVersion: String = project.rootProject.property("mod_version") as String

version = "$modVersion+$mcVersion"
group = project.rootProject.property("maven_group") as String
base.archivesName = project.rootProject.property("archives_base_name") as String

repositories {
    mavenCentral()
}

dependencies {
    minecraft("com.mojang:minecraft:$mcVersion")
    mappings("net.fabricmc:yarn:${target.yarn}:v2")
    modImplementation("net.fabricmc:fabric-loader:0.16.14")
    modImplementation("net.fabricmc.fabric-api:fabric-api:${target.fabricApi}")
}

val extraMixin = when {
    mcVersion == "1.20.1" -> "tessera.1.20.1.mixins.json"
    mcVersion.startsWith("1.20.") -> "tessera.legacy.mixins.json"
    else -> "tessera.modern.mixins.json"
}
val mixinCompat = if (target.java == 17) "JAVA_17" else "JAVA_21"

tasks.processResources {
    inputs.property("version", modVersion)
    inputs.property("minecraft", mcVersion)
    inputs.property("java", target.java)
    inputs.property("extraMixin", extraMixin)
    filesMatching("fabric.mod.json") {
        expand(mapOf("version" to modVersion, "minecraft" to mcVersion,
                "java" to target.java, "extraMixin" to extraMixin))
    }
    filesMatching("*.mixins.json") {
        expand(mapOf("mixinCompat" to mixinCompat))
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(target.java)
}

java {
    withSourcesJar()
    sourceCompatibility = JavaVersion.toVersion(target.java)
    targetCompatibility = JavaVersion.toVersion(target.java)
}

tasks.jar {
    from("LICENSE") {
        rename { "${it}_${base.archivesName.get()}" }
    }
}
