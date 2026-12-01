package socks.dns

import org.xbill.DNS.ARecord
import org.xbill.DNS.CNAMERecord
import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Record
import org.xbill.DNS.Section
import org.xbill.DNS.Type
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DnsCodecTest {
    private val queried = Name.fromString("example.com.")
    private val ip = InetAddress.getByAddress(byteArrayOf(1, 2, 3, 4))

    private fun response(
        questionType: Int = Type.A,
        response: Boolean = true,
        vararg answers: Record,
    ): ByteArray {
        val msg = Message()
        msg.header.setID(7)
        if (response) msg.header.setFlag(Flags.QR.toInt())
        msg.addRecord(Record.newRecord(queried, questionType, DClass.IN), Section.QUESTION)
        answers.forEach { msg.addRecord(it, Section.ANSWER) }
        return msg.toWire()
    }

    @Test
    fun directARecordIsAccepted() {
        val answer = DnsCodec.parseResponse(response(answers = arrayOf(ARecord(queried, DClass.IN, 30, ip))))
        assertNotNull(answer)
        assertEquals(ip, answer.address)
        assertEquals(7, answer.id)
        assertEquals(queried, answer.question)
    }

    @Test
    fun cnameChainIsFollowed() {
        val alias = Name.fromString("alias.example.net.")
        val answer = DnsCodec.parseResponse(
            response(answers = arrayOf(CNAMERecord(queried, DClass.IN, 30, alias), ARecord(alias, DClass.IN, 30, ip))),
        )
        assertEquals(ip, answer?.address)
    }

    @Test
    fun aRecordOfUnrelatedNameIsRejected() {
        val other = Name.fromString("evil.example.org.")
        val answer = DnsCodec.parseResponse(response(answers = arrayOf(ARecord(other, DClass.IN, 30, ip))))
        assertNotNull(answer)
        assertNull(answer.address)
    }

    @Test
    fun aRecordNotOnTheCnameChainIsRejected() {
        val alias = Name.fromString("alias.example.net.")
        val other = Name.fromString("other.example.net.")
        val answer = DnsCodec.parseResponse(
            response(answers = arrayOf(CNAMERecord(queried, DClass.IN, 30, alias), ARecord(other, DClass.IN, 30, ip))),
        )
        assertNull(answer?.address)
    }

    @Test
    fun cnameLoopTerminatesWithoutAddress() {
        val a = Name.fromString("a.example.net.")
        val b = Name.fromString("b.example.net.")
        val answer = DnsCodec.parseResponse(
            response(
                answers = arrayOf(
                    CNAMERecord(queried, DClass.IN, 30, a),
                    CNAMERecord(a, DClass.IN, 30, b),
                    CNAMERecord(b, DClass.IN, 30, a),
                ),
            ),
        )
        assertNotNull(answer)
        assertNull(answer.address)
    }

    @Test
    fun responseToDifferentQuestionTypeIsIgnored() {
        val bytes = response(questionType = Type.AAAA, answers = arrayOf(ARecord(queried, DClass.IN, 30, ip)))
        assertNull(DnsCodec.parseResponse(bytes))
    }

    @Test
    fun packetWithoutResponseFlagIsIgnored() {
        val bytes = response(response = false, answers = arrayOf(ARecord(queried, DClass.IN, 30, ip)))
        assertNull(DnsCodec.parseResponse(bytes))
    }

    @Test
    fun garbageIsIgnored() {
        assertNull(DnsCodec.parseResponse(byteArrayOf(1, 2, 3)))
    }
}