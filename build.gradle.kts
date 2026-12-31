import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.21"
    application
}

group = "com.prdpchinna.speedometer.roadlimit.builder"
version = "1.0.0"

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
        allWarningsAsErrors.set(true)
    }
}

application {
    mainClass.set("com.prdpchinna.speedometer.roadlimit.builder.MainKt")
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    useJUnit()
    systemProperty("regenerateGolden", System.getProperty("regenerateGolden", "false"))
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = false
    }
}
