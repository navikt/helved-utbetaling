plugins {
    `kotlin-dsl`
}

repositories {
    mavenCentral()
    gradlePluginPortal()
}

dependencies {
    // Provides the ShadowJar type referenced by the helved.fatjar precompiled
    // script plugin. Version must match what the io.ktor.plugin transitively
    // applies in app modules.
    implementation("com.gradleup.shadow:shadow-gradle-plugin:9.1.0")
    compileOnly(kotlin("compiler-embeddable"))
    implementation(localGroovy())

    testImplementation(platform("org.junit:junit-bom:5.12.2"))
    testImplementation(kotlin("test-junit5"))
    testImplementation(kotlin("compiler-embeddable"))
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}
