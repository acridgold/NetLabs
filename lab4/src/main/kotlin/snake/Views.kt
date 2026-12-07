package snake

data class PlayerView(
    val id: Int,
    val name: String,
    val role: NodeRole,
    val status: PlayerStatus,
    val score: Int,
    val type: PlayerType,
    val isSelf: Boolean,
    val snakeLength: Int
)

data class SnakeView(val playerId: Int, val cells: List<Coord>, val isSelf: Boolean, val dir: Dir)

data class GameView(
    val gameName: String,
    val phase: String,
    val ready: Boolean,
    val config: GameConfig?,
    val selfId: Int,
    val selfRole: NodeRole?,
    val selfStatus: PlayerStatus?,
    val players: List<PlayerView>,
    val snakes: List<SnakeView>,
    val foods: List<Coord>,
    val stateOrder: Int,
    val foodTarget: Int,
    val statusPending: Boolean,
    val canInviteRobot: Boolean,
    val robotInviting: Boolean,
    val autopilot: Boolean,
    val cheat: Boolean,
    val autopilotMode: AutopilotMode = AutopilotMode.EAT
)

data class GameRow(
    val name: String,
    val master: Endpoint,
    val config: GameConfig,
    val canJoin: Boolean,
    val playerCount: Int
)

data class UiState(
    val inGame: Boolean,
    val games: List<GameRow>,
    val view: GameView?,
    val serverInfo: String
)

interface UiSink {
    fun onState(state: UiState)

    fun onMessage(text: String, isError: Boolean)
}
