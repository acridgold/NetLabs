package socks.clients

import socks.util.Log
import java.util.TreeMap

interface TrackedConnection {
    val id: Long
    val uid: String
    val clientAddr: String
    val target: String
    val startedAtMs: Long
    val bytesUp: Long
    val bytesDown: Long

    fun kill()
}

data class ConnectionView(
    val id: Long,
    val clientAddr: String,
    val target: String,
    val startedAtMs: Long,
    val bytesUp: Long,
    val bytesDown: Long,
)

data class ClientView(
    val uid: String,
    val banned: Boolean,
    val activeConnections: Int,
    val totalConnections: Long,
    val blockedAttempts: Long,
    val bytesUp: Long,
    val bytesDown: Long,
    val connections: List<ConnectionView>,
    val hiddenConnections: Int = 0,
)

data class SnapshotLimits(
    val maxClients: Int,
    val maxIdleClients: Int,
    val maxConnectionsPerClient: Int,
    val maxConnectionsTotal: Int,
) {
    companion object {
        val UNLIMITED = SnapshotLimits(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE)
    }
}

class Snapshot(
    val clients: List<ClientView>,
    val hiddenClients: Int,
    val activeConnections: Int,
)

class ClientRegistry(
    private val idleTtlMs: Long = DEFAULT_IDLE_TTL_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private class Record(val uid: String) {
        val connections = LinkedHashSet<TrackedConnection>()
        var banned = false
        var totalConnections = 0L
        var blockedAttempts = 0L
        var bytesUp = 0L
        var bytesDown = 0L
        var lastSeenMs = 0L
        var lastBlockedLogMs = 0L
        var idleKey: Long? = null
    }

    private val clients = HashMap<String, Record>()
    private val active = LinkedHashSet<String>()
    private val banned = LinkedHashSet<String>()
    private val idle = TreeMap<Long, String>()
    private var idleSeq = 0L
    private var activeConnections = 0

    fun isBanned(uid: String): Boolean = clients[uid]?.banned == true

    fun register(c: TrackedConnection) {
        val rec = clients.getOrPut(c.uid) { Record(c.uid) }
        rec.connections.add(c)
        rec.totalConnections++
        rec.lastSeenMs = clock()
        activeConnections++
        if (!rec.banned) {
            leaveIdle(rec)
            active.add(rec.uid)
        }
    }

    fun unregister(c: TrackedConnection) {
        val rec = clients[c.uid] ?: return
        if (!rec.connections.remove(c)) return
        activeConnections--
        rec.lastSeenMs = clock()
        if (rec.connections.isEmpty() && !rec.banned) {
            active.remove(rec.uid)
            enterIdle(rec)
        }
    }

    fun addTraffic(uid: String, up: Long, down: Long) {
        val rec = clients[uid] ?: return
        rec.bytesUp += up
        rec.bytesDown += down
    }

    fun onBlocked(uid: String) {
        val rec = clients[uid] ?: return
        rec.blockedAttempts++
        val now = clock()
        if (now - rec.lastBlockedLogMs >= BLOCKED_LOG_INTERVAL_MS) {
            rec.lastBlockedLogMs = now
            Log.access("$uid BLOCKED: клиент забанен (отклонено подключений: ${rec.blockedAttempts})")
        }
    }

    fun ban(uid: String): Int? {
        val rec = clients[uid] ?: return null
        rec.banned = true
        active.remove(uid)
        leaveIdle(rec)
        banned.add(uid)
        val victims = rec.connections.toList()
        Log.ban(uid, victims.size)
        victims.forEach { it.kill() }
        return victims.size
    }

    fun unban(uid: String): Boolean {
        val rec = clients[uid] ?: return false
        if (!rec.banned) return false
        rec.banned = false
        banned.remove(uid)
        if (rec.connections.isEmpty()) {
            rec.lastSeenMs = clock()
            enterIdle(rec)
        } else {
            active.add(uid)
        }
        Log.unban(uid)
        return true
    }

    fun prune() {
        val now = clock()
        while (true) {
            val oldest = idle.firstEntry() ?: return
            val rec = clients[oldest.value]
            if (rec != null && now - rec.lastSeenMs <= idleTtlMs) return
            idle.pollFirstEntry()
            if (rec != null) {
                rec.idleKey = null
                clients.remove(rec.uid)
            }
        }
    }

    fun snapshot(limits: SnapshotLimits = SnapshotLimits.UNLIMITED): Snapshot {
        val views = ArrayList<ClientView>()
        var connectionBudget = limits.maxConnectionsTotal

        fun view(rec: Record) {
            val shown = ArrayList<ConnectionView>()
            for (c in rec.connections) {
                if (shown.size >= limits.maxConnectionsPerClient || connectionBudget <= 0) break
                shown.add(ConnectionView(c.id, c.clientAddr, c.target, c.startedAtMs, c.bytesUp, c.bytesDown))
                connectionBudget--
            }
            views.add(
                ClientView(
                    uid = rec.uid,
                    banned = rec.banned,
                    activeConnections = rec.connections.size,
                    totalConnections = rec.totalConnections,
                    blockedAttempts = rec.blockedAttempts,
                    bytesUp = rec.bytesUp,
                    bytesDown = rec.bytesDown,
                    connections = shown,
                    hiddenConnections = rec.connections.size - shown.size,
                ),
            )
        }

        for (uid in banned) clients[uid]?.let(::view)

        var shownActive = 0
        for (uid in active) {
            if (shownActive >= limits.maxClients) break
            clients[uid]?.let(::view)
            shownActive++
        }

        var shownIdle = 0
        for (uid in idle.descendingMap().values) {
            if (shownIdle >= limits.maxIdleClients) break
            clients[uid]?.let(::view)
            shownIdle++
        }

        return Snapshot(views, clients.size - views.size, activeConnections)
    }

    private fun enterIdle(rec: Record) {
        leaveIdle(rec)
        val key = ++idleSeq
        rec.idleKey = key
        idle[key] = rec.uid
    }

    private fun leaveIdle(rec: Record) {
        rec.idleKey?.let { idle.remove(it) }
        rec.idleKey = null
    }

    private companion object {
        const val BLOCKED_LOG_INTERVAL_MS = 5_000L
        const val DEFAULT_IDLE_TTL_MS = 30 * 60 * 1000L
    }
}