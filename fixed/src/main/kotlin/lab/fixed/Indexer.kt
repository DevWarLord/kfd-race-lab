package lab.fixed

data class Stats(val totalLines: Long, val filesByExtension: Map<String, Int>)

class Indexer {
    private val lock = Any()
    private var totalLines = 0L
    private val filesByExtension = mutableMapOf<String, Int>()

    fun record(path: String, lines: Int) {
        val extension = path.substringAfterLast('.')
        // Оба поля меняются под одним замком: чтение-изменение-запись totalLines и счётчика
        // расширения выполняется целиком, другой поток не может вклиниться между чтением и записью.
        synchronized(lock) {
            totalLines += lines
            filesByExtension[extension] = filesByExtension.getOrDefault(extension, 0) + 1
        }
    }

    // Снимок берётся под тем же замком: он видит все завершённые record() и согласован по двум полям.
    fun snapshot(): Stats = synchronized(lock) { Stats(totalLines, filesByExtension.toMap()) }
}
