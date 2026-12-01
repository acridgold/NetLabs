package snake

object Const {
    const val PROTOCOL_VERSION = 2
    const val MULTICAST_GROUP = "239.192.0.4"
    const val MULTICAST_PORT = 9193
    const val DEFAULT_SERVER_HOST = "snakes.ippolitov.me"
    const val DEFAULT_SERVER_PORT = 9193

    const val MAX_DATAGRAM = 1200
    const val MAX_PLAYERS = 6
    const val MAX_SNAKES = 4
    const val MIN_SNAKE_LEN = 2
    const val MAX_SNAKE_LEN = 32
    const val MAX_PLAYER_NAME_BYTES = 24
    const val MAX_GAME_NAME_BYTES = 32
    const val MAX_ERROR_BYTES = 128
    const val SPAWN_SQUARE = 5

    const val RETRANSMIT_MS = 100L
    const val PING_MS = 100L
    const val LINK_TIMEOUT_MS = 1000L
    const val ANNOUNCE_MS = 1000L
    const val ANNOUNCE_TTL_MS = 3000L
    const val DISCOVER_MS = 1000L
    const val CONFIG_DISCOVER_MS = 500L
    const val JOIN_DEADLINE_MS = 5000L
    const val REJOIN_SEARCH_MS = 3000L

    const val DEDUP_WINDOW = 1024
    const val MAX_PENDING_PER_PEER = 64
    const val MAX_ENDPOINT_RECORDS = 64
    const val MAX_QUEUED_DATAGRAMS = 4000

    const val ROBOT_INVITE_MS = 15_000L
}


data class GameConfig(val width: Int, val height: Int, val foodStatic: Int, val stateDelayMs: Int) {

    fun validate(): String? = when {
        width !in 10..100 -> "Ширина поля должна быть от 10 до 100 (сейчас $width)"
        height !in 10..100 -> "Высота поля должна быть от 10 до 100 (сейчас $height)"
        foodStatic !in 0..10 -> "Запас еды должен быть от 0 до 10 (сейчас $foodStatic)"
        stateDelayMs !in 100..3000 -> "Интервал хода должен быть от 100 до 3000 мс (сейчас $stateDelayMs)"
        else -> null
    }

    override fun toString() = "${width}x$height food=$foodStatic delay=${stateDelayMs}ms"
}
