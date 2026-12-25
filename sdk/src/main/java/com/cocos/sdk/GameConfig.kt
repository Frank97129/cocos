package com.cocos.sdk

import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeoutException

/** Runs on the SDK worker. Return a normalized game object or a catalog with a games array. */
fun interface GameManifestParser {
    fun parse(json: String): JSONObject
}

/** Maps one room's selected game to a resource request. No network or disk work here. */
fun interface GameDataParser {
    fun parse(gameData: JSONObject): GameConfig
}

data class GameConfig @JvmOverloads constructor(
    val gameId: String,
    val manifestUrl: String,
    val parser: GameManifestParser? = null,
    val cached: Boolean = false,
    val version: String? = null,
    val manifestJson: String? = null,
    val nativeBundle: NativeBundle? = null,
    val fetchGameData: Boolean = false
) {
    /** Metadata for an Android bundle. Executable file records come from a separate trusted source. */
    data class NativeBundle(
        val businessId: String,
        val engineVersion: String,
        val bundleUrl: String,
        val entryScene: String,
        val orientation: String
    )

    companion object {
        /** Accepts a manifest reference, a single-game record or an Android bundle descriptor. */
        @JvmStatic fun fromJson(gameData: JSONObject): GameConfig = parseGameData(gameData)
    }

    override fun toString() = "GameConfig(gameId=$gameId, version=$version, cached=$cached, inline=${manifestJson != null})"
}

data class SdkOptions(
    val maxCacheBytes: Long = 512L * 1024 * 1024,
    val maxRetries: Int = 1,
    val allowedHosts: Set<String> = emptySet(),
    val gameDataParser: GameDataParser? = null,
    val getUserInfo: (() -> JSONObject?)? = null,
    val getEnv: (() -> String?)? = null,
    val getLanguage: (() -> String?)? = null,
    /** Show Creator's startup logo when initializing a new engine. Game loading progress is independent. */
    val showSplashScreen: Boolean = true,
    /** Log SDK state and cache diagnostics to Logcat. Never logs user or launch fields. */
    val isDebug: Boolean = false,
    val logger: ((String) -> Unit)? = null
) {
    constructor(maxCacheBytes: Long, maxRetries: Int, allowedHosts: Set<String>, logger: ((String) -> Unit)?) :
        this(maxCacheBytes, maxRetries, allowedHosts, gameDataParser = null, logger = logger)

    // Keep the previous positional constructors and the trailing logger lambda.
    constructor(maxCacheBytes: Long, maxRetries: Int, allowedHosts: Set<String>, gameDataParser: GameDataParser?,
        getUserInfo: (() -> JSONObject?)?, getEnv: (() -> String?)?, getLanguage: (() -> String?)?,
        showSplashScreen: Boolean, logger: ((String) -> Unit)?) :
        this(maxCacheBytes, maxRetries, allowedHosts, gameDataParser, getUserInfo, getEnv, getLanguage,
            showSplashScreen, false, logger)

    constructor(maxCacheBytes: Long, maxRetries: Int, allowedHosts: Set<String>, gameDataParser: GameDataParser?,
        getUserInfo: (() -> JSONObject?)?, getEnv: (() -> String?)?, getLanguage: (() -> String?)?,
        logger: ((String) -> Unit)?) :
        this(maxCacheBytes, maxRetries, allowedHosts, gameDataParser, getUserInfo, getEnv, getLanguage, true, logger)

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

    internal fun debug(message: String) {
        if (isDebug) android.util.Log.d("CocosSdk", message)
    }

    internal fun log(message: String) {
        debug(message)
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
