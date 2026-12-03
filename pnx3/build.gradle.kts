plugins {
    `java-library`
    `maven-publish`
}

group = "org.powernukkitx"
version = "0.1.0-SNAPSHOT"

repositories { mavenCentral() }

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
    withSourcesJar()
}

dependencies {
    implementation("io.airlift:aircompressor:2.0.3")
    implementation("it.unimi.dsi:fastutil:8.5.19")
    implementation("com.google.guava:guava:33.7.1-jre")
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.1.3")
}

tasks.test { useJUnitPlatform() }
tasks.jar { from("LICENSE") { into("META-INF") } }

publishing {
    publications {
        create<MavenPublication>("polarz") { from(components["java"]) }
    }
}
