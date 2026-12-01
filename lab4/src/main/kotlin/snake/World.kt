package snake

import java.util.*

class Spawn(val head: Coord, val tail: Coord, val direction: Dir)

class TurnReport(
    val died: List<Int>,
    val scoreDeltas: Map<Int, Int>,
    val eaten: List<Coord>
)

class World(val config: GameConfig, val rnd: Random = Random()) {
    val players = LinkedHashMap<Int, Player>()
    val snakes = LinkedHashMap<Int, Snake>()
    val foods = LinkedHashSet<Coord>()
    var stateOrder: Int = 0
    var nextPlayerId: Int = 1

    val width: Int get() = config.width
    val height: Int get() = config.height

    fun wrap(x: Int, y: Int) = Coord(Math.floorMod(x, width), Math.floorMod(y, height))
    fun neighbor(c: Coord, d: Dir) = wrap(c.x + d.dx, c.y + d.dy)

    fun foodTarget(): Int = config.foodStatic + snakes.size

    fun occupied(): HashSet<Coord> {
        val occ = HashSet<Coord>()
        for (s in snakes.values) occ.addAll(s.cells)
        return occ
    }

    fun isUTurn(s: Snake, d: Dir): Boolean = s.cells.size >= 2 && neighbor(s.head, d) == s.cells[1]

    // ---------------------------------------------------------------- появление змейки

    fun findSpawn(randomize: Boolean = true): Spawn? {
        if (snakes.size >= Const.MAX_SNAKES) return null
        val w = width
        val h = height
        val occ = BooleanArray(w * h)
        for (s in snakes.values) for (c in s.cells) occ[c.y * w + c.x] = true
        val centers = IntArray(w * h) { it }
        if (randomize) {
            for (i in centers.size - 1 downTo 1) {
                val j = rnd.nextInt(i + 1)
                val t = centers[i]; centers[i] = centers[j]; centers[j] = t
            }
        }
        val half = Const.SPAWN_SQUARE / 2
        for (idx in centers) {
            val cx = idx % w
            val cy = idx / w
            val head = Coord(cx, cy)
            if (head in foods) continue
            var free = true
            loop@ for (dy in -half..half) {
                for (dx in -half..half) {
                    if (occ[Math.floorMod(cy + dy, h) * w + Math.floorMod(cx + dx, w)]) {
                        free = false
                        break@loop
                    }
                }
            }
            if (!free) continue
            val dirs = Dir.values().toMutableList()
            if (randomize) dirs.shuffle(rnd)
            for (d in dirs) {
                val tail = neighbor(head, d)
                if (tail in foods) continue
                return Spawn(head, tail, d.opposite)
            }
        }
        return null
    }

    fun canSpawn(): Boolean = findSpawn(randomize = false) != null

    fun placeSnake(playerId: Int, spawn: Spawn) {
        check(playerId !in snakes) { "у игрока $playerId уже есть змейка" }
        snakes[playerId] = Snake(playerId, listOf(spawn.head, spawn.tail), spawn.direction)
    }

    fun removeSnake(playerId: Int) {
        snakes.remove(playerId)
    }

    // ---------------------------------------------------------------- еда

    fun refillFood(): Int {
        val need = foodTarget() - foods.size
        if (need <= 0) return 0
        val w = width
        val h = height
        val blocked = BooleanArray(w * h)
        for (s in snakes.values) for (c in s.cells) blocked[c.y * w + c.x] = true
        for (f in foods) blocked[f.y * w + f.x] = true
        var freeCount = 0
        val free = IntArray(w * h)
        for (i in 0 until w * h) if (!blocked[i]) free[freeCount++] = i
        val n = minOf(need, freeCount)
        for (i in 0 until n) {
            val j = i + rnd.nextInt(freeCount - i)
            val t = free[i]; free[i] = free[j]; free[j] = t
            foods.add(Coord(free[i] % w, free[i] / w))
        }
        return n
    }

    // ---------------------------------------------------------------- очки

    fun addScore(playerId: Int, delta: Int) {
        val p = players[playerId] ?: return
        val sum = p.score.toLong() + delta.toLong()
        p.score = if (sum > Int.MAX_VALUE) Int.MAX_VALUE else if (sum < 0) 0 else sum.toInt()
    }

    // ---------------------------------------------------------------- ход

    private class Moved(val old: Snake, val dir: Dir, val cells: List<Coord>, val ate: Boolean)

    fun step(steers: Map<Int, Dir>): TurnReport {
        val moved = ArrayList<Moved>(snakes.size)
        // 1. продвигаем головы
        for (s in snakes.values) {
            var dir = s.direction
            val req = steers[s.playerId]
            if (req != null && !isUTurn(s, req)) dir = req
            val nh = neighbor(s.head, dir)
            val ate = nh in foods
            val grow = ate && s.length < Const.MAX_SNAKE_LEN
            val body = if (grow) s.cells else s.cells.subList(0, s.cells.size - 1)
            val nc = ArrayList<Coord>(body.size + 1)
            nc.add(nh)
            nc.addAll(body)
            moved.add(Moved(s, dir, nc, ate))
        }
        val deltas = LinkedHashMap<Int, Int>()
        fun bump(id: Int, d: Int) {
            deltas[id] = (deltas[id] ?: 0) + d
        }

        val eaten = ArrayList<Coord>()
        for (m in moved) if (m.ate) {
            bump(m.old.playerId, 1)
            if (m.cells[0] !in eaten) eaten.add(m.cells[0])
        }
        foods.removeAll(eaten.toSet())

        // 2. столкновения по итоговым положениям
        val occupants = HashMap<Coord, MutableList<Int>>()
        for ((i, m) in moved.withIndex()) for (c in m.cells) occupants.getOrPut(c) { ArrayList(2) }.add(i)
        val deadIdx = HashSet<Int>()
        for ((i, m) in moved.withIndex()) {
            val occ = occupants[m.cells[0]]!!
            if (occ.size > 1) deadIdx.add(i)
            // 3. очки владельцам чужих змеек, в которые врезалась эта голова
            for (j in occ.filter { it != i }.distinct()) bump(moved[j].old.playerId, 1)
        }

        // 4. применяем: погибшие удаляются, владельцы -> VIEWING
        val died = ArrayList<Int>()
        for ((i, m) in moved.withIndex()) {
            val id = m.old.playerId
            if (i in deadIdx) {
                snakes.remove(id)
                players[id]?.status = PlayerStatus.VIEWING
                died.add(id)
            } else {
                snakes[id] = Snake(id, m.cells, m.dir)
            }
        }
        for ((id, d) in deltas) addScore(id, d)
        return TurnReport(died, deltas, eaten)
    }

    fun copyForSim(): World {
        val c = World(config, rnd)
        for ((id, p) in players) c.players[id] = p.copy()
        c.snakes.putAll(snakes)
        c.foods.addAll(foods)
        c.stateOrder = stateOrder
        c.nextPlayerId = nextPlayerId
        return c
    }

    fun describe(): String =
        "order=$stateOrder players=${players.size} snakes=${snakes.size} foods=${foods.size}/${foodTarget()} nextId=$nextPlayerId"
}
