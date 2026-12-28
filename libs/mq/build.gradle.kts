dependencies {
    api(project(":libs:tracing"))
    api(project(":libs:utils"))
    api("no.nav.helved:xml:3.1.252")
    api("com.ibm.mq:com.ibm.mq.allclient:10.0.1.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    testImplementation(kotlin("test"))
    testImplementation(project(":libs:mq-test"))
}
