package lab.proof

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import lab.fixed.importer.FileEntry
import lab.fixed.importer.FileImport
import lab.fixed.importer.ImportProgress
import lab.fixed.importer.ImportStatus
import lab.fixed.importer.Page
import lab.fixed.importer.PageClient
import lab.fixed.importer.files
import lab.fixed.importer.matchingFiles
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** Все тесты ограничены по времени: зависший импорт должен уронить тест, а не CI. */
private fun test(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) = runBlocking<Unit> {
    withTimeout(10_000) { block() }
}

private fun progress(status: ImportStatus, files: Int, lines: Long, failedPage: Int? = null) =
    ImportProgress(status, files, lines, failedPage)

class PageClientTest {
    @Test
    @DisplayName("Шаг 1: loadPage(2) отдаёт только вторую страницу, в журнале [2]")
    fun loadsOnlyRequestedPage() = test {
        val client = PageClient()

        val page = client.loadPage(2)

        assertEquals(
            Page(
                listOf(FileEntry("src/Parser.kt", 7), FileEntry("logo.svg", 40), FileEntry("src/Report.kt", 5)),
                next = 3,
            ),
            page,
        )
        assertEquals(listOf(2), client.requestedPages)
    }

    @Test
    @DisplayName("У последней страницы номер следующей равен null")
    fun lastPageHasNoNext() = test {
        assertEquals(null, PageClient().loadPage(3).next)
    }
}

class FileImportTest {
    @Test
    @DisplayName("Холодный поток: до сбора журнал пуст, повторный сбор снова начинается с первой страницы")
    fun flowIsCold() = test {
        val client = PageClient()
        val flow = client.matchingFiles("kt", 3)

        assertEquals(emptyList<Int>(), client.requestedPages)

        val first = flow.toList()
        assertEquals(listOf(1, 2), client.requestedPages)
        val second = flow.toList()
        assertEquals(listOf(1, 2, 1, 2), client.requestedPages)
        assertEquals(first, second)
        assertEquals(listOf("src/Main.kt", "src/Parser.kt", "src/Report.kt"), first.map { it.path })
    }

    @Test
    @DisplayName("Поток всех файлов отдаёт записи по одному в порядке таблицы")
    fun filesInTableOrder() = test {
        val client = PageClient()
        val paths = client.files().toList().map { it.path }

        assertEquals(
            listOf("README.md", "src/Main.kt", "src/Parser.kt", "logo.svg", "src/Report.kt", "src/Cache.kt", "notes.txt"),
            paths,
        )
        assertEquals(listOf(1, 2, 3), client.requestedPages)
    }

    @Test
    @DisplayName("kt, лимит 3: готово, 3 файла, 24 строки, запросы [1, 2]")
    fun ktLimitThree() = test {
        val client = PageClient()
        val import = FileImport(client, "kt", 3)

        import.start(this).join()

        assertEquals(progress(ImportStatus.DONE, 3, 24), import.progress.value)
        assertEquals(listOf("src/Main.kt", "src/Parser.kt", "src/Report.kt"), import.recordedPaths)
        // Даже при верной сумме запрос третьей страницы был бы ошибкой.
        assertEquals(listOf(1, 2), client.requestedPages)
    }

    @Test
    @DisplayName("java, лимит 3: готово, 0 файлов, 0 строк, запросы [1, 2, 3]")
    fun javaNoMatches() = test {
        val client = PageClient()
        val import = FileImport(client, "java", 3)

        import.start(this).join()

        assertEquals(progress(ImportStatus.DONE, 0, 0), import.progress.value)
        assertEquals(listOf(1, 2, 3), client.requestedPages)
    }

    @Test
    @DisplayName("Поздний наблюдатель во время ожидания страницы 2 сразу видит «в работе, 1 файл, 12 строк»")
    fun lateObserverSeesCurrentProgress() = test {
        val client = PageClient()
        val hold = client.holdOn(2)
        val import = FileImport(client, "kt", 3)

        val job = import.start(this)
        hold.started.await()
        val firstSeen = import.progress.first()
        hold.release()
        job.join()

        assertEquals(progress(ImportStatus.RUNNING, 1, 12), firstSeen)
        assertEquals(progress(ImportStatus.DONE, 3, 24), import.progress.value)
        assertEquals(listOf(1, 2), client.requestedPages)
    }

    @Test
    @DisplayName("Ошибка на странице 2: статус «ошибка», страница 2, 1 файл, 12 строк, запросы [1, 2]")
    fun failureOnSecondPage() = test {
        val client = PageClient()
        client.failOn(2)
        val import = FileImport(client, "kt", 3)

        val job = import.start(this)
        job.join()

        assertEquals(progress(ImportStatus.FAILED, 1, 12, failedPage = 2), import.progress.value)
        assertEquals(listOf(1, 2), client.requestedPages)
        assertEquals(false, job.isCancelled)
    }

    @Test
    @DisplayName("«Стоп» во время ожидания страницы 2: отменено, 1 файл, 12 строк, запросы [1, 2], isCancelled")
    fun cancelWhileWaiting() = test {
        val client = PageClient()
        val hold = client.holdOn(2)
        val import = FileImport(client, "kt", 3)

        val job = import.start(this)
        hold.started.await()
        job.cancel()
        job.join()
        // Разрешение ответить после отмены уже ничего не меняет.
        hold.release()

        assertTrue(job.isCancelled)
        assertEquals(progress(ImportStatus.CANCELLED, 1, 12), import.progress.value)
        assertEquals(listOf("src/Main.kt"), import.recordedPaths)
        assertEquals(listOf(1, 2), client.requestedPages)
    }

    @Test
    @DisplayName("После ошибки «Продолжить»: тот же индикатор, готово, 3 файла, 24 строки, запросы [1, 2, 2]")
    fun resumeAfterFailure() = test {
        val client = PageClient()
        client.failOn(2)
        val import = FileImport(client, "kt", 3)
        import.start(this).join()
        val indicator = import.progress

        client.heal()
        import.resume(this).join()

        assertSame(indicator, import.progress)
        assertEquals(progress(ImportStatus.DONE, 3, 24), import.progress.value)
        assertEquals(listOf("src/Main.kt", "src/Parser.kt", "src/Report.kt"), import.recordedPaths)
        assertEquals(listOf(1, 2, 2), client.requestedPages)
    }

    @Test
    @DisplayName("После ошибки «Начать заново»: новый импорт с нуля, 24 строки (не 36), запросы [1, 2, 1, 2]")
    fun restartAfterFailure() = test {
        val client = PageClient()
        client.failOn(2)
        val failed = FileImport(client, "kt", 3)
        failed.start(this).join()

        client.heal()
        val again = failed.restart()
        assertNotSame(failed, again)
        assertEquals(progress(ImportStatus.NOT_STARTED, 0, 0), again.progress.value)
        again.start(this).join()

        assertEquals(progress(ImportStatus.DONE, 3, 24), again.progress.value)
        assertEquals(listOf(1, 2, 1, 2), client.requestedPages)
    }

    @Test
    @DisplayName("После отмены «Начать заново»: снова страницы 1 и 2, итог 24 строки")
    fun restartAfterCancel() = test {
        val client = PageClient()
        val hold = client.holdOn(2)
        val cancelled = FileImport(client, "kt", 3)
        val job = cancelled.start(this)
        hold.started.await()
        cancelled.cancel()
        job.join()

        client.heal()
        val again = cancelled.restart()
        again.start(this).join()

        assertEquals(progress(ImportStatus.CANCELLED, 1, 12), cancelled.progress.value)
        assertEquals(progress(ImportStatus.DONE, 3, 24), again.progress.value)
        assertEquals(listOf(1, 2, 1, 2), client.requestedPages)
    }

    @Test
    @DisplayName("После отмены «Продолжить» недоступно")
    fun resumeNotAllowedAfterCancel() = test {
        val client = PageClient()
        val hold = client.holdOn(2)
        val import = FileImport(client, "kt", 3)
        val job = import.start(this)
        hold.started.await()
        job.cancel()
        job.join()

        assertThrows(IllegalStateException::class.java) { import.resume(this) }
    }

    @Test
    @DisplayName("Лимит должен быть положительным")
    fun limitMustBePositive() {
        assertThrows(IllegalArgumentException::class.java) { FileImport(PageClient(), "kt", 0) }
    }

    @Test
    @DisplayName("Самостоятельный тест: запросили три файла, нашлись два")
    fun fewerMatchesThanLimit() = test {
        // Две kt-записи на трёх страницах, вторая страница без совпадений.
        val pages = mapOf(
            1 to Page(listOf(FileEntry("app/Start.kt", 21), FileEntry("build.gradle", 15)), next = 2),
            2 to Page(listOf(FileEntry("docs/guide.md", 80)), next = 3),
            3 to Page(listOf(FileEntry("lib/Util.java", 33), FileEntry("app/Finish.kt", 18)), next = null),
        )
        val expectedLines = 21L + 18L
        val client = PageClient(pages)
        val import = FileImport(client, "kt", 3)

        import.start(this).join()

        assertEquals(progress(ImportStatus.DONE, 2, expectedLines), import.progress.value)
        assertEquals(listOf("app/Start.kt", "app/Finish.kt"), import.recordedPaths)
        // Импорт дошёл до последней подготовленной страницы и на ней закончил.
        assertEquals(pages.keys.sorted(), client.requestedPages)
    }
}
