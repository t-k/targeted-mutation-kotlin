package tmt.kotlin.gradle

import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.campaign.CheckpointJournal
import tmt.kotlin.model.FindingStatus
import java.io.File

class CrossLangGuardsTest {
    @Test fun rejectsFifoBeforeCampaign(@TempDir root: File) {
        val project = ProjectBuilder.builder().withProjectDir(root).build()
        project.pluginManager.apply(TargetedMutationPlugin::class.java)
        val fifo = root.resolve("report")
        assertTrue(ProcessBuilder("mkfifo", fifo.path).start().waitFor() == 0)
        val checkpoint = root.resolve("checkpoint")
        project.extensions.getByType(TargetedMutationExtension::class.java).apply {
            outputFile.set(fifo)
            checkpointFile.set(checkpoint)
        }
        val task = project.tasks.getByName("tmtAnalyze") as TmtAnalyzeTask
        val error = assertThrows(GradleException::class.java) { task.execute() }
        assertTrue("regular file" in error.message.orEmpty(), error.message)
        assertTrue(fifo.exists() && !fifo.isFile && !checkpoint.exists())
    }

    @Test fun danglingReportCannotOverwriteNewCheckpoint(@TempDir root: File) {
        val project = ProjectBuilder.builder().withProjectDir(root).build()
        project.pluginManager.apply(TargetedMutationPlugin::class.java)
        val checkpoint = root.resolve("checkpoint")
        val link = java.nio.file.Files.createSymbolicLink(root.resolve("out").toPath(), checkpoint.toPath().fileName)
        project.extensions.getByType(TargetedMutationExtension::class.java).apply {
            outputFile.set(link.toFile())
            checkpointFile.set(checkpoint)
        }
        val task = project.tasks.getByName("tmtAnalyze") as TmtAnalyzeTask
        val error = assertThrows(GradleException::class.java) { task.execute() }
        assertTrue("Output path collision" in error.message.orEmpty(), error.message)
        assertTrue(!checkpoint.exists())
    }

    @Test fun reportReplacesLinkWithoutWritingThroughIt(@TempDir root: File) {
        val project = ProjectBuilder.builder().withProjectDir(root).build()
        project.pluginManager.apply(TargetedMutationPlugin::class.java)
        val original = root.resolve("original").apply { writeText("keep") }
        val link = java.nio.file.Files.createSymbolicLink(root.resolve("report").toPath(), original.toPath())
        project.extensions.getByType(TargetedMutationExtension::class.java).outputFile.set(link.toFile())
        (project.tasks.getByName("tmtAnalyze") as TmtAnalyzeTask).execute()
        assertTrue(original.readText() == "keep")
        assertTrue(!java.nio.file.Files.isSymbolicLink(link) && link.toFile().length() > 0)
    }

    @Test fun collisionsFailBeforeCampaign(@TempDir tmp: File) {
        for (kind in listOf("checkpoint", "baseline", "lock")) {
            val root = tmp.resolve(kind).apply { mkdir() }
            val project = ProjectBuilder.builder().withProjectDir(root).build()
            project.pluginManager.apply(TargetedMutationPlugin::class.java)
            val target = root.resolve(if (kind == "lock") ".baseline.json.lock" else "report").apply { writeText("untouched") }
            project.extensions.getByType(TargetedMutationExtension::class.java).apply {
                outputFile.set(target)
                when (kind) {
                    "checkpoint" -> checkpointFile.set(target)
                    "baseline" -> writeBaselineFile.set(target)
                    "lock" -> writeBaselineFile.set(root.resolve("baseline.json"))
                }
            }
            val task = project.tasks.getByName("tmtAnalyze") as TmtAnalyzeTask
            val error = assertThrows(GradleException::class.java) { task.execute() }
            assertTrue("Output path collision" in error.message.orEmpty(), error.message)
            assertTrue(target.readText() == "untouched")
        }
    }

    @Test fun sourceReplaySigkillMakesAnalyzeIncompleteAfterMergedBaseline(@TempDir root: File) {
        val source = "fun f(x: Int) = x < 1"
        root.resolve("settings.gradle").writeText("")
        root.resolve("build.gradle").writeText("")
        root.resolve("src/main/kotlin/A.kt").apply { parentFile.mkdirs() }.writeText(source)
        root.resolve("gradlew").apply {
            val report = "build/test-results/test/TEST-Case.xml"
            writeText("""
                #!/bin/sh
                set -eu
                mkdir -p build/test-results/test
                if grep -Fxq '$source' src/main/kotlin/A.kt; then
                    echo '<testsuite tests="2"><testcase name="test"><flakyFailure/></testcase></testsuite>' > "$report"
                else
                    echo '<testsuite tests="1"><testcase name="test"><failure/></testcase></testsuite>' > "$report"
                    exit 137
                fi
            """.trimIndent())
            setExecutable(true)
        }
        val journal = root.resolve("checkpoint.jsonl")
        val project = ProjectBuilder.builder().withProjectDir(root).build()
        project.pluginManager.apply(TargetedMutationPlugin::class.java)
        project.extensions.getByType(TargetedMutationExtension::class.java).apply {
            profile.set("source-only")
            checkpointFile.set(journal)
            useWarmWorkspace.set(false)
            jobs.set(1)
        }
        val task = project.tasks.getByName("tmtAnalyze") as TmtAnalyzeTask
        val failure = assertThrows(GradleException::class.java) { task.execute() }
        assertTrue("incomplete verdict" in failure.message.orEmpty(), failure.message)
        val findings = CheckpointJournal(journal).loadCompleted().values
        assertTrue(findings.isNotEmpty() && findings.all { it.status == FindingStatus.BUILD_ERROR && "137" in it.detail.orEmpty() })
    }
}
