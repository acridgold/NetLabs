package snake

import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorldTest {
    private fun world(w: Int = 20, h: Int = 20, food: Int = 0) = World(GameConfig(w, h, food, 1000), Random(42))

    private fun World.player(id: Int, status: PlayerStatus = PlayerStatus.PLAYING): Player {
        val p = Player(id, "p$id", null, NodeRole.NORMAL, PlayerType.HUMAN, 0, status)
        players[id] = p
        return p
    }

    private fun World.put(id: Int, dir: Dir, vararg cells: Pair<Int, Int>) {
        player(id)
        snakes[id] = Snake(id, cells.map { Coord(it.first, it.second) }, dir)
    }

    @Test
    fun spawnIsCenteredInFreeSquareAndHeadPointsAwayFromTail() {
        val w = world()
        w.player(1)
        val sp = assertNotNull(w.findSpawn())
        assertTrue(sp.head != sp.tail, "хвост — отдельная соседняя клетка")
        assertEquals(sp.tail, w.neighbor(sp.head, sp.direction.opposite), "голова направлена от хвоста")
        w.placeSnake(1, sp)
        assertEquals(2, w.snakes[1]!!.length)
    }

    @Test
    fun spawnAvoidsOtherSnakesSquareAndFood() {
        val w = world(10, 10)
        w.put(1, Dir.RIGHT, 5 to 5, 4 to 5)
        repeat(30) {
            val sp = assertNotNull(w.findSpawn())
            for (dy in -2..2) for (dx in -2..2) {
                val c = w.wrap(sp.head.x + dx, sp.head.y + dy)
                assertFalse(c in w.occupied(), "в квадрате 5x5 вокруг ${sp.head} чужая клетка $c")
            }
        }
    }

    @Test
    fun noSpawnWithFourSnakes() {
        val w = world(30, 30)
        w.put(1, Dir.RIGHT, 2 to 2, 1 to 2)
        w.put(2, Dir.RIGHT, 12 to 2, 11 to 2)
        w.put(3, Dir.RIGHT, 22 to 2, 21 to 2)
        w.put(4, Dir.RIGHT, 2 to 12, 1 to 12)
        w.player(5)
        assertNull(w.findSpawn())
    }

    @Test
    fun noSpawnWhenNoFreeSquare() {
        val w = world(10, 10)
        // одна длинная змейка проходит через (2,2), (7,2), (7,7), (2,7): каждая её клетка «закрывает» квадрат 5x5,
        // и вместе эти четыре точки закрывают все 100 центров поля 10x10
        val cells = ArrayList<Pair<Int, Int>>()
        for (x in 2..7) cells.add(x to 2)
        for (y in 3..7) cells.add(7 to y)
        for (x in 6 downTo 2) cells.add(x to 7)
        w.put(1, Dir.RIGHT, *cells.toTypedArray())
        w.player(2)
        assertNull(w.findSpawn(), "свободного квадрата 5x5 нет")
        assertFalse(w.canSpawn())
    }

    @Test
    fun eatingGrowsAndScores() {
        val w = world()
        w.put(1, Dir.RIGHT, 5 to 5, 4 to 5)
        w.foods.add(Coord(6, 5))
        val rep = w.step(emptyMap())
        assertTrue(rep.died.isEmpty())
        assertEquals(3, w.snakes[1]!!.length)
        assertEquals(1, w.players[1]!!.score)
        assertTrue(w.foods.isEmpty())
        assertEquals(Coord(6, 5), w.snakes[1]!!.head)
        assertEquals(Coord(4, 5), w.snakes[1]!!.cells.last())
    }

    @Test
    fun movingWithoutFoodKeepsLengthAndFreesTail() {
        val w = world()
        w.put(1, Dir.RIGHT, 5 to 5, 4 to 5, 3 to 5)
        w.step(emptyMap())
        assertEquals(listOf(Coord(6, 5), Coord(5, 5), Coord(4, 5)), w.snakes[1]!!.cells)
    }

    @Test
    fun snakeOfMaxLengthEatsButDoesNotGrow() {
        val w = world(40, 20)
        w.put(1, Dir.RIGHT, *Array(32) { (31 - it) to 5 })
        w.foods.add(Coord(32, 5))
        w.step(emptyMap())
        assertEquals(32, w.snakes[1]!!.length)
        assertEquals(1, w.players[1]!!.score)
        assertTrue(w.foods.isEmpty())
        assertEquals(Coord(1, 5), w.snakes[1]!!.cells.last(), "хвост освободился")
    }

    @Test
    fun uTurnIsIgnored() {
        val w = world()
        w.put(1, Dir.RIGHT, 5 to 5, 4 to 5)
        w.step(mapOf(1 to Dir.LEFT))
        assertEquals(Coord(6, 5), w.snakes[1]!!.head)
        assertEquals(Dir.RIGHT, w.snakes[1]!!.direction)
    }

    @Test
    fun torusWrapsOnAllSides() {
        val w = world(10, 10)
        w.put(1, Dir.LEFT, 0 to 3, 1 to 3)
        w.step(emptyMap())
        assertEquals(Coord(9, 3), w.snakes[1]!!.head)
        w.step(mapOf(1 to Dir.UP))
        w.step(mapOf(1 to Dir.UP))
        w.step(mapOf(1 to Dir.UP))
        w.step(mapOf(1 to Dir.UP))
        assertEquals(Coord(9, 9), w.snakes[1]!!.head)
    }

    @Test
    fun headOnCollisionKillsBothAndEachGetsOnePoint() {
        val w = world()
        w.put(1, Dir.RIGHT, 5 to 5, 4 to 5)
        w.put(2, Dir.LEFT, 7 to 5, 8 to 5)
        val rep = w.step(emptyMap())
        assertEquals(setOf(1, 2), rep.died.toSet())
        assertTrue(w.snakes.isEmpty())
        assertEquals(1, w.players[1]!!.score)
        assertEquals(1, w.players[2]!!.score)
        assertEquals(PlayerStatus.VIEWING, w.players[1]!!.status)
        assertEquals(PlayerStatus.VIEWING, w.players[2]!!.status)
    }

    @Test
    fun threeHeadsOnOneCellEachGetTwoPoints() {
        val w = world()
        w.put(1, Dir.RIGHT, 5 to 5, 4 to 5)
        w.put(2, Dir.LEFT, 7 to 5, 8 to 5)
        w.put(3, Dir.DOWN, 6 to 4, 6 to 3)
        w.step(emptyMap())
        assertEquals(listOf(2, 2, 2), listOf(1, 2, 3).map { w.players[it]!!.score })
        assertTrue(w.snakes.isEmpty())
    }

    @Test
    fun headIntoForeignBodyKillsAttackerAndRewardsOwner() {
        val w = world()
        w.put(1, Dir.RIGHT, 5 to 5, 4 to 5, 3 to 5, 2 to 5)
        w.put(2, Dir.DOWN, 3 to 4, 3 to 3)
        val rep = w.step(emptyMap())
        assertEquals(listOf(2), rep.died)
        assertEquals(1, w.players[1]!!.score)
        assertEquals(0, w.players[2]!!.score)
        assertNotNull(w.snakes[1])
    }

    @Test
    fun selfCollisionKillsWithoutPoints() {
        val w = world()
        // змейка длиной 5 «закручена»: голова врезается в своё тело
        w.put(1, Dir.UP, 5 to 5, 5 to 6, 6 to 6, 6 to 5, 6 to 4)
        // голова (5,5) вверх -> (5,4); тело (5,6),(6,6),(6,5) — не задето. Развернём вправо: (6,5) — тело
        val rep = w.step(mapOf(1 to Dir.RIGHT))
        assertEquals(listOf(1), rep.died)
        assertEquals(0, w.players[1]!!.score)
    }

    @Test
    fun headSwapKillsBoth() {
        val w = world()
        w.put(1, Dir.RIGHT, 5 to 5, 4 to 5)
        w.put(2, Dir.LEFT, 6 to 5, 7 to 5)
        val rep = w.step(emptyMap())
        assertEquals(setOf(1, 2), rep.died.toSet())
    }

    @Test
    fun chasingFreedTailIsLegalButNotIfTailStays() {
        val a = world()
        a.put(1, Dir.UP, 5 to 5, 5 to 6, 5 to 7)
        a.put(2, Dir.UP, 5 to 8, 5 to 9)
        val rep = a.step(emptyMap())
        assertTrue(rep.died.isEmpty(), "хвост освобождается — преследователь жив")

        val b = world()
        b.put(1, Dir.UP, 5 to 5, 5 to 6, 5 to 7)
        b.put(2, Dir.UP, 5 to 8, 5 to 9)
        b.foods.add(Coord(5, 4))
        val rep2 = b.step(emptyMap())
        assertEquals(listOf(2), rep2.died, "жертва съела еду, хвост остался — преследователь погиб")
        assertEquals(2, b.players[1]!!.score, "+1 за еду и +1 за чужую голову")
    }

    @Test
    fun severalHeadsInFoodAllScoreAndDie() {
        val w = world()
        w.put(1, Dir.RIGHT, 5 to 5, 4 to 5)
        w.put(2, Dir.LEFT, 7 to 5, 8 to 5)
        w.foods.add(Coord(6, 5))
        w.step(emptyMap())
        assertEquals(2, w.players[1]!!.score) // еда + столкновение
        assertEquals(2, w.players[2]!!.score)
        assertTrue(w.foods.isEmpty())
    }

    @Test
    fun foodRefillsToTargetOnFreeCellsOnly() {
        val w = world(10, 10, food = 3)
        w.put(1, Dir.RIGHT, 5 to 5, 4 to 5)
        assertEquals(4, w.foodTarget())
        w.refillFood()
        assertEquals(4, w.foods.size)
        assertTrue(w.foods.none { it in w.occupied() })
        w.refillFood()
        assertEquals(4, w.foods.size, "лишнего не добавляем")
        w.removeSnake(1)
        w.refillFood()
        assertEquals(4, w.foods.size, "избыточная еда остаётся при уменьшении числа змеек")
    }

    @Test
    fun foodIsPlacedAsMuchAsPossibleOnFullField() {
        val w = world(10, 10, food = 10)
        // змейка из 32 клеток занимает часть поля: еды всё равно должно быть ровно целевое число (10 + 1 змейка)
        w.put(1, Dir.RIGHT, *Array(32) { (it) to 0 }.reversedArray())
        w.refillFood()
        assertEquals(11, w.foods.size)
    }

    @Test
    fun scoreSaturatesAtIntMax() {
        val w = world()
        w.player(1).score = Int.MAX_VALUE - 1
        w.addScore(1, 5)
        assertEquals(Int.MAX_VALUE, w.players[1]!!.score)
    }
}
