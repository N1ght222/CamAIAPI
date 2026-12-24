package com.example.camaiapi.process

import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Делит цикл по строкам между всеми ядрами. Вложенные вызовы запрещены (взаимная блокировка пула). */
object Parallel {
    val threads = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 7) // одно ядро — системе

    private val pool = Executors.newFixedThreadPool(threads) { r ->
        Thread(r, "cam-proc").apply { isDaemon = true }
    }

    /**
     * Вызывает [body](from, until) для кусков диапазона [0, n). Куски выдаются по мере
     * освобождения потоков: быстрые ядра берут больше, чем энергосберегающие.
     */
    fun forRange(n: Int, body: (Int, Int) -> Unit) {
        if (n <= 0) return
        val chunk = (n / (threads * 6)).coerceAtLeast(1)
        val next = AtomicInteger(0)
        val task = Callable<Unit> {
            while (true) {
                val from = next.getAndAdd(chunk)
                if (from >= n) break
                body(from, minOf(from + chunk, n))
            }
        }
        try {
            pool.invokeAll(List(threads) { task }).forEach { it.get() }
        } catch (e: ExecutionException) {
            throw e.cause ?: e // OutOfMemoryError должен дойти до вызывающего как есть
        }
    }
}
