package com.cocos.sdk

import org.json.JSONObject
import java.io.File

enum class Phase { DOWNLOAD, LOAD }

interface GameListener {
    fun onProgress(game: Game, phase: Phase, percent: Int) {}
    fun onReady(game: Game) {}
    fun onEvent(game: Game, name: String, data: Any?) {}
    fun onError(game: Game, error: Throwable)
    fun onClosed() {}
}

internal class GameBridge(
    private val listener: GameListener,
    private val dispatch: (String, String) -> Unit,
    private val loading: (Boolean) -> Unit,
    private val finish: () -> Unit
) {
    private var engineReady = false
    private var stopped = false
    private var active: Game? = null
    private var activeId = 0L
    private var pending: Game? = null
    private var requestId = 0L
    private var lastProgress = -1
    private var directory: File? = null
    private var sent = false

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
        if (stopped || pending == null) return
        require(path.isAbsolute && path.name == pending?.id)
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
        when (event) {
            "CLOSE_GAME", "GAME_EVENT" -> {
                val origin = message.optLong("requestId", if (sent) requestId else activeId)
                val game = when {
                    sent && origin == requestId -> pending
                    origin == activeId -> active
                    else -> null
                } ?: return
                if (event == "CLOSE_GAME") return finish()
                val name = message.opt("name") as? String ?: return
                if (name.isNotBlank()) {
                    listener.onEvent(game, name, message.opt("data").takeUnless { it == JSONObject.NULL })
                }
            }
            "GAME_READY", "GAME_ERROR", "PROGRESS" -> {
                val game = pending ?: return
                if (!sent || message.optLong("requestId", -1) != requestId) return
                when (event) {
                    "GAME_ERROR" -> fail(IllegalStateException(message.optString("message", "Scene load failed")))
                    "GAME_READY" -> {
                        active = game
                        activeId = requestId
                        complete()
                        listener.onReady(game)
                    }
                    "PROGRESS" -> {
                        val percent = message.optInt("percent", -1)
                        if (percent in 0..100 && percent > lastProgress) {
                            lastProgress = percent
                            listener.onProgress(game, Phase.LOAD, percent)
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
        complete()
        if (fatal || active == null) finish()
        listener.onError(game, error)
    }

    fun stop() {
        stopped = true
        pending = null
        active = null
        directory = null
    }
}
