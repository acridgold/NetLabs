package snake

import me.ippolitov.fit.snakes.v2.SnakesProto.GameMessage


data class DiscoveredGame(
    val name: String,
    val master: Endpoint,
    val config: GameConfig,
    val canJoin: Boolean,
    val playerCount: Int,
    val lastSeenMs: Long
)


class Discovery {
    private val games = LinkedHashMap<Pair<String, Endpoint>, DiscoveredGame>()


    fun onAnnouncement(src: Endpoint, msg: GameMessage, now: Long): Boolean {
        var changed = false
        for (g in msg.announcement.gamesList) {
            val name = g.gameName
            if (name.isEmpty() || utf8Len(name) > Const.MAX_GAME_NAME_BYTES) {
                Log.d("Discovery", "запись с некорректным именем игры от $src пропущена")
                continue
            }
            val cfg = Codec.configFromProto(g.config)
            val err = cfg.validate()
            if (err != null) {
                Log.d("Discovery", "игра '$name' от $src с некорректным конфигом пропущена: $err")
                continue
            }
            if (g.players.playersCount > Const.MAX_PLAYERS) {
                Log.d("Discovery", "игра '$name' от $src: игроков больше ${Const.MAX_PLAYERS} — пропущена")
                continue
            }
            val key = Pair(name, src)
            val rec = DiscoveredGame(name, src, cfg, g.canJoin, g.players.playersCount, now)
            val old = games.put(key, rec)
            if (old == null) {
                Log.i(
                    "Discovery",
                    "новая игра в списке: '$name' @ $src $cfg игроков=${rec.playerCount} canJoin=${rec.canJoin}"
                )
                changed = true
            } else if (old.config != rec.config || old.canJoin != rec.canJoin || old.playerCount != rec.playerCount) {
                Log.d("Discovery", "игра '$name' @ $src обновилась: игроков=${rec.playerCount} canJoin=${rec.canJoin}")
                changed = true
            }
        }
        return changed
    }

    fun expire(now: Long): Boolean {
        var changed = false
        val it = games.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (now - e.value.lastSeenMs > Const.ANNOUNCE_TTL_MS) {
                Log.i("Discovery", "игра '${e.value.name}' @ ${e.value.master} устарела и удалена из списка")
                it.remove()
                changed = true
            }
        }
        return changed
    }

    fun snapshot(): List<DiscoveredGame> = games.values.sortedWith(compareBy({ it.name }, { it.master.toString() }))

    fun findByName(name: String): List<DiscoveredGame> = games.values.filter { it.name == name }

    fun find(name: String, master: Endpoint): DiscoveredGame? = games[Pair(name, master)]

    fun clear() {
        games.clear()
    }
}
