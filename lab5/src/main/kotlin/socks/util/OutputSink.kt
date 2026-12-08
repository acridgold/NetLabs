package socks.util

import java.io.PrintStream
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger

internal interface OutputSink {
    /** Никогда не блокирует вызывающий поток. Возвращает число принятых байт (0 — сейчас не готов). */
    fun tryWrite(data: ByteArray, offset: Int, length: Int): Int

    /** Вызывается при остановке: дописать накопленное и вернуть состояние дескриптора. */
    fun finish() {}
}

/**
 * Запасной вариант, когда нативный приёмник недоступен: запись в PrintStream (может блокироваться)
 * выполняется в отдельном демон-потоке, а tryWrite лишь кладёт данные в ограниченную очередь.
 */
internal class ThreadedSink(private val stream: PrintStream) : OutputSink {
    private val queue = LinkedBlockingQueue<ByteArray>(QUEUE_CAPACITY)
    private val inFlight = AtomicInteger(0)

    init {
        Thread(::runWriter, "log-writer").apply { isDaemon = true }.start()
    }

    override fun tryWrite(data: ByteArray, offset: Int, length: Int): Int {
        val count = minOf(length, NativeFdSink.CHUNK)
        val chunk = data.copyOfRange(offset, offset + count)
        inFlight.incrementAndGet()
        if (queue.offer(chunk)) return count
        inFlight.decrementAndGet()
        return 0
    }

    override fun finish() {
        val deadline = System.nanoTime() + FINISH_WAIT_NS
        while (inFlight.get() > 0 && System.nanoTime() < deadline) {
            try {
                Thread.sleep(10)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun runWriter() {
        while (true) {
            val chunk = try {
                queue.take()
            } catch (_: InterruptedException) {
                return
            }
            try {
                stream.write(chunk, 0, chunk.size)
                stream.flush()
            } catch (_: Exception) {
            } finally {
                inFlight.decrementAndGet()
            }
        }
    }

    private companion object {
        const val QUEUE_CAPACITY = 256
        const val FINISH_WAIT_NS = 1_000_000_000L
    }
}

/**
 * Запись в файловый дескриптор без блокировки: на дескриптор выставляется O_NONBLOCK,
 * EAGAIN из write() трактуется как «пока не готов». Флаг относится к открытому описанию файла
 * и поэтому восстанавливается в finish().
 */
internal class NativeFdSink private constructor(
    private val fd: Int,
    private val poll: MethodHandle,
    private val write: MethodHandle,
    private val fcntl: MethodHandle,
    private val originalFlags: Int,
    private val pollFd: MemorySegment,
    private val buffer: MemorySegment,
    private val callState: MemorySegment,
    private val errnoOffset: Long,
) : OutputSink {
    override fun tryWrite(data: ByteArray, offset: Int, length: Int): Int {
        pollFd.set(ValueLayout.JAVA_INT, 0L, fd)
        pollFd.set(ValueLayout.JAVA_SHORT, 4L, POLLOUT.toShort())
        pollFd.set(ValueLayout.JAVA_SHORT, 6L, 0.toShort())
        val ready = poll.invokeWithArguments(pollFd, 1L, 0) as Int
        if (ready < 0) return length
        val revents = pollFd.get(ValueLayout.JAVA_SHORT, 6L).toInt()
        if (revents and (POLLERR or POLLHUP or POLLNVAL) != 0) return length
        if (revents and POLLOUT == 0) return 0
        val count = minOf(length, CHUNK)
        MemorySegment.copy(MemorySegment.ofArray(data), offset.toLong(), buffer, 0L, count.toLong())
        val written = write.invokeWithArguments(callState, fd, buffer, count.toLong()) as Long
        if (written >= 0) return written.toInt()
        val errno = callState.get(ValueLayout.JAVA_INT, errnoOffset)
        return if (errno == EAGAIN || errno == EINTR) 0 else length
    }

    override fun finish() {
        try {
            fcntl.invokeWithArguments(fd, F_SETFL, originalFlags)
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val CHUNK = 4096
        private const val POLLOUT = 0x0004
        private const val POLLERR = 0x0008
        private const val POLLHUP = 0x0010
        private const val POLLNVAL = 0x0020
        private const val F_GETFL = 3
        private const val F_SETFL = 4
        private const val EINTR = 4

        private val isMac = System.getProperty("os.name").lowercase().contains("mac")
        private val O_NONBLOCK = if (isMac) 0x0004 else 0x0800
        private val EAGAIN = if (isMac) 35 else 11

        fun create(fd: Int): NativeFdSink? {
            return try {
                val linker = Linker.nativeLinker()
                val lookup = linker.defaultLookup()
                val capture = Linker.Option.captureCallState("errno")
                val poll = linker.downcallHandle(
                    lookup.find("poll").orElseThrow(),
                    FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_INT,
                    ),
                )
                val write = linker.downcallHandle(
                    lookup.find("write").orElseThrow(),
                    FunctionDescriptor.of(
                        ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG,
                    ),
                    capture,
                )
                val fcntl = linker.downcallHandle(
                    lookup.find("fcntl").orElseThrow(),
                    FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT,
                    ),
                    Linker.Option.firstVariadicArg(2),
                )
                val flags = fcntl.invokeWithArguments(fd, F_GETFL, 0) as Int
                if (flags < 0) return null
                if (flags and O_NONBLOCK == 0) {
                    val rc = fcntl.invokeWithArguments(fd, F_SETFL, flags or O_NONBLOCK) as Int
                    if (rc < 0) return null
                }
                val arena = Arena.global()
                val stateLayout = Linker.Option.captureStateLayout()
                val errnoOffset = stateLayout.byteOffset(MemoryLayout.PathElement.groupElement("errno"))
                NativeFdSink(
                    fd, poll, write, fcntl, flags,
                    arena.allocate(8L, 4L),
                    arena.allocate(CHUNK.toLong(), 1L),
                    arena.allocate(stateLayout),
                    errnoOffset,
                )
            } catch (_: Throwable) {
                null
            }
        }
    }
}

internal class AsyncOutput(private val sink: OutputSink) {
    private val lines = ArrayDeque<ByteArray>()
    private var queuedBytes = 0
    private var offset = 0
    private var dropped = 0L

    fun offer(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (queuedBytes + bytes.size > QUEUE_LIMIT_BYTES) {
            dropped++
            return
        }
        if (dropped > 0) {
            val notice = "потеряно записей журнала: $dropped\n".toByteArray(Charsets.UTF_8)
            dropped = 0
            lines.addLast(notice)
            queuedBytes += notice.size
        }
        lines.addLast(bytes)
        queuedBytes += bytes.size
    }

    fun drain() {
        while (true) {
            val head = lines.firstOrNull() ?: return
            while (offset < head.size) {
                val written = sink.tryWrite(head, offset, minOf(head.size - offset, NativeFdSink.CHUNK))
                if (written <= 0) return
                offset += written
            }
            lines.removeFirst()
            queuedBytes -= head.size
            offset = 0
        }
    }

    fun finish() = sink.finish()

    fun hasPending(): Boolean = lines.isNotEmpty()

    private companion object {
        const val QUEUE_LIMIT_BYTES = 1 shl 20
    }
}
