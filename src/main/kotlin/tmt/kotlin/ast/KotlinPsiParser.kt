package tmt.kotlin.ast

import org.jetbrains.kotlin.cli.common.CLIConfigurationKeys
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.psi.PsiManager
import org.jetbrains.kotlin.com.intellij.testFramework.LightVirtualFile
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.idea.KotlinFileType
import org.jetbrains.kotlin.psi.KtFile
import tmt.kotlin.model.SourceSpan

/**
 * Parses Kotlin source code into Kotlin compiler PSI (`KtFile`) using `kotlin-compiler-embeddable`.
 */
object KotlinPsiParser {
    private val lock = Any()
    private val disposable = Disposer.newDisposable("tmt-kotlin-psi")
    private val environment: KotlinCoreEnvironment by lazy {
        val config = CompilerConfiguration().apply {
            put(CLIConfigurationKeys.MESSAGE_COLLECTOR_KEY, MessageCollector.NONE)
        }
        KotlinCoreEnvironment.createForProduction(
            disposable,
            config,
            EnvironmentConfigFiles.JVM_CONFIG_FILES,
        )
    }

    fun parse(fileName: String, content: String): KtFile = synchronized(lock) {
        val virtualFile = LightVirtualFile(fileName, KotlinFileType.INSTANCE, content)
        val psiFile = PsiManager.getInstance(environment.project).findFile(virtualFile)
        requireNotNull(psiFile as? KtFile) { "Failed to parse Kotlin file: $fileName" }
    }
}

/**
 * Maps character offsets in a Kotlin source file to 1-based line and UTF-16 column numbers.
 */
class LineIndex(private val text: String) {
    private val lineStarts: IntArray = buildList {
        add(0)
        for (i in text.indices) {
            if (text[i] == '\n') {
                add(i + 1)
            }
        }
    }.toIntArray()

    val lines: List<String> = text.split('\n').map { it.removeSuffix("\r") }

    fun lineOf(offset: Int): Int {
        val clamped = offset.coerceIn(0, text.length)
        val idx = lineStarts.binarySearch(clamped)
        return if (idx >= 0) idx + 1 else (-idx - 1)
    }

    fun columnOf(offset: Int): Int {
        val clamped = offset.coerceIn(0, text.length)
        val line = lineOf(clamped)
        return clamped - lineStarts[line - 1] + 1
    }

    fun spanOf(startOffset: Int, endOffset: Int): SourceSpan {
        val safeStart = startOffset.coerceIn(0, text.length)
        val safeEnd = endOffset.coerceIn(safeStart, text.length)
        return SourceSpan(
            startLine = lineOf(safeStart),
            startColumn = columnOf(safeStart),
            endLine = lineOf(safeEnd),
            endColumn = columnOf(safeEnd),
            startOffset = safeStart,
            endOffset = safeEnd,
        )
    }
}
