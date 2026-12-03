package lab.proof

import lab.fixed.Indexer as FixedIndexer
import lab.given.Indexer as GivenIndexer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.concurrent.thread

/** Последовательный эталон: та же логика подсчёта, один поток, без индексатора. */
fun sequentialReference(items: List<Pair<String, Int>>): Pair<Long, Map<String, Int>> {
    var lines = 0L
    val files = HashMap<String, Int>()
    for ((path, n) in items) {
        lines += n
        files.merge(path.substringAfterLast('.'), 1, Int::plus)
    }
    return lines to files
}

class FixedIndexerTest {
    @Test
    fun fixedMatchesSequentialReferenceOnSeveralExtensions() {
        val chunks = makeInput()
        val all = chunks.flatten()
        val (expectedLines, expectedFiles) = sequentialReference(all)
        // Во входе действительно несколько расширений.
        assertEquals(setOf("kt", "java", "md", "kts", "json"), expectedFiles.keys)

        // Эталон совпадает с исходным индексатором, вызванным последовательно (сравниваем поля, типы разные).
        val sequentialGiven = GivenIndexer().apply { all.forEach { (p, n) -> record(p, n) } }.snapshot()
        assertEquals(expectedLines, sequentialGiven.totalLines)
        assertEquals(expectedFiles, sequentialGiven.filesByExtension)

        repeat(20) { round ->
            val indexer = FixedIndexer()
            chunks.map { chunk -> thread { chunk.forEach { (p, n) -> indexer.record(p, n) } } }
                .forEach { it.join() }
            val actual = indexer.snapshot()
            assertEquals(expectedLines, actual.totalLines, "totalLines, round $round")
            assertEquals(expectedFiles, actual.filesByExtension, "filesByExtension, round $round")
        }
    }

    @Test
    fun fixedHandlesPathsWithoutDotLikeGiven() {
        val items = listOf("Makefile" to 7, "a/b.c/README" to 1, "x.tar.gz" to 2, "y.kt" to 4)
        val given = GivenIndexer().apply { items.forEach { (p, n) -> record(p, n) } }.snapshot()
        val fixed = FixedIndexer().apply { items.forEach { (p, n) -> record(p, n) } }.snapshot()
        assertEquals(given.totalLines, fixed.totalLines)
        assertEquals(given.filesByExtension, fixed.filesByExtension)
    }
}
