plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    application
}

kotlin {
    jvmToolchain(17)
}

application {
    mainClass.set("com.gggateway.desktop.MainKt")
    applicationName = "gggateway-pc"
    applicationDefaultJvmArgs = listOf(
        "-Djava.net.useSystemProxies=true",
        "-Dfile.encoding=UTF-8",
    )
}

dependencies {
    implementation(project(":gateway"))
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.ktor:ktor-server-cio:3.3.3")
    testImplementation(kotlin("test"))
}
