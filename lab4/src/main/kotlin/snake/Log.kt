package snake

import java.io.File
import java.io.FileOutputStream
import java.io.PrintStream
import java.text.SimpleDateFormat
import java.util.*


object Log {
    private val order = mapOf("T" to 0, "D" to 1, "I" to 2, "W" to 3, "E" to 4)

    @Volatile
    var minLevel: Int = order[System.getProperty("snake.log.level", "T").uppercase()] ?: 0

    @Volatile
    var toConsole: Boolean = true

    private val lock = Any()
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS")
    private var file: PrintStream? = null

    fun init(path: String = System.getProperty("snake.log", "snake.log")) {
        synchronized(lock) {
            try {
                file?.close()
                file = PrintStream(FileOutputStream(File(path), true), true, "UTF-8")
            } catch (e: Exception) {
                System.err.println("Не удалось открыть лог-файл $path: $e")
                file = null
            }
        }
    }

    private fun write(level: String, tag: String, msg: String, t: Throwable?) {
        if ((order[level] ?: 0) < minLevel) return
        val sb = StringBuilder(msg.length + 64)
        synchronized(lock) {
            sb.append(fmt.format(Date())).append(' ').append(level).append(" [")
                .append(Thread.currentThread().name).append("] ").append(tag).append(": ").append(msg)
            val line = sb.toString()
            if (toConsole) println(line)
            file?.println(line)
            if (t != null) {
                if (toConsole) t.printStackTrace(System.out)
                file?.let { t.printStackTrace(it) }
            }
        }
    }

    fun t(tag: String, msg: String) = write("T", tag, msg, null)
    fun d(tag: String, msg: String) = write("D", tag, msg, null)
    fun i(tag: String, msg: String) = write("I", tag, msg, null)
    fun w(tag: String, msg: String, t: Throwable? = null) = write("W", tag, msg, t)
    fun e(tag: String, msg: String, t: Throwable? = null) = write("E", tag, msg, t)
}
