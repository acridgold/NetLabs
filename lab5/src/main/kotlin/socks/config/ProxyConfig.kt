package socks.config

import java.net.InetSocketAddress

data class ProxyConfig(
    val listenPort: Int,
    val dnsServer: InetSocketAddress,
    val uiPort: Int? = DEFAULT_UI_PORT,
    val bufferSize: Int = 32 * 1024,
    val handshakeTimeoutMs: Long = 30_000,
    val connectTimeoutMs: Long = 15_000,
    val errorReplyTimeoutMs: Long = 5_000,
    val dnsAttemptTimeoutMs: Long = 2_000,
    val dnsMaxAttempts: Int = 3,
    val registryCleanupIntervalMs: Long = 60_000,
    val clientIdleTtlMs: Long = 30 * 60 * 1000L,
    val panelMaxClients: Int = 100,
    val panelMaxIdleClients: Int = 30,
    val panelMaxConnectionsPerClient: Int = 10,
    val panelMaxConnectionsTotal: Int = 200,
    val panelStateCacheMs: Long = 500,
) {
    init {
        require(bufferSize >= 8 * 1024) { "bufferSize должен быть не меньше 8 КиБ" }
        require(dnsMaxAttempts >= 1) { "dnsMaxAttempts должен быть >= 1" }
        require(panelMaxClients >= 1 && panelMaxIdleClients >= 0) { "Некорректные лимиты панели" }
        require(panelMaxConnectionsPerClient >= 1 && panelMaxConnectionsTotal >= 1) { "Некорректные лимиты панели" }
        require(uiPort == null || uiPort != listenPort) { "Порт панели совпадает с портом прокси" }
    }

    val targetTimeoutMs: Long
        get() = dnsAttemptTimeoutMs * dnsMaxAttempts + connectTimeoutMs + 5_000

    companion object {
        const val DEFAULT_UI_PORT = 8081
        const val FALLBACK_UI_PORT = 8082
    }
}