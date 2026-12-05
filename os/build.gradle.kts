/*
 * Build file for the OpenSearch variant of the plugin.
 */

group = "io.github.maiorsi.opensearch"
version = "0.1.0"

plugins {
    id("base")
    id("java-library")
    id("maven-publish")
}

repositories {
    mavenCentral()
}

dependencies {
    api("org.roaringbitmap:RoaringBitmap:1.6.31")
    compileOnly("org.opensearch:opensearch:3.10.1")
    testImplementation("org.opensearch:opensearch:3.10.1")
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

tasks.named<Test>("test") {
    useJUnitPlatform()
}

tasks.register<JavaExec>("benchmark") {
    group = "verification"
    description = "Runs the dependency-free RoaringBitmap decode/filter benchmark"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("io.github.maiorsi.opensearch.RoaringBitmapBenchmark")
    jvmArgs("-Xmx2g")
}

tasks.register(name = "distZip", type = Zip::class) {
     dependsOn(tasks.named("build"))
     from(layout.buildDirectory.dir("libs")) {
         include("*.jar")
     }
     from(layout.projectDirectory.dir("src/assembly")) {
         include("plugin-descriptor.properties")
     }
     archiveFileName.set("os-rb-plugin.zip")
     destinationDirectory.set(file(layout.buildDirectory.dir("distributions")))
 }
