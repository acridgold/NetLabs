package snake

import me.ippolitov.fit.snakes.v2.SnakesProto.GameMessage


class Stored(val ackReceiverId: Int?, val errorBytes: ByteArray?)

enum class Verdict { NEW, DUPLICATE, TOO_OLD }


class DedupWindow {
    var high: Long = -1
        private set
    private val seqs = LongArray(Const.DEDUP_WINDOW) { -1L }
    private val values = arrayOfNulls<Stored>(Const.DEDUP_WINDOW)

    fun classify(seq: Long): Verdict {
        if (high < 0 || seq > high) return Verdict.NEW
        if (seq < high - (Const.DEDUP_WINDOW - 1)) return Verdict.TOO_OLD
        val slot = (seq % Const.DEDUP_WINDOW).toInt()
        return if (seqs[slot] == seq) Verdict.DUPLICATE else Verdict.NEW
    }

    fun stored(seq: Long): Stored? {
        val slot = (seq % Const.DEDUP_WINDOW).toInt()
        return if (seqs[slot] == seq) values[slot] else null
    }

    fun record(seq: Long, s: Stored) {
        val slot = (seq % Const.DEDUP_WINDOW).toInt()
        seqs[slot] = seq
        values[slot] = s
        if (seq > high) high = seq
    }
}

class EndpointRecord {
    val window = DedupWindow()
    var knownId: Int? = null
}

enum class Kind { PING, STEER, STATE, STATUS, JOIN, LEAVE, ROLE, ERROR }

class Pending(
    val msg: GameMessage,
    val bytes: ByteArray,
    val kind: Kind,
    val firstSent: Long,
    var lastSent: Long,
    val expireAt: Long
) {
    val seq: Long get() = msg.msgSeq
}

class Peer(val ep: Endpoint) {
    var id: Int? = null
    var lastSent = 0L
    var lastRecv = 0L
    var linkActive = false
    var maxReliableSeq = -1L

    /** Окно отправки: переданы и ждут ACK; не больше [Const.MAX_PENDING_PER_PEER]. */
    val pending = LinkedHashMap<Long, Pending>()

    /** Ждут места в окне отправки и ещё не передавались; уходят в [pending] по мере подтверждений. */
    val backlog = LinkedHashMap<Long, Pending>()

    fun unacked(): List<Pending> = pending.values + backlog.values

    fun clearQueues() {
        pending.clear()
        backlog.clear()
    }
}

class SeqExhausted : Exception("исчерпан счётчик msg_seq")


class Comms(private val tx: Transport, private val clock: () -> Long) {
    var gameName: String = ""
    var selfId: Int? = null
    private var seqCounter = 0L
    val peers = HashMap<Endpoint, Peer>()
    private val records = HashMap<Pair<String, Endpoint>, EndpointRecord>()

    fun nextSeq(): Long {
        if (seqCounter == Long.MAX_VALUE) throw SeqExhausted()
        return seqCounter++
    }

    fun peer(ep: Endpoint): Peer = peers.getOrPut(ep) { Peer(ep) }

    fun record(game: String, ep: Endpoint): EndpointRecord? = records[Pair(game, ep)]


    fun recordOrCreate(game: String, ep: Endpoint): EndpointRecord? {
        val key = Pair(game, ep)
        val ex = records[key]
        if (ex != null) return ex
        if (records.size >= Const.MAX_ENDPOINT_RECORDS) {
            Log.w("Comms", "бюджет записей дедупликации исчерпан (${records.size}); endpoint $ep не допускается")
            return null
        }
        val r = EndpointRecord()
        records[key] = r
        return r
    }

    // ------------------------------------------------------------ отправка

    private fun transmit(peer: Peer, bytes: ByteArray, msg: GameMessage, retry: Boolean) {
        tx.send(peer.ep, bytes)
        peer.lastSent = clock()
        Log.t("TX", "${if (retry) "повтор " else ""}-> ${peer.ep} [${bytes.size}Б] ${Codec.brief(msg)}")
        if (msg.typeCase != GameMessage.TypeCase.STATE) Log.t("TX", "   ${Codec.full(msg)}")
    }


    fun sendReliable(
        dest: Endpoint, kind: Kind, ids: Boolean = true, expireAfterMs: Long? = null,
        fill: GameMessage.Builder.() -> Unit
    ): Long {
        val peer = peer(dest)
        val now = clock()
        if (kind == Kind.PING && peer.pending.values.any { it.kind == Kind.PING }) return -1
        if (kind == Kind.STEER || kind == Kind.STATE) {
            for (queue in arrayOf(peer.pending, peer.backlog)) {
                val it = queue.entries.iterator()
                while (it.hasNext()) {
                    val e = it.next()
                    if (e.value.kind == kind) {
                        Log.t("Comms", "заменяем устаревшее ${kind} seq=${e.key} для $dest")
                        it.remove()
                    }
                }
            }
        }
        if (peer.pending.size >= Const.MAX_PENDING_PER_PEER) {
            // Окно отправки занято. Уступить место может только Ping (операции он не несёт).
            // Остальное не вытесняется и не отбрасывается: новое сообщение ждёт в backlog, пока ACK освободит место.
            val ping = peer.pending.values.firstOrNull { it.kind == Kind.PING }
            if (ping != null) {
                peer.pending.remove(ping.seq)
                Log.d("Comms", "окно отправки к $dest занято — Ping seq=${ping.seq} уступает место $kind")
            } else if (kind == Kind.PING) {
                return -1
            }
        }
        val seq = nextSeq()
        val msg = Codec.newMessage(
            seq, gameName, if (ids) selfId else null, if (ids) peer.id else null, fill
        )
        val bytes = Codec.encode(msg)
        val p = Pending(msg, bytes, kind, now, now, if (expireAfterMs != null) now + expireAfterMs else Long.MAX_VALUE)
        peer.backlog[seq] = p
        val windowStart = seq - (Const.DEDUP_WINDOW - 1)
        for (queue in arrayOf(peer.pending, peer.backlog)) {
            val it2 = queue.entries.iterator()
            while (it2.hasNext()) {
                val e = it2.next()
                if (e.key < windowStart) {
                    Log.w(
                        "Comms",
                        "прекращаем повтор ${e.value.kind} seq=${e.key} к $dest: вышел из окна (последний seq=$seq)"
                    )
                    it2.remove()
                }
            }
        }
        if (seq > peer.maxReliableSeq) peer.maxReliableSeq = seq
        promote(peer, now)
        if (peer.backlog.containsKey(seq)) {
            Log.w(
                "Comms",
                "окно отправки к $dest занято (${peer.pending.size}) — $kind seq=$seq ждёт подтверждений (в ожидании: ${peer.backlog.size})"
            )
        }
        return seq
    }

    /** Передаёт ожидающие сообщения в порядке постановки, пока в окне отправки есть место. */
    private fun promote(peer: Peer, now: Long) {
        val it = peer.backlog.values.iterator()
        while (peer.pending.size < Const.MAX_PENDING_PER_PEER && it.hasNext()) {
            val p = it.next()
            it.remove()
            p.lastSent = now
            peer.pending[p.seq] = p
            transmit(peer, p.bytes, p.msg, false)
        }
    }


    fun sendAck(dest: Endpoint, seq: Long, receiverId: Int?, senderId: Int? = null) {
        val from = senderId ?: selfId
        val msg = Codec.newMessage(seq, gameName, from, receiverId) { ack = GameMessage.AckMsg.getDefaultInstance() }
        val bytes = Codec.encode(msg)
        tx.send(dest, bytes)
        peers[dest]?.lastSent = clock()
        Log.t("TX", "-> $dest [${bytes.size}Б] ${Codec.brief(msg)}")
    }


    fun resendStored(dest: Endpoint, seq: Long, st: Stored) {
        val eb = st.errorBytes
        if (eb != null) {
            tx.send(dest, eb)
            peers[dest]?.lastSent = clock()
            Log.t("TX", "-> $dest [${eb.size}Б] повтор сохранённого ErrorMsg в ответ на дубликат seq=$seq")
        } else {
            sendAck(dest, seq, st.ackReceiverId)
        }
    }


    fun sendUnreliable(dest: Endpoint?, fill: GameMessage.Builder.() -> Unit, game: String? = null) {
        val msg = Codec.newMessage(nextSeq(), game, null, null, fill)
        val bytes = Codec.encode(msg)
        if (dest == null) {
            tx.sendMulticast(bytes)
            Log.t("TX", "-> multicast [${bytes.size}Б] ${Codec.brief(msg)}")
        } else {
            tx.send(dest, bytes)
            Log.t("TX", "-> $dest [${bytes.size}Б] ${Codec.brief(msg)}")
        }
    }

    // ------------------------------------------------------------ приём подтверждений

    fun pendingOf(src: Endpoint, seq: Long): Pending? = peers[src]?.let { it.pending[seq] ?: it.backlog[seq] }

    fun removePending(src: Endpoint, seq: Long) {
        val peer = peers[src] ?: return
        if (peer.pending.remove(seq) != null) promote(peer, clock())
        else peer.backlog.remove(seq)
    }

    fun touchRecv(ep: Endpoint) {
        peers[ep]?.lastRecv = clock()
    }

    // ------------------------------------------------------------ таймеры

    fun retransmitTick(now: Long) {
        for (peer in peers.values) {
            if (peer.pending.isEmpty() && peer.backlog.isEmpty()) continue
            val snapshot = ArrayList(peer.pending.values)
            for (p in snapshot) {
                if (p.expireAt <= now) {
                    peer.pending.remove(p.seq)
                    Log.d("Comms", "срок повторов ${p.kind} seq=${p.seq} к ${peer.ep} истёк")
                    continue
                }
                if (now - p.lastSent >= Const.RETRANSMIT_MS) {
                    p.lastSent = now
                    transmit(peer, p.bytes, p.msg, true)
                }
            }
            val waiting = peer.backlog.values.iterator()
            while (waiting.hasNext()) {
                val p = waiting.next()
                if (p.expireAt <= now) {
                    waiting.remove()
                    Log.d("Comms", "срок ${p.kind} seq=${p.seq} к ${peer.ep} истёк до отправки")
                }
            }
            promote(peer, now)
        }
    }


    fun pingTick(now: Long) {
        for (peer in peers.values.toList()) {
            if (!peer.linkActive) continue
            if (now - peer.lastSent >= Const.PING_MS) {
                sendReliable(peer.ep, Kind.PING) { ping = GameMessage.PingMsg.getDefaultInstance() }
            }
        }
    }

    // ------------------------------------------------------------ управление соседями

    fun dropPeer(ep: Endpoint) {
        val p = peers.remove(ep)
        if (p != null) {
            Log.d("Comms", "сосед $ep удалён, отброшено неподтверждённых: ${p.pending.size + p.backlog.size}")
        }
    }


    fun movePending(from: Endpoint, to: Endpoint, newReceiverId: Int?) {
        val src = peers[from] ?: return
        val dst = peer(to)
        val moved = src.unacked()
        src.clearQueues()
        for (p in moved) {
            if (dst.backlog.isEmpty() && dst.pending.size >= Const.MAX_PENDING_PER_PEER) {
                val ping = dst.pending.values.firstOrNull { it.kind == Kind.PING }
                if (ping != null) {
                    dst.pending.remove(ping.seq)
                    Log.d("Comms", "окно отправки к $to занято при переносе — Ping seq=${ping.seq} уступает место")
                }
            }
            // Места в окне нет: перенесённый запрос не отбрасывается, а ждёт подтверждений в backlog.
            val wait = dst.backlog.isNotEmpty() || dst.pending.size >= Const.MAX_PENDING_PER_PEER
            if (wait && p.kind == Kind.PING) {
                Log.d("Comms", "окно отправки к $to занято при переносе — Ping seq=${p.seq} не переносится")
                continue
            }
            val b = p.msg.toBuilder()
            if (newReceiverId != null) b.receiverId = newReceiverId else b.clearReceiverId()
            val m = b.build()
            val np = Pending(m, Codec.encode(m), p.kind, p.firstSent, 0L, p.expireAt)
            if (wait) dst.backlog[p.seq] = np else dst.pending[p.seq] = np
            if (p.seq > dst.maxReliableSeq) dst.maxReliableSeq = p.seq
            Log.i(
                "Comms",
                "запрос ${p.kind} seq=${p.seq} перенесён $from -> $to (receiver_id=$newReceiverId)" +
                        if (wait) ", ждёт места в окне отправки" else ""
            )
        }
    }


    fun gc(now: Long) {
        val it = peers.entries.iterator()
        while (it.hasNext()) {
            val p = it.next().value
            if (!p.linkActive && p.pending.isEmpty() && p.backlog.isEmpty() && now - p.lastSent > 5000) it.remove()
        }
    }
}
