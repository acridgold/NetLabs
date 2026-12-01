package snake

import me.ippolitov.fit.snakes.v2.SnakesProto
import me.ippolitov.fit.snakes.v2.SnakesProto.GameMessage
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CodecTest {
    private val cfg = GameConfig(100, 100, 10, 100)

    @Test
    fun snakeRoundTripAcrossBorder() {
        val s = Snake(1, listOf(Coord(1, 0), Coord(0, 0), Coord(9, 0), Coord(8, 0)), Dir.LEFT)
        val enc = Codec.encodeSnake(s, 10, 10)
        assertEquals(2, enc.pointsCount, "одна прямая = голова + одно смещение")
        assertEquals(-3, enc.getPoints(1).x)
        assertFalse(enc.getPoints(1).hasY(), "нулевая компонента не записывается")
        val dec = Codec.decodeSnake(enc, 10, 10)
        assertEquals(s.cells, dec.cells)
        assertEquals(Dir.LEFT, dec.direction)
    }

    @Test
    fun randomSnakesRoundTrip() {
        val rnd = Random(7)
        repeat(300) {
            val w = 10 + rnd.nextInt(20)
            val h = 10 + rnd.nextInt(20)
            val cells = ArrayList<Coord>()
            cells.add(Coord(rnd.nextInt(w), rnd.nextInt(h)))
            val len = 2 + rnd.nextInt(31)
            var guard = 0
            while (cells.size < len && guard++ < 1000) {
                val d = Dir.values()[rnd.nextInt(4)]
                val c = Coord(Math.floorMod(cells.last().x + d.dx, w), Math.floorMod(cells.last().y + d.dy, h))
                if (c !in cells) cells.add(c)
            }
            if (cells.size < 2) return@repeat
            val s = Snake(3, cells, Dir.UP)
            val dec = Codec.decodeSnake(Codec.encodeSnake(s, w, h), w, h)
            assertEquals(cells, dec.cells)
        }
    }

    private fun snakeProto(vararg pts: Pair<Int?, Int?>): SnakesProto.GameState.Snake {
        val b = SnakesProto.GameState.Snake.newBuilder().setPlayerId(1).setHeadDirection(SnakesProto.Direction.RIGHT)
        for (p in pts) {
            val c = SnakesProto.GameState.Coord.newBuilder()
            p.first?.let { c.x = it }
            p.second?.let { c.y = it }
            b.addPoints(c)
        }
        return b.build()
    }

    @Test
    fun decodeRejectsBrokenSnakes() {
        assertFailsWith<ProtocolViolation> { Codec.decodeSnake(snakeProto(5 to 5), 20, 20) }
        assertFailsWith<ProtocolViolation> { Codec.decodeSnake(snakeProto(5 to 5, null to null), 20, 20) }
        assertFailsWith<ProtocolViolation> { Codec.decodeSnake(snakeProto(5 to 5, 1 to 1), 20, 20) }
        assertFailsWith<ProtocolViolation> { Codec.decodeSnake(snakeProto(5 to 5, 32 to null), 40, 40) }
        assertFailsWith<ProtocolViolation> { Codec.decodeSnake(snakeProto(5 to 5, 12 to null), 10, 10) } // сама себя пересекает на торе
        assertFailsWith<ProtocolViolation> { Codec.decodeSnake(snakeProto(5 to 5, 2 to null, null to 2, -2 to null, null to -2), 20, 20) }
    }

    @Test
    fun decodeNormalizesCoordinates() {
        val s = Codec.decodeSnake(snakeProto(23 to -1, -1 to null), 20, 20)
        assertEquals(listOf(Coord(3, 19), Coord(2, 19)), s.cells)
    }

    @Test
    fun worstCaseStateFitsIntoDatagramLimit() {
        val w = World(GameConfig(100, 100, 10, 100), Random(1))
        val big = 2_147_483_640
        for (i in 0 until 6) {
            val role = if (i == 0) NodeRole.MASTER else if (i == 1) NodeRole.DEPUTY else NodeRole.NORMAL
            val status = if (i < 4) PlayerStatus.PLAYING else PlayerStatus.VIEWING
            w.players[big + i] = Player(big + i, "Я".repeat(12), if (i == 0) null else Endpoint("255.255.255.255", 65535), role, PlayerType.HUMAN, Int.MAX_VALUE, status)
        }
        for (k in 0 until 4) {
            val sx = 10 + 22 * k
            val cells = List(32) { i -> Coord(sx + (i + 1) / 2, 10 + i / 2) }.reversed()
            w.snakes[big + k] = Snake(big + k, cells, Dir.RIGHT)
        }
        val rnd = Random(3)
        while (w.foods.size < 14) w.foods.add(Coord(rnd.nextInt(100), 90 + rnd.nextInt(10)))
        w.stateOrder = Int.MAX_VALUE - 1
        w.nextPlayerId = big + 6
        val st = Codec.worldToState(w, big)
        val msg = Codec.newMessage(Long.MAX_VALUE - 1, "я".repeat(16), big, big + 1) { setState(GameMessage.StateMsg.newBuilder().setState(st)) }
        val size = Codec.encode(msg).size
        println("Максимальный State: $size байт (лимит ${Const.MAX_DATAGRAM})")
        assertTrue(size <= Const.MAX_DATAGRAM, "State $size Б не помещается в датаграмму")
    }

    @Test
    fun oversizedOutgoingMessageIsRejectedNotTruncated() {
        val big = GameMessage.ErrorMsg.newBuilder().setErrorMessage("x".repeat(2000)).setRequestSeq(1)
        val msg = Codec.newMessage(1, "g", null, null) { setError(big) }
        assertFailsWith<ProtocolViolation> { Codec.encode(msg) }
    }

    @Test
    fun validateStructureChecksRoles() {
        val w = World(cfg)
        w.players[1] = Player(1, "a", null, NodeRole.MASTER, PlayerType.HUMAN, 0, PlayerStatus.VIEWING)
        w.players[2] = Player(2, "b", Endpoint("1.2.3.4", 5), NodeRole.NORMAL, PlayerType.HUMAN, 0, PlayerStatus.VIEWING)
        w.nextPlayerId = 3
        Codec.validateStructure(Codec.worldToState(w, 1))
        w.players[2]!!.role = NodeRole.MASTER
        assertFailsWith<ProtocolViolation> { Codec.validateStructure(Codec.worldToState(w, 1)) }
        w.players[2]!!.role = NodeRole.NORMAL
        w.nextPlayerId = 2
        assertFailsWith<ProtocolViolation> { Codec.validateStructure(Codec.worldToState(w, 1)) }
    }

    @Test
    fun decodeWorldFillsMasterEndpointFromPacketSource() {
        val w = World(cfg)
        w.players[1] = Player(1, "a", null, NodeRole.MASTER, PlayerType.HUMAN, 0, PlayerStatus.VIEWING)
        w.players[2] = Player(2, "b", Endpoint("10.0.0.2", 4000), NodeRole.DEPUTY, PlayerType.HUMAN, 3, PlayerStatus.VIEWING)
        w.nextPlayerId = 3
        val dec = Codec.decodeWorld(Codec.worldToState(w, 1), cfg, Endpoint("10.0.0.1", 3000))
        assertEquals(Endpoint("10.0.0.1", 3000), dec.players[1]!!.endpoint)
        assertEquals(Endpoint("10.0.0.2", 4000), dec.players[2]!!.endpoint)
        assertEquals(3, dec.players[2]!!.score)
    }
}
