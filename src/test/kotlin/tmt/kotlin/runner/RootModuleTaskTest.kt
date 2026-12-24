package tmt.kotlin.runner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.File

/** `--module :` selects the root project, as in Gradle task paths. */
class RootModuleTaskTest {
    @ParameterizedTest
    @CsvSource(
        "jvm, :, , :test", "jvm, ' : ', , :test", "jvm, , , test", "jvm, :app, , :app:test", "jvm, app, , :app:test",
        "jvm, :, check, :check", "jvm, :, :check, :check", "jvm, :, :app:check, :app:check", "jvm, , check, check", "jvm, :app, check, check",
        "multiplatform, :, , :jvmTest", "android, :, , :testDebugUnitTest",
    )
    fun `task of the selected module`(plugin: String, module: String?, explicitTask: String?, expected: String, @TempDir root: File) {
        val script = if (plugin == "android") {
            "plugins { id(\"com.android.library\"); kotlin(\"android\") }\nandroid { compileSdk = 35 }\n"
        } else {
            "plugins { kotlin(\"$plugin\") }\n"
        }
        root.resolve("settings.gradle.kts").writeText("include(\":app\")\n")
        for (dir in listOf(root, root.resolve("app").apply { mkdirs() })) {
            dir.resolve("build.gradle.kts").writeText(script)
            dir.resolve("src/main/kotlin/Lib.kt").apply { parentFile.mkdirs() }.writeText("fun f(x: Int): Boolean = x > 0\n")
        }
        val project = ProjectDiscovery.discover(root, modulePath = module, explicitGradleTask = explicitTask)
        assertEquals(expected, project.defaultTestTask)
    }

    @Test
    fun `the root project does not include sources of subprojects`(@TempDir root: File) {
        root.resolve("settings.gradle.kts").writeText("include(\":app\")\n")
        for (dir in listOf(root, root.resolve("app").apply { mkdirs() })) {
            dir.resolve("build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
            dir.resolve("src/main/kotlin/Lib.kt").apply { parentFile.mkdirs() }.writeText("fun f(x: Int): Boolean = x > 0\n")
        }
        val project = ProjectDiscovery.discover(root, modulePath = ":")
        assertEquals(listOf(root.canonicalFile.resolve("src/main/kotlin/Lib.kt")), project.kotlinSourceFiles)
    }

    @Test
    fun `Android tasks use the same prefix`() {
        assertEquals(listOf("", "", ":", ":app:", ":a:b:"), listOf(null, " ", ":", "app", ":a:b").map(ProjectDiscovery::gradleTaskPrefix))
    }
}
