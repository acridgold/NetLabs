package snake

import javax.swing.SwingUtilities


fun main(args: Array<String>) {
    Log.init()
    Log.i("Main", "запуск; java=${System.getProperty("java.version")} os=${System.getProperty("os.name")}")
    Thread.setDefaultUncaughtExceptionHandler { t, e ->
        Log.e(
            "Main",
            "необработанное исключение в потоке ${t.name}",
            e
        )
    }
    Theme.install()
    val defaultName = args.firstOrNull() ?: System.getProperty("user.name", "player").take(12)
    SwingUtilities.invokeLater {
        val ui = SwingUi(defaultName)
        val engine = Engine(ui)
        ui.engine = engine
        engine.start()
    }
}
