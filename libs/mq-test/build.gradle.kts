dependencies {
    implementation(project(":libs:mq"))
    implementation(project(":libs:utils"))
    api("com.ibm.mq:com.ibm.mq.allclient:10.0.1.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
}

