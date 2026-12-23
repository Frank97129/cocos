package com.cocos.sdk

import java.io.File

/** All callbacks enter on the main thread, including completions from the IO worker. */
internal class GameLoad(
    listener: GameListener,
    private val usage: CacheUsage,
    private val resolve: (GameConfig, (Result<Game>) -> Unit) -> GameTask,
    private val download: (Game, (Int) -> Unit, (Result<File>) -> Unit) -> GameTask,
    private val launch: () -> Unit,
    dispatch: (String, String) -> Unit,
    private val onSceneLoading: (Boolean) -> Unit,
    private val finish: () -> Unit
) {
    var state = GameState.IDLE
        private set(value) {
            if (field == value) return
            field = value
            (bridge.listener as? SessionEvents)?.onStateChanged(value)
        }
    private var task: GameTask? = null
    private var generation = 0L
    // SystemJS keeps modules registered even after a switch unmounts their bundle.
    private val scripts = mutableMapOf<String, String>()
    val bridge: GameBridge = GameBridge(listener, dispatch, ::sceneLoading, finish) { state == GameState.READY }

    private fun sceneLoading(loading: Boolean) {
        if (loading) state = GameState.LOADING
        else {
            usage.active = bridge.active?.cacheKey
            usage.pending = null
            state = if (bridge.active == null) GameState.IDLE else GameState.READY
        }
        onSceneLoading(loading)
    }

    private fun begin(replaceInitial: Boolean = false): Boolean {
        when (state) {
            GameState.CLOSING, GameState.LOADING, GameState.RELEASED, GameState.WAITING_FOR_CONTAINER -> return false
            GameState.RESOLVING, GameState.DOWNLOADING -> {
                if (bridge.active == null && !replaceInitial) return false
                task?.cancel()
                bridge.cancelDownload()
                usage.pending = null
            }
            else -> Unit
        }
        generation++
        return true
    }

    fun load(config: GameConfig, replaceInitial: Boolean = false): Boolean {
        if (!begin(replaceInitial)) return false
        val request = generation
        state = GameState.RESOLVING
        task = resolve(config) { result ->
            if (generation != request) return@resolve
            task = null
            result.fold({ startDownload(it, request) }, { error ->
                val target = bridge.listener
                if (bridge.active == null) finish() else state = GameState.READY
                target?.onManifestError(config, error.asGameError(GameErrorCode.MANIFEST))
            })
        }
        return true
    }

    fun switch(config: GameConfig, owner: GameListener): Boolean {
        if (bridge.listener !== owner || (bridge.active == null && owner !is SessionEvents)) return false
        return load(config, replaceInitial = owner is SessionEvents)
    }

    fun load(game: Game): Boolean {
        if (!begin()) return false
        startDownload(game, generation)
        return true
    }

    private fun startDownload(game: Game, request: Long) {
        val active = bridge.active
        val loaded = scripts[game.id]
        if ((active?.id == game.id && active.cacheKey != game.cacheKey) ||
            (loaded != null && loaded != game.cacheKey)) {
            state = GameState.READY
            bridge.listener?.onError(game, GameException(GameErrorCode.REOPEN_REQUIRED,
                "Close and reopen to change a mounted bundle version"))
            return
        }
        check(bridge.begin(game))
        usage.pending = game.cacheKey
        state = GameState.DOWNLOADING
        task = download(game, { percent ->
            if (generation == request && state == GameState.DOWNLOADING) {
                bridge.listener?.onProgress(game, Phase.DOWNLOAD, percent)
            }
        }) { result ->
            if (generation != request) return@download
            task = null
            result.fold({ folder ->
                state = GameState.LOADING
                if (game.hasGameScript) scripts[game.id] = game.cacheKey
                bridge.installed(folder)
                if (active == null) launch()
            }, { bridge.fail(it.asGameError(GameErrorCode.RESOURCE)) })
        }
    }

    fun stop(): GameListener? {
        state = GameState.CLOSING
        generation++
        task?.cancel()
        task = null
        return bridge.stop()
    }

    fun released() {
        scripts.clear()
        usage.active = null
        usage.pending = null
    }
}
