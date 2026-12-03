package lab.fixed.importer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** Запись о файле: путь и число строк. */
data class FileEntry(val path: String, val lines: Int)

/** Страница списка файлов: записи и номер следующей страницы (null у последней). */
data class Page(val entries: List<FileEntry>, val next: Int?)

// Данные из таблицы задания: три списка, по одному на страницу.
val PAGE_1: List<FileEntry> = listOf(
    FileEntry("README.md", 30),
    FileEntry("src/Main.kt", 12),
)
val PAGE_2: List<FileEntry> = listOf(
    FileEntry("src/Parser.kt", 7),
    FileEntry("logo.svg", 40),
    FileEntry("src/Report.kt", 5),
)
val PAGE_3: List<FileEntry> = listOf(
    FileEntry("src/Cache.kt", 9),
    FileEntry("notes.txt", 4),
)

val SAMPLE_PAGES: Map<Int, Page> = mapOf(
    1 to Page(PAGE_1, next = 2),
    2 to Page(PAGE_2, next = 3),
    3 to Page(PAGE_3, next = null),
)

/** Ошибка чтения страницы. Хранит номер страницы, которая не загрузилась. */
class PageLoadException(val page: Int, cause: Throwable? = null) :
    RuntimeException("Не удалось загрузить страницу $page", cause)

/** Управляемые режимы клиента для тестов: сбой или ожидание на конкретной странице. */
sealed interface PageFault {
    /** Клиент выбрасывает ошибку чтения, не выдав ни одного файла страницы. */
    data object Fail : PageFault

    /**
     * Клиент сообщает «запрос начался» через [started] и приостанавливается,
     * пока тест не вызовет [release]. Задержки подбирать не нужно.
     */
    class Hold : PageFault {
        val started = CompletableDeferred<Unit>()
        private val allowed = CompletableDeferred<Unit>()

        fun release() {
            allowed.complete(Unit)
        }

        internal suspend fun awaitRelease() = allowed.await()
    }
}

/**
 * Клиент, который отдаёт страницы по номеру. Ведёт журнал [requestedPages]
 * со всеми запрошенными номерами по порядку.
 */
class PageClient(private val pages: Map<Int, Page> = SAMPLE_PAGES) {
    private val log = mutableListOf<Int>()
    private val faults = mutableMapOf<Int, PageFault>()

    /** Журнал запросов: номера страниц в порядке вызовов [loadPage]. */
    val requestedPages: List<Int>
        get() = synchronized(log) { log.toList() }

    /** На странице [page] клиент будет выбрасывать ошибку, пока режим не снят. */
    fun failOn(page: Int) {
        synchronized(faults) { faults[page] = PageFault.Fail }
    }

    /** На странице [page] клиент сообщит о начале запроса и будет ждать разрешения ответить. */
    fun holdOn(page: Int): PageFault.Hold {
        val hold = PageFault.Hold()
        synchronized(faults) { faults[page] = hold }
        return hold
    }

    /** Клиент снова отдаёт страницы как обычно. */
    fun heal() {
        synchronized(faults) { faults.clear() }
    }

    suspend fun loadPage(number: Int): Page {
        synchronized(log) { log += number }
        when (val fault = synchronized(faults) { faults[number] }) {
            PageFault.Fail -> throw PageLoadException(number)
            is PageFault.Hold -> {
                fault.started.complete(Unit)
                fault.awaitRelease()
            }
            null -> Unit
        }
        return pages[number] ?: throw PageLoadException(number, NoSuchElementException("Нет страницы $number"))
    }
}

/**
 * Холодный поток всех файлов, начиная со страницы [startPage]. Пока поток не собирают,
 * ни одна страница не запрашивается. Страницы читаются последовательно: следующая
 * запрашивается только тогда, когда сборщику нужны ещё записи.
 */
fun PageClient.files(startPage: Int = 1): Flow<FileEntry> = flow {
    var number: Int? = startPage
    while (number != null) {
        val page = try {
            loadPage(number)
        } catch (e: CancellationException) {
            throw e
        } catch (e: PageLoadException) {
            throw e
        } catch (e: Exception) {
            throw PageLoadException(number, e)
        }
        for (entry in page.entries) emit(entry)
        number = page.next
    }
}
