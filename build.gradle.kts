plugins {
    java
    id("io.github.goooler.shadow") version "8.1.8"
}

group = "dev.hidenametag"
version = "1.0.0"
description = "Folia-compatible HideNameTag plugin for Minecraft 1.21 — hold Alt to inspect nearby players"

java {
    toolchain.languageVersion = JavaLanguageVersion.of(21)
}

repositories {
    mavenCentral()
    maven("https://artifactory.papermc.io/artifactory/universe/") {
        name = "papermc"
    }
    maven("https://repo.extendedclip.com/content/repositories/placeholderapi/")
}

dependencies {
    compileOnly("dev.folia:folia-api:1.21.11-R0.1-SNAPSHOT")
    compileOnly("me.clip:placeholderapi:2.12.2")
}

tasks {
    processResources {
        filesMatching("plugin.yml") {
            expand("version" to project.version)
        }
    }

    shadowJar {
        archiveClassifier.set("")
        archiveFileName.set("Whoami-${project.version}-by-ntdotjsx.jar")
    }

    build {
        dependsOn(shadowJar)
    }

    compileJava {
        options.encoding = "UTF-8"
        options.release = 21
    }
}
