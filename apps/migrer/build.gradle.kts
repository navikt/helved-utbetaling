plugins {
    id("com.gradleup.shadow")
    application
    kotlin("plugin.serialization")
}

application {
    mainClass.set("migrer.MigrerKt")
}

tasks.register("buildFatJar") {
    dependsOn(tasks.shadowJar)
}

dependencies {
    implementation(project(":models"))
    implementation(project(":libs:kafka"))
    implementation(project(":libs:kotlinx"))
    implementation(project(":libs:utils"))
    implementation("org.http4k:http4k-core:6.61.0.0")
    implementation("org.http4k:http4k-ops-micrometer:6.61.0.0")
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")

    testImplementation(kotlin("test"))
    testImplementation(project(":libs:kafka-test"))
}
