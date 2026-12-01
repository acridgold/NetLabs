plugins {
    kotlin("jvm") version "2.1.10"
    application
}

group = "ru.nsu.fit"
version = "1.0"

repositories {
    mavenCentral()
}

dependencies {
    implementation("dnsjava:dnsjava:3.6.3")
    runtimeOnly("org.slf4j:slf4j-nop:2.0.16")

    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(22)
}

application {
    mainClass.set("socks.MainKt")
    applicationName = "lab5"
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

tasks.named<JavaExec>("run") {
    args = (findProperty("proxyArgs") as String?)?.split(" ") ?: listOf("1080")
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}