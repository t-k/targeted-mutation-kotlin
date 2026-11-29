plugins {
    kotlin("jvm")
    `java-gradle-plugin`
    `maven-publish`
    id("com.gradle.plugin-publish") version "1.3.1"
}

group = rootProject.group
version = rootProject.version

repositories {
    mavenCentral()
}

dependencies {
    implementation(project(":"))
    testImplementation(gradleTestKit())
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    jvmToolchain(21)
}

gradlePlugin {
    website.set("https://github.com/t-k/targeted-mutation-kotlin")
    vcsUrl.set("https://github.com/t-k/targeted-mutation-kotlin.git")

    plugins {
        create("targetedMutation") {
            id = "io.github.t-k.targeted-mutation"
            displayName = "Targeted Mutation Testing for Kotlin (JVM & Android)"
            description = "Finds missing boundary inputs (INPUT GAP) and weak assertions (ASSERTION GAP) with 1-build shared probes, observation pruning, and Android E2E support."
            tags.set(listOf("kotlin", "mutation-testing", "android", "testing", "verification", "junit"))
            implementationClass = "tmt.kotlin.gradle.TargetedMutationPlugin"
        }
    }
}

tasks.test {
    dependsOn(":publishToMavenLocal", "publishToMavenLocal")
    useJUnitPlatform()
    systemProperty("tmt.version", project.version.toString())
    testLogging {
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
