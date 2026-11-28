import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The reference relay: a small, dependency-light JVM server. It carries public HTTP traffic to a
// phone over that phone's outbound tunnel. It never runs workloads.
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

application {
    mainClass.set("dev.pockethost.relay.MainKt")
    applicationName = "pockethost-relay"
}

dependencies {
    implementation(project(":core"))

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.withType<Test> {
    useJUnit()
    testLogging {
        events("passed", "skipped", "failed")
    }
}
