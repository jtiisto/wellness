package dev.jtiisto.wellness.core.data.shell

import dev.jtiisto.wellness.core.data.network.ServerConfig
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders

/**
 * Fetches the server's ordered list of enabled Android modules
 * (`GET /api/modules?client=android`).
 */
class ShellModulesApi(
    private val client: HttpClient,
    private val config: ServerConfig,
) {
    suspend fun modules(): String =
        client.get(config.endpoint(MODULES_PATH)) {
            parameter(CLIENT_PARAM, CLIENT_ANDROID)
            header(HttpHeaders.CacheControl, "no-store")
            header(HttpHeaders.Pragma, "no-cache")
        }.bodyAsText()

    companion object {
        const val MODULES_PATH = "/api/modules"
        const val CLIENT_PARAM = "client"
        const val CLIENT_ANDROID = "android"
    }
}
