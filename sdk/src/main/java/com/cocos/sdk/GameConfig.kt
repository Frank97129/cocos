package com.cocos.sdk

import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeoutException

/** Runs on the SDK worker. Return a normalized game object or a catalog with a games array. */
fun interface GameManifestParser {
    fun parse(json: String): JSONObject
}

data class GameConfig(
    val gameId: String,
    val manifestUrl: String,
    val parser: GameManifestParser? = null,
    val cached: Boolean = false
)

data class SdkOptions(
    val maxCacheBytes: Long = 512L * 1024 * 1024,
    val maxRetries: Int = 1,
    val allowedHosts: Set<String> = emptySet(),
    val logger: ((String) -> Unit)? = null
) {
    init {
        require(maxCacheBytes > 0 && maxRetries in 0..3)
        require(allowedHosts.none { it.isBlank() })
    }

    internal fun checkHost(url: String) {
        if (allowedHosts.isNotEmpty()) {
            val host = URI(url).host
            require(allowedHosts.any { it.equals(host, ignoreCase = true) }) { "Untrusted CDN host" }
        }
    }

    internal fun log(message: String) {
        try {
            logger?.invoke(message)
        } catch (_: Exception) {
            // Logging must not interrupt a game or a cache transaction.
        }
    }
}

enum class GameState { IDLE, RESOLVING, DOWNLOADING, LOADING, READY, CLOSING, WAITING_FOR_CONTAINER, RELEASED }

enum class GameErrorCode {
    MANIFEST, GAME_NOT_FOUND, NETWORK, STORAGE, RESOURCE, ENGINE, TIMEOUT, REOPEN_REQUIRED, CONTAINER
}

class GameException internal constructor(
    val code: GameErrorCode,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

internal class NetworkFailure(cause: IOException) : IOException(cause.message, cause)

internal fun Throwable.asGameError(fallback: GameErrorCode): GameException {
    if (this is GameException) return this
    val category = when (this) {
        is TimeoutException -> GameErrorCode.TIMEOUT
        is LinkageError -> GameErrorCode.ENGINE
        is NetworkFailure -> GameErrorCode.NETWORK
        is IOException -> GameErrorCode.STORAGE
        else -> fallback
    }
    return GameException(category, message ?: category.name, this)
}
