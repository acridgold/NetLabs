package snake

import me.ippolitov.fit.snakes.v2.SnakesProto.GameMessage
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** Несколько настоящих движков в одном процессе общаются по UDP через loopback (multicast выключен). */
class IntegrationTest {
    class TestSink : UiSink {
        @Volatile
        var state: UiState? = null
        val messages = CopyOnWriteArrayList<String>()
        override fun onState(state: UiState) {
            this.state = state
        }

        override fun onMessage(text: String, isError: Boolean) {
            messages.add(text)
        }

        val view: GameView? get() = state?.view
    }

    private class Node(val name: String) {
        val sink = TestSink()
        val engine = Engine(sink, enableMulticast = false, serverOverride = Endpoint("127.0.0.1", 9))
        fun start(): Node {
            engine.start()
            return this
        }
    }

    private val nodes = ArrayList<Node>()
    private val cfg = GameConfig(30, 30, 2, 100)

    @BeforeTest
    fun setUp() {
        File("build").mkdirs()
        Log.toConsole = false
        Log.init("build/integration-test.log")
    }

    @AfterTest
    fun tearDown() {
        for (n in nodes) n.engine.crash()
        nodes.clear()
    }

    private fun node(name: String): Node = Node(name).start().also { nodes.add(it) }

    private fun waitUntil(what: String, ms: Long = 6000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            try {
                if (cond()) return
            } catch (_: NullPointerException) {
            }
            Thread.sleep(20)
        }
        fail("не дождались: $what")
    }

    private val Node.view: GameView? get() = sink.view
    private fun Node.ready() = sink.view?.ready == true

    private fun host(game: String, who: String = "Host"): Node {
        val n = node(who)
        waitUntil("порт движка") { n.engine.gamePort != 0 }
        n.engine.createGame(game, who, cfg)
        waitUntil("$who создал игру") { n.ready() }
        return n
    }

    private fun join(game: String, to: Node, who: String, status: PlayerStatus = PlayerStatus.PLAYING): Node {
        val n = node(who)
        waitUntil("порт движка") { n.engine.gamePort != 0 }
        n.engine.joinGame(game, Endpoint("127.0.0.1", to.engine.gamePort), cfg, who, status)
        return n
    }

    @Test
    fun joinStatusChangesAndRefusals() {
        val m = host("t-join")
        val a = join("t-join", m, "Bob")
        waitUntil("Bob в игре") { a.ready() }
        assertEquals(2, a.view!!.selfId)
        assertEquals(NodeRole.DEPUTY, a.view!!.selfRole, "первый кандидат становится DEPUTY")
        waitUntil("у ведущего два игрока") { m.view!!.players.size == 2 }
        val c = join("t-join", m, "Carl", PlayerStatus.VIEWING)
        waitUntil("Carl в игре") { c.ready() }
        assertEquals(NodeRole.NORMAL, c.view!!.selfRole)
        assertEquals(PlayerStatus.VIEWING, c.view!!.selfStatus)
        waitUntil("3 участника, 2 змейки у всех") { listOf(m, a, c).all { it.view!!.players.size == 3 && it.view!!.snakes.size == 2 } }
        // состояния продолжают идти
        val o1 = c.view!!.stateOrder
        waitUntil("state_order растёт") { c.view!!.stateOrder > o1 + 2 }

        // Bob: прекратить играть и вернуться
        a.engine.requestStatus(PlayerStatus.VIEWING)
        waitUntil("Bob смотрит") { a.view!!.selfStatus == PlayerStatus.VIEWING && a.view!!.snakes.size == 1 }
        a.engine.requestStatus(PlayerStatus.PLAYING)
        waitUntil("Bob снова играет") { a.view!!.selfStatus == PlayerStatus.PLAYING && a.view!!.snakes.size == 2 }

        // ещё двое играющих -> 4 змейки; пятый играющий получает отказ, наблюдатель — нет (6-й участник)
        val d = join("t-join", m, "Dan")
        val e = join("t-join", m, "Eve")
        waitUntil("4 змейки") { m.view!!.snakes.size == 4 && m.view!!.players.size == 5 }
        val f = join("t-join", m, "Fay")
        waitUntil("отказ: четыре змейки") { f.sink.messages.any { it.contains("четыре змейки") } && f.sink.state?.inGame == false }
        val g = join("t-join", m, "Gus", PlayerStatus.VIEWING)
        waitUntil("6-й участник-наблюдатель принят") { g.ready() && m.view!!.players.size == 6 }
        val h = join("t-join", m, "Hal", PlayerStatus.VIEWING)
        waitUntil("отказ: лимит участников") { h.sink.messages.any { it.contains("максимальное число") } && h.sink.state?.inGame == false }
        assertTrue(d.ready() && e.ready())
        // ровно один MASTER и один DEPUTY, роли согласованы у всех
        for (n in listOf(m, a, c, d, e, g)) {
            val ps = n.view!!.players
            assertEquals(1, ps.count { it.role == NodeRole.MASTER }, n.name)
            assertEquals(1, ps.count { it.role == NodeRole.DEPUTY }, n.name)
        }
        // выход обычного участника
        c.engine.leaveGame()
        waitUntil("Carl вышел, остальные продолжают") { c.sink.state?.inGame == false && m.view!!.players.none { it.name == "Carl" } }
    }

    @Test
    fun masterTurnsAndSteering() {
        val m = host("t-steer")
        val a = join("t-steer", m, "Bob")
        waitUntil("Bob в игре") { a.ready() && a.view!!.snakes.size == 2 }
        val before = a.view!!.snakes.first { it.isSelf }.cells.first()
        Thread.sleep(450)
        val after = a.view!!.snakes.first { it.isSelf }.cells.first()
        assertTrue(before != after, "змейка движется сама")
        // повернём: выбираем направление, перпендикулярное текущему
        val s = a.view!!.snakes.first { it.isSelf }.cells
        val horizontal = s[0].y == s[1].y
        a.engine.steer(if (horizontal) Dir.DOWN else Dir.RIGHT)
        waitUntil("змейка Bob повернула") {
            val c = a.view!!.snakes.firstOrNull { it.isSelf }?.cells ?: return@waitUntil false
            if (horizontal) c[0].x == c[1].x else c[0].y == c[1].y
        }
    }

    @Test
    fun failoverWhenMasterCrashes() {
        val m = host("t-fail")
        val a = join("t-fail", m, "Bob")
        waitUntil("Bob DEPUTY") { a.ready() && a.view!!.selfRole == NodeRole.DEPUTY }
        val c = join("t-fail", m, "Carl")
        waitUntil("Carl в игре") { c.ready() && c.view!!.players.size == 3 }
        val orderBefore = c.view!!.stateOrder
        m.engine.crash()
        waitUntil("Bob стал MASTER", 5000) { a.view!!.selfRole == NodeRole.MASTER }
        waitUntil("Carl переключился на нового ведущего и получил состояние", 5000) {
            val v = c.view!!
            v.players.size == 2 && v.players.none { it.name == "Host" } && v.players.first { it.role == NodeRole.MASTER }.name == "Bob" && v.stateOrder > orderBefore
        }
        assertEquals(NodeRole.DEPUTY, c.view!!.selfRole, "Carl назначен новым DEPUTY")
        val o = c.view!!.stateOrder
        waitUntil("игра продолжается у нового ведущего") { c.view!!.stateOrder > o + 3 }
        // очки и идентификаторы сохраняются, id не переиспользуется
        val d = join("t-fail", a, "Dan")
        waitUntil("Dan присоединился к новому ведущему") { d.ready() && d.view!!.selfId == 4 }
    }

    @Test
    fun gracefulMasterLeaveHandsOverControl() {
        val m = host("t-handover")
        val a = join("t-handover", m, "Bob")
        waitUntil("Bob DEPUTY") { a.ready() && a.view!!.selfRole == NodeRole.DEPUTY }
        val c = join("t-handover", m, "Carl")
        waitUntil("Carl в игре") { c.ready() && c.view!!.players.size == 3 }
        m.engine.leaveGame()
        waitUntil("Host вышел") { m.sink.state?.inGame == false }
        waitUntil("Bob MASTER", 3000) { a.view!!.selfRole == NodeRole.MASTER }
        waitUntil("Carl у нового ведущего, Host удалён", 3000) {
            val v = c.view!!
            v.players.size == 2 && v.players.none { it.name == "Host" } && v.players.first { it.role == NodeRole.MASTER }.name == "Bob"
        }
    }

    // ------------------------------------------------------------------ «сырой» клиент для проверки протокола

    private class Raw(val port: Int) {
        val sock = DatagramSocket().also { it.soTimeout = 300 }
        val dest = InetAddress.getByName("127.0.0.1")
        fun send(m: GameMessage) {
            val b = m.toByteArray()
            sock.send(DatagramPacket(b, b.size, dest, port))
        }

        fun recv(ms: Int = 300): GameMessage? {
            sock.soTimeout = ms
            return try {
                val buf = ByteArray(2000)
                val p = DatagramPacket(buf, buf.size)
                sock.receive(p)
                GameMessage.parseFrom(buf.copyOf(p.length))
            } catch (e: java.net.SocketTimeoutException) {
                null
            }
        }

        var id = 0

        /** Собирает всё, что приходит за ms миллисекунд. autoAck — подтверждать полученное, чтобы ведущий не удалил нас по тайм-ауту. */
        fun drain(ms: Int = 300, autoAck: Boolean = false): List<GameMessage> {
            val l = ArrayList<GameMessage>()
            val end = System.currentTimeMillis() + ms
            while (true) {
                val left = (end - System.currentTimeMillis()).toInt()
                if (left <= 0) break
                val m = recv(left) ?: break
                l.add(m)
                if (autoAck && id != 0 && !m.hasAck()) {
                    send(GameMessage.newBuilder().setMsgSeq(m.msgSeq).setSenderId(id).setReceiverId(1).setProtocolVersion(2)
                        .setGameName(m.gameName).setAck(GameMessage.AckMsg.getDefaultInstance()).build())
                }
            }
            return l
        }
    }

    private fun joinMsg(seq: Long, game: String, name: String, st: PlayerStatus = PlayerStatus.VIEWING, version: Int = 2) =
        GameMessage.newBuilder().setMsgSeq(seq).setProtocolVersion(version).setGameName(game)
            .setJoin(GameMessage.JoinMsg.newBuilder().setPlayerName(name).setGameName(game).setRequestedStatus(st)).build()

    @Test
    fun duplicatesAreAnsweredButNeverExecutedTwice() {
        val m = host("t-dup")
        val r = Raw(m.engine.gamePort)
        r.send(joinMsg(0, "t-dup", "Raw"))
        r.send(joinMsg(0, "t-dup", "Raw"))
        r.send(joinMsg(0, "t-dup", "Raw"))
        val msgs = r.drain(300)
        val acks = msgs.filter { it.hasAck() && it.msgSeq == 0L }
        assertTrue(acks.size >= 3, "на каждый повтор — ACK; получено ${acks.size}")
        assertEquals(1, acks.map { it.receiverId }.toSet().size, "один и тот же id")
        waitUntil("ровно один новый участник") { m.view!!.players.size == 2 }
        assertEquals(2, m.view!!.players.size)
        val id = acks[0].receiverId
        r.id = id
        // Join с новым seq с того же endpoint возвращает существующий id
        r.send(joinMsg(5, "t-dup", "Raw"))
        val again = r.drain(250, autoAck = true).first { it.hasAck() && it.msgSeq == 5L }
        assertEquals(id, again.receiverId)
        assertEquals(2, m.view!!.players.size)
        // чужая версия протокола игнорируется без ACK
        r.send(joinMsg(6, "t-dup", "Raw", version = 1))
        assertTrue(r.drain(250, autoAck = true).none { it.hasAck() && it.msgSeq == 6L })
        // Leave: ACK и на повтор после удаления
        val leave = GameMessage.newBuilder().setMsgSeq(10).setSenderId(id).setReceiverId(1).setProtocolVersion(2)
            .setGameName("t-dup").setLeave(GameMessage.LeaveMsg.getDefaultInstance()).build()
        r.send(leave)
        assertTrue(r.drain(250, autoAck = true).any { it.hasAck() && it.msgSeq == 10L })
        waitUntil("участник удалён") { m.view!!.players.size == 1 }
        r.send(leave)
        assertTrue(r.drain(250).any { it.hasAck() && it.msgSeq == 10L }, "повтор Leave после удаления получает прежний ACK")
        assertEquals(1, m.view!!.players.size)
    }

    @Test
    fun silentParticipantIsRemovedByTimeout() {
        val m = host("t-timeout")
        val r = Raw(m.engine.gamePort)
        r.send(joinMsg(0, "t-timeout", "Ghost", PlayerStatus.PLAYING))
        assertNotNull(r.drain(300).firstOrNull { it.hasAck() })
        waitUntil("Ghost в игре") { m.view!!.players.size == 2 && m.view!!.snakes.size == 2 }
        // Ghost не отвечает ни ACK, ни Ping — через ~1 с удаляется вместе со змейкой
        waitUntil("Ghost удалён по тайм-ауту", 3000) { m.view!!.players.size == 1 && m.view!!.snakes.size == 1 }
    }

    @Test
    fun masterSendsStateRetransmitsUntilAcked() {
        val m = host("t-retx")
        val r = Raw(m.engine.gamePort)
        r.send(joinMsg(0, "t-retx", "Raw"))
        val msgs = r.drain(600)
        val states = msgs.filter { it.hasState() }
        assertTrue(states.isNotEmpty())
        val seqs = states.map { it.msgSeq }
        assertTrue(seqs.groupBy { it }.any { it.value.size >= 2 }, "неподтверждённый State повторяется с тем же seq: $seqs")
    }

    /**
     * Имитация сервера курса: клиент шлёт Join с новым именем игры, конфига у него нет.
     * Сервер сначала шлёт State (раньше ACK!), потом ACK, а конфиг отдаёт только в ответ на Discover.
     */
    @Test
    fun createOnServerWithUnknownConfigBuffersEarlyState() {
        val srv = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).also { it.soTimeout = 200 }
        val srvPort = srv.localPort
        val client = Node("Zed").also { nodes.add(it) }
        val sink = client.sink
        val eng = Engine(sink, enableMulticast = false, serverOverride = Endpoint("127.0.0.1", srvPort))
        eng.start()
        waitUntil("порт клиента") { eng.gamePort != 0 }
        try {
            eng.createOnServer("srv-game", "Zed")
            var join: GameMessage? = null
            var clientEp: java.net.SocketAddress? = null
            val deadline = System.currentTimeMillis() + 4000
            val announceCfg = GameConfig(25, 25, 3, 200)
            var acked = false
            var stateSeq = 0L
            var ackedState = false
            val w = World(announceCfg)
            var sentAnnouncement = false
            while (System.currentTimeMillis() < deadline && sink.view?.ready != true) {
                val buf = ByteArray(2000)
                val p = DatagramPacket(buf, buf.size)
                try {
                    srv.receive(p)
                } catch (e: java.net.SocketTimeoutException) {
                    continue
                }
                val m = GameMessage.parseFrom(buf.copyOf(p.length))
                clientEp = p.socketAddress
                val cp = p.port
                fun reply(x: GameMessage) {
                    val b = x.toByteArray()
                    srv.send(DatagramPacket(b, b.size, p.socketAddress))
                }
                when {
                    m.hasJoin() && join == null -> {
                        join = m
                        assertEquals("srv-game", m.gameName)
                        assertEquals("srv-game", m.join.gameName)
                        assertTrue(!m.hasSenderId() && !m.hasReceiverId(), "Join до регистрации без id")
                        w.players[1] = Player(1, "Robot", null, NodeRole.MASTER, PlayerType.ROBOT, 0, PlayerStatus.PLAYING)
                        w.players[2] = Player(2, "Zed", Endpoint("127.0.0.1", cp), NodeRole.DEPUTY, PlayerType.HUMAN, 0, PlayerStatus.PLAYING)
                        w.nextPlayerId = 3
                        w.placeSnake(1, w.findSpawn()!!)
                        w.placeSnake(2, w.findSpawn()!!)
                        w.refillFood()
                        w.stateOrder = 7
                        // State раньше ACK на Join
                        stateSeq = 100
                        reply(Codec.newMessage(stateSeq, "srv-game", 1, 2) { setState(GameMessage.StateMsg.newBuilder().setState(Codec.worldToState(w, 1))) })
                        reply(Codec.newMessage(m.msgSeq, "srv-game", 1, 2) { ack = GameMessage.AckMsg.getDefaultInstance() })
                        acked = true
                    }
                    m.hasJoin() -> {
                        // повтор Join — сервер ответил бы тем же ACK
                        reply(Codec.newMessage(m.msgSeq, "srv-game", 1, 2) { ack = GameMessage.AckMsg.getDefaultInstance() })
                    }
                    m.hasAck() && m.msgSeq == stateSeq -> ackedState = true
                    m.hasDiscover() -> {
                        sentAnnouncement = true
                        val ann = Codec.announcementOf(w, "srv-game", 1)
                        reply(Codec.newMessage(55, null, null, null) { setAnnouncement(GameMessage.AnnouncementMsg.newBuilder().addGames(ann)) })
                    }
                    m.hasPing() -> reply(Codec.newMessage(m.msgSeq, "srv-game", 1, 2) { ack = GameMessage.AckMsg.getDefaultInstance() })
                    else -> {}
                }
            }
            assertTrue(acked && sentAnnouncement, "клиент должен был прислать Join и Discover")
            waitUntil("клиент применил буферизованный State после получения конфига") { sink.view?.ready == true }
            assertTrue(ackedState, "ранний State подтверждён ещё до получения конфига")
            assertEquals(2, sink.view!!.selfId)
            assertEquals(7, sink.view!!.stateOrder)
            assertEquals(NodeRole.DEPUTY, sink.view!!.selfRole)
            assertEquals(2, sink.view!!.players.size)
            assertNotNull(clientEp)
        } finally {
            eng.crash()
            srv.close()
        }
    }
}
