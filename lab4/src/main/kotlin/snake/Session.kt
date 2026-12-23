package snake

import me.ippolitov.fit.snakes.v2.SnakesProto
import me.ippolitov.fit.snakes.v2.SnakesProto.GameMessage
import me.ippolitov.fit.snakes.v2.SnakesProto.GameMessage.TypeCase

class SessionEnv(
    val comms: Comms,
    val tx: Transport,
    val clock: () -> Long,
    val discovery: Discovery,
    val serverEndpoint: () -> Endpoint?,
    val publish: (GameView) -> Unit,
    val message: (String, Boolean) -> Unit
)

private const val CHEAT_FIELD = 100

private class Fatal(msg: String) : Exception(msg)

private class BufferedState(val src: Endpoint, val state: SnakesProto.GameState)

class Session(private val env: SessionEnv, val gameName: String, val playerName: String) {
    enum class Phase { CONNECTING, ACTIVE, LEAVING, DONE }

    private val tag = "Session"
    private val comms = env.comms
    private fun now() = env.clock()

    var phase = Phase.CONNECTING
        private set
    var endReason: String? = null
        private set
    val finished: Boolean get() = phase == Phase.DONE

    private var role = NodeRole.NORMAL
    private var selfId = 0
    private var config: GameConfig? = null
    private var world: World? = null

    // ---- ведущий
    private val steerDir = HashMap<Int, Dir>()
    private val steerSeq = HashMap<Int, Long>()
    private val statusSeq = HashMap<Int, Long>()
    private var nextTurnAt = 0L
    private var nextAnnounceAt = 0L
    private var robotInviteUntil = 0L
    private var nextDeputyCheckAt = 0L

    // ---- не ведущий
    private var master: Endpoint? = null
    private var masterId = 0
    private var joinSeq = -1L
    private var ackReceived = false
    private var tentativeId = 0
    private var attemptStart = 0L
    private var recovering = false
    private var recoverStart = 0L
    private var readyAt = 0L
    private var nextConfigDiscover = 0L
    private var buffered: BufferedState? = null
    private var switchUnconfirmed = false
    private var statusWaiting: PlayerStatus? = null
    private var statusAcked = false
    private var statusReqSeq = -1L
    private var lastSteerSent: Dir? = null
    private var lastSteerOrder = -1
    private val localIps: Set<String> by lazy { localIpv4Addresses() }

    // ---- автопилот
    private var autopilot = false
    private var cheatMode = false
    private var autopilotMode = AutopilotMode.EAT
    private val autoMemory = AutopilotMemory()
    private var nextAutoRespawnAt = 0L
    private var statusReqSilent = false

    // ---- выход
    private var leaveDeadline = 0L
    private var handoverDeputy: Player? = null
    private var handoverStateSeq = -1L
    private var handoverRoleSeq = -1L

    // ====================================================================== служебное

    private inline fun guard(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Fatal) {
            Log.e(tag, "фатально ($what): ${e.message}")
            finish(e.message ?: "ошибка")
        } catch (e: SeqExhausted) {
            Log.e(tag, "исчерпан msg_seq ($what)")
            finish("Исчерпан счётчик сообщений — игра завершена")
        } catch (e: ProtocolViolation) {
            Log.e(tag, "ошибка протокола при отправке ($what): ${e.message}")
            finish("Ошибка протокола: ${e.message}")
        } catch (e: Exception) {
            Log.e(tag, "необработанная ошибка ($what)", e)
            finish("Внутренняя ошибка: $e")
        }
    }

    private fun finish(reason: String?) {
        if (phase == Phase.DONE) return
        Log.i(tag, "сессия '$gameName' завершена: ${reason ?: "штатно"}")
        endReason = reason
        phase = Phase.DONE
    }

    private fun publishView() {
        val w = world
        val phaseText = when (phase) {
            Phase.CONNECTING -> "Подключение…"
            Phase.ACTIVE -> "Игра идёт"
            Phase.LEAVING -> "Выход…"
            Phase.DONE -> "Завершено"
        }
        if (w == null) {
            env.publish(
                GameView(
                    gameName,
                    phaseText,
                    false,
                    config,
                    selfId,
                    null,
                    null,
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    0,
                    0,
                    false,
                    false,
                    false,
                    autopilot,
                    cheatMode,
                    autopilotMode
                )
            )
            return
        }
        val me = w.players[selfId]
        val players = w.players.values.sortedBy { it.id }.map {
            PlayerView(
                it.id,
                it.name,
                it.role,
                it.status,
                it.score,
                it.type,
                it.id == selfId,
                w.snakes[it.id]?.length ?: 0
            )
        }
        val snakes = w.snakes.values.map { SnakeView(it.playerId, it.cells, it.playerId == selfId, it.direction) }
        env.publish(
            GameView(
                gameName,
                phaseText,
                phase == Phase.ACTIVE,
                w.config,
                selfId,
                me?.role,
                me?.status,
                players,
                snakes,
                ArrayList(w.foods),
                w.stateOrder,
                w.foodTarget(),
                statusWaiting != null,
                role == NodeRole.MASTER && phase == Phase.ACTIVE,
                role == NodeRole.MASTER && now() < robotInviteUntil,
                autopilot,
                cheatMode,
                autopilotMode
            )
        )
    }

    private fun members(): List<Player> {
        val w = world ?: return emptyList()
        return w.players.values.filter { it.id != selfId && it.endpoint != null }.toList()
    }

    private fun memberAt(ep: Endpoint): Player? = members().firstOrNull { it.endpoint == ep }

    private fun bumpOrder(w: World) {
        if (w.stateOrder == Int.MAX_VALUE) throw Fatal("Исчерпан диапазон state_order — игра завершена")
        w.stateOrder++
    }

    // ====================================================================== запуск

    fun startAsMaster(cfg: GameConfig) {
        guard("startAsMaster") {
            config = cfg
            comms.gameName = gameName
            val w = World(cfg)
            selfId = 1
            comms.selfId = 1
            w.nextPlayerId = 2
            w.players[1] = Player(1, playerName, null, NodeRole.MASTER, PlayerType.HUMAN, 0, PlayerStatus.PLAYING)
            val sp = w.findSpawn() ?: throw Fatal("Не удалось разместить змейку создателя")
            w.placeSnake(1, sp)
            w.refillFood()
            world = w
            role = NodeRole.MASTER
            phase = Phase.ACTIVE
            val t = now()
            nextTurnAt = t + cfg.stateDelayMs
            nextAnnounceAt = t
            Log.i(
                tag,
                "создана игра '$gameName' ($cfg) создателем '$playerName' id=1; игровой порт :${env.tx.localPort}; змейка: ${w.snakes[1]!!.cells}; ${w.describe()}"
            )
            publishView()
        }
    }

    fun startJoin(target: Endpoint, status: PlayerStatus, cfg: GameConfig?) {
        guard("startJoin") {
            comms.gameName = gameName
            master = target
            config = cfg
            attemptStart = now()
            Log.i(
                tag,
                "присоединяемся к '$gameName' @ $target как $status; конфиг ${cfg ?: "неизвестен (будет получен из Announcement)"}"
            )
            joinSeq = comms.sendReliable(target, Kind.JOIN, ids = false) {
                setJoin(
                    GameMessage.JoinMsg.newBuilder().setPlayerType(PlayerType.HUMAN)
                        .setPlayerName(playerName).setGameName(gameName).setRequestedStatus(status)
                )
            }
            publishView()
        }
    }

    // ====================================================================== входящие

    fun onDatagram(src: Endpoint, msg: GameMessage) {
        guard("onDatagram") {
            if (phase == Phase.DONE) return@guard
            if (!msg.hasGameName() || msg.gameName != gameName) {
                Log.d(tag, "игнор: чужая игра '${msg.gameName}' от $src (${Codec.brief(msg)})")
                return@guard
            }
            when {
                phase == Phase.LEAVING -> {
                    if (msg.typeCase == TypeCase.ACK) onAck(src, msg)
                    else Log.t(tag, "выходим — сообщение ${msg.typeCase} от $src не обрабатывается")
                }

                role == NodeRole.MASTER -> masterOnMessage(src, msg)
                else -> clientOnMessage(src, msg)
            }
        }
    }

    fun onDiscover(src: Endpoint) {
        guard("onDiscover") {
            if (role != NodeRole.MASTER || phase != Phase.ACTIVE) return@guard
            val w = world ?: return@guard
            Log.d(tag, "Discover от $src — отвечаем unicast-анонсом")
            sendAnnouncement(src, w)
        }
    }

    fun onAnnouncement(src: Endpoint, msg: GameMessage) {
        guard("onAnnouncement") {
            if (phase != Phase.CONNECTING || config != null || role == NodeRole.MASTER) return@guard
            if (src != master) return@guard
            val g = msg.announcement.gamesList.firstOrNull { it.gameName == gameName } ?: return@guard
            val cfg = Codec.configFromProto(g.config)
            val err = cfg.validate()
            if (err != null) {
                Log.w(tag, "конфиг игры в Announcement некорректен: $err")
                return@guard
            }
            config = cfg
            Log.i(tag, "получен конфиг игры '$gameName' от $src: $cfg")
            if (ackReceived) {
                readyAt = now()
                tryApplyBuffered()
            }
        }
    }

    // ====================================================================== ACK (общий)

    private fun onAck(src: Endpoint, msg: GameMessage) {
        val seq = msg.msgSeq
        val p = comms.pendingOf(src, seq)
        if (p == null) {
            Log.d(tag, "несопоставленный ACK seq=$seq от $src — игнор")
            return
        }
        if (role == NodeRole.MASTER) {
            val m = memberAt(src)
            if (m != null && msg.hasSenderId() && msg.senderId != m.id) {
                Log.w(tag, "ACK seq=$seq от $src с чужим sender_id=${msg.senderId} (ожидали ${m.id}) — игнор")
                return
            }
        } else if (selfId != 0 && msg.hasReceiverId() && msg.receiverId != selfId) {
            Log.w(tag, "ACK seq=$seq с чужим receiver_id=${msg.receiverId} — игнор")
            return
        }
        if (p.kind == Kind.JOIN && !acceptJoinAck(src, msg)) return
        comms.removePending(src, seq)
        comms.touchRecv(src)
        Log.d(tag, "ACK seq=$seq (${p.kind}) от $src принят")
        when (p.kind) {
            Kind.STATUS -> if (seq == statusReqSeq) statusAcked = true
            Kind.LEAVE -> if (phase == Phase.LEAVING) finish(null)
            Kind.STATE -> if (phase == Phase.LEAVING && role == NodeRole.MASTER && seq == handoverStateSeq) handoverSendRole()
            Kind.ROLE -> if (phase == Phase.LEAVING && role == NodeRole.MASTER && seq == handoverRoleSeq) {
                Log.i(tag, "заместитель принял управление — выходим")
                finish(null)
            }

            else -> {}
        }
    }

    // ====================================================================== ВЕДУЩИЙ

    private fun masterOnMessage(src: Endpoint, msg: GameMessage) {
        when (msg.typeCase) {
            TypeCase.JOIN -> masterOnJoin(src, msg)
            TypeCase.ACK -> onAck(src, msg)
            TypeCase.PING, TypeCase.STEER, TypeCase.PLAYER_STATUS_CHANGE, TypeCase.LEAVE -> masterOnMember(src, msg)
            else -> Log.d(tag, "ведущий игнорирует ${msg.typeCase} от $src")
        }
    }

    private fun refuseJoin(src: Endpoint, seq: Long, rec: EndpointRecord, text: String) {
        Log.i(tag, "отказ в Join от $src (seq=$seq): $text")
        val errText = truncUtf8(text, Const.MAX_ERROR_BYTES)
        val errSeq = comms.sendReliable(src, Kind.ERROR, ids = true, expireAfterMs = Const.LINK_TIMEOUT_MS) {
            setError(GameMessage.ErrorMsg.newBuilder().setErrorMessage(errText).setRequestSeq(seq))
        }
        val bytes = comms.pendingOf(src, errSeq)?.bytes
        rec.window.record(seq, Stored(null, bytes))
    }

    private fun masterOnJoin(src: Endpoint, msg: GameMessage) {
        val w = world ?: return
        val seq = msg.msgSeq
        Log.i(tag, "получен JOIN от $src (seq=$seq, игрок '${msg.join.playerName}')")
        if (seq < 0) {
            Log.w(tag, "Join с отрицательным seq от $src — игнор")
            return
        }
        val existing = comms.record(gameName, src)
        if (existing != null) {
            when (existing.window.classify(seq)) {
                Verdict.DUPLICATE -> {
                    Log.d(tag, "дубликат Join seq=$seq от $src — повторяем прежний ответ, операция не выполняется")
                    existing.window.stored(seq)?.let { comms.resendStored(src, seq, it) }
                    memberAt(src)?.let { comms.touchRecv(src) }
                    return
                }

                Verdict.TOO_OLD -> {
                    Log.d(tag, "Join seq=$seq от $src ниже окна дедупликации — игнор")
                    return
                }

                Verdict.NEW -> {}
            }
        }
        val j = msg.join
        if (j.gameName != gameName) {
            Log.w(tag, "Join: game_name в JoinMsg '${j.gameName}' не совпадает с оболочкой '$gameName' — игнор")
            return
        }
        val rec = comms.recordOrCreate(gameName, src) ?: return
        if (j.playerName.isEmpty()) return refuseJoin(src, seq, rec, "Имя игрока не может быть пустым")
        if (utf8Len(j.playerName) > Const.MAX_PLAYER_NAME_BYTES) return refuseJoin(
            src,
            seq,
            rec,
            "Имя игрока длиннее 24 байт"
        )
        val already = memberAt(src)
        if (already != null) {
            Log.i(
                tag,
                "Join от уже подключённого $src: возвращаем существующий id=${already.id}, новая змейка не создаётся"
            )
            rec.window.record(seq, Stored(already.id, null))
            rec.knownId = already.id
            comms.sendAck(src, seq, already.id)
            comms.touchRecv(src)
            sendCurrentState(already)
            return
        }
        if (w.players.size >= Const.MAX_PLAYERS) return refuseJoin(
            src,
            seq,
            rec,
            "В игре уже максимальное число участников (6)"
        )
        if (w.nextPlayerId == Int.MAX_VALUE) return refuseJoin(
            src,
            seq,
            rec,
            "Исчерпан диапазон идентификаторов игроков"
        )
        var spawn: Spawn? = null
        if (j.requestedStatus == PlayerStatus.PLAYING) {
            spawn = w.findSpawn()
            if (spawn == null) {
                val why =
                    if (w.snakes.size >= Const.MAX_SNAKES) "В игре уже четыре змейки" else "Нет свободного места на поле для новой змейки"
                return refuseJoin(src, seq, rec, why)
            }
        }
        val id = w.nextPlayerId++
        val p = Player(id, j.playerName, src, NodeRole.NORMAL, j.playerType, 0, j.requestedStatus)
        w.players[id] = p
        if (spawn != null) w.placeSnake(id, spawn)
        rec.knownId = id
        rec.window.record(seq, Stored(id, null))
        val peer = comms.peer(src)
        peer.id = id
        peer.linkActive = true
        peer.lastRecv = now()
        Log.i(tag, "принят участник #$id '${p.name}' @ $src статус=${p.status} тип=${p.type}")
        comms.sendAck(src, seq, id)
        commitChange("присоединился '${p.name}' #$id (${p.status})")
    }

    /**
     * Участник мог сменить IP-адрес отправителя (несколько интерфейсов/адресов у одной машины),
     * но порт сокета остаётся тем же. Узнаём его по sender_id + порту и перепривязываем endpoint.
     */
    private fun rebindMember(src: Endpoint, msg: GameMessage): Player? {
        val w = world ?: return null
        if (!msg.hasSenderId()) return null
        val p = w.players[msg.senderId] ?: return null
        if (p.id == selfId) return null
        val old = p.endpoint ?: return null
        if (old == src) return p
        if (old.port != src.port) return null
        Log.w(tag, "участник #${p.id} '${p.name}' теперь пишет с адреса $src (раньше $old) — перепривязываем")
        comms.movePending(old, src, p.id)
        comms.dropPeer(old)
        p.endpoint = src
        val peer = comms.peer(src)
        peer.id = p.id
        peer.linkActive = true
        peer.lastRecv = now()
        comms.recordOrCreate(gameName, src)?.knownId = p.id
        return p
    }

    private fun masterOnMember(src: Endpoint, msg: GameMessage) {
        val w = world ?: return
        val seq = msg.msgSeq
        if (seq < 0) {
            Log.w(tag, "${msg.typeCase} с отрицательным seq от $src — игнор")
            return
        }
        val m = memberAt(src) ?: rebindMember(src, msg)
        if (m == null) {
            Log.d(tag, "${msg.typeCase} от неизвестного endpoint $src — игнор")
            return
        }
        val rec = comms.record(gameName, src)
            ?: comms.recordOrCreate(gameName, src)?.also { it.knownId = m.id }
        if (rec == null) {
            Log.d(tag, "${msg.typeCase} от $src: нет места под запись дедупликации — игнор")
            return
        }
        when (rec.window.classify(seq)) {
            Verdict.DUPLICATE -> {
                if (rec.knownId == null || !msg.hasSenderId() || msg.senderId != rec.knownId) {
                    Log.w(tag, "дубликат seq=$seq от $src с неверным sender_id — игнор")
                    return
                }
                Log.d(
                    tag,
                    "дубликат ${msg.typeCase} seq=$seq от $src — повторяем прежний ответ, операция не выполняется"
                )
                rec.window.stored(seq)?.let { comms.resendStored(src, seq, it) }
                comms.touchRecv(src)
                return
            }

            Verdict.TOO_OLD -> {
                Log.d(tag, "${msg.typeCase} seq=$seq от $src ниже окна дедупликации — игнор без ответа")
                return
            }

            Verdict.NEW -> {}
        }
        if (!msg.hasSenderId() || msg.senderId != m.id) {
            Log.w(
                tag,
                "${msg.typeCase} от $src: sender_id=${if (msg.hasSenderId()) msg.senderId else "нет"}, ожидался ${m.id} — игнор"
            )
            return
        }
        if (!msg.hasReceiverId() || msg.receiverId != selfId) {
            Log.w(
                tag,
                "${msg.typeCase} от $src: receiver_id=${if (msg.hasReceiverId()) msg.receiverId else "нет"}, ожидался $selfId — игнор"
            )
            return
        }
        comms.touchRecv(src)
        fun ack() {
            rec.window.record(seq, Stored(m.id, null))
            comms.sendAck(src, seq, m.id)
        }
        when (msg.typeCase) {
            TypeCase.PING -> {
                Log.t(tag, "Ping от #${m.id}")
                ack()
            }

            TypeCase.STEER -> {
                ack()
                if (msg.steer.unknownFields.hasField(CHEAT_FIELD)) {
                    Log.w(tag, "ЧИТ: #${m.id} '${m.name}' запросил разворот хвост↔голова у всех остальных змеек")
                    masterApplyCheat(m.id)
                    return
                }
                val s = w.snakes[m.id]
                if (m.status != PlayerStatus.PLAYING || s == null) {
                    Log.d(tag, "Steer от #${m.id}, у которого нет змейки — подтверждён и проигнорирован")
                    return
                }
                val d = Dir.fromProto(msg.steer.direction)
                if (w.isUTurn(s, d)) {
                    Log.d(tag, "Steer $d от #${m.id}: разворот в шею — недопустим, прежняя команда сохраняется")
                    return
                }
                val last = steerSeq[m.id] ?: -1L
                if (seq > last) {
                    steerSeq[m.id] = seq
                    steerDir[m.id] = d
                    Log.d(tag, "Steer #${m.id}: направление $d принято (seq=$seq)")
                } else {
                    Log.d(
                        tag,
                        "Steer #${m.id} seq=$seq устарел (последний применённый $last) — подтверждён без применения"
                    )
                }
            }

            TypeCase.PLAYER_STATUS_CHANGE -> masterOnStatusChange(src, seq, m, rec, msg.playerStatusChange.status)
            TypeCase.LEAVE -> {
                Log.i(tag, "Leave от #${m.id} '${m.name}'")
                ack()
                removeMember(m, "вышел из игры")
                commitChange("вышел '${m.name}' #${m.id}")
            }

            else -> {}
        }
    }

    private fun masterOnStatusChange(src: Endpoint, seq: Long, m: Player, rec: EndpointRecord, req: PlayerStatus) {
        val w = world ?: return
        val last = statusSeq[m.id] ?: -1L
        if (seq < last) {
            Log.d(tag, "PlayerStatusChange seq=$seq от #${m.id} устарел (последний $last) — подтверждён без применения")
            rec.window.record(seq, Stored(m.id, null))
            comms.sendAck(src, seq, m.id)
            return
        }
        statusSeq[m.id] = seq
        if (req == m.status) {
            Log.i(
                tag,
                "#${m.id} запросил текущий статус $req — подтверждаем, шлём актуальное состояние без смены state_order"
            )
            rec.window.record(seq, Stored(m.id, null))
            comms.sendAck(src, seq, m.id)
            sendCurrentState(m)
            return
        }
        if (req == PlayerStatus.VIEWING) {
            w.removeSnake(m.id)
            steerDir.remove(m.id)
            m.status = PlayerStatus.VIEWING
            rec.window.record(seq, Stored(m.id, null))
            comms.sendAck(src, seq, m.id)
            commitChange("#${m.id} '${m.name}' перешёл к просмотру")
            return
        }
        val spawn = w.findSpawn()
        if (spawn == null) {
            val why =
                if (w.snakes.size >= Const.MAX_SNAKES) "Уже играют четыре змейки" else "Нет свободного места на поле для змейки"
            Log.i(tag, "#${m.id} не может вернуться к игре: $why")
            val errSeq = comms.sendReliable(src, Kind.ERROR, expireAfterMs = Const.LINK_TIMEOUT_MS) {
                setError(
                    GameMessage.ErrorMsg.newBuilder().setErrorMessage(truncUtf8(why, Const.MAX_ERROR_BYTES))
                        .setRequestSeq(seq)
                )
            }
            rec.window.record(seq, Stored(null, comms.pendingOf(src, errSeq)?.bytes))
            return
        }
        w.placeSnake(m.id, spawn)
        m.status = PlayerStatus.PLAYING
        rec.window.record(seq, Stored(m.id, null))
        comms.sendAck(src, seq, m.id)
        commitChange("#${m.id} '${m.name}' вернулся к игре")
    }

    private fun removeMember(m: Player, why: String) {
        val w = world ?: return
        Log.i(tag, "участник #${m.id} '${m.name}' (${m.role}) удалён: $why")
        w.players.remove(m.id)
        w.snakes.remove(m.id)
        steerDir.remove(m.id)
        steerSeq.remove(m.id)
        statusSeq.remove(m.id)
        m.endpoint?.let { comms.dropPeer(it) }
    }

    private fun deputyCandidate(w: World): Player? =
        w.players.values
            .filter { it.id != selfId && it.role == NodeRole.NORMAL && it.endpoint != null }
            .minByOrNull { it.id }

    private fun needsDeputy(w: World): Boolean =
        w.players.values.none { it.role == NodeRole.DEPUTY } && deputyCandidate(w) != null

    private fun ensureDeputy(): Player? {
        val w = world ?: return null
        if (w.players.values.any { it.role == NodeRole.DEPUTY }) return null
        val cand = deputyCandidate(w) ?: return null
        cand.role = NodeRole.DEPUTY
        Log.i(tag, "назначен DEPUTY: #${cand.id} '${cand.name}'")
        return cand
    }


    private fun commitChange(reason: String) {
        val w = world ?: return
        w.refillFood()
        val dep = ensureDeputy()
        bumpOrder(w)
        if (dep != null) {
            comms.sendReliable(dep.endpoint!!, Kind.ROLE) {
                setNodeRoleChange(
                    GameMessage.NodeRoleChangeMsg.newBuilder().setReceiverRole(NodeRole.DEPUTY)
                        .setStateOrder(w.stateOrder)
                )
            }
        }
        Log.i(tag, "состояние #${w.stateOrder}: $reason; ${w.describe()}")
        broadcastState()
    }

    private fun broadcastState() {
        val w = world ?: return
        val st = Codec.worldToState(w, selfId)
        for (m in members()) {
            comms.sendReliable(m.endpoint!!, Kind.STATE) { setState(GameMessage.StateMsg.newBuilder().setState(st)) }
        }
        publishView()
    }

    private fun sendCurrentState(m: Player) {
        val w = world ?: return
        val st = Codec.worldToState(w, selfId)
        comms.sendReliable(m.endpoint!!, Kind.STATE) { setState(GameMessage.StateMsg.newBuilder().setState(st)) }
    }

    private fun masterTick(now: Long) {
        val w = world ?: return
        val dead = members().filter {
            val p = comms.peers[it.endpoint!!]
            p != null && now - p.lastRecv > Const.LINK_TIMEOUT_MS
        }
        if (dead.isNotEmpty()) {
            for (m in dead) removeMember(m, "нет сообщений более ${Const.LINK_TIMEOUT_MS} мс (тайм-аут)")
            commitChange("тайм-аут: ${dead.joinToString { "#${it.id}" }}")
        }
        // заместителя может не быть (он вышел, ушёл в наблюдатели и т.п.) — назначаем при первой возможности
        if (now >= nextDeputyCheckAt) {
            nextDeputyCheckAt = now + 1000
            if (needsDeputy(w)) commitChange("назначение заместителя")
        }
        if (autopilot && now >= nextAutoRespawnAt && w.players[selfId]?.status == PlayerStatus.VIEWING && w.canSpawn()) {
            nextAutoRespawnAt = now + 1000
            Log.i(tag, "автопилот: возвращаем нас в игру (ведущий)")
            masterSelfStatus(PlayerStatus.PLAYING)
        }
        if (now >= nextTurnAt) doTurn(now)
        comms.pingTick(now)
        if (now >= nextAnnounceAt) {
            nextAnnounceAt = now + Const.ANNOUNCE_MS
            sendAnnouncement(null, w)
            if (now < robotInviteUntil) {
                val srv = env.serverEndpoint()
                if (srv != null) {
                    Log.d(tag, "приглашение робота: unicast-анонс на сервер $srv")
                    sendAnnouncement(srv, w)
                }
            }
        }
    }

    private fun doTurn(now: Long) {
        val w = world ?: return
        val cfg = config ?: return
        if (autopilot) autopilotMasterMove(w)
        val steers = HashMap(steerDir)
        steerDir.clear()
        val rep = w.step(steers)
        for (id in rep.died) {
            steerDir.remove(id)
            Log.i(tag, "змейка #$id погибла и стала наблюдателем (сетевая роль ${w.players[id]?.role} сохранена)")
        }
        if (rep.scoreDeltas.isNotEmpty()) Log.d(tag, "очки за ход: ${rep.scoreDeltas}")
        val added = w.refillFood()
        bumpOrder(w)
        nextTurnAt += cfg.stateDelayMs
        if (nextTurnAt <= now) nextTurnAt = now + cfg.stateDelayMs
        Log.d(
            tag,
            "ход -> состояние #${w.stateOrder}: съедено=${rep.eaten.size}, погибло=${rep.died}, еды добавлено=$added; ${w.describe()}"
        )
        broadcastState()
    }

    private fun sendAnnouncement(dest: Endpoint?, w: World) {
        val ann = Codec.announcementOf(w, gameName, selfId)
        comms.sendUnreliable(dest, { setAnnouncement(GameMessage.AnnouncementMsg.newBuilder().addGames(ann)) })
    }

    // ---- команды пользователя на стороне ведущего

    private fun masterSelfStatus(req: PlayerStatus) {
        val w = world ?: return
        val me = w.players[selfId] ?: return
        if (me.status == req) return
        if (req == PlayerStatus.VIEWING) {
            w.removeSnake(selfId)
            steerDir.remove(selfId)
            me.status = PlayerStatus.VIEWING
            commitChange("ведущий перешёл к просмотру")
        } else {
            val sp = w.findSpawn()
            if (sp == null) {
                env.message("Нет места для змейки — остаёмся наблюдателем", true)
                return
            }
            w.placeSnake(selfId, sp)
            me.status = PlayerStatus.PLAYING
            commitChange("ведущий вернулся к игре")
        }
    }

    // ====================================================================== НЕ ВЕДУЩИЙ

    private fun clientOnMessage(src: Endpoint, msg: GameMessage) {
        val m = master ?: return
        if (src != m && !acceptFromDeputy(src, msg)) {
            Log.d(tag, "игнор: ${Codec.brief(msg)} от $src — это не текущий ведущий $m")
            return
        }
        when (msg.typeCase) {
            TypeCase.ACK -> onAck(src, msg)
            TypeCase.PING -> clientOnPing(src, msg)
            TypeCase.STATE -> clientOnState(src, msg)
            TypeCase.NODE_ROLE_CHANGE -> clientOnRoleChange(src, msg)
            TypeCase.ERROR -> clientOnError(src, msg)
            else -> Log.d(tag, "клиент игнорирует ${msg.typeCase} от $src")
        }
    }


    /**
     * Заместитель объявил себя ведущим. Узнаём его по sender_id и роли DEPUTY в нашей копии состояния;
     * совпадение IP не требуем (у машины может быть несколько адресов) — достаточно того же порта
     * либо того же IP. Фактический адрес запоминаем.
     */
    private fun acceptFromDeputy(src: Endpoint, msg: GameMessage): Boolean {
        val w = world ?: return false
        if (!msg.hasSenderId()) return false
        val dep = w.players[msg.senderId] ?: return false
        if (dep.role != NodeRole.DEPUTY || dep.id == selfId) return false
        val known = dep.endpoint
        if (known != null && known != src && known.port != src.port && known.ip != src.ip) return false
        val ok = when (msg.typeCase) {
            TypeCase.NODE_ROLE_CHANGE ->
                msg.nodeRoleChange.hasSenderRole() && msg.nodeRoleChange.senderRole == NodeRole.MASTER

            TypeCase.STATE -> msg.state.hasState() && msg.state.state.players.playersList.any { it.role == NodeRole.MASTER && it.id == dep.id }
            else -> false
        }
        if (!ok) return false
        Log.w(tag, "заместитель #${dep.id} @ $src объявил себя ведущим — переключаемся")
        switchMaster(dep, src)
        return true
    }

    private fun switchMaster(dep: Player, newEp: Endpoint) {
        val w = world ?: return
        val old = master ?: return
        Log.w(tag, "ведущий $old (#$masterId) заменён: новый ведущий $newEp (#${dep.id})")
        w.players.remove(masterId)
        w.snakes.remove(masterId)
        dep.role = NodeRole.MASTER
        dep.endpoint = newEp
        comms.movePending(old, newEp, dep.id)
        comms.dropPeer(old)
        val peer = comms.peer(newEp)
        peer.id = dep.id
        peer.linkActive = true
        peer.lastRecv = now()
        peer.lastSent = 0
        master = newEp
        masterId = dep.id
        switchUnconfirmed = true
        publishView()
    }


    private fun clientPrelude(src: Endpoint, msg: GameMessage): EndpointRecord? {
        val seq = msg.msgSeq
        if (seq < 0) {
            Log.w(tag, "${msg.typeCase} с отрицательным seq — игнор")
            return null
        }
        if (selfId != 0 && (!msg.hasReceiverId() || msg.receiverId != selfId)) {
            Log.w(
                tag,
                "${msg.typeCase}: receiver_id=${if (msg.hasReceiverId()) msg.receiverId else "нет"}, ожидался $selfId — игнор"
            )
            return null
        }
        if (masterId != 0 && (!msg.hasSenderId() || msg.senderId != masterId)) {
            Log.w(
                tag,
                "${msg.typeCase}: sender_id=${if (msg.hasSenderId()) msg.senderId else "нет"}, ожидался $masterId — игнор"
            )
            return null
        }
        val rec = comms.recordOrCreate(gameName, src) ?: return null
        when (rec.window.classify(seq)) {
            Verdict.DUPLICATE -> {
                Log.d(tag, "дубликат ${msg.typeCase} seq=$seq — повторяем прежний ответ, операция не выполняется")
                rec.window.stored(seq)?.let { comms.resendStored(src, seq, it) }
                comms.touchRecv(src)
                return null
            }

            Verdict.TOO_OLD -> {
                Log.d(tag, "${msg.typeCase} seq=$seq ниже окна дедупликации — игнор без ответа")
                return null
            }

            Verdict.NEW -> {}
        }
        return rec
    }

    private fun clientAck(src: Endpoint, msg: GameMessage, rec: EndpointRecord, senderId: Int? = null) {
        val to = if (masterId != 0) masterId else if (msg.hasSenderId()) msg.senderId else null
        rec.window.record(msg.msgSeq, Stored(to, null))
        comms.sendAck(src, msg.msgSeq, to, senderId)
        comms.touchRecv(src)
    }

    private fun clientOnPing(src: Endpoint, msg: GameMessage) {
        val rec = clientPrelude(src, msg) ?: return
        Log.t(tag, "Ping от ведущего")
        clientAck(src, msg, rec)
    }

    private fun clientOnError(src: Endpoint, msg: GameMessage) {
        val rec = clientPrelude(src, msg) ?: return
        val e = msg.error
        clientAck(src, msg, rec)
        Log.w(tag, "ErrorMsg от ведущего (запрос seq=${e.requestSeq}): ${e.errorMessage}")
        if (phase == Phase.CONNECTING && !ackReceived && e.requestSeq == joinSeq) {
            finish("Отказ в присоединении: ${e.errorMessage}")
        } else {
            if (e.requestSeq == statusReqSeq && statusWaiting != null) {
                comms.removePending(src, statusReqSeq)
                statusWaiting = null
                publishView()
            }
            if (statusReqSilent && e.requestSeq == statusReqSeq) Log.d(
                tag,
                "ошибка на запрос автопилота (не показываем): ${e.errorMessage}"
            )
            else env.message(e.errorMessage, true)
        }
    }

    private fun clientOnRoleChange(src: Endpoint, msg: GameMessage) {
        val n = msg.nodeRoleChange
        if (!n.hasSenderRole() && !n.hasReceiverRole()) {
            Log.w(tag, "NodeRoleChange без ролей — игнор")
            return
        }
        // передача управления от выходящего ведущего: принимает только DEPUTY
        val handover =
            n.hasSenderRole() && n.senderRole == NodeRole.NORMAL && n.hasReceiverRole() && n.receiverRole == NodeRole.MASTER
        if (handover && role != NodeRole.DEPUTY) {
            Log.w(tag, "NodeRoleChange(передача управления) получен не заместителем — игнор")
            return
        }
        val rec = clientPrelude(src, msg) ?: return
        val cur = world
        clientAck(src, msg, rec)
        if (handover) {
            if (cur != null && n.stateOrder <= cur.stateOrder) {
                Log.d(
                    tag,
                    "передача управления с order=${n.stateOrder} устарела (мы на ${cur.stateOrder}) — подтверждена без применения"
                )
                return
            }
            Log.i(tag, "ведущий добровольно передаёт управление нам (next order=${n.stateOrder})")
            becomeMaster(n.stateOrder, "передача управления")
            return
        }
        if (n.hasReceiverRole() && n.receiverRole == NodeRole.DEPUTY) {
            if (cur != null && n.stateOrder < cur.stateOrder) {
                Log.d(tag, "назначение DEPUTY с order=${n.stateOrder} устарело — подтверждено без применения")
            } else {
                role = NodeRole.DEPUTY
                cur?.players?.get(selfId)?.role = NodeRole.DEPUTY
                Log.i(tag, "нас назначили DEPUTY (order=${n.stateOrder})")
                publishView()
            }
        }
        if (n.hasSenderRole() && n.senderRole == NodeRole.MASTER) {
            Log.d(tag, "NodeRoleChange: отправитель теперь MASTER (мы уже на него переключены)")
        }
    }

    private fun clientOnState(src: Endpoint, msg: GameMessage) {
        if (!msg.state.hasState()) return
        val st = msg.state.state
        try {
            Codec.validateStructure(st)
        } catch (e: ProtocolViolation) {
            Log.w(tag, "State seq=${msg.msgSeq} отброшен как некорректный: ${e.message}")
            return
        }
        val masterEntry = st.players.playersList.first { it.role == NodeRole.MASTER }
        if (!msg.hasSenderId() || msg.senderId != masterEntry.id) {
            Log.w(tag, "State: sender_id не совпадает с id ведущего в списке (${masterEntry.id}) — игнор")
            return
        }
        if (masterEntry.id == selfId) {
            Log.w(tag, "State: ведущим назван сам получатель — игнор")
            return
        }
        var earlyId = 0
        if (!ackReceived) {
            if (!msg.hasReceiverId()) {
                Log.w(tag, "ранний State без receiver_id — игнор")
                return
            }
            earlyId = msg.receiverId
            val me = st.players.playersList.firstOrNull { it.id == earlyId }
            if (me == null || me.role == NodeRole.MASTER) {
                Log.w(tag, "ранний State: receiver_id=$earlyId не найден среди участников — игнор")
                return
            }
            val mine =
                st.players.playersList.firstOrNull { it.hasIpAddress() && it.port == env.tx.localPort && it.ipAddress in localIps }
            if (mine == null) {
                Log.w(tag, "ранний State: наш endpoint не найден среди участников — игнор")
                return
            }
            if (mine.id != earlyId) {
                Log.w(tag, "ранний State: наш endpoint в players у #${mine.id}, а receiver_id=$earlyId — игнор")
                return
            }
        }
        val rec = clientPrelude(src, msg) ?: return
        val cfg = config
        if (!ackReceived || cfg == null) {
            if (earlyId != 0) tentativeId = earlyId
            val b = buffered
            if (b == null || st.stateOrder > b.state.stateOrder) buffered = BufferedState(src, st)
            Log.d(tag, "State order=${st.stateOrder} получен до ACK/конфига — сохранён в буфере (макс. order)")
            clientAck(src, msg, rec, earlyId.takeIf { it != 0 })
            return
        }
        val cur = world
        if (cur != null && st.stateOrder <= cur.stateOrder) {
            Log.d(
                tag,
                "State order=${st.stateOrder} не новее применённого ${cur.stateOrder} — подтверждён без применения"
            )
            clientAck(src, msg, rec)
            return
        }
        val nw = try {
            Codec.decodeWorld(st, cfg, src)
        } catch (e: ProtocolViolation) {
            Log.w(tag, "State order=${st.stateOrder} не прошёл проверку: ${e.message}")
            return
        }
        clientAck(src, msg, rec)
        applyWorld(nw, src)
    }

    private fun tryApplyBuffered() {
        val b = buffered ?: return
        val cfg = config ?: return
        if (!ackReceived) return
        buffered = null
        val nw = try {
            Codec.decodeWorld(b.state, cfg, b.src)
        } catch (e: ProtocolViolation) {
            Log.w(tag, "буферизованный State не прошёл проверку: ${e.message}")
            return
        }
        val cur = world
        if (cur != null && nw.stateOrder <= cur.stateOrder) return
        Log.i(tag, "применяем буферизованный State order=${nw.stateOrder}")
        applyWorld(nw, b.src)
    }

    private fun applyWorld(nw: World, src: Endpoint) {
        val me = nw.players[selfId]
        if (me == null) {
            Log.w(tag, "в State order=${nw.stateOrder} нас (#$selfId) нет")
            finish("Вас больше нет в списке участников игры (исключены по тайм-ауту или изменение потеряно при смене ведущего)")
            return
        }
        world = nw
        val newRole = if (me.role == NodeRole.DEPUTY) NodeRole.DEPUTY else NodeRole.NORMAL
        if (newRole != role) Log.i(tag, "наша роль по состоянию #${nw.stateOrder}: $role -> $newRole")
        role = newRole
        masterId = nw.players.values.first { it.role == NodeRole.MASTER }.id
        comms.peer(src).id = masterId
        comms.recordOrCreate(gameName, src)?.knownId = masterId
        switchUnconfirmed = false
        val waiting = statusWaiting
        if (waiting != null && (me.status == waiting || statusAcked)) {
            statusWaiting = null
            statusAcked = false
        }
        if (phase == Phase.CONNECTING) {
            phase = Phase.ACTIVE
            Log.i(
                tag,
                "подключение завершено: мы #$selfId '${me.name}' роль=${me.role} статус=${me.status}; ${nw.describe()}"
            )
        } else {
            Log.d(tag, "применено состояние: ${nw.describe()}; мы роль=${me.role} статус=${me.status} очки=${me.score}")
        }
        publishView()
        if (autopilot) autopilotClientMove()
    }

    private fun acceptJoinAck(src: Endpoint, msg: GameMessage): Boolean {
        if (!msg.hasReceiverId() || msg.receiverId <= 0) {
            Log.w(tag, "ACK на Join без корректного receiver_id — игнор")
            return false
        }
        val id = msg.receiverId
        if (tentativeId != 0 && tentativeId != id) {
            Log.w(tag, "ACK на Join выдаёт id=$id, а ранний State называл #$tentativeId — игнор")
            return false
        }
        selfId = id
        comms.selfId = id
        ackReceived = true
        if (msg.hasSenderId()) masterId = msg.senderId
        val peer = comms.peer(src)
        peer.id = if (masterId != 0) masterId else null
        peer.linkActive = true
        peer.lastRecv = now()
        recovering = false
        if (masterId != 0) comms.recordOrCreate(gameName, src)?.knownId = masterId
        Log.i(tag, "Join подтверждён: нам выдан id=$id; ведущий #$masterId @ $src")
        if (config != null) readyAt = now() else nextConfigDiscover = now()
        return true.also { pendingApplyAfterAck = true }
    }

    private var pendingApplyAfterAck = false

    private fun connectingTick(now: Long) {
        if (pendingApplyAfterAck) {
            pendingApplyAfterAck = false
            tryApplyBuffered()
            if (phase == Phase.DONE) return
        }
        if (!ackReceived) {
            if (!recovering && now - attemptStart > Const.JOIN_DEADLINE_MS) {
                recovering = true
                recoverStart = now
                Log.w(
                    tag,
                    "нет ACK на Join за ${Const.JOIN_DEADLINE_MS} мс — ищем новый анонс игры '$gameName' на другом endpoint (до ${Const.REJOIN_SEARCH_MS} мс)"
                )
            }
            if (recovering) {
                val cur = master!!
                val cand = env.discovery.findByName(gameName).firstOrNull { it.master != cur }
                if (cand != null) {
                    Log.i(tag, "найден новый анонс '$gameName' @ ${cand.master} — повторяем Join с тем же seq на него")
                    comms.movePending(cur, cand.master, null)
                    comms.dropPeer(cur)
                    comms.peer(cand.master)
                    master = cand.master
                    config = cand.config
                    attemptStart = now
                    recovering = false
                    tentativeId = 0
                    buffered = null
                    readyAt = 0
                    nextConfigDiscover = 0
                } else if (now - recoverStart > Const.REJOIN_SEARCH_MS) {
                    finish("Не удалось присоединиться к игре '$gameName': ведущий не отвечает (JOIN не дошёл или не получен ACK). Проверьте файрвол на машине ведущего: UDP-порт игры должен быть открыт.")
                }
            }
            return
        }
        if (config == null) {
            if (now >= nextConfigDiscover) {
                nextConfigDiscover = now + Const.CONFIG_DISCOVER_MS
                Log.d(tag, "конфиг неизвестен — шлём Discover на ${master}")
                comms.sendUnreliable(master, { setDiscover(GameMessage.DiscoverMsg.getDefaultInstance()) })
            }
            if (now - attemptStart > Const.JOIN_DEADLINE_MS) failRegistered("Не получен конфиг игры за ${Const.JOIN_DEADLINE_MS / 1000} секунд")
        } else if (world == null) {
            if (readyAt == 0L) readyAt = now
            if (now - readyAt > 3000) failRegistered("Ведущий не прислал состояние игры")
        }
    }

    private fun failRegistered(reason: String) {
        val m = master
        Log.w(tag, "присоединение не удалось: $reason")
        if (m != null && selfId != 0) {
            try {
                comms.sendReliable(m, Kind.LEAVE) { setLeave(GameMessage.LeaveMsg.getDefaultInstance()) }
            } catch (e: Exception) {
                Log.w(tag, "Leave при неудачном подключении не отправлен: $e")
            }
        }
        finish(reason)
    }

    private fun clientTick(now: Long) {
        val m = master ?: return
        if (phase == Phase.CONNECTING) {
            connectingTick(now)
            if (phase == Phase.DONE) return
        }
        if (ackReceived) {
            // ВАЖНО: проверка живости ведущего не должна зависеть от того, что запись peer
            // существует и помечена linkActive — иначе заместитель «не замечает» пропажу ведущего.
            val peer = comms.peer(m)
            if (!peer.linkActive) {
                peer.linkActive = true
                peer.lastRecv = now
            }
            if (now - peer.lastRecv > Const.LINK_TIMEOUT_MS) {
                onMasterLost()
                return
            }
            comms.pingTick(now)
        }
    }

    private fun onMasterLost() {
        val m = master ?: return
        Log.w(tag, "связь с ведущим $m потеряна (нет сообщений более ${Const.LINK_TIMEOUT_MS} мс); наша роль=$role")
        if (role == NodeRole.DEPUTY) {
            becomeMaster(null, "отказ ведущего")
            return
        }
        // роль могла ещё не прийти отдельным сообщением, но по нашей копии состояния мы — заместитель
        if (world?.players?.get(selfId)?.role == NodeRole.DEPUTY) {
            becomeMaster(null, "отказ ведущего (роль DEPUTY по копии состояния)")
            return
        }
        if (switchUnconfirmed) {
            finish("Потеряна связь и с заместителем ведущего — игра недоступна")
            return
        }
        val w = world
        val dep = w?.players?.values?.firstOrNull {
            it.role == NodeRole.DEPUTY && it.endpoint != null && it.id != masterId && it.id != selfId
        }
        if (dep == null) {
            finish("Потеряна связь с ведущим, заместителя нет — сессия завершена")
            return
        }
        switchMaster(dep, dep.endpoint!!)
    }


    private fun becomeMaster(handoverOrder: Int?, reason: String) {
        val w = world
        if (w == null) {
            finish("Потеряна связь с ведущим, а копии состояния нет — продолжить нельзя")
            return
        }
        val t = now()
        val oldEp = master
        val oldId = masterId
        Log.w(
            tag,
            "СТАНОВИМСЯ MASTER ($reason): старый ведущий #$oldId @ $oldEp; наш id=$selfId, state_order=${w.stateOrder}, next_player_id=${w.nextPlayerId}"
        )
        // наши неподтверждённые запросы к старому ведущему: Steer применяем локально, остальное отбрасываем
        val oldPeer = oldEp?.let { comms.peers[it] }
        val ownUnacked = oldPeer?.unacked() ?: emptyList()
        val ownSteer = ownUnacked.filter { it.kind == Kind.STEER }.maxByOrNull { it.seq }
        val ownStatus = ownUnacked.filter { it.kind == Kind.STATUS }.maxByOrNull { it.seq }
        ownUnacked.forEach {
            Log.i(
                tag,
                "неподтверждённый запрос ${it.kind} seq=${it.seq} к старому ведущему отбрасывается"
            )
        }
        w.players.remove(oldId)
        w.snakes.remove(oldId)
        oldEp?.let { comms.dropPeer(it) }
        val me = w.players[selfId]
        if (me == null) {
            finish("Нас нет в сохранённом состоянии — принять управление нельзя")
            return
        }
        for (p in w.players.values.toList()) {
            if (p.id != selfId && p.endpoint == null) {
                Log.w(tag, "участник #${p.id} без endpoint — обслужить нельзя, удаляем")
                w.players.remove(p.id)
                w.snakes.remove(p.id)
            }
        }
        me.role = NodeRole.MASTER
        role = NodeRole.MASTER
        master = null
        masterId = selfId
        steerDir.clear()
        steerSeq.clear()
        statusSeq.clear()
        statusWaiting = null
        nextDeputyCheckAt = t + 1000
        for (p in members()) {
            val peer = comms.peer(p.endpoint!!)
            peer.id = p.id
            peer.linkActive = true
            peer.lastRecv = t
            peer.lastSent = 0
            comms.recordOrCreate(gameName, p.endpoint!!)?.knownId = p.id
        }
        if (ownSteer != null) {
            val d = Dir.fromProto(ownSteer.msg.steer.direction)
            val s = w.snakes[selfId]
            if (s != null && !w.isUTurn(s, d)) steerDir[selfId] = d
        }
        if (ownStatus != null) {
            val req = ownStatus.msg.playerStatusChange.status
            if (req == PlayerStatus.VIEWING) {
                w.removeSnake(selfId)
                steerDir.remove(selfId)
                me.status = PlayerStatus.VIEWING
            } else if (req == PlayerStatus.PLAYING && me.status != PlayerStatus.PLAYING) {
                val sp = w.findSpawn()
                if (sp != null) {
                    w.placeSnake(selfId, sp)
                    me.status = PlayerStatus.PLAYING
                }
            }
        }
        w.refillFood()
        val dep = ensureDeputy()
        var order = w.stateOrder + 1
        if (handoverOrder != null && handoverOrder > order) order = handoverOrder
        if (w.stateOrder == Int.MAX_VALUE) throw Fatal("Исчерпан диапазон state_order — игра завершена")
        w.stateOrder = order
        for (p in members()) {
            val isDep = dep != null && p.id == dep.id
            comms.sendReliable(p.endpoint!!, Kind.ROLE) {
                val b = GameMessage.NodeRoleChangeMsg.newBuilder().setSenderRole(NodeRole.MASTER).setStateOrder(order)
                if (isDep) b.receiverRole = NodeRole.DEPUTY
                setNodeRoleChange(b)
            }
        }
        phase = Phase.ACTIVE
        nextTurnAt = t + w.config.stateDelayMs
        nextAnnounceAt = t
        Log.i(
            tag,
            "мы MASTER: участников=${members().size}, новый DEPUTY=${dep?.id}, первое состояние #$order; ${w.describe()}"
        )
        broadcastState()
    }

    // ====================================================================== тик

    fun tick(now: Long) {
        guard("tick") {
            when (phase) {
                Phase.CONNECTING, Phase.ACTIVE -> {
                    comms.retransmitTick(now)
                    if (role == NodeRole.MASTER) masterTick(now) else clientTick(now)
                    comms.gc(now)
                }

                Phase.LEAVING -> {
                    comms.retransmitTick(now)
                    if (now >= leaveDeadline) {
                        Log.w(
                            tag,
                            "ACK на выход не получен за ${Const.LINK_TIMEOUT_MS} мс — закрываемся; остальные обработают тайм-аутом"
                        )
                        finish(null)
                    }
                }

                Phase.DONE -> {}
            }
        }
    }

    // ====================================================================== команды пользователя


    fun setAutopilot(on: Boolean, reason: String = "по команде пользователя") {
        guard("setAutopilot") {
            if (autopilot == on) return@guard
            autopilot = on
            Log.i(tag, "автопилот ${if (on) "ВКЛЮЧЁН" else "ВЫКЛЮЧЕН"} ($reason)")
            env.message(
                if (on) "Автопилот включён: бот играет за вас" else "Вы управляете змейкой сами ($reason)",
                false
            )
            publishView()
            if (on && phase == Phase.ACTIVE) {
                if (role == NodeRole.MASTER) {
                    nextAutoRespawnAt = 0
                } else {
                    nextAutoRespawnAt = 0
                    autopilotClientMove()
                }
            }
        }
    }


    /**
     * Чит-кнопка (импульс, не переключатель): у всех ДРУГИХ змеек голова и хвост меняются местами,
     * и змейка едет в противоположную сторону (хвост становится головой).
     * Ведущий делает это сам; не-ведущий шлёт ведущему Steer с дополнительным полем CHEAT_FIELD
     * (другие реализации ведущего его игнорируют; наш — исполняет).
     */
    fun setCheat(on: Boolean) {
        guard("setCheat") {
            if (!on) return@guard
            if (phase != Phase.ACTIVE) return@guard
            if (role == NodeRole.MASTER) {
                masterApplyCheat(selfId)
            } else {
                val m = master
                if (m == null || !ackReceived) {
                    Log.w(tag, "ЧИТ: нет связи с ведущим — не отправлено")
                    return@guard
                }
                // Kind.ROLE: такие запросы не вытесняются новыми Steer (в т.ч. от автопилота) и не склеиваются как Ping
                val seq = comms.sendReliable(m, Kind.ROLE) { setSteer(cheatSteerBuilder()) }
                Log.i(tag, "ЧИТ: запрос seq=$seq отправлен ведущему $m; ждите в его логе строку 'ЧИТ:'")
                env.message("Чит отправлен ведущему (сработает, только если ведущий запущен на этой же сборке)", false)
            }
        }
    }

    private fun cheatSteerBuilder(): GameMessage.SteerMsg.Builder {
        val f = com.google.protobuf.UnknownFieldSet.Field.newBuilder().addVarint(1L).build()
        val u = com.google.protobuf.UnknownFieldSet.newBuilder().addField(CHEAT_FIELD, f).build()
        return GameMessage.SteerMsg.newBuilder().setDirection(Dir.UP.proto).setUnknownFields(u)
    }

    /** Хвост становится головой: клетки в обратном порядке, направление — от шеи к новой голове. */
    private fun reversedSnake(w: World, s: Snake): Snake {
        if (s.cells.size < 2) return s
        val cells = s.cells.reversed()
        val head = cells[0]
        val neck = cells[1]
        val d = Dir.values().firstOrNull { w.neighbor(neck, it) == head } ?: return s
        return Snake(s.playerId, cells, d)
    }

    private fun masterApplyCheat(exceptId: Int) {
        val w = world ?: return
        var n = 0
        for (id in w.snakes.keys.toList()) {
            if (id == exceptId) continue
            val s = w.snakes[id] ?: continue
            w.snakes[id] = reversedSnake(w, s)
            steerDir.remove(id)
            n++
        }
        Log.i(tag, "ЧИТ: развёрнуто змеек: $n (кроме #$exceptId)")
        if (n > 0) {
            bumpOrder(w)
            broadcastState()
        }
    }

    fun setAutopilotMode(mode: AutopilotMode) {
        guard("setAutopilotMode") {
            if (autopilotMode == mode) return@guard
            autopilotMode = mode
            autoMemory.reset()
            Log.i(tag, "сценарий автопилота: ${mode.title}")
            env.message("Сценарий автопилота: ${mode.title}", false)
            publishView()
        }
    }

    private fun rightOf(d: Dir): Dir = when (d) {
        Dir.UP -> Dir.RIGHT
        Dir.RIGHT -> Dir.DOWN
        Dir.DOWN -> Dir.LEFT
        Dir.LEFT -> Dir.UP
    }

    private fun autopilotMasterMove(w: World) {
        val me = w.players[selfId] ?: return
        if (me.status != PlayerStatus.PLAYING || w.snakes[selfId] == null) return
        val enemy = HashMap(steerDir)
        enemy.remove(selfId)
        val t0 = System.nanoTime()
        val ch = Autopilot.choose(w, selfId, enemy, autopilotMode, autoMemory) ?: return
        steerDir[selfId] = ch.dir
        Log.d(
            tag,
            "автопилот[${autopilotMode.title}→${ch.mode.title}]: выбран ход ${ch.dir} риск=${"%.2f".format(ch.deathRisk)} оценка=${"%.1f".format(ch.score)} (${(System.nanoTime() - t0) / 1000} мкс)"
        )
    }


    private fun autopilotClientMove() {
        if (role == NodeRole.MASTER || phase != Phase.ACTIVE) return
        val w = world ?: return
        val m = master ?: return
        val me = w.players[selfId] ?: return
        if (me.status == PlayerStatus.PLAYING && w.snakes[selfId] != null) {
            val t0 = System.nanoTime()
            val ch = Autopilot.choose(w, selfId, null, autopilotMode, autoMemory) ?: return
            Log.d(
                tag,
                "автопилот[${autopilotMode.title}→${ch.mode.title}]: выбран ход ${ch.dir} риск=${"%.2f".format(ch.deathRisk)} оценка=${"%.1f".format(ch.score)} (${(System.nanoTime() - t0) / 1000} мкс)"
            )
            lastSteerSent = ch.dir
            lastSteerOrder = w.stateOrder
            comms.sendReliable(m, Kind.STEER) { setSteer(GameMessage.SteerMsg.newBuilder().setDirection(ch.dir.proto)) }
        } else if (me.status == PlayerStatus.VIEWING && statusWaiting == null && now() >= nextAutoRespawnAt) {
            nextAutoRespawnAt = now() + 1000
            Log.i(tag, "автопилот: просим вернуть нас в игру")
            statusWaiting = PlayerStatus.PLAYING
            statusAcked = false
            statusReqSilent = true
            statusReqSeq = comms.sendReliable(m, Kind.STATUS) {
                setPlayerStatusChange(GameMessage.PlayerStatusChangeMsg.newBuilder().setStatus(PlayerStatus.PLAYING))
            }
        }
    }


    fun steer(dir: Dir) {
        guard("steer") {
            if (phase != Phase.ACTIVE) return@guard
            val w = world ?: return@guard
            val s = w.snakes[selfId] ?: return@guard
            if (autopilot) setAutopilot(false, "вы перехватили управление")
            if (w.isUTurn(s, dir)) {
                Log.d(tag, "команда $dir — разворот в шею, не отправляем")
                return@guard
            }
            if (role == NodeRole.MASTER) {
                steerDir[selfId] = dir
                Log.d(tag, "наше направление (ведущий): $dir")
            } else {
                if (dir == lastSteerSent && w.stateOrder == lastSteerOrder) return@guard
                lastSteerSent = dir
                lastSteerOrder = w.stateOrder
                Log.d(tag, "отправляем Steer $dir ведущему")
                comms.sendReliable(master!!, Kind.STEER) {
                    setSteer(
                        GameMessage.SteerMsg.newBuilder().setDirection(dir.proto)
                    )
                }
            }
        }
    }

    fun requestStatus(status: PlayerStatus) {
        guard("requestStatus") {
            if (phase != Phase.ACTIVE) return@guard
            val w = world ?: return@guard
            Log.i(tag, "пользователь запросил статус $status")
            if (status == PlayerStatus.VIEWING && autopilot) setAutopilot(false, "вы перешли к просмотру")
            statusReqSilent = false
            if (role == NodeRole.MASTER) {
                masterSelfStatus(status)
            } else {
                if (w.players[selfId] == null) return@guard
                statusWaiting = status
                statusAcked = false
                statusReqSeq = comms.sendReliable(master!!, Kind.STATUS) {
                    setPlayerStatusChange(GameMessage.PlayerStatusChangeMsg.newBuilder().setStatus(status))
                }
                publishView()
            }
        }
    }

    fun inviteRobot() {
        guard("inviteRobot") {
            if (role != NodeRole.MASTER || phase != Phase.ACTIVE) return@guard
            if (env.serverEndpoint() == null) {
                env.message("Адрес сервера курса ещё не определён (DNS)", true)
                return@guard
            }
            robotInviteUntil = now() + Const.ROBOT_INVITE_MS
            nextAnnounceAt = now()
            Log.i(
                tag,
                "приглашаем робота сервера: unicast-анонсы на сервер в течение ${Const.ROBOT_INVITE_MS / 1000} с"
            )
            env.message("Приглашение отправлено серверу курса — робот присоединится как обычный участник", false)
            publishView()
        }
    }

    fun leave() {
        guard("leave") {
            when (phase) {
                Phase.DONE, Phase.LEAVING -> return@guard
                else -> {}
            }
            Log.i(tag, "пользователь выходит из игры (роль=$role)")
            if (role == NodeRole.MASTER) {
                masterLeave()
            } else if (!ackReceived) {
                Log.i(tag, "отмена присоединения до ACK")
                finish(null)
            } else {
                val m = master!!
                phase = Phase.LEAVING
                leaveDeadline = now() + Const.LINK_TIMEOUT_MS
                val peer = comms.peer(m)
                peer.clearQueues()
                comms.sendReliable(m, Kind.LEAVE) { setLeave(GameMessage.LeaveMsg.getDefaultInstance()) }
                publishView()
            }
        }
    }

    private fun masterLeave() {
        val w = world ?: run {
            finish(null)
            return
        }
        val dep = w.players.values.firstOrNull { it.role == NodeRole.DEPUTY && it.id != selfId && it.endpoint != null }
        if (dep == null) {
            Log.i(tag, "заместителя нет — игра завершается вместе с нашим выходом")
            finish(null)
            return
        }
        phase = Phase.LEAVING
        leaveDeadline = now() + Const.LINK_TIMEOUT_MS
        handoverDeputy = dep
        for (m in members()) comms.peers[m.endpoint!!]?.clearQueues()
        Log.i(
            tag,
            "выходим как MASTER: передаём актуальное состояние #${w.stateOrder} заместителю #${dep.id}, затем управление"
        )
        val st = Codec.worldToState(w, selfId)
        handoverStateSeq =
            comms.sendReliable(dep.endpoint!!, Kind.STATE) { setState(GameMessage.StateMsg.newBuilder().setState(st)) }
        publishView()
    }

    private fun handoverSendRole() {
        val w = world ?: return
        val dep = handoverDeputy ?: return
        val order =
            if (w.stateOrder == Int.MAX_VALUE) throw Fatal("Исчерпан диапазон state_order") else w.stateOrder + 1
        Log.i(tag, "заместитель подтвердил состояние — передаём управление (следующий order=$order)")
        handoverRoleSeq = comms.sendReliable(dep.endpoint!!, Kind.ROLE) {
            setNodeRoleChange(
                GameMessage.NodeRoleChangeMsg.newBuilder().setSenderRole(NodeRole.NORMAL)
                    .setReceiverRole(NodeRole.MASTER).setStateOrder(order)
            )
        }
    }
}
