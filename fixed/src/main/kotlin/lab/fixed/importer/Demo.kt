package lab.fixed.importer

import kotlinx.coroutines.runBlocking

/**
 * Демонстрация для README: обычный запуск и прерванные запуски.
 * Запуск: ./gradlew :fixed:run
 */
fun main() = runBlocking {
    println("== Обычный запуск: kt, лимит 3 ==")
    run {
        val client = PageClient()
        val import = FileImport(client, "kt", 3)
        val hold = client.holdOn(2)
        val job = import.start(this)
        hold.started.await()
        println("ждём страницу 2, индикатор: ${import.progress.value}")
        hold.release()
        job.join()
        println("запросы: ${client.requestedPages}")
        println("индексатор: ${import.recordedPaths}")
        println("итог: ${import.progress.value}")
    }

    println()
    println("== Сбой на странице 2, затем «Продолжить» ==")
    run {
        val client = PageClient()
        client.failOn(2)
        val import = FileImport(client, "kt", 3)
        import.start(this).join()
        println("после сбоя: ${import.progress.value}, запросы: ${client.requestedPages}")
        client.heal()
        import.resume(this).join()
        println("после «Продолжить»: ${import.progress.value}, запросы: ${client.requestedPages}")
    }

    println()
    println("== «Стоп» во время ожидания страницы 2, затем «Начать заново» ==")
    run {
        val client = PageClient()
        val hold = client.holdOn(2)
        val import = FileImport(client, "kt", 3)
        val job = import.start(this)
        hold.started.await()
        import.cancel()
        job.join()
        println("после «Стоп»: ${import.progress.value}, запросы: ${client.requestedPages}, isCancelled=${job.isCancelled}")
        client.heal()
        val again = import.restart()
        again.start(this).join()
        println("после «Начать заново»: ${again.progress.value}, запросы: ${client.requestedPages}")
    }
}
