package tmt.kotlin.gradle

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.campaign.CampaignEngine
import tmt.kotlin.campaign.CampaignOptions
import tmt.kotlin.model.MutationProfile
import java.io.File

/** Settings of the extension must reach the engine. An explicit `jobs` wins over the memory limit; the default stays adjustable. */
class JobsOptionTest {
    @Test
    fun explicitTimeoutIncludesDefaultValue(@TempDir dir: File) {
        for (value in listOf(null, 120L, 9L)) {
            for (options in optionsOfCampaignTasks(dir) { if (value != null) it.timeoutSeconds.set(value) }) {
                assertEquals(value ?: 120L, options.timeoutSeconds)
                assertEquals(value != null, options.timeoutExplicit)
            }
        }
    }

    @Test
    fun `jobs set in the build script are explicit for every campaign task`(@TempDir dir: File) {
        for (options in optionsOfCampaignTasks(dir) { it.jobs.set(3) }) {
            assertEquals(3, options.jobs)
            assertTrue(options.jobsExplicit)
        }
    }

    @Test
    fun `unset jobs use the engine default and may be lowered`(@TempDir dir: File) {
        for (options in optionsOfCampaignTasks(dir) { assertFalse(it.jobs.isPresent) }) {
            assertEquals(CampaignOptions(rootDir = dir).jobs, options.jobs)
            assertFalse(options.jobsExplicit)
        }
    }

    @Test
    fun `failOnGaps reaches the engine, which computes the reported exit code`(@TempDir dir: File) {
        for (value in listOf(true, false)) {
            // tmtBaseline records gaps, so it never fails on them.
            val expected = listOf(value, false, value)
            assertEquals(expected, optionsOfCampaignTasks(dir) { it.failOnGaps.set(value) }.map { it.failOnGaps })
        }
    }

    @Test
    fun `out-of-range timeouts fail before anything runs`(@TempDir dir: File) {
        dir.resolve("settings.gradle.kts").writeText("")
        dir.resolve("build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        dir.resolve("src/main/kotlin/Lib.kt").apply { parentFile.mkdirs() }.writeText("fun f(x: Int) = x > 0\n")
        val settings = listOf<(TargetedMutationExtension) -> Unit>(
            { it.timeoutSeconds.set(0L) }, { it.timeoutSeconds.set(-1L) }, { it.buildTimeoutSeconds.set(Long.MAX_VALUE) },
        )
        for (setting in settings) {
            val options = optionsOfCampaignTasks(dir, setting).first()
            val error = assertThrows(IllegalArgumentException::class.java) { CampaignEngine().run(options) }
            assertTrue("must be between 1 and" in error.message.orEmpty(), error.message)
        }
    }

    private fun optionsOfCampaignTasks(dir: File, configure: (TargetedMutationExtension) -> Unit): List<CampaignOptions> {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        project.pluginManager.apply(TargetedMutationPlugin::class.java)
        configure(project.extensions.getByType(TargetedMutationExtension::class.java))
        return listOf("tmtAnalyze", "tmtBaseline", "tmtAndroidE2e").map { name ->
            (project.tasks.getByName(name) as TmtAnalyzeTask).campaignOptions(MutationProfile.TARGETED)
        }
    }
}
