package snake

import me.ippolitov.fit.snakes.v2.SnakesProto.GameMessage
import me.ippolitov.fit.snakes.v2.SnakesProto.GameMessage.TypeCase
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger


class Engine(
    private val sink: UiSink,
    private val enableMulticast: Boolean = true,
    private val serverOverride: Endpoint? = null,
    private val serverHost: String = System.getProperty("snake.server.host", Const.DEFAULT_SERVER_HOST),
    private val serverPort: Int = Integer.getInteger("snake.server.port", Const.DEFAULT_SERVER_PORT)
) {
    private val tag = "Engine"
    private val queue = LinkedBlockingQueue<() -> Unit>()
    private val queuedPackets = AtomicInteger()

    @Volatile
    private var running = true
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 }
    private val discovery = Discovery()

    private var generation = 0
    private lateinit var transport: Transport
    private lateinit var comms: Comms
    private var session: Session? = null
    private var mcast: MulticastListener? = null
    private var lastView: GameView? = null

    @Volatile
    private var server: Endpoint? = serverOverride


    @Volatile
    var gamePort: Int = 0
        private set

    private var nextDiscoverAt = 0L
    private var nextIfaceRefreshAt = 0L
    private var nextUiAt = 0L
    private var uiDirty = true
    private val thread = Thread({ loop() }, "engine")
    private var resolverThread: Thread? = null

    fun start() {
        post {
            openTransport()
            if (enableMulticast) {
                val l = MulticastListener { src, data -> enqueuePacket(-1, src, data, true) }
                mcast = l
                l.refresh()
            }
        }
        thread.isDaemon = true
        thread.start()
        if (serverOverride == null) startResolver()
        Log.i(tag, "движок запущен; сервер курса: ${serverOverride ?: "$serverHost:$serverPort (DNS)"}")
    }


    fun shutdown() {
        post {
            Log.i(tag, "завершение работы: выходим из игры (если мы в ней) и закрываем сокеты")
            session?.leave()
            afterSession()
            shutdownDeadline = clock() + Const.LINK_TIMEOUT_MS + 300
        }
    }

    private var shutdownDeadline = 0L

    private fun stopNow() {
        Log.i(tag, "останавливаем движок")
        running = false
        try {
            transport.close()
        } catch (_: Exception) {
        }
        mcast?.close()
    }

    // ------------------------------------------------------------------ DNS сервера курса

    private fun startResolver() {
        val t = Thread({
            while (running) {
                var delay = 60_000L
                try {
                    val all = InetAddress.getAllByName(serverHost)
                    val v4 = all.filterIsInstance<Inet4Address>().firstOrNull()
                    if (v4 != null) {
                        val ep = Endpoint(v4.hostAddress, serverPort)
                        if (ep != server) Log.i(tag, "сервер курса $serverHost разрешён в IPv4: $ep")
                        server = ep
                        uiDirty = true
                    } else {
                        Log.w(tag, "у $serverHost нет IPv4-адреса: ${all.toList()}")
                        delay = 5_000
                    }
                } catch (e: Exception) {
                    Log.w(tag, "DNS: не удалось разрешить $serverHost: $e")
                    delay = 5_000
                }
                try {
                    Thread.sleep(delay)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }, "dns-resolver")
        t.isDaemon = true
        t.start()
        resolverThread = t
    }

    // ------------------------------------------------------------------ очередь

    fun post(task: () -> Unit) {
        queue.offer(task)
    }

    private fun enqueuePacket(gen: Int, src: Endpoint, data: ByteArray, viaMulticast: Boolean) {
        if (queuedPackets.incrementAndGet() > Const.MAX_QUEUED_DATAGRAMS) {
            queuedPackets.decrementAndGet()
            Log.w("RX", "очередь входящих переполнена — датаграмма от $src отброшена")
            return
        }
        queue.offer {
            queuedPackets.decrementAndGet()
            if (viaMulticast || gen == generation) handleDatagram(src, data, viaMulticast)
            else Log.t("RX", "пакет от $src старого сокета (gen=$gen) отброшен")
        }
    }

    private fun loop() {
        Log.i(tag, "поток движка запущен")
        while (running) {
            try {
                val task = queue.poll(5, TimeUnit.MILLISECONDS)
                if (task != null) {
                    runSafely(task)
                    var n = 0
                    while (n++ < 200) {
                        val t2 = queue.poll() ?: break
                        runSafely(t2)
                    }
                }
                tick()
            } catch (e: Throwable) {
                Log.e(tag, "ошибка в цикле движка", e)
            }
        }
        Log.i(tag, "поток движка остановлен")
    }

    private fun runSafely(task: () -> Unit) {
        try {
            task()
        } catch (e: Throwable) {
            Log.e(tag, "ошибка в задаче движка", e)
        }
    }

    // ------------------------------------------------------------------ транспорт и сессия

    private fun openTransport() {
        generation++
        val gen = generation
        transport = Transport { src, data -> enqueuePacket(gen, src, data, false) }
        gamePort = transport.localPort
        comms = Comms(transport, clock)
        Log.i(tag, "новый игровой сокет :${transport.localPort} (gen=$gen)")
    }

    private fun env() = SessionEnv(
        comms, transport, clock, discovery, { server },
        { v -> lastView = v; uiDirty = true },
        { text, err -> sink.onMessage(text, err) }
    )

    private fun endSession() {
        val s = session ?: return
        val reason = s.endReason
        Log.i(tag, "сессия закончилась (${reason ?: "штатно"}); открываем новый UDP-сокет для следующей игры")
        session = null
        lastView = null
        transport.close()
        openTransport()
        nextDiscoverAt = 0
        if (reason != null) sink.onMessage(reason, true)
        uiDirty = true
    }

    private fun tick() {
        val now = clock()
        if (shutdownDeadline != 0L && (session == null || now >= shutdownDeadline)) {
            stopNow()
            return
        }
        if (discovery.expire(now)) uiDirty = true
        val s = session
        if (s != null) {
            s.tick(now)
            if (s.finished) endSession()
        }
        val cur = session
        if (cur == null || cur.phase == Session.Phase.CONNECTING) {
            if (now >= nextDiscoverAt) {
                nextDiscoverAt = now + Const.DISCOVER_MS
                val srv = server
                if (srv != null) {
                    try {
                        comms.sendUnreliable(srv, { setDiscover(GameMessage.DiscoverMsg.getDefaultInstance()) })
                    } catch (e: Exception) {
                        Log.w(tag, "Discover на сервер не отправлен: $e")
                    }
                } else {
                    Log.d(tag, "адрес сервера курса ещё не известен — Discover пропущен")
                }
            }
        }
        if (now >= nextIfaceRefreshAt) {
            nextIfaceRefreshAt = now + 5000
            transport.refreshInterfaces()
            mcast?.refresh()
        }
        if (uiDirty && now >= nextUiAt) {
            nextUiAt = now + 50
            uiDirty = false
            publishUi()
        }
        if (cur == null && now >= nextUiAt - 50 + 500) uiDirty = true // периодически обновляем список при показе
    }

    private fun publishUi() {
        val rows = discovery.snapshot().map { GameRow(it.name, it.master, it.config, it.canJoin, it.playerCount) }
        val info = server?.let { "Сервер курса: $it" } ?: "Сервер курса: адрес определяется…"
        sink.onState(UiState(session != null, rows, lastView, info))
    }

    // ------------------------------------------------------------------ входящие

    private fun handleDatagram(src: Endpoint, data: ByteArray, viaMulticast: Boolean) {
        if (data.size > Const.MAX_DATAGRAM) {
            Log.d("RX", "<- $src: датаграмма ${data.size}Б больше лимита ${Const.MAX_DATAGRAM} — игнор")
            return
        }
        val msg = try {
            GameMessage.parseFrom(data)
        } catch (e: Exception) {
            Log.d("RX", "<- $src [${data.size}Б]: не разбирается как GameMessage (${e.message}) — игнор")
            return
        }
        Log.t("RX", "<- $src [${data.size}Б]${if (viaMulticast) " (multicast)" else ""} ${Codec.brief(msg)}")
        if (msg.typeCase != TypeCase.STATE) Log.t("RX", "   ${Codec.full(msg)}")
        if (msg.protocolVersion != Const.PROTOCOL_VERSION) {
            Log.d("RX", "protocol_version=${msg.protocolVersion} != ${Const.PROTOCOL_VERSION} — игнор без ACK")
            return
        }
        val now = clock()
        when (msg.typeCase) {
            TypeCase.ANNOUNCEMENT -> {
                if (discovery.onAnnouncement(src, msg, now)) uiDirty = true
                session?.onAnnouncement(src, msg)
            }

            else -> {
                if (viaMulticast) {
                    Log.d("RX", "по multicast ожидаются только анонсы, ${msg.typeCase} от $src игнорируется")
                    return
                }
                if (msg.typeCase == TypeCase.DISCOVER) {
                    session?.onDiscover(src)
                } else {
                    val s = session
                    if (s == null) Log.d("RX", "нет активной сессии — ${msg.typeCase} от $src игнорируется")
                    else s.onDatagram(src, msg)
                }
            }
        }
        if (session?.finished == true) endSession()
    }

    // ------------------------------------------------------------------ команды UI (любой поток)

    private fun validNames(game: String, player: String): String? = when {
        game.isEmpty() -> "Введите имя игры"
        utf8Len(game) > Const.MAX_GAME_NAME_BYTES -> "Имя игры не длиннее ${Const.MAX_GAME_NAME_BYTES} байт UTF-8"
        player.isEmpty() -> "Введите имя игрока"
        utf8Len(player) > Const.MAX_PLAYER_NAME_BYTES -> "Имя игрока не длиннее ${Const.MAX_PLAYER_NAME_BYTES} байт UTF-8"
        else -> null
    }

    fun createGame(gameName: String, playerName: String, cfg: GameConfig) = post {
        Log.i(tag, "UI: создать игру '$gameName' игрок '$playerName' $cfg")
        val err = validNames(gameName, playerName) ?: cfg.validate()
        if (err != null) {
            sink.onMessage(err, true); return@post
        }
        if (session != null) {
            sink.onMessage("Вы уже в игре", true); return@post
        }
        val s = Session(env(), gameName, playerName)
        session = s
        s.startAsMaster(cfg)
        if (s.finished) endSession()
        uiDirty = true
    }

    fun joinGame(gameName: String, master: Endpoint, cfg: GameConfig?, playerName: String, status: PlayerStatus) =
        post {
            Log.i(tag, "UI: присоединиться к '$gameName' @ $master как $status, игрок '$playerName'")
            val err = validNames(gameName, playerName)
            if (err != null) {
                sink.onMessage(err, true); return@post
            }
            if (session != null) {
                sink.onMessage("Вы уже в игре", true); return@post
            }
            val s = Session(env(), gameName, playerName)
            session = s
            s.startJoin(master, status, cfg)
            if (s.finished) endSession()
            uiDirty = true
        }

    fun createOnServer(gameName: String, playerName: String) = post {
        Log.i(tag, "UI: создать игру '$gameName' на сервере курса, игрок '$playerName'")
        val err = validNames(gameName, playerName)
        if (err != null) {
            sink.onMessage(err, true); return@post
        }
        val srv = server
        if (srv == null) {
            sink.onMessage("Адрес сервера курса ещё не определён (DNS)", true); return@post
        }
        if (session != null) {
            sink.onMessage("Вы уже в игре", true); return@post
        }
        val s = Session(env(), gameName, playerName)
        session = s
        s.startJoin(srv, PlayerStatus.PLAYING, null)
        if (s.finished) endSession()
        uiDirty = true
    }

    fun steer(dir: Dir) = post { session?.steer(dir) }
    fun requestStatus(status: PlayerStatus) = post { session?.requestStatus(status); afterSession() }
    fun leaveGame() = post { Log.i(tag, "UI: выйти из игры"); session?.leave(); afterSession() }
    fun inviteRobot() = post { session?.inviteRobot() }
    fun setAutopilot(on: Boolean) = post { session?.setAutopilot(on) }
    fun setCheat(on: Boolean) = post { session?.setCheat(on) }
    fun setAutopilotMode(m: AutopilotMode) = post { session?.setAutopilotMode(m) }
    
    private fun afterSession() {
        if (session?.finished == true) endSession()
        uiDirty = true
    }


    fun crash() = post {
        Log.w(tag, "ТЕСТ: имитация аварии — закрываем сокет без прощания")
        running = false
        try {
            transport.close()
        } catch (_: Exception) {
        }
        mcast?.close()
    }
}
