package lab.fixed.importer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import lab.fixed.Indexer

enum class ImportStatus(val title: String) {
    NOT_STARTED("не запущен"),
    RUNNING("в работе"),
    DONE("готово"),
    FAILED("ошибка"),
    CANCELLED("отменено"),
}

/** Значение индикатора: статус, сколько файлов уже учтено и сумма их строк. */
data class ImportProgress(
    val status: ImportStatus,
    val files: Int,
    val lines: Long,
    /** Номер страницы, которая не загрузилась (только при статусе [ImportStatus.FAILED]). */
    val failedPage: Int? = null,
) {
    override fun toString(): String = buildString {
        append(status.title).append(", ")
        append(files).append(' ').append(plural(files, "файл", "файла", "файлов")).append(", ")
        append(lines).append(' ').append(plural((lines % 100).toInt(), "строка", "строки", "строк"))
        if (failedPage != null) append(", не загрузилась страница ").append(failedPage)
    }
}

internal fun plural(n: Int, one: String, few: String, many: String): String {
    val mod100 = n % 100
    val mod10 = n % 10
    return when {
        mod100 in 11..14 -> many
        mod10 == 1 -> one
        mod10 in 2..4 -> few
        else -> many
    }
}

/**
 * Совпадения для импорта: файлы с расширением [extension], не больше [limit] штук.
 * Поток холодный. После [limit]-го совпадения чтение страниц прекращается, а если
 * совпадений меньше, поток дочитывает последнюю страницу.
 */
fun PageClient.matchingFiles(extension: String, limit: Int, startPage: Int = 1): Flow<FileEntry> {
    require(limit > 0) { "Лимит должен быть положительным: $limit" }
    val suffix = "." + extension.removePrefix(".")
    return files(startPage)
        .filter { it.path.endsWith(suffix) }
        .take(limit)
}

/**
 * Один импорт: находит первые [limit] файлов с расширением [extension],
 * передаёт их индексатору и показывает прогресс через [progress].
 *
 * Состояние (индексатор, прогресс, номер сбойной страницы) живёт в объекте,
 * то есть только до закрытия программы.
 */
class FileImport(
    private val client: PageClient,
    val extension: String,
    val limit: Int,
) {
    init {
        require(limit > 0) { "Лимит должен быть положительным: $limit" }
    }

    // Индексатор создаётся в начале нового импорта: у каждого объекта FileImport свой.
    private val indexer = Indexer()
    private val recorded = mutableListOf<String>()
    private val state = MutableStateFlow(ImportProgress(ImportStatus.NOT_STARTED, 0, 0))
    private var job: Job? = null

    /** Индикатор: статус, число учтённых файлов и сумма их строк. */
    val progress: StateFlow<ImportProgress> = state.asStateFlow()

    /** Пути, которые уже переданы индексатору. */
    val recordedPaths: List<String> get() = synchronized(recorded) { recorded.toList() }

    /** Запускает импорт с первой страницы. Возвращённую корутину можно отменить. */
    fun start(scope: CoroutineScope): Job {
        check(state.value.status == ImportStatus.NOT_STARTED) {
            "Импорт уже запускался. Для нового запуска используйте restart()"
        }
        return launchRun(scope, startPage = 1)
    }

    /**
     * «Продолжить» после ошибки: тот же индексатор и тот же индикатор,
     * чтение начинается со страницы, которая не загрузилась.
     */
    fun resume(scope: CoroutineScope): Job {
        val current = state.value
        check(current.status == ImportStatus.FAILED && current.failedPage != null) {
            "Продолжить можно только после ошибки загрузки, сейчас: $current"
        }
        return launchRun(scope, startPage = current.failedPage)
    }

    /** «Начать заново»: новый импорт с пустым индексатором и нулевым прогрессом. */
    fun restart(): FileImport {
        check(state.value.status in setOf(ImportStatus.FAILED, ImportStatus.CANCELLED, ImportStatus.DONE)) {
            "Начать заново можно после завершения, ошибки или отмены, сейчас: ${state.value}"
        }
        return FileImport(client, extension, limit)
    }

    /** «Стоп»: отменяет корутину текущего запуска. */
    fun cancel() {
        job?.cancel()
    }

    private fun launchRun(scope: CoroutineScope, startPage: Int): Job {
        // Статус меняется сразу, чтобы повторный start/resume до первой страницы был невозможен.
        state.value = current(ImportStatus.RUNNING)
        return scope.launch { execute(startPage) }.also { job = it }
    }

    private suspend fun execute(startPage: Int) {
        val remaining = limit - current(ImportStatus.RUNNING).files
        try {
            if (remaining > 0) {
                client.matchingFiles(extension, remaining, startPage).collect { file ->
                    indexer.record(file.path, file.lines)
                    synchronized(recorded) { recorded += file.path }
                    state.value = current(ImportStatus.RUNNING)
                }
            }
            state.value = current(ImportStatus.DONE)
        } catch (e: CancellationException) {
            // «Стоп»: фиксируем то, что уже посчитано, и передаём отмену дальше.
            state.value = current(ImportStatus.CANCELLED)
            throw e
        } catch (e: PageLoadException) {
            state.value = current(ImportStatus.FAILED, failedPage = e.page)
        }
    }

    private fun current(status: ImportStatus, failedPage: Int? = null): ImportProgress {
        // Сумму строк и число файлов берём из lab.fixed.Indexer.snapshot().
        val stats = indexer.snapshot()
        return ImportProgress(status, stats.filesByExtension.values.sum(), stats.totalLines, failedPage)
    }
}
