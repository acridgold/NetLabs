package snake

import me.ippolitov.fit.snakes.v2.SnakesProto
import java.nio.charset.StandardCharsets

typealias NodeRole = SnakesProto.NodeRole
typealias PlayerStatus = SnakesProto.PlayerStatus
typealias PlayerType = SnakesProto.PlayerType


data class Endpoint(val ip: String, val port: Int) {
    override fun toString() = "$ip:$port"
}

data class Coord(val x: Int, val y: Int)

enum class Dir(val dx: Int, val dy: Int, val proto: SnakesProto.Direction) {
    UP(0, -1, SnakesProto.Direction.UP),
    DOWN(0, 1, SnakesProto.Direction.DOWN),
    LEFT(-1, 0, SnakesProto.Direction.LEFT),
    RIGHT(1, 0, SnakesProto.Direction.RIGHT);

    val opposite: Dir
        get() = when (this) {
            UP -> DOWN
            DOWN -> UP
            LEFT -> RIGHT
            RIGHT -> LEFT
        }

    companion object {
        fun fromProto(d: SnakesProto.Direction): Dir = when (d) {
            SnakesProto.Direction.UP -> UP
            SnakesProto.Direction.DOWN -> DOWN
            SnakesProto.Direction.LEFT -> LEFT
            SnakesProto.Direction.RIGHT -> RIGHT
        }
    }
}


class Player(
    val id: Int,
    var name: String,
    var endpoint: Endpoint?,
    var role: NodeRole,
    var type: PlayerType,
    var score: Int,
    var status: PlayerStatus
) {
    fun copy(): Player = Player(id, name, endpoint, role, type, score, status)
    override fun toString() = "Player(id=$id '$name' ep=$endpoint $role $status score=$score $type)"
}

class Snake(val playerId: Int, val cells: List<Coord>, val direction: Dir) {
    val head: Coord get() = cells[0]
    val length: Int get() = cells.size
}

fun utf8Len(s: String): Int = s.toByteArray(StandardCharsets.UTF_8).size


fun truncUtf8(s: String, maxBytes: Int): String {
    if (utf8Len(s) <= maxBytes) return s
    val sb = StringBuilder()
    var bytes = 0
    var i = 0
    while (i < s.length) {
        val cp = s.codePointAt(i)
        val chars = Character.charCount(cp)
        val piece = String(Character.toChars(cp))
        val l = utf8Len(piece)
        if (bytes + l > maxBytes) break
        sb.append(piece)
        bytes += l
        i += chars
    }
    return sb.toString()
}


fun isValidIpv4(s: String): Boolean {
    if (s.length > 15 || s.isEmpty()) return false
    val parts = s.split('.')
    if (parts.size != 4) return false
    for (p in parts) {
        if (p.isEmpty() || p.length > 3) return false
        if (!p.all { it in '0'..'9' }) return false
        if (p.length > 1 && p[0] == '0') return false
        if (p.toInt() > 255) return false
    }
    return true
}

fun ipv4ToBytes(ip: String): ByteArray {
    val p = ip.split('.')
    return ByteArray(4) { p[it].toInt().toByte() }
}


class ProtocolViolation(msg: String) : Exception(msg)
