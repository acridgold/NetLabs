package socks.util

import java.io.PrintStream
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle

internal interface OutputSink {
    fun tryWrite(data: ByteArray, offset: Int, length: Int): Int
}

internal class StreamSink(private val stream: PrintStream) : OutputSink {
    override fun tryWrite(data: ByteArray, offset: Int, length: Int): Int {
        stream.write(data, offset, length)
        stream.flush()
        return length
    }
}

internal class NativeFdSink private constructor(
    private val fd: Int,
    private val poll: MethodHandle,
    private val write: MethodHandle,
    private val pollFd: MemorySegment,
    private val buffer: MemorySegment,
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
        val written = write.invokeWithArguments(fd, buffer, count.toLong()) as Long
        return if (written < 0) length else written.toInt()
    }

    companion object {
        const val CHUNK = 4096
        private const val POLLOUT = 0x0004
        private const val POLLERR = 0x0008
        private const val POLLHUP = 0x0010
        private const val POLLNVAL = 0x0020

        fun create(fd: Int): NativeFdSink? {
            return try {
                val linker = Linker.nativeLinker()
                val lookup = linker.defaultLookup()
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
                )
                val arena = Arena.global()
                NativeFdSink(fd, poll, write, arena.allocate(8L, 4L), arena.allocate(CHUNK.toLong(), 1L))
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

    fun hasPending(): Boolean = lines.isNotEmpty()

    private companion object {
        const val QUEUE_LIMIT_BYTES = 1 shl 20
    }
}
