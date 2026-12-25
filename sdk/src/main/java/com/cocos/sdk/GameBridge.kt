package com.cocos.sdk

import org.json.JSONObject
import java.io.File

enum class Phase { DOWNLOAD, LOAD }

fun interface GameListener {
    fun onStateChanged(state: GameState) {}
    fun onProgress(game: Game, phase: Phase, percent: Int) {}
    fun onReady(game: Game) {}
    fun onEvent(game: Game, name: String, data: Any?) {}
    fun onError(game: Game, error: Throwable)
    fun onGameDataError(error: GameException) {}
    fun onManifestError(config: GameConfig, error: GameException) {}
    fun onClosed() {}
}

internal class GameBridge(
    listener: GameListener,
    private val dispatch: (String, String) -> Unit,
    private val loading: (Boolean) -> Unit,
    private val finish: () -> Unit,
    private val canReceiveActive: () -> Boolean = { true }
) {
    var listener: GameListener? = listener
        private set
    private var engineReady = false
    private var stopped = false
    var active: Game? = null
        private set
    private var muted: Boolean? = null
    private var activeId = 0L
    private var pending: Game? = null
    private var requestId = 0L
    private var lastProgress = -1
    private var directory: File? = null
    private var sent = false

    fun detach(target: GameListener): Boolean {
        if (listener !== target) return false
        listener = null
        return true
    }

    fun setMuted(value: Boolean): Boolean {
        if (stopped) return false
        muted = value
        return active == null || sent || send("setMuted", value)
    }

    fun cancelDownload() {
        check(!sent)
        pending = null
        directory = null
    }

    fun begin(game: Game): Boolean {
        if (stopped || pending != null) return false
        pending = game
        directory = null
        requestId++
        sent = false
        lastProgress = -1
        return true
    }

    fun installed(path: File) {
        val game = pending ?: return
        if (stopped) return
        require(path.isAbsolute && path.name == game.id)
        directory = path
        issueCommand()
    }

    private fun issueCommand() {
        val game = pending ?: return
        val folder = directory ?: return
        if (!engineReady || sent || stopped) return
        val payload = JSONObject()
            .put("requestId", requestId)
            .put("engineVersion", ENGINE)
            .put("bundleUrl", folder.absolutePath)
            .put("md5Version", game.md5Version)
            .put("scene", game.scene)
        if (game.hasGameScript) payload.put("scriptBundle", game.id)
        val session = listener as? SessionEvents
        if (session?.roomSafeArea == true) payload.put("roomSafeArea", true)
        session?.loadParams?.let { payload.put("loadParams", it.publicFields()) }
        sent = true
        loading(true)
        dispatch(if (active == null) "OPEN_GAME" else "SWITCH_GAME", payload.toString())
    }

    fun receive(event: String, raw: String?) {
        if (stopped) return
        if (event == "READY") {
            engineReady = true
            issueCommand()
            return
        }
        if (raw != null && raw.length > 65536) return
        val message = runCatching { JSONObject(raw ?: "{}") }.getOrNull() ?: return
        val tag = message.opt("requestId")
        val origin = when {
            tag is Long || tag is Int -> (tag as Number).toLong()
            // Bootstrap always tags session events. Older direct callers may omit the event tag.
            tag == null && listener !is SessionEvents && (event == "GAME_EVENT" || event == "CLOSE_GAME") ->
                if (sent) requestId else activeId
            else -> return
        }
        when (event) {
            "CLOSE_GAME", "GAME_EVENT" -> {
                val game = when {
                    sent && origin == requestId -> pending
                    pending == null && origin == activeId && canReceiveActive() -> active
                    else -> null
                } ?: return
                if (event == "CLOSE_GAME") return finish()
                val name = message.opt("name") as? String ?: return
                if (name.isNotBlank()) {
                    listener?.onEvent(game, name, message.opt("data").takeUnless { it == JSONObject.NULL })
                }
            }
            "GAME_READY", "GAME_ERROR", "PROGRESS" -> {
                val game = pending ?: return
                if (!sent || origin != requestId) return
                when (event) {
                    "GAME_ERROR" -> fail(IllegalStateException(message.optString("message", "Scene load failed")))
                    "GAME_READY" -> {
                        active = game
                        activeId = requestId
                        complete()
                        muted?.let { send("setMuted", it) }
                        listener?.onReady(game)
                    }
                    "PROGRESS" -> {
                        val percent = message.optInt("percent", -1)
                        if (percent in 0..100 && percent > lastProgress) {
                            lastProgress = percent
                            listener?.onProgress(game, Phase.LOAD, percent)
                        }
                    }
                }
            }
        }
    }

    fun send(name: String, data: Any?): Boolean {
        if (stopped || active == null || sent || name.isBlank()) return false
        val payload = JSONObject().put("name", name).put("data", data ?: JSONObject.NULL).toString()
        if (payload.length > 65536) return false
        dispatch("HOST_EVENT", payload)
        return true
    }

    private fun complete() {
        pending = null
        sent = false
        directory = null
        loading(false)
    }

    fun fail(error: Throwable, fatal: Boolean = false) {
        val game = pending ?: active ?: return
        if (stopped) return
        val target = listener
        complete()
        if (fatal || active == null) finish()
        else muted?.let { send("setMuted", it) }
        target?.onError(game, error.asGameError(GameErrorCode.ENGINE))
    }

    fun stop(): GameListener? {
        val target = listener
        listener = null
        stopped = true
        pending = null
        active = null
        directory = null
        return target
    }
}
