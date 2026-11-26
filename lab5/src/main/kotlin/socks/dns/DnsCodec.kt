package socks.dns

import org.xbill.DNS.*
import java.net.InetAddress

internal object DnsCodec {
    private const val MAX_CNAME_HOPS = 8

    class Answer(val id: Int, val question: Name, val rcode: Int, val address: InetAddress?)

    fun buildQuery(name: Name, id: Int): ByteArray {
        val msg = Message.newQuery(Record.newRecord(name, Type.A, DClass.IN))
        msg.header.setID(id)
        return msg.toWire()
    }

    fun parseResponse(bytes: ByteArray): Answer? {
        val msg = try {
            Message(bytes)
        } catch (_: Exception) {
            return null
        }
        if (!msg.header.getFlag(Flags.QR.toInt())) return null
        val questions = msg.getSection(Section.QUESTION)
        if (questions.size != 1) return null
        val question = questions[0]
        if (question.type != Type.A || question.dClass != DClass.IN) return null
        return Answer(msg.header.id, question.name, msg.header.rcode, findAddress(msg, question.name))
    }

    private fun findAddress(msg: Message, start: Name): InetAddress? {
        val answers = msg.getSection(Section.ANSWER).filter { it.dClass == DClass.IN }
        val addresses = answers.filterIsInstance<ARecord>()
        val aliases = answers.filterIsInstance<CNAMERecord>()
        var current = start
        var hops = 0
        while (hops <= MAX_CNAME_HOPS) {
            val target = current
            val record = addresses.firstOrNull { it.name == target }
            if (record != null) return record.address
            val alias = aliases.firstOrNull { it.name == target } ?: return null
            current = alias.target
            hops++
        }
        return null
    }
}
