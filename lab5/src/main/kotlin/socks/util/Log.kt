package socks.util

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

internal object Log {
    private const val RETRY_MS = 100L

    private val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val color = System.console()?.isTerminal == true
    private val out = AsyncOutput(NativeFdSink.create(1) ?: ThreadedSink(System.out))
    private val err = AsyncOutput(NativeFdSink.create(2) ?: ThreadedSink(System.err))
    private var scheduler: ((Long, () -> Unit) -> Unit)? = null
    private var retryScheduled = false

    fun bind(scheduler: (Long, () -> Unit) -> Unit) {
        this.scheduler = scheduler
    }

    fun flush() {
        out.drain()
        err.drain()
    }

    /** Финальный сброс при остановке: дописывает очереди и возвращает состояние дескрипторов. */
    fun shutdown() {
        flush()
        out.finish()
        err.finish()
    }

    private fun ts(): String = LocalDateTime.now().format(fmt)

    private fun submit(target: AsyncOutput, text: String) {
        target.offer(text + "\n")
        pump()
    }

    private fun pump() {
        flush()
        if (retryScheduled || !(out.hasPending() || err.hasPending())) return
        val schedule = scheduler ?: return
        retryScheduled = true
        schedule(RETRY_MS) {
            retryScheduled = false
            pump()
        }
    }

    fun access(msg: String) = submit(out, "${ts()} $msg")

    fun info(msg: String) = submit(err, "${ts()} [INFO] $msg")

    fun warn(msg: String) = submit(err, "${ts()} [WARN] $msg")

    fun ban(uid: String, closedConnections: Int) {
        val text = "  ЧЕРТ ЗАБАНЕН: $uid  (закрыто соединений: $closedConnections)  "
        val bar = "!".repeat(text.length + 2)
        val on = if (color) "\u001B[1;97;41m" else ""
        val off = if (color) "\u001B[0m" else ""
        val t = ts()
        submit(out, "$t $on$bar$off\n$t $on!$text!$off\n$t $on$bar$off")
    }

    fun unban(uid: String) = access("РАЗБАНЕН: $uid")
}
