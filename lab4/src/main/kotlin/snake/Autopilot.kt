package snake

import java.util.*

/** Сценарий автопилота. */
enum class AutopilotMode(val title: String) {
    /** Мирный: гонится за едой, чужих обходит, выживание важнее всего. */
    EAT("Еда"),

    /** Охотник: давит территорию соперников, преследует головы и ищет ходы, после которых соперник врезается. */
    KILL("Охота");

    val next: AutopilotMode get() = if (this == EAT) KILL else EAT
}

/**
 * Память автопилота между ходами: нужна, чтобы «Охота» не ходила кругами.
 *  - штраф за возвращение на недавно посещённые клетки;
 *  - если змейка кружит (мало разных клеток за последние ходы) или охота длится слишком долго без добычи —
 *    на время включается мирный режим «Еда», затем охота возобновляется.
 */
class AutopilotMemory {
    private val recent = ArrayList<Coord>()
    private var huntTurns = 0
    private var calmLeft = 0
    private var lastScore = Int.MIN_VALUE

    fun reset() {
        recent.clear()
        huntTurns = 0
        calmLeft = 0
        lastScore = Int.MIN_VALUE
    }

    fun count(c: Coord): Int = recent.count { it == c }

    fun advance(mode: AutopilotMode, head: Coord, score: Int): AutopilotMode {
        recent.add(head)
        if (recent.size > 30) recent.removeAt(0)
        if (lastScore != Int.MIN_VALUE && score > lastScore) huntTurns = 0 // была добыча — терпение восстановлено
        lastScore = score
        if (mode != AutopilotMode.KILL) {
            huntTurns = 0
            calmLeft = 0
            return mode
        }
        if (calmLeft > 0) {
            calmLeft--
            return AutopilotMode.EAT
        }
        val looping = recent.size >= 24 && recent.toSet().size <= 14
        if (looping || ++huntTurns > 45) {
            Log.i("Autopilot", "охота буксует (${if (looping) "кружим" else "долго без добычи"}) — 25 ходов едим")
            calmLeft = 25
            huntTurns = 0
            recent.clear()
            return AutopilotMode.EAT
        }
        return AutopilotMode.KILL
    }
}

object Autopilot {
    class Choice(
        val dir: Dir,
        val deathRisk: Double,
        val killRate: Double,
        val score: Double,
        val mode: AutopilotMode = AutopilotMode.EAT
    )

    /** Веса оценки позиции для сценария. */
    private class Weights(
        val riskTolerance: Double, // насколько больший риск смерти готовы терпеть ради оценки
        val squeeze: Double,       // сжатие свободной области соперников
        val kill: Double,          // убийство в «номинальном» ходе соперников
        val killRate: Double,      // доля вариантов ходов соперников, при которых кто-то гибнет, а мы нет
        val scoreDelta: Double,    // очки, полученные за этот ход
        val food: Double,          // притяжение к еде
        val chase: Double,         // притяжение к головам соперников
        val revisit: Double        // штраф за каждую недавнюю остановку в этой клетке
    )

    private val EAT_W = Weights(1e-9, 1.5, 150.0, 100.0, 250.0, 200.0, 0.1, 1.5)
    private val KILL_W = Weights(0.12, 4.0, 2500.0, 1500.0, 60.0, 25.0, 3.0, 6.0)

    private fun weightsOf(mode: AutopilotMode) = if (mode == AutopilotMode.KILL) KILL_W else EAT_W

    fun choose(
        w: World,
        me: Int,
        knownEnemyDirs: Map<Int, Dir>?,
        mode: AutopilotMode = AutopilotMode.EAT,
        memory: AutopilotMemory = AutopilotMemory(),
        rnd: Random = Random()
    ): Choice? {
        val mine = w.snakes[me] ?: return null
        val eff = memory.advance(mode, mine.head, w.players[me]?.score ?: 0)
        val wt = weightsOf(eff)
        val enemies = w.snakes.values.filter { it.playerId != me }
        val candidates = Dir.values().filter { !w.isUTurn(mine, it) }
        if (candidates.isEmpty()) return null

        val options: List<List<Dir>> = enemies.map { e ->
            if (knownEnemyDirs != null) {
                val k = knownEnemyDirs[e.playerId]
                listOf(if (k != null && !w.isUTurn(e, k)) k else e.direction)
            } else {
                Dir.values().filter { !w.isUTurn(e, it) }
            }
        }
        val nominalIdx = enemies.indices.map { i -> options[i].indexOf(enemies[i].direction).coerceAtLeast(0) }
        val total = options.fold(1) { a, o -> a * o.size }

        val results = ArrayList<Choice>()
        for (c in candidates) {
            var deaths = 0
            var kills = 0
            var nominalWorld: World? = null
            var nominalRep: TurnReport? = null
            for (code in 0 until total) {
                var rest = code
                val steers = HashMap<Int, Dir>()
                steers[me] = c
                var nominal = true
                for ((i, e) in enemies.withIndex()) {
                    val o = options[i]
                    val idx = rest % o.size
                    rest /= o.size
                    steers[e.playerId] = o[idx]
                    if (idx != nominalIdx[i]) nominal = false
                }
                val sim = w.copyForSim()
                val rep = sim.step(steers)
                if (me in rep.died) deaths++
                else if (rep.died.any { it != me }) kills++
                if (nominal) {
                    nominalWorld = sim
                    nominalRep = rep
                }
            }
            val risk = deaths.toDouble() / total
            val killRate = kills.toDouble() / total
            val revisits = memory.count(w.neighbor(mine.head, c))
            val score = evaluate(w, nominalWorld!!, nominalRep!!, me, wt) +
                    wt.killRate * killRate - wt.revisit * revisits + rnd.nextDouble() * 0.5
            results.add(Choice(c, risk, killRate, score, eff))
        }
        // сначала выживание: в пул попадают ходы, риск которых не хуже минимального + допуск сценария
        val minRisk = results.minOf { it.deathRisk }
        val pool = results.filter { it.deathRisk <= minRisk + wt.riskTolerance + 1e-9 }
        return pool.maxByOrNull { it.score }
    }

    private fun bfs(start: Int, blocked: BooleanArray, w: Int, h: Int, queue: IntArray): IntArray {
        val dist = IntArray(w * h) { -1 }
        var qh = 0
        var qt = 0
        dist[start] = 0
        queue[qt++] = start
        while (qh < qt) {
            val cur = queue[qh++]
            val x = cur % w
            val y = cur / w
            val d = dist[cur] + 1
            val nbs = intArrayOf(
                y * w + (if (x + 1 == w) 0 else x + 1),
                y * w + (if (x == 0) w - 1 else x - 1),
                (if (y + 1 == h) 0 else y + 1) * w + x,
                (if (y == 0) h - 1 else y - 1) * w + x
            )
            for (nb in nbs) {
                if (dist[nb] != -1 || blocked[nb]) continue
                dist[nb] = d
                queue[qt++] = nb
            }
        }
        return dist
    }

    private fun torusDist(a: Coord, b: Coord, w: Int, h: Int): Int {
        val dx = Math.abs(a.x - b.x)
        val dy = Math.abs(a.y - b.y)
        return minOf(dx, w - dx) + minOf(dy, h - dy)
    }


    private fun evaluate(before: World, sim: World, rep: TurnReport, me: Int, wt: Weights): Double {
        val s = sim.snakes[me] ?: return -1e9
        val w = sim.width
        val h = sim.height
        val n = w * h
        val blocked = BooleanArray(n)
        for (sn in sim.snakes.values) for (c in sn.cells) blocked[c.y * w + c.x] = true
        val queue = IntArray(n)
        val dists = HashMap<Int, IntArray>()
        for (sn in sim.snakes.values) dists[sn.playerId] = bfs(sn.head.y * w + sn.head.x, blocked, w, h, queue)
        val my = dists[me]!!
        val others = sim.snakes.values.filter { it.playerId != me }.map { dists[it.playerId]!! }

        var mineCells = 0
        var theirCells = 0
        var area = 0
        for (i in 0 until n) {
            val d = my[i]
            if (d >= 0) area++
            var bestOther = Int.MAX_VALUE
            for (o in others) {
                val od = o[i]
                if (od >= 0 && od < bestOther) bestOther = od
            }
            if (d >= 0 && d < bestOther) mineCells++
            else if (bestOther != Int.MAX_VALUE && (d < 0 || bestOther < d)) theirCells++
        }

        var score = (mineCells - theirCells).toDouble()
        score += minOf(area, 250) * 0.4
        if (area < s.length + 3) score -= 3000.0 - area * 20.0 // загнали себя в тупик

        for (e in sim.snakes.values) {
            if (e.playerId == me) continue
            val ea = dists[e.playerId]!!.count { it >= 0 }
            score += (150 - minOf(ea, 150)) * wt.squeeze
        }
        score += wt.kill * rep.died.count { it != me } // убийства
        val delta = (sim.players[me]?.score ?: 0) - (before.players[me]?.score ?: 0)
        score += wt.scoreDelta * delta

        var bestFood = Int.MAX_VALUE
        var weight = 0.3
        for (f in sim.foods) {
            val idx = f.y * w + f.x
            val d = my[idx]
            if (d < 0 || d >= bestFood) continue
            bestFood = d
            var ours = true
            for (o in others) {
                val od = o[idx]
                if (od in 0..d) ours = false
            }
            weight = if (ours) 1.0 else 0.3
        }
        if (bestFood != Int.MAX_VALUE) score += weight * wt.food / (1 + bestFood)

        val enemyHeads = sim.snakes.values.filter { it.playerId != me }.map { it.head }
        if (enemyHeads.isNotEmpty() && area > s.length + 10) {
            score -= wt.chase * enemyHeads.minOf { torusDist(s.head, it, w, h) }
        }
        return score
    }
}
