package lab.proof

import lab.fixed.Indexer as FixedIndexer
import lab.given.Indexer as GivenIndexer
import org.jetbrains.lincheck.Lincheck
import org.jetbrains.lincheck.LincheckAssertionError
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.concurrent.thread

/** Ошибка нашей проверки статистики: по её имени и маркеру узнаём её в отчёте Lincheck. */
class StatsMismatchError(message: String) : RuntimeException(message)

@Tag("race-proof")
class RaceProofTest {
    private var firstTrace: String? = null

    @Test
    fun checkTarget() {
        val target = requireNotNull(System.getProperty("kfd.target"))
        require(target in setOf("given", "fixed")) { "Unknown target: $target" }
        val failures = (1..100).count { defectReproduced(target) }
        println("RACE-PROOF: $failures/100 runs failed on $target/")
        assertEquals(0, failures, "Counterexample found")
    }

    private fun defectReproduced(target: String): Boolean {
        try {
            Lincheck.runConcurrentTest { twoWorkersScenario(target) }
        } catch (e: LincheckAssertionError) {
            val report = e.message.orEmpty()
            // Засчитываем только отказ нашей проверки статистики, к которому приложена трасса.
            // Зависание, таймаут, внутренняя ошибка Lincheck или чужое исключение прерывают запуск.
            val ourCheckFailed = FAILURE_TITLE in report &&
                "${StatsMismatchError::class.java.canonicalName}: $MARKER" in report &&
                TRACE_TITLE in report
            if (!ourCheckFailed) throw e
            if (firstTrace == null) saveFirstTrace(target, report)
            return true
        }
        return false
    }

    /** Два потока делят один свежий индексатор и передают по одной записи. */
    private fun twoWorkersScenario(target: String) {
        val (lines, files) = when (target) {
            "given" -> {
                val indexer = GivenIndexer()
                val t1 = thread { indexer.record("A.kt", 3) }
                val t2 = thread { indexer.record("B.kt", 5) }
                t1.join(); t2.join()
                indexer.snapshot().let { it.totalLines to it.filesByExtension }
            }
            "fixed" -> {
                val indexer = FixedIndexer()
                val t1 = thread { indexer.record("A.kt", 3) }
                val t2 = thread { indexer.record("B.kt", 5) }
                t1.join(); t2.join()
                indexer.snapshot().let { it.totalLines to it.filesByExtension }
            }
            else -> error("Unknown target: $target")
        }
        if (lines != EXPECTED_LINES || files != EXPECTED_FILES) {
            throw StatsMismatchError(
                "$MARKER expected totalLines=$EXPECTED_LINES filesByExtension=$EXPECTED_FILES, " +
                    "actual totalLines=$lines filesByExtension=$files"
            )
        }
    }

    private fun saveFirstTrace(target: String, report: String) {
        firstTrace = report
        val file = File("build/race-proof/first-trace-$target.txt")
        file.parentFile.mkdirs()
        file.writeText(report)
        println("RACE-PROOF first trace on $target/ (saved to ${file.path}):")
        println(report)
    }

    private companion object {
        const val MARKER = "STATS MISMATCH:"
        const val FAILURE_TITLE = "= Concurrent test failed ="
        const val TRACE_TITLE = "The following interleaving leads to the error:"
        const val EXPECTED_LINES = 8L
        val EXPECTED_FILES = mapOf("kt" to 2)
    }
}
