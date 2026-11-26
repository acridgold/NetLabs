package socks.clients

import socks.util.Log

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

class ClientRegistry(
    private val idleTtlMs: Long = DEFAULT_IDLE_TTL_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private class Record(val uid: String) {
        val connections = LinkedHashSet<TrackedConnection>()
        var banned = false
        var totalConnections = 0L
        var blockedAttempts = 0L
        var closedUp = 0L
        var closedDown = 0L
        var lastSeenMs = 0L
        var lastBlockedLogMs = 0L
    }

    private val clients = LinkedHashMap<String, Record>()

    fun isBanned(uid: String): Boolean = clients[uid]?.banned == true

    fun register(c: TrackedConnection) {
        val rec = clients.getOrPut(c.uid) { Record(c.uid) }
        rec.connections.add(c)
        rec.totalConnections++
        rec.lastSeenMs = clock()
    }

    fun unregister(c: TrackedConnection) {
        val rec = clients[c.uid] ?: return
        if (rec.connections.remove(c)) {
            rec.closedUp += c.bytesUp
            rec.closedDown += c.bytesDown
            rec.lastSeenMs = clock()
        }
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
        val victims = rec.connections.toList()
        Log.ban(uid, victims.size)
        victims.forEach { it.kill() }
        return victims.size
    }

    fun unban(uid: String): Boolean {
        val rec = clients[uid] ?: return false
        if (!rec.banned) return false
        rec.banned = false
        Log.unban(uid)
        return true
    }

    fun prune() {
        val now = clock()
        clients.values.removeIf { !it.banned && it.connections.isEmpty() && now - it.lastSeenMs > idleTtlMs }
    }

    fun snapshot(maxConnectionsPerClient: Int = Int.MAX_VALUE): List<ClientView> =
        clients.values.map { r ->
            var up = r.closedUp
            var down = r.closedDown
            val shown = ArrayList<ConnectionView>(minOf(r.connections.size, maxConnectionsPerClient))
            for (c in r.connections) {
                up += c.bytesUp
                down += c.bytesDown
                if (shown.size < maxConnectionsPerClient) {
                    shown.add(ConnectionView(c.id, c.clientAddr, c.target, c.startedAtMs, c.bytesUp, c.bytesDown))
                }
            }
            ClientView(
                uid = r.uid,
                banned = r.banned,
                activeConnections = r.connections.size,
                totalConnections = r.totalConnections,
                blockedAttempts = r.blockedAttempts,
                bytesUp = up,
                bytesDown = down,
                connections = shown,
                hiddenConnections = r.connections.size - shown.size,
            )
        }

    private companion object {
        const val BLOCKED_LOG_INTERVAL_MS = 5_000L
        const val DEFAULT_IDLE_TTL_MS = 30 * 60 * 1000L
    }
}
