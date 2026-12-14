dependencies {
    implementation(project(":libs:utils"))
    implementation("io.github.classgraph:classgraph:4.8.201")

    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    api("org.postgresql:postgresql:42.7.15")
    api("com.zaxxer:HikariCP:7.1.0")

    testImplementation("com.h2database:h2:2.5.252")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation(kotlin("test"))
}

// libs:jdbc tests each use their own in-memory H2 datasource via captured local
// `ctx` and unique DB names, so class-concurrency is safe.
