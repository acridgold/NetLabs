package snake

import java.awt.*
import java.awt.event.ActionEvent
import java.awt.geom.Ellipse2D
import java.awt.geom.RoundRectangle2D
import javax.swing.*
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.JTableHeader

class Card(layout: LayoutManager? = BorderLayout()) : JPanel(layout) {
    init {
        isOpaque = false
        border = BorderFactory.createEmptyBorder(Theme.px(0.9), Theme.px(1.0), Theme.px(0.9), Theme.px(1.0))
    }

    override fun paintComponent(g0: Graphics) {
        val g = g0 as Graphics2D
        Theme.smooth(g)
        val arc = Theme.px(1.4)
        g.color = Theme.card
        g.fill(RoundRectangle2D.Float(0f, 0f, width - 1f, height - 1f, arc.toFloat(), arc.toFloat()))
        g.color = Theme.cardLine
        g.draw(RoundRectangle2D.Float(0f, 0f, width - 1f, height - 1f, arc.toFloat(), arc.toFloat()))
        super.paintComponent(g0)
    }
}

class Backdrop : JPanel(BorderLayout()) {
    private var t = 0.0
    private val timer = Timer(33) {
        t += 0.033
        repaint()
    }

    init {
        isOpaque = true
        addHierarchyListener {
            if (isShowing) timer.start() else timer.stop()
        }
    }

    private fun drawSnake(
        g: Graphics2D, cx: Double, cy: Double, ax: Double, ay: Double, speed: Double, phase: Double,
        segments: Int, radius: Double, c1: Color, c2: Color
    ) {
        fun px(tau: Double) = cx + ax * Math.sin(0.55 * tau + phase) + 0.22 * ax * Math.sin(1.9 * tau + phase * 2)
        fun py(tau: Double) = cy + ay * Math.sin(0.8 * tau + phase * 1.3) + 0.18 * ay * Math.cos(1.5 * tau)
        val tau0 = t * speed
        val step = 0.055
        for (i in segments - 1 downTo 0) {
            val tau = tau0 - i * step
            val x = px(tau)
            val y = py(tau)
            val k = i.toDouble() / segments
            val r = radius * (0.38 + 0.62 * Math.pow(1.0 - k, 0.55))
            val col = Theme.lerp(c1, c2, k)
            g.color = Color(col.red, col.green, col.blue, 36)
            g.fill(Ellipse2D.Double(x - r * 1.5, y - r * 1.5, r * 3, r * 3))
            g.color = Color(col.red, col.green, col.blue, 150)
            g.fill(Ellipse2D.Double(x - r, y - r, r * 2, r * 2))
            if (i % 2 == 0) {
                g.color = Color(255, 255, 255, 22)
                g.fill(Ellipse2D.Double(x - r * 0.5, y - r * 0.8, r * 0.8, r * 0.5))
            }
        }
        // голова
        val hx = px(tau0)
        val hy = py(tau0)
        val bx = px(tau0 - step)
        val by = py(tau0 - step)
        var dx = hx - bx
        var dy = hy - by
        val len = Math.hypot(dx, dy).coerceAtLeast(1e-6)
        dx /= len
        dy /= len
        val r = radius * 1.05
        g.color = Color(c1.red, c1.green, c1.blue, 210)
        g.fill(Ellipse2D.Double(hx - r, hy - r, r * 2, r * 2))
        // язычок
        if (Math.sin(t * 6 + phase) > 0.2) {
            g.color = Color(0xFF, 0x5C, 0x7A, 200)
            g.stroke = BasicStroke((r * 0.14).toFloat())
            val tx = hx + dx * r * 1.9
            val ty = hy + dy * r * 1.9
            g.drawLine((hx + dx * r).toInt(), (hy + dy * r).toInt(), tx.toInt(), ty.toInt())
            g.drawLine(
                tx.toInt(),
                ty.toInt(),
                (tx + (dx - dy * 0.6) * r * 0.5).toInt(),
                (ty + (dy + dx * 0.6) * r * 0.5).toInt()
            )
            g.drawLine(
                tx.toInt(),
                ty.toInt(),
                (tx + (dx + dy * 0.6) * r * 0.5).toInt(),
                (ty + (dy - dx * 0.6) * r * 0.5).toInt()
            )
        }
        // глаза
        for (side in intArrayOf(-1, 1)) {
            val ex = hx + dx * r * 0.35 - dy * r * 0.5 * side
            val ey = hy + dy * r * 0.35 + dx * r * 0.5 * side
            g.color = Color.WHITE
            g.fill(Ellipse2D.Double(ex - r * 0.26, ey - r * 0.26, r * 0.52, r * 0.52))
            g.color = Color(0x10151D)
            g.fill(Ellipse2D.Double(ex + dx * r * 0.08 - r * 0.13, ey + dy * r * 0.08 - r * 0.13, r * 0.26, r * 0.26))
        }
    }

    override fun paintComponent(g0: Graphics) {
        val g = g0 as Graphics2D
        Theme.smooth(g)
        g.paint = GradientPaint(0f, 0f, Theme.bg0, width.toFloat(), height.toFloat(), Theme.bg1)
        g.fillRect(0, 0, width, height)
        // мягкая «сетка поля»
        val cell = Theme.px(2.2)
        g.color = Color(255, 255, 255, 10)
        var x = 0
        while (x < width) {
            var y = 0
            while (y < height) {
                g.fillRect(x + cell / 2 - 1, y + cell / 2 - 1, 2, 2)
                y += cell
            }
            x += cell
        }
        val w = width.toDouble()
        val h = height.toDouble()
        val r = Theme.px(1.5).toDouble()
        // «еда»
        for (i in 0 until 7) {
            val fx = w * (0.1 + 0.8 * ((i * 0.37 + 0.13) % 1.0))
            val fy = h * (0.12 + 0.76 * ((i * 0.61 + 0.29) % 1.0))
            val pulse = 0.8 + 0.2 * Math.sin(t * 2 + i)
            g.color = Color(0xFF, 0x5C, 0x5C, 70)
            g.fill(Ellipse2D.Double(fx - r * pulse, fy - r * pulse, r * 2 * pulse, r * 2 * pulse))
            g.color = Color(0xFF, 0x7A, 0x7A, 120)
            g.fill(Ellipse2D.Double(fx - r * 0.5 * pulse, fy - r * 0.5 * pulse, r * pulse, r * pulse))
        }
        drawSnake(g, w * 0.5, h * 0.5, w * 0.42, h * 0.36, 1.0, 0.0, 80, r * 1.25, Theme.accent, Theme.accent2.darker())
        drawSnake(g, w * 0.5, h * 0.5, w * 0.36, h * 0.40, 0.8, 2.4, 55, r * 0.95, Color(0xB06CFF), Color(0x27C6E0))
    }
}

class BoardPanel : JPanel() {
    @Volatile
    var view: GameView? = null
        set(v) {
            field = v
            repaint()
        }

    private val palette = arrayOf(
        Color(0x3DDC84), Color(0x4DA3FF), Color(0xFF9F43), Color(0xB06CFF), Color(0x27C6E0), Color(0xFF6B9D)
    )

    fun colorOf(playerId: Int): Color = palette[Math.floorMod(playerId, palette.size)]

    init {
        isOpaque = false
        isFocusable = false
        minimumSize = Dimension(Theme.px(20.0), Theme.px(14.0))
    }

    private fun pill(g: Graphics2D, text: String, x: Int, y: Int, bg: Color, fg: Color) {
        g.font = Theme.font(0.9, Font.BOLD)
        val fm = g.fontMetrics
        val pad = Theme.px(0.7)
        val w = fm.stringWidth(text) + pad * 2
        val h = fm.height + pad
        g.color = bg
        g.fillRoundRect(x, y, w, h, h, h)
        g.color = fg
        g.drawString(text, x + pad, y + (h - fm.height) / 2 + fm.ascent)
    }

    override fun paintComponent(g0: Graphics) {
        val g = g0 as Graphics2D
        Theme.smooth(g)
        val v = view
        val cfg = v?.config
        if (v == null || cfg == null || !v.ready) {
            g.color = Theme.muted
            g.font = Theme.font(1.1)
            g.drawString(v?.phase ?: "Ожидание состояния игры…", Theme.px(1.5), Theme.px(2.5))
            return
        }
        val cell = minOf(width / cfg.width, height / cfg.height).coerceAtLeast(2)
        val bw = cell * cfg.width
        val bh = cell * cfg.height
        val ox = (width - bw) / 2
        val oy = (height - bh) / 2
        val arc = Theme.px(0.8)
        g.color = Color(0x10141C)
        g.fillRoundRect(ox - 3, oy - 3, bw + 6, bh + 6, arc, arc)
        val clip = g.clip
        g.clip(
            RoundRectangle2D.Float(
                ox.toFloat(),
                oy.toFloat(),
                bw.toFloat(),
                bh.toFloat(),
                arc.toFloat(),
                arc.toFloat()
            )
        )
        g.color = Color(0x1A202B)
        g.fillRect(ox, oy, bw, bh)
        if (cell >= 6) {
            g.color = Color(0x1F2633)
            for (y in 0 until cfg.height) for (x in 0 until cfg.width) {
                if ((x + y) % 2 == 0) g.fillRect(ox + x * cell, oy + y * cell, cell, cell)
            }
        }
        g.clip = clip
        g.color = if (v.autopilot) Theme.accent else Color(255, 255, 255, 50)
        g.stroke = BasicStroke(if (v.autopilot) 2.5f else 1.2f)
        g.drawRoundRect(ox - 3, oy - 3, bw + 6, bh + 6, arc, arc)
        g.stroke = BasicStroke(1f)

        // еда
        for (f in v.foods) {
            val fx = ox + f.x * cell
            val fy = oy + f.y * cell
            val s = (cell * 0.72).toInt().coerceAtLeast(3)
            val off = (cell - s) / 2
            g.color = Color(0xFF, 0x4D, 0x5A, 60)
            g.fillOval(fx + off - 2, fy + off - 2, s + 4, s + 4)
            g.color = Color(0xFF, 0x4D, 0x5A)
            g.fillOval(fx + off, fy + off, s, s)
            g.color = Color(255, 255, 255, 140)
            g.fillOval(fx + off + s / 5, fy + off + s / 6, (s / 4).coerceAtLeast(1), (s / 4).coerceAtLeast(1))
        }
        // змейки
        val names = v.players.associate { it.id to it.name }
        val inset = (cell * 0.07).toInt().coerceAtLeast(1)
        val carc = (cell * 0.38).toInt().coerceAtLeast(2)
        for (s in v.snakes) {
            val c = colorOf(s.playerId)
            val n = s.cells.size
            for (i in n - 1 downTo 0) {
                val p = s.cells[i]
                val k = if (n > 1) i.toDouble() / (n - 1) else 0.0
                g.color = Theme.lerp(c.brighter(), c.darker().darker(), k * 0.9)
                g.fillRoundRect(
                    ox + p.x * cell + inset,
                    oy + p.y * cell + inset,
                    cell - inset * 2,
                    cell - inset * 2,
                    carc,
                    carc
                )
            }
            val h = s.cells[0]
            val hx = ox + h.x * cell
            val hy = oy + h.y * cell
            if (cell >= 8) {
                val er = (cell * 0.17).toInt().coerceAtLeast(2)
                val d = s.dir
                val cxp = hx + cell / 2
                val cyp = hy + cell / 2
                for (side in intArrayOf(-1, 1)) {
                    val ex = cxp + (d.dx * cell * 0.18 + -d.dy * side * cell * 0.22).toInt()
                    val ey = cyp + (d.dy * cell * 0.18 + d.dx * side * cell * 0.22).toInt()
                    g.color = Color.WHITE
                    g.fillOval(ex - er, ey - er, er * 2, er * 2)
                    g.color = Color(0x10151D)
                    val pr = (er * 0.55).toInt().coerceAtLeast(1)
                    g.fillOval(ex + d.dx * er / 3 - pr, ey + d.dy * er / 3 - pr, pr * 2, pr * 2)
                }
            }
            if (s.isSelf) {
                g.color = Color.WHITE
                g.stroke = BasicStroke(2f)
                g.drawRoundRect(hx, hy, cell - 1, cell - 1, carc, carc)
                g.stroke = BasicStroke(1f)
            }
            if (cell >= 9) {
                g.font = Theme.font(0.8, Font.BOLD)
                val nm = names[s.playerId] ?: ""
                val fm = g.fontMetrics
                val tx = (hx + cell / 2 - fm.stringWidth(nm) / 2).coerceIn(ox, ox + bw - fm.stringWidth(nm))
                val ty = (hy - 3).coerceAtLeast(oy + fm.ascent)
                g.color = Color(0, 0, 0, 150)
                g.drawString(nm, tx + 1, ty + 1)
                g.color = c.brighter()
                g.drawString(nm, tx, ty)
            }
        }
        val pad = Theme.px(0.8)
        if (v.autopilot) pill(g, "АВТОПИЛОТ", ox + pad, oy + pad, Theme.accent, Color(0x07140D))
        else if (v.selfStatus == PlayerStatus.VIEWING) pill(
            g,
            "Вы наблюдаете",
            ox + pad,
            oy + pad,
            Color(0xCC2B3547.toInt(), true),
            Theme.text
        )
    }
}

class SwingUi(defaultPlayerName: String) : UiSink {
    lateinit var engine: Engine

    private val frame = JFrame("Змейка по сети")
    private val cards = CardLayout()
    private val root = JPanel(cards)

    // ---- меню
    private val nameField = JTextField(defaultPlayerName, 14)
    private val serverLabel = JLabel("Сервер курса: …")
    private val menuMsg = msgArea()
    private var rows: List<GameRow> = emptyList()
    private val gamesModel = object : AbstractTableModel() {
        private val cols = arrayOf("Игра", "Ведущий", "Игроки", "Поле", "Еда", "Ход, мс", "Вступить")
        override fun getRowCount() = rows.size
        override fun getColumnCount() = cols.size
        override fun getColumnName(c: Int) = cols[c]
        override fun getValueAt(r: Int, c: Int): Any {
            val g = rows[r]
            return when (c) {
                0 -> g.name
                1 -> g.master.toString()
                2 -> "${g.playerCount}/${Const.MAX_PLAYERS}"
                3 -> "${g.config.width}×${g.config.height}"
                4 -> g.config.foodStatic
                5 -> g.config.stateDelayMs
                else -> if (g.canJoin) "можно" else "только смотреть"
            }
        }
    }
    private val gamesTable = JTable(gamesModel)

    // ---- игра
    private val board = BoardPanel()
    private var players: List<PlayerView> = emptyList()
    private val scoreModel = object : AbstractTableModel() {
        private val cols = arrayOf("Игрок", "Сеть", "Участие", "Очки")
        override fun getRowCount() = players.size
        override fun getColumnCount() = cols.size
        override fun getColumnName(c: Int) = cols[c]
        override fun getValueAt(r: Int, c: Int): Any {
            val p = players[r]
            return when (c) {
                0 -> p.name + (if (p.isSelf) " (вы)" else "") + (if (p.type == PlayerType.ROBOT) " [робот]" else "")
                1 -> p.role.name
                2 -> if (p.status == PlayerStatus.PLAYING) "играет" else "смотрит"
                else -> p.score
            }
        }
    }
    private val scoreTable = JTable(scoreModel)
    private val gameTitle = JLabel(" ")
    private val gamePhase = JLabel(" ")
    private val statsArea = msgArea()
    private val gameMsg = msgArea()
    private val autoBtn = StyledButton("Автопилот")
    private val cheatBtn = StyledButton("Чит-мод")
    private val toggleBtn = StyledButton("Смотреть / прекратить играть")
    private val leaveBtn = StyledButton("Выйти из игры")
    private val robotBtn = StyledButton("Пригласить робота")
    private val modeBtn = StyledButton("Сценарий")
    private var inGame = false
    private var lastView: GameView? = null
    private val backdrop = Backdrop()

    private fun msgArea(): JTextArea {
        val a = JTextArea(2, 20)
        a.isEditable = false
        a.isFocusable = false
        a.lineWrap = true
        a.wrapStyleWord = true
        a.isOpaque = false
        a.background = Color(0, 0, 0, 0)
        a.font = Theme.font(0.95)
        a.foreground = Theme.text
        a.border = BorderFactory.createEmptyBorder(Theme.px(0.3), 0, 0, 0)
        return a
    }

    private fun label(text: String, scale: Double = 1.0, style: Int = Font.PLAIN, color: Color = Theme.text): JLabel {
        val l = JLabel(text)
        l.font = Theme.font(scale, style)
        l.foreground = color
        return l
    }

    init {
        buildMenu()
        buildGame()
        frame.contentPane.add(root)
        frame.defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
        frame.addWindowListener(object : java.awt.event.WindowAdapter() {
            override fun windowClosing(e: java.awt.event.WindowEvent) {
                Log.i("UI", "окно закрывается")
                engine.shutdown()
                Thread {
                    try {
                        Thread.sleep(1500)
                    } catch (_: InterruptedException) {
                    }
                    Log.i("UI", "завершение процесса")
                    System.exit(0)
                }.start()
                frame.isVisible = false
            }
        })
        // размеры — от шрифта и экрана, а не пиксели: при любом масштабе всё помещается
        val screen = Toolkit.getDefaultToolkit().screenSize
        val w = minOf((screen.width * 0.92).toInt(), Theme.px(120.0))
        val h = minOf((screen.height * 0.92).toInt(), Theme.px(68.0))
        frame.minimumSize = Dimension(minOf(Theme.px(70.0), screen.width), minOf(Theme.px(40.0), screen.height))
        frame.size = Dimension(w, h)
        frame.setLocationRelativeTo(null)
        frame.isVisible = true
        cards.show(root, "menu")
    }

    // ------------------------------------------------------------------ меню

    private fun styleTable(t: JTable, alpha: Boolean) {
        t.font = Theme.font(0.95)
        t.rowHeight = Theme.px(2.1)
        t.autoResizeMode = JTable.AUTO_RESIZE_ALL_COLUMNS
        t.setShowGrid(false)
        t.intercellSpacing = Dimension(0, 0)
        t.fillsViewportHeight = true
        t.foreground = Theme.text
        if (alpha) {
            t.isOpaque = false
            t.background = Color(0, 0, 0, 0)
        }
        t.selectionBackground = Color(0x1F7A4D)
        t.selectionForeground = Color.WHITE
        val header: JTableHeader = t.tableHeader
        header.font = Theme.font(0.9, Font.BOLD)
        header.reorderingAllowed = false
        header.defaultRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(
                tb: JTable,
                v: Any?,
                s: Boolean,
                f: Boolean,
                r: Int,
                c: Int
            ): Component {
                super.getTableCellRendererComponent(tb, v, s, f, r, c)
                background = Color(0x232C3B)
                foreground = Theme.muted
                font = Theme.font(0.85, Font.BOLD)
                border = BorderFactory.createEmptyBorder(Theme.px(0.4), Theme.px(0.6), Theme.px(0.4), Theme.px(0.6))
                isOpaque = true
                return this
            }
        }
        t.setDefaultRenderer(Any::class.java, object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(
                tb: JTable,
                v: Any?,
                sel: Boolean,
                f: Boolean,
                r: Int,
                c: Int
            ): Component {
                super.getTableCellRendererComponent(tb, v, sel, false, r, c)
                border = BorderFactory.createEmptyBorder(0, Theme.px(0.6), 0, Theme.px(0.6))
                isOpaque = true
                background = when {
                    sel -> Color(0x1F7A4D)
                    r % 2 == 0 -> Color(0x161C27)
                    else -> Color(0x1A2130)
                }
                foreground = Theme.text
                toolTipText = v?.toString()
                if (tb === scoreTable) {
                    val pl = players.getOrNull(r)
                    if (pl != null) {
                        if (c == 0) {
                            foreground = board.colorOf(pl.id)
                            font = Theme.font(0.95, if (pl.isSelf) Font.BOLD else Font.PLAIN)
                        }
                        if (pl.status == PlayerStatus.VIEWING && c != 0) foreground = Theme.muted
                    }
                }
                return this
            }
        })
    }

    private fun buildMenu() {
        backdrop.border = BorderFactory.createEmptyBorder(Theme.px(1.6), Theme.px(2.0), Theme.px(1.6), Theme.px(2.0))
        (backdrop.layout as BorderLayout).vgap = Theme.px(1.0)

        val header = JPanel(BorderLayout())
        header.isOpaque = false
        val titles = JPanel(GridLayout(2, 1))
        titles.isOpaque = false
        titles.add(label("ЗМЕЙКА ПО СЕТИ", 2.3, Font.BOLD, Theme.accent))
        titles.add(label("Играйте сами или доверьте змейку автопилоту", 1.0, Font.PLAIN, Theme.muted))
        header.add(titles, BorderLayout.WEST)
        serverLabel.font = Theme.font(0.85)
        serverLabel.foreground = Theme.muted
        header.add(serverLabel, BorderLayout.EAST)
        backdrop.add(header, BorderLayout.NORTH)

        val listCard = Card(BorderLayout(0, Theme.px(0.7)))
        val nameRow = JPanel(BorderLayout(Theme.px(0.7), 0))
        nameRow.isOpaque = false
        nameRow.add(label("Ваше имя", 1.0, Font.BOLD), BorderLayout.WEST)
        nameField.font = Theme.font(1.0)
        nameRow.add(nameField, BorderLayout.CENTER)
        listCard.add(nameRow, BorderLayout.NORTH)
        styleTable(gamesTable, true)
        gamesTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        val widths = doubleArrayOf(16.0, 13.0, 6.0, 7.0, 5.0, 6.0, 10.0)
        for ((i, wEm) in widths.withIndex()) gamesTable.columnModel.getColumn(i).preferredWidth = Theme.px(wEm)
        val sp = JScrollPane(gamesTable)
        sp.isOpaque = false
        sp.viewport.isOpaque = false
        sp.border = BorderFactory.createLineBorder(Theme.line)
        listCard.add(sp, BorderLayout.CENTER)
        backdrop.add(listCard, BorderLayout.CENTER)

        val bottom = Card(BorderLayout(0, Theme.px(0.5)))
        val buttons = JPanel(GridLayout(1, 4, Theme.px(0.8), 0))
        buttons.isOpaque = false
        val create = StyledButton("Создать игру…")
        val createSrv = StyledButton("Создать игру на сервере…")
        val play = StyledButton("Играть", primary = true)
        val watch = StyledButton("Наблюдать")
        create.addActionListener { onCreate(false) }
        createSrv.addActionListener { onCreate(true) }
        play.addActionListener { onJoin(PlayerStatus.PLAYING) }
        watch.addActionListener { onJoin(PlayerStatus.VIEWING) }
        buttons.add(create); buttons.add(createSrv); buttons.add(play); buttons.add(watch)
        bottom.add(buttons, BorderLayout.CENTER)
        bottom.add(menuMsg, BorderLayout.SOUTH)
        backdrop.add(bottom, BorderLayout.SOUTH)
        root.add(backdrop, "menu")
    }

    private fun playerName(): String = nameField.text.trim()

    private fun formRow(p: JPanel, row: Int, caption: String, field: JComponent) {
        val l = GridBagConstraints()
        l.gridx = 0; l.gridy = row; l.anchor = GridBagConstraints.WEST; l.insets =
            Insets(Theme.px(0.3), 0, Theme.px(0.3), Theme.px(1.0))
        p.add(JLabel(caption), l)
        val f = GridBagConstraints()
        f.gridx = 1; f.gridy = row; f.fill = GridBagConstraints.HORIZONTAL; f.weightx = 1.0; f.insets =
            Insets(Theme.px(0.3), 0, Theme.px(0.3), 0)
        p.add(field, f)
    }

    private fun onCreate(onServer: Boolean) {
        val gameName = JTextField(if (onServer) "game-" + (1000 + (Math.random() * 9000).toInt()) else "моя игра", 16)
        val width = JSpinner(SpinnerNumberModel(40, 10, 100, 1))
        val height = JSpinner(SpinnerNumberModel(30, 10, 100, 1))
        val food = JSpinner(SpinnerNumberModel(1, 0, 10, 1))
        val delay = JSpinner(SpinnerNumberModel(1000, 100, 3000, 50))
        val form = JPanel(GridBagLayout())
        formRow(form, 0, "Имя игры (до 32 байт)", gameName)
        if (!onServer) {
            formRow(form, 1, "Ширина (10–100)", width)
            formRow(form, 2, "Высота (10–100)", height)
            formRow(form, 3, "Запас еды (0–10)", food)
            formRow(form, 4, "Интервал хода, мс (100–3000)", delay)
        } else {
            val note = msgArea()
            note.text = "Параметры поля сервер выберет сам и добавит в игру робота."
            formRow(form, 1, "", note)
        }
        val title = if (onServer) "Создать игру на сервере курса" else "Создать игру"
        if (JOptionPane.showConfirmDialog(
                frame,
                form,
                title,
                JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE
            ) != JOptionPane.OK_OPTION
        ) return
        if (onServer) {
            engine.createOnServer(gameName.text.trim(), playerName())
        } else {
            val cfg = GameConfig(width.value as Int, height.value as Int, food.value as Int, delay.value as Int)
            engine.createGame(gameName.text.trim(), playerName(), cfg)
        }
    }

    private fun onJoin(status: PlayerStatus) {
        val r = gamesTable.selectedRow
        if (r < 0 || r >= rows.size) {
            onMessage("Выберите игру в списке", true)
            return
        }
        val g = rows[r]
        if (status == PlayerStatus.PLAYING && !g.canJoin) {
            onMessage("В эту игру нельзя вступить игроком (нет места) — можно только наблюдать", true)
            return
        }
        engine.joinGame(g.name, g.master, g.config, playerName(), status)
    }

    // ------------------------------------------------------------------ игра

    private fun buildGame() {
        val page = JPanel(BorderLayout(Theme.px(1.0), 0))
        page.background = Theme.bg0
        page.border = BorderFactory.createEmptyBorder(Theme.px(1.0), Theme.px(1.0), Theme.px(1.0), Theme.px(1.0))

        val boardCard = Card(BorderLayout())
        boardCard.border = BorderFactory.createEmptyBorder(Theme.px(0.6), Theme.px(0.6), Theme.px(0.6), Theme.px(0.6))
        boardCard.add(board, BorderLayout.CENTER)
        page.add(boardCard, BorderLayout.CENTER)

        val side = Card(BorderLayout(0, Theme.px(0.7)))
        side.preferredSize = Dimension(Theme.px(30.0), 10)
        val head = JPanel(BorderLayout())
        head.isOpaque = false
        gameTitle.font = Theme.font(1.4, Font.BOLD)
        gameTitle.foreground = Theme.accent
        gamePhase.font = Theme.font(0.85)
        gamePhase.foreground = Theme.muted
        head.add(gameTitle, BorderLayout.NORTH)
        head.add(gamePhase, BorderLayout.CENTER)
        statsArea.rows = 5
        head.add(statsArea, BorderLayout.SOUTH)
        side.add(head, BorderLayout.NORTH)

        styleTable(scoreTable, false)
        scoreTable.isFocusable = false
        val sp = JScrollPane(scoreTable)
        sp.border = BorderFactory.createLineBorder(Theme.line)
        sp.isFocusable = false
        sp.minimumSize = Dimension(10, Theme.px(8.0))
        sp.preferredSize = Dimension(10, Theme.px(10.0))
        side.add(sp, BorderLayout.CENTER)

        val south = JPanel(BorderLayout(0, Theme.px(0.5)))
        south.isOpaque = false
        val btns = JPanel(GridLayout(0, 1, 0, Theme.px(0.5)))
        btns.isOpaque = false
        btns.add(autoBtn); btns.add(modeBtn); btns.add(cheatBtn); btns.add(toggleBtn); btns.add(robotBtn); btns.add(leaveBtn)
        south.add(btns, BorderLayout.NORTH)
        val hint = msgArea()
        hint.text = "WASD / стрелки — управление (перехват у автопилота).\nB или Пробел — вкл/выкл автопилот."
        hint.foreground = Theme.muted
        hint.font = Theme.font(0.85)
        hint.rows = 3
        south.add(hint, BorderLayout.CENTER)
        gameMsg.rows = 3
        south.add(gameMsg, BorderLayout.SOUTH)
        side.add(south, BorderLayout.SOUTH)
        page.add(side, BorderLayout.EAST)
        root.add(page, "game")

        autoBtn.addActionListener { engine.setAutopilot(!(lastView?.autopilot ?: false)) }
        modeBtn.addActionListener { lastView?.let { engine.setAutopilotMode(it.autopilotMode.next) } }
        cheatBtn.addActionListener { engine.setCheat(!(lastView?.cheat ?: false)) }
        toggleBtn.addActionListener {
            val v = lastView ?: return@addActionListener
            if (v.selfStatus == PlayerStatus.PLAYING) engine.requestStatus(PlayerStatus.VIEWING)
            else engine.requestStatus(PlayerStatus.PLAYING)
        }
        leaveBtn.addActionListener { engine.leaveGame() }
        robotBtn.addActionListener { engine.inviteRobot() }

        fun bind(key: String, name: String, action: () -> Unit) {
            root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(key), name)
            root.actionMap.put(name, object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent?) {
                    if (inGame) action()
                }
            })
        }

        fun steer(key: String, dir: Dir) = bind(key, "steer-$key") { engine.steer(dir) }
        steer("W", Dir.UP); steer("S", Dir.DOWN); steer("A", Dir.LEFT); steer("D", Dir.RIGHT)
        steer("UP", Dir.UP); steer("DOWN", Dir.DOWN); steer("LEFT", Dir.LEFT); steer("RIGHT", Dir.RIGHT)
        val toggleAuto = { engine.setAutopilot(!(lastView?.autopilot ?: false)) }
        bind("B", "auto-b", toggleAuto)
        bind("SPACE", "auto-space", toggleAuto)
    }

    // ------------------------------------------------------------------ UiSink

    override fun onState(state: UiState) {
        SwingUtilities.invokeLater { apply(state) }
    }

    override fun onMessage(text: String, isError: Boolean) {
        SwingUtilities.invokeLater {
            val c = if (isError) Theme.danger else Theme.accent
            menuMsg.foreground = c
            gameMsg.foreground = c
            menuMsg.text = text
            gameMsg.text = text
            Log.i("UI", "сообщение пользователю (${if (isError) "ошибка" else "инфо"}): $text")
        }
    }

    private fun apply(state: UiState) {
        serverLabel.text = state.serverInfo
        val sel = gamesTable.selectedRow.let { if (it in rows.indices) rows[it] else null }
        if (rows != state.games) {
            rows = state.games
            gamesModel.fireTableDataChanged()
            if (sel != null) {
                val idx = rows.indexOfFirst { it.name == sel.name && it.master == sel.master }
                if (idx >= 0) gamesTable.setRowSelectionInterval(idx, idx)
            }
        }
        val wasInGame = inGame
        inGame = state.inGame
        if (state.inGame) {
            if (!wasInGame) cards.show(root, "game")
            val v = state.view
            lastView = v
            board.view = v
            if (v != null) {
                players = v.players
                scoreModel.fireTableDataChanged()
                val me = v.players.firstOrNull { it.isSelf }
                val cfg = v.config
                gameTitle.text = v.gameName
                gamePhase.text = v.phase
                statsArea.text =
                    "Вы: ${v.selfRole ?: "?"}, " + (if (v.selfStatus == PlayerStatus.PLAYING) "играете" else "наблюдаете") +
                            "\nОчки: ${me?.score ?: 0}" + (if (me != null && me.snakeLength > 0) "   Длина: ${me.snakeLength}" else "") +
                            "\nЕда: цель ${v.foodTarget} (запас ${cfg?.foodStatic ?: "?"} + змеек ${v.snakes.size}), на поле ${v.foods.size}" +
                            "\nСостояние #${v.stateOrder}" + (if (cfg != null) ", ход ${cfg.stateDelayMs} мс" else "")
                autoBtn.active = v.autopilot
                autoBtn.text = if (v.autopilot) "Автопилот ВКЛ — забрать управление" else "Включить автопилот"
                autoBtn.isEnabled = v.ready
                modeBtn.text = "Сценарий: ${v.autopilotMode.title}"
                modeBtn.isEnabled = v.ready
                cheatBtn.active = v.cheat
                cheatBtn.text = if (v.cheat) "Чит-мод ВКЛ" else "Чит-мод"
                cheatBtn.isEnabled = v.ready
                toggleBtn.isEnabled = v.ready && !v.statusPending
                toggleBtn.text = when {
                    v.statusPending -> "Ожидание ведущего…"
                    v.selfStatus == PlayerStatus.PLAYING -> "Смотреть (прекратить играть)"
                    else -> "Вернуться к игре"
                }
                robotBtn.isVisible = v.canInviteRobot
                robotBtn.isEnabled = v.canInviteRobot && !v.robotInviting
            }
        } else {
            if (wasInGame) cards.show(root, "menu")
            lastView = null
            board.view = null
        }
    }
}
