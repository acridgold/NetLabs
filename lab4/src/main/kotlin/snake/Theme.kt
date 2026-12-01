package snake

import java.awt.*
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JButton
import javax.swing.UIManager
import javax.swing.plaf.FontUIResource


object Theme {
    val bg0 = Color(0x0C0F15)
    val bg1 = Color(0x151B26)
    val card = Color(14, 18, 26, 205)
    val cardLine = Color(255, 255, 255, 28)
    val line = Color(0x2C3442)
    val text = Color(0xE8ECF3)
    val muted = Color(0x8D97A8)
    val accent = Color(0x3DDC84)
    val accent2 = Color(0x27C6E0)
    val danger = Color(0xFF6B6B)
    val warn = Color(0xFFC857)

    var base: Font = Font("SansSerif", Font.PLAIN, 14)
        private set

    fun font(scale: Double = 1.0, style: Int = Font.PLAIN): Font =
        base.deriveFont(style, (base.size2D * scale).toFloat())


    fun px(em: Double): Int = Math.round(em * base.size2D).toInt().coerceAtLeast(1)

    fun install() {
        val size = Integer.getInteger("snake.ui.font", 14)
        base = Font("SansSerif", Font.PLAIN, size)
        Log.i("UI", "тема: базовый шрифт $size, uiScale=${System.getProperty("sun.java2d.uiScale") ?: "авто"}")
        try {
            UIManager.put("control", Color(0x1B2230))
            UIManager.put("nimbusBase", Color(0x2B3547))
            UIManager.put("nimbusBlueGrey", Color(0x303B50))
            UIManager.put("nimbusLightBackground", Color(0x131923))
            UIManager.put("nimbusSelectionBackground", Color(0x1F7A4D))
            UIManager.put("nimbusSelectedText", Color.WHITE)
            UIManager.put("nimbusFocus", accent)
            UIManager.put("nimbusDisabledText", muted)
            UIManager.put("text", text)
            UIManager.put("info", Color(0x2B3547))
            UIManager.put("infoText", text)
            UIManager.put("OptionPane.background", Color(0x1B2230))
            UIManager.put("Panel.background", Color(0x1B2230))
            UIManager.put("defaultFont", FontUIResource(base))
            val nimbus = UIManager.getInstalledLookAndFeels().firstOrNull { it.name == "Nimbus" }
            if (nimbus != null) UIManager.setLookAndFeel(nimbus.className)
        } catch (e: Exception) {
            Log.w("UI", "Nimbus недоступен, остаётся стандартный look&feel: $e")
        }
        UIManager.put("defaultFont", FontUIResource(base))
    }

    fun lerp(a: Color, b: Color, t: Double): Color {
        val k = t.coerceIn(0.0, 1.0)
        return Color(
            (a.red + (b.red - a.red) * k).toInt(), (a.green + (b.green - a.green) * k).toInt(),
            (a.blue + (b.blue - a.blue) * k).toInt(), (a.alpha + (b.alpha - a.alpha) * k).toInt()
        )
    }

    fun smooth(g: Graphics) {
        val g2 = g as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
    }


    fun wrap(text: String, fm: FontMetrics, width: Int): List<String> {
        val lines = ArrayList<String>()
        var cur = StringBuilder()
        for (word in text.split(' ')) {
            val trial = if (cur.isEmpty()) word else "$cur $word"
            if (fm.stringWidth(trial) <= width || cur.isEmpty()) {
                cur = StringBuilder(trial)
            } else {
                lines.add(cur.toString())
                cur = StringBuilder(word)
            }
        }
        if (cur.isNotEmpty()) lines.add(cur.toString())
        return lines
    }
}

class StyledButton(label: String, private val primary: Boolean = false) : JButton(label) {
    var active: Boolean = false
        set(v) {
            field = v
            repaint()
        }
    private var hover = false
    private var pressed = false

    init {
        isFocusable = false // чтобы WASD / пробел не перехватывались кнопками
        isContentAreaFilled = false
        isBorderPainted = false
        isOpaque = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        font = Theme.font(1.0, Font.BOLD)
        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                hover = true; repaint()
            }

            override fun mouseExited(e: MouseEvent) {
                hover = false; pressed = false; repaint()
            }

            override fun mousePressed(e: MouseEvent) {
                pressed = true; repaint()
            }

            override fun mouseReleased(e: MouseEvent) {
                pressed = false; repaint()
            }
        })
    }

    override fun getPreferredSize(): Dimension {
        val fm = getFontMetrics(font)
        return Dimension(fm.stringWidth(text) + Theme.px(2.6), Theme.px(3.0))
    }

    override fun getMinimumSize(): Dimension = Dimension(Theme.px(5.0), Theme.px(3.0))

    override fun paintComponent(g0: Graphics) {
        val g = g0 as Graphics2D
        Theme.smooth(g)
        val arc = Theme.px(1.0)
        val on = primary || active
        val base = when {
            !isEnabled -> Color(0x232A38)
            on -> if (pressed) Theme.accent.darker() else if (hover) Theme.accent.brighter() else Theme.accent
            else -> if (pressed) Color(0x1E2533) else if (hover) Color(0x38445A) else Color(0x2B3547)
        }
        g.color = base
        g.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
        g.color = if (on && isEnabled) Theme.accent.brighter() else Color(255, 255, 255, 30)
        g.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
        g.font = font
        val fm = g.fontMetrics
        val lines = Theme.wrap(text, fm, width - Theme.px(1.2))
        g.color = when {
            !isEnabled -> Theme.muted
            on -> Color(0x07140D)
            else -> Theme.text
        }
        val lh = fm.height
        var y = (height - lh * lines.size) / 2 + fm.ascent
        for (l in lines) {
            g.drawString(l, (width - fm.stringWidth(l)) / 2, y)
            y += lh
        }
    }
}
