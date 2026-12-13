package io.github.xixka.qbittorrent.data

/**
 * Endpoint of the bundled engine's WebUI API: the loopback address, the
 * port and the credentials the engine was provisioned with (see
 * Prefs.serverConfig). The app talks to nothing else.
 */
data class ServerConfig(
    val port: Int = DEFAULT_PORT,
    val username: String = "admin",
    val password: String = "",
) {
    fun baseUrl(): String = "http://$LOCAL_ENGINE_HOST:$port/"

    companion object {
        /** Loopback address the bundled engine's WebUI is reached on. */
        const val LOCAL_ENGINE_HOST = "127.0.0.1"

        const val DEFAULT_PORT = 8080
    }
}
