package tmt.kotlin.gradle

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.campaign.CampaignOptions
import tmt.kotlin.model.MutationProfile
import java.io.File

/** An explicit `jobs` must win over the memory limit, while the default must stay adjustable. */
class JobsOptionTest {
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

    private fun optionsOfCampaignTasks(dir: File, configure: (TargetedMutationExtension) -> Unit): List<CampaignOptions> {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        project.pluginManager.apply(TargetedMutationPlugin::class.java)
        configure(project.extensions.getByType(TargetedMutationExtension::class.java))
        return listOf("tmtAnalyze", "tmtBaseline", "tmtAndroidE2e").map { name ->
            (project.tasks.getByName(name) as TmtAnalyzeTask).campaignOptions(MutationProfile.TARGETED)
        }
    }
}
