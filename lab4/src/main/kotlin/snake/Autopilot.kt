package snake

import java.util.*


object Autopilot {
    class Choice(val dir: Dir, val deathRisk: Double, val score: Double)


    fun choose(w: World, me: Int, knownEnemyDirs: Map<Int, Dir>?, rnd: Random = Random()): Choice? {
        val mine = w.snakes[me] ?: return null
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

        var best: Choice? = null
        for (c in candidates) {
            var deaths = 0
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
                if (nominal) {
                    nominalWorld = sim
                    nominalRep = rep
                }
            }
            val risk = deaths.toDouble() / total
            val score = evaluate(w, nominalWorld!!, nominalRep!!, me) + rnd.nextDouble() * 0.01
            val cur = best
            if (cur == null || risk < cur.deathRisk - 1e-9 || (Math.abs(risk - cur.deathRisk) <= 1e-9 && score > cur.score)) {
                best = Choice(c, risk, score)
            }
        }
        return best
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


    private fun evaluate(before: World, sim: World, rep: TurnReport, me: Int): Double {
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
            score += (150 - minOf(ea, 150)) * 1.5
        }
        score += 500.0 * rep.died.count { it != me } // убийства
        val delta = (sim.players[me]?.score ?: 0) - (before.players[me]?.score ?: 0)
        score += 120.0 * delta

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
        if (bestFood != Int.MAX_VALUE) score += weight * 60.0 / (1 + bestFood)

        val enemyHeads = sim.snakes.values.filter { it.playerId != me }.map { it.head }
        if (enemyHeads.isNotEmpty() && area > s.length + 10) {
            score -= 0.3 * enemyHeads.minOf { torusDist(s.head, it, w, h) }
        }
        return score
    }
}
