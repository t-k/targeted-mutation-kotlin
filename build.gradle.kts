plugins {
    kotlin("jvm") version "2.0.21"
    kotlin("plugin.serialization") version "2.0.21"
    application
    `maven-publish`
}

group = "io.github.tk.tmt"
version = "0.1.0"

repositories {
    mavenCentral()
}

val kotlinVersion = "2.0.21"
val junitVersion = "5.11.4"

dependencies {
    implementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:$kotlinVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    testImplementation(platform("org.junit:junit-bom:$junitVersion"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict")
    }
}

application {
    mainClass.set("tmt.kotlin.cli.MainKt")
    applicationName = "targeted-mutation-kotlin"
}

tasks.test {
    dependsOn("compileNativeSimd")
    useJUnitPlatform()
    testLogging {
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

tasks.register("compileNativeSimd") {
    val srcFile = file("native/tmt_simd.c")
    val outDir = layout.buildDirectory.dir("native").get().asFile
    val osName = System.getProperty("os.name").lowercase()
    val libName = when {
        osName.contains("mac") -> "libtmt_simd.dylib"
        osName.contains("win") -> "tmt_simd.dll"
        else -> "libtmt_simd.so"
    }
    val outFile = File(outDir, libName)
    inputs.file(srcFile)
    outputs.file(outFile)
    doLast {
        if (!srcFile.isFile) return@doLast
        outDir.mkdirs()
        val javaHome = System.getProperty("java.home")
        val jniInclude = File(javaHome, "include")
        val platformInclude = when {
            osName.contains("mac") -> File(jniInclude, "darwin")
            osName.contains("win") -> File(jniInclude, "win32")
            else -> File(jniInclude, "linux")
        }
        if (!jniInclude.isDirectory || !platformInclude.isDirectory) return@doLast
        val compiler = when {
            osName.contains("mac") && File("/usr/bin/clang").isFile -> "/usr/bin/clang"
            osName.contains("mac") -> "clang"
            else -> "cc"
        }
        val cmd = listOf(
            compiler,
            "-O3",
            "-shared",
            "-fPIC",
            "-I${jniInclude.absolutePath}",
            "-I${platformInclude.absolutePath}",
            srcFile.absolutePath,
            "-o",
            outFile.absolutePath,
        )
        runCatching {
            val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
            p.waitFor()
        }
    }
}

tasks.jar {
    manifest {
        attributes(
            "Main-Class" to "tmt.kotlin.cli.MainKt",
            "Implementation-Version" to project.version,
        )
    }
}

tasks.register<Jar>("fatJar") {
    archiveClassifier.set("all")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes(
            "Main-Class" to "tmt.kotlin.cli.MainKt",
            "Implementation-Version" to project.version,
        )
    }
    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)
    from({
        configurations.runtimeClasspath.get().filter { it.name.endsWith("jar") }.map { zipTree(it) }
    })
}

java {
    withSourcesJar()
    withJavadocJar()
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
            artifactId = "targeted-mutation-kotlin"
            pom {
                name.set("targeted-mutation-kotlin")
                description.set("Targeted mutation testing for Kotlin (JVM, Android, and KMP) with observation pruning and 1-build shared probes")
                url.set("https://github.com/t-k/targeted-mutation-kotlin")
                licenses {
                    license {
                        name.set("The Apache License, Version 2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                    }
                }
            }
        }
    }
}
