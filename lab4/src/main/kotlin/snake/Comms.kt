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
    val pending = LinkedHashMap<Long, Pending>()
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
            val it = peer.pending.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e.value.kind == kind) {
                    Log.t("Comms", "заменяем устаревшее ${kind} seq=${e.key} для $dest")
                    it.remove()
                }
            }
        }
        if (peer.pending.size >= Const.MAX_PENDING_PER_PEER) {
            // Steer жертвой не является: его может заменить только более новая команда поворота (заменена выше)
            val periodic = kind == Kind.PING || kind == Kind.STATE
            val victim = peer.pending.values.firstOrNull { it.kind == Kind.PING || it.kind == Kind.STATE }
                ?: if (periodic) null
                else peer.pending.entries.filter { it.value.kind != Kind.STEER }.minByOrNull { it.key }?.value
            if (victim != null) {
                peer.pending.remove(victim.seq)
                Log.w("Comms", "очередь к $dest переполнена — отброшено ${victim.kind} seq=${victim.seq} ради $kind")
            } else {
                Log.w(
                    "Comms",
                    "очередь к $dest переполнена управляющими операциями (${peer.pending.size}) — $kind не отправлено"
                )
                return -1
            }
        }
        val seq = nextSeq()
        val msg = Codec.newMessage(
            seq, gameName, if (ids) selfId else null, if (ids) peer.id else null, fill
        )
        val bytes = Codec.encode(msg)
        val p = Pending(msg, bytes, kind, now, now, if (expireAfterMs != null) now + expireAfterMs else Long.MAX_VALUE)
        peer.pending[seq] = p
        val windowStart = seq - (Const.DEDUP_WINDOW - 1)
        val it2 = peer.pending.entries.iterator()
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
        if (seq > peer.maxReliableSeq) peer.maxReliableSeq = seq
        transmit(peer, bytes, msg, false)
        return seq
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

    fun pendingOf(src: Endpoint, seq: Long): Pending? = peers[src]?.pending?.get(seq)

    fun removePending(src: Endpoint, seq: Long) {
        peers[src]?.pending?.remove(seq)
    }

    fun touchRecv(ep: Endpoint) {
        peers[ep]?.lastRecv = clock()
    }

    // ------------------------------------------------------------ таймеры

    fun retransmitTick(now: Long) {
        for (peer in peers.values) {
            if (peer.pending.isEmpty()) continue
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
        if (p != null) Log.d("Comms", "сосед $ep удалён, отброшено неподтверждённых: ${p.pending.size}")
    }


    fun movePending(from: Endpoint, to: Endpoint, newReceiverId: Int?) {
        val src = peers[from] ?: return
        val dst = peer(to)
        val moved = ArrayList(src.pending.values)
        src.pending.clear()
        for (p in moved) {
            if (dst.pending.size >= Const.MAX_PENDING_PER_PEER) {
                // Steer не удаляем: заменять его может только новая команда поворота
                val victim = dst.pending.values.firstOrNull {
                    it.kind == Kind.PING || it.kind == Kind.STATE
                }
                if (victim != null) {
                    dst.pending.remove(victim.seq)
                    Log.w(
                        "Comms",
                        "очередь к $to переполнена при переносе — отброшено ${victim.kind} seq=${victim.seq}"
                    )
                } else {
                    Log.w(
                        "Comms",
                        "очередь к $to переполнена при переносе управляющими операциями — запрос ${p.kind} seq=${p.seq} отброшен"
                    )
                    continue
                }
            }
            val b = p.msg.toBuilder()
            if (newReceiverId != null) b.receiverId = newReceiverId else b.clearReceiverId()
            val m = b.build()
            val np = Pending(m, Codec.encode(m), p.kind, p.firstSent, 0L, p.expireAt)
            dst.pending[p.seq] = np
            if (p.seq > dst.maxReliableSeq) dst.maxReliableSeq = p.seq
            Log.i("Comms", "запрос ${p.kind} seq=${p.seq} перенесён $from -> $to (receiver_id=$newReceiverId)")
        }
    }


    fun gc(now: Long) {
        val it = peers.entries.iterator()
        while (it.hasNext()) {
            val p = it.next().value
            if (!p.linkActive && p.pending.isEmpty() && now - p.lastSent > 5000) it.remove()
        }
    }
}
