package socks.util

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong

internal object Log {
    private const val QUEUE_CAPACITY = 8192

    private class Entry(val toStderr: Boolean, val text: String)

    private val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val queue = ArrayBlockingQueue<Entry>(QUEUE_CAPACITY)
    private val dropped = AtomicLong()
    private val color = System.console()?.isTerminal == true

    init {
        val writer = Thread({ drain() }, "log-writer")
        writer.isDaemon = true
        writer.start()
        Runtime.getRuntime().addShutdownHook(Thread { flushRemaining() })
    }

    private fun ts(): String = LocalDateTime.now().format(fmt)

    private fun write(entry: Entry) {
        if (entry.toStderr) System.err.println(entry.text) else println(entry.text)
    }

    private fun drain() {
        while (true) {
            val entry = try {
                queue.take()
            } catch (_: InterruptedException) {
                return
            }
            val lost = dropped.getAndSet(0)
            if (lost > 0) System.err.println("${ts()} [WARN] потеряно записей журнала: $lost")
            write(entry)
        }
    }

    private fun flushRemaining() {
        while (true) {
            write(queue.poll() ?: return)
        }
    }

    private fun enqueue(toStderr: Boolean, text: String) {
        if (!queue.offer(Entry(toStderr, text))) dropped.incrementAndGet()
    }

    fun access(msg: String) = enqueue(false, "${ts()} $msg")

    fun info(msg: String) = enqueue(true, "${ts()} [INFO] $msg")

    fun warn(msg: String) = enqueue(true, "${ts()} [WARN] $msg")

    fun ban(uid: String, closedConnections: Int) {
        val text = "  ЧЕРТ ЗАБАНЕН: $uid  (закрыто соединений: $closedConnections)  "
        val bar = "!".repeat(text.length + 2)
        val on = if (color) "\u001B[1;97;41m" else ""
        val off = if (color) "\u001B[0m" else ""
        val t = ts()
        enqueue(false, "$t $on$bar$off\n$t $on!$text!$off\n$t $on$bar$off")
    }

    fun unban(uid: String) = access("РАЗБАНЕН: $uid")
}
