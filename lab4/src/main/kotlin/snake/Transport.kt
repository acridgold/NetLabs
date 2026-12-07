package snake

import java.io.IOException
import java.net.*

private const val GAME_PORT_BASE_DEFAULT = 9200
private const val GAME_PORT_TRIES = 20

fun multicastInterfaces(): List<NetworkInterface> {
    val res = ArrayList<NetworkInterface>()
    try {
        val all = NetworkInterface.getNetworkInterfaces() ?: return res
        for (ni in all) {
            try {
                if (!ni.isUp || !ni.supportsMulticast()) continue
                if (ni.isLoopback || ni.isPointToPoint) continue
                if (ni.inetAddresses.toList().none { it is Inet4Address }) continue
                res.add(ni)
            } catch (e: SocketException) {
                Log.w("Net", "интерфейс ${ni.name} пропущен: $e")
            }
        }
    } catch (e: Exception) {
        Log.w("Net", "не удалось перечислить сетевые интерфейсы: $e")
    }
    return res
}

fun localIpv4Addresses(): Set<String> {
    val res = HashSet<String>()
    try {
        for (ni in NetworkInterface.getNetworkInterfaces() ?: return res) {
            for (a in ni.inetAddresses) if (a is Inet4Address) res.add(a.hostAddress)
        }
    } catch (e: Exception) {
        Log.w("Net", "локальные адреса недоступны: $e")
    }
    return res
}

private fun openGameSocket(): MulticastSocket {
    val any = InetAddress.getByName("0.0.0.0") // строго IPv4: без dual-stack сюрпризов
    val base = Integer.getInteger("snake.game.port", GAME_PORT_BASE_DEFAULT)
    if (base > 0) {
        for (p in base until minOf(base + GAME_PORT_TRIES, 65536)) {
            val s = MulticastSocket(null)
            try {
                s.reuseAddress = false // иначе два экземпляра смогут занять один порт, и unicast уйдёт «не туда»
                s.bind(InetSocketAddress(any, p))
                return s
            } catch (e: SocketException) {
                try {
                    s.close()
                } catch (_: Exception) {
                }
            }
        }
        Log.w("Net", "порты $base..${base + GAME_PORT_TRIES - 1} заняты — берём случайный (файрвол может его резать!)")
    }
    val s = MulticastSocket(null)
    s.reuseAddress = false
    s.bind(InetSocketAddress(any, 0))
    return s
}

class Transport(private val onPacket: (Endpoint, ByteArray) -> Unit) {
    private val socket = openGameSocket()
    private val group: InetAddress = InetAddress.getByName(Const.MULTICAST_GROUP)

    @Volatile
    private var closed = false

    @Volatile
    private var ifaces: List<NetworkInterface> = emptyList()
    private val thread = Thread({ rxLoop() }, "udp-rx-game")
    val localPort: Int = socket.localPort

    init {
        Log.i(
            "Net",
            "игровой UDP-сокет открыт на ${socket.localAddress}:$localPort; адреса этой машины: ${localIpv4Addresses()}. " +
                    "Если другие не могут присоединиться — откройте UDP $localPort во входящих (open-firewall.sh)"
        )
        refreshInterfaces()
        thread.isDaemon = true
        thread.start()
    }

    fun refreshInterfaces() {
        val list = multicastInterfaces()
        val names = list.joinToString { it.name }
        if (names != ifaces.joinToString { it.name }) Log.i("Net", "multicast-интерфейсы отправки: [$names]")
        ifaces = list
    }

    fun send(dest: Endpoint, data: ByteArray) {
        if (closed) return
        try {
            val addr = InetAddress.getByAddress(ipv4ToBytes(dest.ip))
            socket.send(DatagramPacket(data, data.size, addr, dest.port))
        } catch (e: IOException) {
            Log.w("Net", "ошибка отправки на $dest: $e")
        }
    }

    fun sendMulticast(data: ByteArray) {
        if (closed) return
        val list = ifaces
        if (list.isEmpty()) Log.d("Net", "нет интерфейсов для multicast-отправки")
        for (ni in list) {
            try {
                socket.networkInterface = ni
                socket.send(DatagramPacket(data, data.size, group, Const.MULTICAST_PORT))
                Log.t("Net", "multicast ${data.size}Б через ${ni.name}")
            } catch (e: IOException) {
                Log.w("Net", "multicast через ${ni.name} не удался: $e")
            }
        }
    }

    private fun rxLoop() {
        val buf = ByteArray(65536)
        val pkt = DatagramPacket(buf, buf.size)
        while (!closed) {
            try {
                pkt.length = buf.size
                socket.receive(pkt)
                val a = pkt.address
                if (a !is Inet4Address) {
                    Log.t("Net", "пакет не от IPv4-адреса $a — игнор")
                    continue
                }
                Log.t("Net", "UDP-пакет ${pkt.length}Б от ${a.hostAddress}:${pkt.port} принят сокетом :$localPort")
                onPacket(Endpoint(a.hostAddress, pkt.port), buf.copyOfRange(pkt.offset, pkt.offset + pkt.length))
            } catch (e: SocketException) {
                if (!closed) Log.e("Net", "приём остановлен: $e")
                break
            } catch (e: IOException) {
                Log.w("Net", "ошибка приёма: $e")
            } catch (e: Throwable) {
                Log.e("Net", "необработанная ошибка в приёмном потоке", e)
            }
        }
        Log.d("Net", "приёмный поток игрового сокета :$localPort завершён")
    }

    fun close() {
        if (closed) return
        closed = true
        Log.i("Net", "игровой UDP-сокет :$localPort закрывается")
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }
}

class MulticastListener(private val onPacket: (Endpoint, ByteArray) -> Unit) {
    private var socket: MulticastSocket? = null
    private val joined = HashSet<String>()
    private val group: InetAddress = InetAddress.getByName(Const.MULTICAST_GROUP)

    @Volatile
    private var closed = false
    private var thread: Thread? = null

    private fun open(): Boolean {
        return try {
            val s = MulticastSocket(null)
            s.reuseAddress = true
            s.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), Const.MULTICAST_PORT))
            socket = s
            val t = Thread({ rxLoop(s) }, "udp-rx-multicast")
            t.isDaemon = true
            t.start()
            thread = t
            Log.i("Net", "multicast-приёмник слушает порт ${Const.MULTICAST_PORT}")
            true
        } catch (e: Exception) {
            Log.w("Net", "не удалось открыть multicast-приёмник: $e")
            socket = null
            false
        }
    }

    /** Вызывается периодически: (пере)открывает сокет и вступает в группу на новых интерфейсах. */
    fun refresh() {
        if (closed) return
        if (socket == null && !open()) return
        val s = socket ?: return
        for (ni in multicastInterfaces()) {
            if (ni.name in joined) continue
            try {
                s.joinGroup(InetSocketAddress(group, 0), ni)
                joined.add(ni.name)
                Log.i("Net", "вступили в $group на интерфейсе ${ni.name}")
            } catch (e: Exception) {
                Log.w("Net", "не удалось вступить в группу на ${ni.name}: $e")
                joined.add(ni.name) // не долбим сбойный интерфейс каждый раз
            }
        }
    }

    private fun rxLoop(s: MulticastSocket) {
        val buf = ByteArray(65536)
        val pkt = DatagramPacket(buf, buf.size)
        while (!closed) {
            try {
                pkt.length = buf.size
                s.receive(pkt)
                val a = pkt.address
                if (a !is Inet4Address) continue
                onPacket(Endpoint(a.hostAddress, pkt.port), buf.copyOfRange(pkt.offset, pkt.offset + pkt.length))
            } catch (e: SocketException) {
                if (!closed) Log.e("Net", "multicast-приём остановлен: $e")
                break
            } catch (e: Throwable) {
                Log.w("Net", "ошибка multicast-приёма: $e")
            }
        }
    }

    fun close() {
        closed = true
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }
}