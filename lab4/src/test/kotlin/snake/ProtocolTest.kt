package snake

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProtocolTest {
    @Test
    fun dedupWindowBasics() {
        val w = DedupWindow()
        assertEquals(Verdict.NEW, w.classify(0))
        w.record(0, Stored(5, null))
        assertEquals(Verdict.DUPLICATE, w.classify(0))
        assertEquals(5, w.stored(0)!!.ackReceiverId)
        assertEquals(Verdict.NEW, w.classify(7), "пропуски допустимы")
        w.record(7, Stored(null, null))
        assertEquals(Verdict.NEW, w.classify(3), "внутри окна, но не виденный номер — новый")
    }

    @Test
    fun dedupWindowForgetsBelowH_minus_1023() {
        val w = DedupWindow()
        w.record(0, Stored(1, null))
        w.record(1023, Stored(1, null))
        assertEquals(Verdict.DUPLICATE, w.classify(0), "H=1023: окно 0..1023")
        w.record(1024, Stored(1, null))
        assertEquals(Verdict.TOO_OLD, w.classify(0), "H=1024: окно 1..1024, номер 0 ниже окна")
        assertEquals(Verdict.NEW, w.classify(5))
        assertNull(w.stored(0))
        w.record(5000, Stored(1, null))
        assertEquals(Verdict.TOO_OLD, w.classify(1023))
        assertEquals(Verdict.NEW, w.classify(4500))
    }

    @Test
    fun ipv4Validation() {
        assertTrue(isValidIpv4("0.0.0.0"))
        assertTrue(isValidIpv4("255.255.255.255"))
        assertTrue(isValidIpv4("10.0.20.1"))
        assertFalse(isValidIpv4("01.2.3.4"))
        assertFalse(isValidIpv4("1.2.3"))
        assertFalse(isValidIpv4("1.2.3.4.5"))
        assertFalse(isValidIpv4("256.1.1.1"))
        assertFalse(isValidIpv4("::1"))
        assertFalse(isValidIpv4("::ffff:1.2.3.4"))
        assertFalse(isValidIpv4("localhost"))
        assertFalse(isValidIpv4("1.2.3.-4"))
        assertFalse(isValidIpv4(""))
        assertFalse(isValidIpv4("١.٢.٣.٤"))
    }

    @Test
    fun utf8Truncation() {
        assertEquals("ab", truncUtf8("abc", 2))
        assertEquals("я", truncUtf8("ярлык", 3), "не режем символ пополам")
        assertTrue(utf8Len(truncUtf8("я".repeat(100), 128)) <= 128)
        assertEquals("abc", truncUtf8("abc", 10))
    }

    @Test
    fun configValidation() {
        assertNull(GameConfig(10, 10, 0, 100).validate())
        assertNull(GameConfig(100, 100, 10, 3000).validate())
        assertTrue(GameConfig(9, 10, 0, 100).validate() != null)
        assertTrue(GameConfig(10, 101, 0, 100).validate() != null)
        assertTrue(GameConfig(10, 10, 11, 100).validate() != null)
        assertTrue(GameConfig(10, 10, 0, 99).validate() != null)
        assertTrue(GameConfig(10, 10, 0, 3001).validate() != null)
    }
}
