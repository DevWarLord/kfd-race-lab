package lab.proof

import lab.fixed.Indexer as FixedIndexer
import lab.given.Indexer as GivenIndexer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Замер цены исправления и масштабирования. Запуск: ./gradlew :proof:throughput
 * Вход строится один раз (makeInput, SEED=42) и используется всеми вариантами.
 * В измеряемый участок входят только запуск рабочих потоков, record() и join().
 * Генерация, snapshot(), сверка с эталоном и печать — вне замера.
 */
@Tag("throughput")
class ThroughputTest {
    private class Variant(val name: String, val threads: Int, val run: (List<List<Pair<String, Int>>>) -> (() -> Pair<Long, Map<String, Int>>)?)

    private class Outcome(val nanos: Long?, val result: Pair<Long, Map<String, Int>>?)

    @Test
    fun measure() {
        val input = makeInput()
        val expected = sequentialReference(input.flatten())
        val (expectedLines, expectedFiles) = expected

        val given8 = Variant("given/, $THREADS потоков", THREADS) { chunks ->
            val ix = GivenIndexer()
            if (!runWorkers(chunks) { (p, n) -> ix.record(p, n) }) null
            else { { ix.snapshot().let { it.totalLines to it.filesByExtension } } }
        }
        val fixed8 = Variant("fixed/, $THREADS потоков", THREADS) { chunks ->
            val ix = FixedIndexer()
            if (!runWorkers(chunks) { (p, n) -> ix.record(p, n) }) null
            else { { ix.snapshot().let { it.totalLines to it.filesByExtension } } }
        }
        val fixed1 = Variant("fixed/, 1 поток", 1) { chunks ->
            val ix = FixedIndexer()
            // Тот же вход и тот же объём: один рабочий поток проходит все части по очереди.
            if (!runWorkers(listOf(chunks)) { chunk -> chunk.forEach { (p, n) -> ix.record(p, n) } }) null
            else { { ix.snapshot().let { it.totalLines to it.filesByExtension } } }
        }
        val variants = listOf(given8, fixed8, fixed1)

        // 1. Корректность fixed/ до замеров.
        val check = fixed8.run(input)?.invoke()
        assertEquals(expectedLines, check!!.first)
        assertEquals(expectedFiles, check.second)

        val log = StringBuilder()
        fun out(s: String) { println(s); log.appendLine(s) }

        out("BENCH: CPU=${cpuModel()}, availableProcessors=${Runtime.getRuntime().availableProcessors()}")
        out("BENCH: OS=${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}")
        out("BENCH: JDK=${System.getProperty("java.vendor")} ${System.getProperty("java.runtime.version")}")
        out("BENCH: input=$FILES items in ${input.size} chunks of ${input.first().size}, SEED=$SEED; warmup=$WARMUP rounds, measured=$MEASURED rounds")
        out("BENCH: expected totalLines=$expectedLines filesByExtension=${expectedFiles.toSortedMap()}")

        val times = variants.associateWith { mutableListOf<Long?>() }
        var givenWrong = 0
        var givenWorstLoss = 0L
        for (round in 0 until WARMUP + MEASURED) {
            val measured = round >= WARMUP
            // Чередуем порядок вариантов от раунда к раунду.
            val order = variants.indices.map { variants[(it + round) % variants.size] }
            val line = StringBuilder(if (measured) "BENCH: round ${round - WARMUP + 1}" else "BENCH: warmup ${round + 1}")
            for (v in order) {
                val o = timed(v, input)
                // Проверка результата — вне замера.
                if (o.result != null) {
                    val ok = o.result.first == expectedLines && o.result.second == expectedFiles
                    if (v === given8) {
                        if (!ok) givenWrong++
                        givenWorstLoss = maxOf(givenWorstLoss, expectedLines - o.result.first)
                    } else {
                        assertEquals(expectedLines, o.result.first, "${v.name}: totalLines")
                        assertEquals(expectedFiles, o.result.second, "${v.name}: filesByExtension")
                    }
                }
                if (measured) times.getValue(v).add(o.nanos)
                line.append(" | ${v.name}: ${o.nanos?.let(::ms) ?: "не завершился"}")
            }
            out(line.toString())
        }

        out("")
        out("RESULTS (ms):")
        val medians = HashMap<Variant, Double?>()
        for (v in variants) {
            val xs = times.getValue(v)
            val done = xs.filterNotNull().map { it / 1e6 }
            val median = if (done.size == xs.size) median(done) else null
            medians[v] = median
            val spread = if (done.isEmpty()) "—" else "min ${fmt(done.min())}, max ${fmt(done.max())}"
            out("${v.name}: ${xs.joinToString(" ") { it?.let(::ms) ?: "—" }}; медиана ${median?.let(::fmt) ?: "нет (не все запуски завершились)"}; $spread")
        }
        out("given/, $THREADS потоков: неверный итог в $givenWrong из ${WARMUP + MEASURED} запусков, максимальная потеря строк $givenWorstLoss")
        val g = medians[given8]
        val f = medians[fixed8]
        val f1 = medians[fixed1]
        if (g != null && f != null) out("Изменение времени fixed8 к given8: ${fmt((f - g) / g * 100)}%")
        if (f1 != null && f != null) out("Масштабирование fixed/: t_1 / t_8 = ${fmt(f1 / f)}")

        File("build/throughput").mkdirs()
        File("build/throughput/results.txt").writeText(log.toString())
    }

    private fun timed(v: Variant, input: List<List<Pair<String, Int>>>): Outcome {
        val start = System.nanoTime()
        val finished = v.run(input)
        val elapsed = System.nanoTime() - start
        // snapshot() берётся уже после остановки таймера.
        return if (finished == null) Outcome(null, null) else Outcome(elapsed, finished())
    }

    /** Запускает по потоку на часть входа и ждёт их. false — если кто-то не уложился в таймаут. */
    private fun <T> runWorkers(parts: List<List<T>>, action: (T) -> Unit): Boolean {
        val workers = parts.map { part -> thread { part.forEach(action) } }
        workers.forEach { it.join(TIMEOUT_MS) }
        return workers.none { it.isAlive }
    }

    private fun median(xs: List<Double>): Double {
        val s = xs.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
    }

    private fun ms(nanos: Long) = fmt(nanos / 1e6)
    private fun fmt(x: Double) = String.format(Locale.ROOT, "%.2f", x)

    private fun cpuModel(): String = runCatching {
        File("/proc/cpuinfo").readLines().first { it.startsWith("model name") }.substringAfter(':').trim()
    }.getOrDefault(System.getenv("PROCESSOR_IDENTIFIER") ?: "unknown")

    private companion object {
        const val WARMUP = 15
        const val MEASURED = 7
        const val TIMEOUT_MS = 60_000L
    }
}
