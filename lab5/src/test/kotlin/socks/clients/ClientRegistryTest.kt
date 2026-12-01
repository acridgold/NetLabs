package socks.clients

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClientRegistryTest {
    private class FakeConn(
        override val id: Long,
        override val uid: String,
        private val registry: ClientRegistry,
        var up: Long = 0,
        var down: Long = 0,
    ) : TrackedConnection {
        var killed = false
        override val clientAddr: String = "$uid:1000"
        override val target: String = "example.com:443"
        override val startedAtMs: Long = 0L
        override val bytesUp: Long get() = up
        override val bytesDown: Long get() = down

        override fun kill() {
            killed = true
            registry.unregister(this)
        }
    }

    @Test
    fun banClosesAllConnectionsOfClientAndBlocksIt() {
        val r = ClientRegistry()
        val a = FakeConn(1, "10.0.0.1", r)
        val b = FakeConn(2, "10.0.0.1", r)
        val other = FakeConn(3, "10.0.0.2", r)
        listOf(a, b, other).forEach { r.register(it) }

        assertEquals(2, r.ban("10.0.0.1"))

        assertTrue(a.killed)
        assertTrue(b.killed)
        assertFalse(other.killed)
        assertTrue(r.isBanned("10.0.0.1"))
        assertFalse(r.isBanned("10.0.0.2"))
    }

    @Test
    fun banUnknownClientReturnsNull() {
        assertNull(ClientRegistry().ban("1.2.3.4"))
    }

    @Test
    fun unbanAllowsClientAgain() {
        val r = ClientRegistry()
        r.register(FakeConn(1, "10.0.0.1", r))
        r.ban("10.0.0.1")
        assertTrue(r.unban("10.0.0.1"))
        assertFalse(r.isBanned("10.0.0.1"))
        assertFalse(r.unban("10.0.0.1"))
    }

    @Test
    fun trafficIsAccumulatedIncrementally() {
        val r = ClientRegistry()
        val a = FakeConn(1, "10.0.0.1", r)
        val b = FakeConn(2, "10.0.0.1", r)
        r.register(a)
        r.register(b)
        r.addTraffic("10.0.0.1", 100, 200)
        r.addTraffic("10.0.0.1", 1, 2)
        r.unregister(a)

        val view = r.snapshot().clients.single()
        assertEquals(101L, view.bytesUp)
        assertEquals(202L, view.bytesDown)
        assertEquals(1, view.activeConnections)
        assertEquals(2L, view.totalConnections)
    }

    @Test
    fun idleClientsArePrunedWithoutSnapshot() {
        var now = 0L
        val r = ClientRegistry(idleTtlMs = 1000, clock = { now })
        val a = FakeConn(1, "10.0.0.1", r)
        val banned = FakeConn(2, "10.0.0.2", r)
        r.register(a)
        r.register(banned)
        r.ban("10.0.0.2")
        r.unregister(a)
        now = 5000
        r.prune()
        assertEquals(listOf("10.0.0.2"), r.snapshot().clients.map { it.uid })
        assertEquals(0, r.snapshot().hiddenClients)
    }

    @Test
    fun activeClientsAreNotPruned() {
        var now = 0L
        val r = ClientRegistry(idleTtlMs = 1000, clock = { now })
        r.register(FakeConn(1, "10.0.0.1", r))
        now = 5000
        r.prune()
        assertEquals(1, r.snapshot().clients.size)
    }

    @Test
    fun pruneRemovesOnlyExpiredIdleClientsInOrder() {
        var now = 0L
        val r = ClientRegistry(idleTtlMs = 1000, clock = { now })
        val a = FakeConn(1, "10.0.0.1", r)
        val b = FakeConn(2, "10.0.0.2", r)
        r.register(a)
        r.register(b)
        now = 100
        r.unregister(a)
        now = 900
        r.unregister(b)
        now = 1500
        r.prune()
        assertEquals(listOf("10.0.0.2"), r.snapshot().clients.map { it.uid })
    }

    @Test
    fun snapshotLimitsListedConnectionsButKeepsTotals() {
        val r = ClientRegistry()
        repeat(5) { r.register(FakeConn(it.toLong(), "10.0.0.1", r)) }
        r.addTraffic("10.0.0.1", 50, 100)
        val snapshot = r.snapshot(SnapshotLimits(10, 10, 2, 100))
        val view = snapshot.clients.single()
        assertEquals(5, view.activeConnections)
        assertEquals(2, view.connections.size)
        assertEquals(3, view.hiddenConnections)
        assertEquals(50L, view.bytesUp)
        assertEquals(100L, view.bytesDown)
        assertEquals(5, snapshot.activeConnections)
    }

    @Test
    fun snapshotLimitsNumberOfListedClients() {
        val r = ClientRegistry()
        repeat(5) { r.register(FakeConn(it.toLong(), "10.0.0.$it", r)) }
        val snapshot = r.snapshot(SnapshotLimits(2, 10, 10, 100))
        assertEquals(2, snapshot.clients.size)
        assertEquals(3, snapshot.hiddenClients)
        assertEquals(5, snapshot.activeConnections)
    }

    @Test
    fun snapshotLimitsTotalListedConnections() {
        val r = ClientRegistry()
        repeat(4) { r.register(FakeConn(it.toLong(), "10.0.0.1", r)) }
        repeat(4) { r.register(FakeConn(10L + it, "10.0.0.2", r)) }
        val snapshot = r.snapshot(SnapshotLimits(10, 10, 10, 5))
        assertEquals(5, snapshot.clients.sumOf { it.connections.size })
    }

    @Test
    fun bannedClientsAreAlwaysListedAndIdleAreLimited() {
        var now = 0L
        val r = ClientRegistry(clock = { now })
        val conns = (1..4).map { FakeConn(it.toLong(), "10.0.0.$it", r) }
        conns.forEach { r.register(it) }
        r.ban("10.0.0.1")
        now = 10
        r.unregister(conns[1])
        now = 20
        r.unregister(conns[2])
        now = 30
        r.unregister(conns[3])
        val uids = r.snapshot(SnapshotLimits(10, 1, 10, 100)).clients.map { it.uid }
        assertEquals(listOf("10.0.0.1", "10.0.0.4"), uids)
    }
}