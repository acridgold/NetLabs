package snake

import com.google.protobuf.TextFormat
import me.ippolitov.fit.snakes.v2.SnakesProto
import me.ippolitov.fit.snakes.v2.SnakesProto.GameMessage
import me.ippolitov.fit.snakes.v2.SnakesProto.GameState


object Codec {
    // ------------------------------------------------------------ конфиг

    fun configToProto(c: GameConfig): SnakesProto.GameConfig =
        SnakesProto.GameConfig.newBuilder()
            .setWidth(c.width).setHeight(c.height).setFoodStatic(c.foodStatic).setStateDelayMs(c.stateDelayMs).build()

    fun configFromProto(p: SnakesProto.GameConfig): GameConfig =
        GameConfig(p.width, p.height, p.foodStatic, p.stateDelayMs)

    // ------------------------------------------------------------ змейка

    private fun unit(a: Int, b: Int, size: Int): Int {
        val d = b - a
        return when {
            d == 0 -> 0
            d == 1 || d == -(size - 1) -> 1
            d == -1 || d == size - 1 -> -1
            else -> throw IllegalStateException("клетки не соседние: $a -> $b (size=$size)")
        }
    }

    private fun coord(x: Int?, y: Int?): GameState.Coord {
        val b = GameState.Coord.newBuilder()
        if (x != null) b.x = x
        if (y != null) b.y = y
        return b.build()
    }


    fun encodeSnake(s: Snake, w: Int, h: Int): GameState.Snake {
        val b = GameState.Snake.newBuilder().setPlayerId(s.playerId).setHeadDirection(s.direction.proto)
        b.addPoints(coord(s.head.x, s.head.y))
        var curX = 0
        var curY = 0
        var run = 0
        fun flush() {
            if (run > 0) b.addPoints(coord(if (curX != 0) curX * run else null, if (curY != 0) curY * run else null))
        }
        for (i in 0 until s.cells.size - 1) {
            val a = s.cells[i]
            val c = s.cells[i + 1]
            val ux = unit(a.x, c.x, w)
            val uy = unit(a.y, c.y, h)
            check((ux == 0) != (uy == 0)) { "шаг змейки должен быть осевым: $a -> $c" }
            if (run > 0 && ux == curX && uy == curY) {
                run++
            } else {
                flush()
                curX = ux; curY = uy; run = 1
            }
        }
        flush()
        return b.build()
    }


    fun decodeSnake(p: GameState.Snake, w: Int, h: Int): Snake {
        if (p.pointsCount < 2) throw ProtocolViolation("у змейки игрока ${p.playerId} меньше двух ключевых точек")
        val first = p.getPoints(0)
        var cx = Math.floorMod(first.x, w)
        var cy = Math.floorMod(first.y, h)
        val cells = ArrayList<Coord>()
        cells.add(Coord(cx, cy))
        for (i in 1 until p.pointsCount) {
            val off = p.getPoints(i)
            val ox = off.x
            val oy = off.y
            if ((ox == 0) == (oy == 0)) throw ProtocolViolation("смещение змейки ${p.playerId} должно быть ненулевым и осевым: ($ox,$oy)")
            val steps = Math.abs(ox.toLong()) + Math.abs(oy.toLong())
            if (steps > Const.MAX_SNAKE_LEN - 1) throw ProtocolViolation("слишком длинная змейка ${p.playerId}: смещение $steps")
            val sx = Integer.signum(ox)
            val sy = Integer.signum(oy)
            repeat(steps.toInt()) {
                cx = Math.floorMod(cx + sx, w)
                cy = Math.floorMod(cy + sy, h)
                cells.add(Coord(cx, cy))
            }
            if (cells.size > Const.MAX_SNAKE_LEN) throw ProtocolViolation("длина змейки ${p.playerId} больше 32")
        }
        if (cells.size < Const.MIN_SNAKE_LEN) throw ProtocolViolation("длина змейки ${p.playerId} меньше 2")
        if (cells.toSet().size != cells.size) throw ProtocolViolation("змейка ${p.playerId} пересекает сама себя")
        val dir = Dir.fromProto(p.headDirection)
        return Snake(p.playerId, cells, dir)
    }

    // ------------------------------------------------------------ игроки и состояние

    fun playerToProto(p: Player, omitEndpoint: Boolean): SnakesProto.GamePlayer {
        val b = SnakesProto.GamePlayer.newBuilder()
            .setName(p.name).setId(p.id).setRole(p.role).setType(p.type).setScore(p.score).setStatus(p.status)
        val ep = p.endpoint
        if (!omitEndpoint && ep != null) b.setIpAddress(ep.ip).setPort(ep.port)
        return b.build()
    }

    fun playersToProto(world: World, senderId: Int): SnakesProto.GamePlayers {
        val b = SnakesProto.GamePlayers.newBuilder()
        for (p in world.players.values.sortedBy { it.id }) b.addPlayers(playerToProto(p, p.id == senderId))
        return b.build()
    }

    fun worldToState(world: World, senderId: Int): GameState {
        val b = GameState.newBuilder().setStateOrder(world.stateOrder).setNextPlayerId(world.nextPlayerId)
        for (s in world.snakes.values.sortedBy { it.playerId }) b.addSnakes(encodeSnake(s, world.width, world.height))
        for (f in world.foods) b.addFoods(coord(f.x, f.y))
        b.setPlayers(playersToProto(world, senderId))
        return b.build()
    }

    fun announcementOf(world: World, gameName: String, senderId: Int): SnakesProto.GameAnnouncement {
        val canJoin = world.players.size < Const.MAX_PLAYERS &&
                world.nextPlayerId < Int.MAX_VALUE && world.canSpawn()
        return SnakesProto.GameAnnouncement.newBuilder()
            .setPlayers(playersToProto(world, senderId))
            .setConfig(configToProto(world.config))
            .setCanJoin(canJoin)
            .setGameName(gameName)
            .build()
    }


    fun validateStructure(state: GameState) {
        if (state.stateOrder < 0) throw ProtocolViolation("state_order < 0")
        val players = state.players.playersList
        if (players.isEmpty()) throw ProtocolViolation("пустой список игроков")
        if (players.size > Const.MAX_PLAYERS) throw ProtocolViolation("игроков больше ${Const.MAX_PLAYERS}")
        val ids = HashSet<Int>()
        var masters = 0
        var deputies = 0
        for (p in players) {
            if (p.id <= 0) throw ProtocolViolation("неположительный id ${p.id}")
            if (!ids.add(p.id)) throw ProtocolViolation("повторяющийся id ${p.id}")
            if (p.name.isEmpty() || utf8Len(p.name) > Const.MAX_PLAYER_NAME_BYTES) throw ProtocolViolation("некорректное имя игрока ${p.id}")
            if (p.score < 0) throw ProtocolViolation("отрицательные очки у ${p.id}")
            when (p.role) {
                NodeRole.MASTER -> masters++
                NodeRole.DEPUTY -> deputies++
                else -> {}
            }
            if (p.hasIpAddress() != p.hasPort()) throw ProtocolViolation("адрес и порт игрока ${p.id} заданы не полностью")
            if (p.hasIpAddress()) {
                if (!isValidIpv4(p.ipAddress)) throw ProtocolViolation("некорректный IPv4 '${p.ipAddress}' у игрока ${p.id}")
                if (p.port !in 1..65535) throw ProtocolViolation("некорректный порт ${p.port} у игрока ${p.id}")
            }
        }
        if (masters != 1) throw ProtocolViolation("в состоянии должно быть ровно одно MASTER, а их $masters")
        if (deputies > 1) throw ProtocolViolation("в состоянии больше одного DEPUTY")
        if (state.snakesCount > Const.MAX_SNAKES) throw ProtocolViolation("змеек больше ${Const.MAX_SNAKES}")
        if (state.nextPlayerId <= (ids.maxOrNull() ?: 0)) throw ProtocolViolation("next_player_id не выше выданных id")
        if (state.foodsCount > 10 + Const.MAX_SNAKES) throw ProtocolViolation("еды больше 14")
    }


    fun decodeWorld(state: GameState, config: GameConfig, masterEndpoint: Endpoint): World {
        validateStructure(state)
        val world = World(config)
        world.stateOrder = state.stateOrder
        world.nextPlayerId = state.nextPlayerId
        for (p in state.players.playersList) {
            val ep = if (p.role == NodeRole.MASTER) masterEndpoint
            else if (p.hasIpAddress()) Endpoint(p.ipAddress, p.port) else null
            world.players[p.id] = Player(p.id, p.name, ep, p.role, p.type, p.score, p.status)
        }
        val occupied = HashSet<Coord>()
        for (sp in state.snakesList) {
            val owner =
                world.players[sp.playerId] ?: throw ProtocolViolation("змейка неизвестного игрока ${sp.playerId}")
            if (owner.status != PlayerStatus.PLAYING) throw ProtocolViolation("у наблюдателя ${owner.id} есть змейка")
            if (sp.playerId in world.snakes) throw ProtocolViolation("две змейки у игрока ${sp.playerId}")
            val snake = decodeSnake(sp, config.width, config.height)
            for (c in snake.cells) if (!occupied.add(c)) throw ProtocolViolation("змейки пересекаются в клетке $c")
            if (world.isUTurn(snake, snake.direction)) {
                Log.w("Codec", "направление головы змейки ${sp.playerId} указывает в шею — принимаем как есть")
            }
            world.snakes[sp.playerId] = snake
        }
        for (p in world.players.values) {
            if (p.status == PlayerStatus.PLAYING && p.id !in world.snakes) throw ProtocolViolation("у играющего ${p.id} нет змейки")
        }
        for (fp in state.foodsList) {
            if (fp.x !in 0 until config.width || fp.y !in 0 until config.height) throw ProtocolViolation("еда вне поля: (${fp.x},${fp.y})")
            val c = Coord(fp.x, fp.y)
            if (!world.foods.add(c)) throw ProtocolViolation("две единицы еды в клетке $c")
            if (c in occupied) throw ProtocolViolation("еда в клетке змейки $c")
        }
        return world
    }

    // ------------------------------------------------------------ сообщения

    fun newMessage(
        seq: Long, game: String?, senderId: Int?, receiverId: Int?, fill: GameMessage.Builder.() -> Unit
    ): GameMessage {
        val b = GameMessage.newBuilder().setMsgSeq(seq).setProtocolVersion(Const.PROTOCOL_VERSION)
        if (game != null) b.gameName = game
        if (senderId != null) b.senderId = senderId
        if (receiverId != null) b.receiverId = receiverId
        b.fill()
        return b.build()
    }


    fun encode(msg: GameMessage): ByteArray {
        val bytes = msg.toByteArray()
        if (bytes.size > Const.MAX_DATAGRAM) {
            throw ProtocolViolation("исходящее сообщение ${msg.typeCase} занимает ${bytes.size} байт > ${Const.MAX_DATAGRAM}")
        }
        return bytes
    }

    fun full(msg: GameMessage): String = TextFormat.printer().shortDebugString(msg)


    fun brief(m: GameMessage): String {
        val sb = StringBuilder()
        sb.append(m.typeCase).append(" seq=").append(m.msgSeq)
        if (m.hasSenderId()) sb.append(" from#").append(m.senderId)
        if (m.hasReceiverId()) sb.append(" to#").append(m.receiverId)
        if (m.hasGameName()) sb.append(" game='").append(m.gameName).append('\'')
        when (m.typeCase) {
            GameMessage.TypeCase.STEER -> sb.append(" dir=").append(m.steer.direction)
            GameMessage.TypeCase.STATE -> sb.append(" order=").append(m.state.state.stateOrder)
                .append(" players=").append(m.state.state.players.playersCount)
                .append(" snakes=").append(m.state.state.snakesCount)
                .append(" foods=").append(m.state.state.foodsCount)

            GameMessage.TypeCase.JOIN -> sb.append(" name='").append(m.join.playerName).append("' status=")
                .append(m.join.requestedStatus)

            GameMessage.TypeCase.ERROR -> sb.append(" req=").append(m.error.requestSeq).append(" '")
                .append(m.error.errorMessage).append('\'')

            GameMessage.TypeCase.NODE_ROLE_CHANGE -> sb.append(" senderRole=")
                .append(if (m.nodeRoleChange.hasSenderRole()) m.nodeRoleChange.senderRole else "-")
                .append(" receiverRole=")
                .append(if (m.nodeRoleChange.hasReceiverRole()) m.nodeRoleChange.receiverRole else "-")
                .append(" order=").append(m.nodeRoleChange.stateOrder)

            GameMessage.TypeCase.PLAYER_STATUS_CHANGE -> sb.append(" status=").append(m.playerStatusChange.status)
            GameMessage.TypeCase.ANNOUNCEMENT -> sb.append(" games=").append(m.announcement.gamesCount)
            else -> {}
        }
        return sb.toString()
    }
}
