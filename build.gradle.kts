plugins {
    java
}

group = "xyz.oxalic.weblink"
version = "2.0.1"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
    maven("https://maven.lavalink.dev/releases")
    maven("https://jitpack.io")
}

dependencies {
    compileOnly("dev.arbjerg.lavalink:plugin-api:4.2.2")
    compileOnly("dev.arbjerg:lavaplayer:2.2.3")
    compileOnly("org.springframework.boot:spring-boot-starter-web:3.4.0")
}

tasks.jar {
    archiveFileName.set("weblink.jar")
}
