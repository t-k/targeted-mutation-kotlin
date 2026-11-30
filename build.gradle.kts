plugins {
    kotlin("jvm") version "2.0.21"
    kotlin("plugin.serialization") version "2.0.21"
    application
    id("com.vanniktech.maven.publish") version "0.31.0"
}

group = "io.github.t-k"
version = "0.2.5"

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

mavenPublishing {
    publishToMavenCentral(com.vanniktech.maven.publish.SonatypeHost.CENTRAL_PORTAL, automaticRelease = true)
    if (project.hasProperty("signingInMemoryKey") || !System.getenv("ORG_GRADLE_PROJECT_signingInMemoryKey").isNullOrBlank()) {
        signAllPublications()
    }
    coordinates("io.github.t-k", "targeted-mutation-kotlin", version.toString())
    pom {
        name.set("targeted-mutation-kotlin")
        description.set("Targeted mutation testing for Kotlin (JVM, Android, and KMP) with observation pruning and 1-build shared probes")
        inceptionYear.set("2026")
        url.set("https://github.com/t-k/targeted-mutation-kotlin")
        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                distribution.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }
        developers {
            developer {
                id.set("t-k")
                name.set("Tatsuo Kaniwa")
                url.set("https://github.com/t-k")
            }
        }
        scm {
            url.set("https://github.com/t-k/targeted-mutation-kotlin")
            connection.set("scm:git:git://github.com/t-k/targeted-mutation-kotlin.git")
            developerConnection.set("scm:git:ssh://git@github.com/t-k/targeted-mutation-kotlin.git")
        }
    }
}
