package com.cocos.sdk

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.widget.FrameLayout
import org.json.JSONObject
import java.lang.ref.WeakReference

/** One embedded game at a time. All methods must be called on the main thread. */
class GameSession internal constructor(
    activity: Activity,
    listener: GameListener,
    private val runtime: SessionRuntime = AndroidSessionRuntime
) {
    private val main = Handler(Looper.getMainLooper())
    private val host = WeakReference(activity)
    private val container = GameContainer(main, ::start, ::suspendForView, ::measureGameView)
    private var lifetime: CocosSdk.HostObserver? = null
    private var listener: GameListener? = listener
    private var events: Events? = null
    private var desired: GameConfig? = null
    private var submitted: GameConfig? = null
    private var active: GameConfig? = null
    private var roomInfo: String? = null
    private var muted: Boolean? = null
    private var requestedArea: GameSafeArea? = null
    // JNI reads the immutable snapshot from the game thread, never the Android View.
    @Volatile internal var viewInfo: GameViewInfo? = null
        private set
    private var epoch = 0L
    private val publishState = Runnable {
        if (state == GameState.IDLE && lastOwner != CocosSdk.generation) return@Runnable
        if (usable()) this.listener?.onStateChanged(state)
    }
    private var lastOwner = 0L

    var currentGame: Game? = null
        private set
    var state: GameState = GameState.IDLE
        private set(value) {
            if (field == value) return
            field = value
            main.removeCallbacks(publishState)
            if (value != GameState.RELEASED) main.post(publishState)
        }

    internal fun belongsTo(activity: Activity) = host.get() === activity

    private fun usable(): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Call on the Android main thread" }
        val activity = host.get()
        if (state == GameState.RELEASED) return false
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            release()
            return false
        }
        return true
    }

    /** May be called before addView(), or after open() has already selected a game. */
    fun bind(container: FrameLayout): Boolean {
        if (!usable()) return false
        if (this.container.matches(container)) return true
        suspendForView()
        this.container.bind(container)
        if (desired != null) this.container.watch()
        return true
    }

    /** A late callback from a replaced view cannot unbind the current one. */
    fun unbind(container: FrameLayout): Boolean {
        if (!usable() || !this.container.matches(container)) return false
        this.container.bind(null)
        suspendForView()
        return true
    }

    /** A snapshot of the public room fields, retained across game switches in this room only. */
    fun setRoomInfo(info: JSONObject?): Boolean {
        if (!usable()) return false
        val snapshot = info?.toString()
        if (snapshot != null && snapshot.length > 60_000) {
            roomInfo = null
            return false
        }
        roomInfo = snapshot
        return true
    }

    /**
     * Enable full-room rendering and inset only the game's SafeArea content. Pass physical
     * pixels relative to the game view, including any desired system insets. Call again
     * when room overlays move. A no-argument call clears the distances.
     */
    fun setSafeArea(left: Int = 0, top: Int = 0, right: Int = 0, bottom: Int = 0): Boolean {
        if (!usable() || left < 0 || top < 0 || right < 0 || bottom < 0) return false
        val next = GameSafeArea(left, top, right, bottom)
        if (requestedArea == next) return true
        requestedArea = next
        viewInfo?.let { updateViewInfo(it.width, it.height) }
        return true
    }

    private fun measureGameView(view: FrameLayout) {
        if (events == null) return
        // The MATCH_PARENT render child occupies the padded container's content box.
        val width = view.width - view.paddingLeft - view.paddingRight
        val height = view.height - view.paddingTop - view.paddingBottom
        if (width > 0 && height > 0) updateViewInfo(width, height)
    }

    private fun updateViewInfo(width: Int, height: Int) {
        viewInfo = GameViewInfo(width, height, requestedArea?.fit(width, height) ?: GameSafeArea())
        events?.publishViewInfo()
    }

    fun open(gameData: JSONObject): Boolean = openData { gameData }

    /** Fetch a seven-field native export descriptor on the SDK worker. Closing cancels the request. */
    fun openUrl(url: String): Boolean {
        if (!usable() || state == GameState.CLOSING) return false
        val config = GameConfig("", url, fetchGameData = true)
        try {
            config.validateReference(CocosSdk.options)
        } catch (_: Exception) {
            listener?.onGameDataError(GameException(GameErrorCode.MANIFEST, "Invalid game JSON URL"))
            return false
        }
        return open(config)
    }

    /** Short room payloads only. Decode large publisher manifests on a worker with GameConfig.fromJson. */
    fun open(gameData: String): Boolean = openData {
        require(gameData.length <= 65_536) { "Room payload exceeds 65536 characters" }
        JSONObject(gameData)
    }

    private inline fun openData(read: () -> JSONObject): Boolean {
        if (!usable() || state == GameState.CLOSING) return false
        val token = epoch
        val config = try {
            val options = CocosSdk.options
            val data = read()
            val parsed = options.gameDataParser?.parse(data) ?: GameConfig.fromJson(data)
            parsed.validateReference(options)
            parsed
        } catch (error: Exception) {
            // JSON exception messages can contain the full room response.
            if (token == epoch) listener?.onGameDataError(error as? GameException ?:
                GameException(GameErrorCode.MANIFEST, "Invalid game data (${error.javaClass.simpleName})"))
            return false
        }
        return token == epoch && open(config)
    }

    /** Repeated calls are idempotent. A different target switches the running game. */
    fun open(config: GameConfig): Boolean {
        if (!usable()) return false
        if (state == GameState.CLOSING) return false
        val activity = host.get() ?: return false
        if (desired == config) return true
        if (!CocosSdk.select(this, activity)) return false
        if (lifetime == null) lifetime = CocosSdk.HostObserver(activity.application, host, ::release)
        epoch++
        desired = config
        if (events == null) {
            state = GameState.WAITING_FOR_CONTAINER
            container.watch()
        } else if (state != GameState.LOADING) {
            switchNow(config)
        }
        return true
    }

    fun switchGame(config: GameConfig): Boolean = open(config)
    fun switchGame(gameData: JSONObject): Boolean = open(gameData)
    fun switchGame(gameData: String): Boolean = open(gameData)

    fun send(name: String, data: Any? = null): Boolean {
        if (!usable() || state != GameState.READY || events == null) return false
        return runtime.send(name, data)
    }

    fun setMuted(muted: Boolean): Boolean {
        if (!usable()) return false
        this.muted = muted
        return events == null || runtime.mute(muted)
    }

    /** Stop the game and cancel any pending open. The handle can be used again. */
    fun close() {
        if (!usable() || desired == null) return
        reset(notify = true)
    }

    /** Permanently detach the listener, view and lifecycle observer without a final callback. */
    fun release() {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Call on the Android main thread" }
        if (state == GameState.RELEASED) return
        listener = null
        roomInfo = null
        requestedArea = null
        reset(notify = false)
        container.bind(null)
        host.clear()
        state = GameState.RELEASED
    }

    private fun reset(notify: Boolean) {
        val generation = ++epoch
        desired = null
        container.stop()
        stopRuntime()
        CocosSdk.deselect(this)
        lifetime?.unregister()
        lifetime = null
        lastOwner = CocosSdk.generation
        state = GameState.IDLE
        if (notify) main.post {
            if (generation == epoch && CocosSdk.generation == lastOwner && usable()) listener?.onClosed()
        }
    }

    private fun stopRuntime() {
        val old = events
        events = null
        viewInfo = null
        currentGame = null
        submitted = null
        active = null
        if (old != null) runtime.close(old)
    }

    private fun suspendForView() {
        if (desired == null) return
        epoch++
        stopRuntime()
        state = GameState.WAITING_FOR_CONTAINER
    }

    private fun start(view: FrameLayout) {
        if (!usable() || events != null) return
        val config = desired ?: return
        val activity = host.get() ?: return
        val callbacks = Events()
        events = callbacks
        measureGameView(view)
        submitted = config
        state = GameState.RESOLVING
        if (!runtime.start(activity, view, config, callbacks)) {
            reset(notify = false)
            listener?.onManifestError(config, GameException(GameErrorCode.CONTAINER,
                "The game container must be in the activity's hardware-accelerated window"))
            return
        }
        if (events === callbacks) muted?.let(runtime::mute)
    }

    private fun switchNow(config: GameConfig) {
        val callbacks = events ?: return
        callbacks.pendingQueries.clear()
        submitted = config
        state = GameState.RESOLVING
        if (!runtime.switch(config, callbacks)) restart()
    }

    private fun restart() {
        container.stop()
        suspendForView()
        container.watch()
    }

    private inner class Events : SessionEvents {
        // Components may ask for data in onLoad(), before the bridge allows HOST_EVENT.
        val pendingQueries = ArrayDeque<HostQuery>()
        override val roomSafeArea get() = requestedArea != null
        private var deliveredViewInfo: GameViewInfo? = null

        fun publishViewInfo() {
            if (!roomSafeArea || events !== this || state != GameState.READY) return
            val info = viewInfo ?: return
            if (info != deliveredViewInfo && runtime.send("GAME_VIEW_INFO_CHANGED", info.toJson())) {
                deliveredViewInfo = info
            }
        }

        override fun onStateChanged(state: GameState) {
            if (events !== this) return
            if (state == GameState.DOWNLOADING || state == GameState.LOADING || state == GameState.CLOSING) {
                this@GameSession.state = state
            }
        }

        override fun onProgress(game: Game, phase: Phase, percent: Int) {
            if (events === this && desired == submitted) listener?.onProgress(game, phase, percent)
        }

        override fun onReady(game: Game) {
            if (events !== this) return
            currentGame = game
            active = submitted
            val next = desired ?: return
            if (next != active) {
                switchNow(next)
                return
            }
            state = GameState.READY
            deliveredViewInfo = null
            publishViewInfo()
            listener?.onReady(game)
            while (pendingQueries.isNotEmpty() && events === this && state == GameState.READY) {
                answer(game, pendingQueries.removeFirst())
            }
        }

        override fun onEvent(game: Game, name: String, data: Any?) {
            val target = submitted ?: return
            if (events !== this || desired != target || (!target.fetchGameData && game.id != target.gameId)) return
            if (name !in HostQuery.names) {
                listener?.onEvent(game, name, data)
                return
            }
            if (state == GameState.READY && currentGame === game) answer(game, HostQuery(name, data))
            else if (state == GameState.LOADING && pendingQueries.size < 16) {
                pendingQueries.addLast(HostQuery(name, data))
            }
        }

        private fun answer(game: Game, query: HostQuery) {
            if (!usable()) return
            val token = epoch
            val response = query.reply(game, roomInfo, CocosSdk.options, viewInfo)
            // A provider may have closed the room or selected another game synchronously.
            if (events !== this || token != epoch || state != GameState.READY || !usable()) return
            if (!runtime.send(query.name, response)) runtime.send(query.name, query.error("RESPONSE_TOO_LARGE"))
        }

        override fun onManifestError(config: GameConfig, error: GameException) {
            if (events !== this || config != submitted) return
            failed(error) { it.onManifestError(config, error) }
        }

        override fun onError(game: Game, error: Throwable) {
            if (events !== this) return
            failed(error) { it.onError(game, error) }
        }

        private fun failed(error: Throwable, notify: (GameListener) -> Unit) {
            pendingQueries.clear()
            val next = desired ?: return
            val closed = state == GameState.CLOSING || active == null
            if ((error as? GameException)?.code == GameErrorCode.REOPEN_REQUIRED) {
                restart()
                return
            }
            if (next != submitted) {
                if (closed) restart() else switchNow(next)
                return
            }
            if (closed) reset(notify = true)
            else {
                submitted = active
                desired = active
                state = GameState.READY
                publishViewInfo()
            }
            listener?.let(notify)
        }

        override fun onClosed() {
            if (events === this) reset(notify = true)
        }
    }
}

internal interface SessionEvents : GameListener {
    val roomSafeArea: Boolean get() = false
}

internal interface SessionRuntime {
    fun start(activity: Activity, view: FrameLayout, config: GameConfig, events: SessionEvents): Boolean
    fun switch(config: GameConfig, events: SessionEvents): Boolean
    fun close(events: SessionEvents)
    fun send(name: String, data: Any?): Boolean
    fun mute(muted: Boolean): Boolean
}

private object AndroidSessionRuntime : SessionRuntime {
    override fun start(activity: Activity, view: FrameLayout, config: GameConfig, events: SessionEvents) =
        CocosSdk.openIn(activity, view, config, events)
    override fun switch(config: GameConfig, events: SessionEvents) = CocosSdk.switchGame(config, events)
    override fun close(events: SessionEvents) { CocosSdk.close(events) }
    override fun send(name: String, data: Any?) = CocosSdk.send(name, data)
    override fun mute(muted: Boolean) = CocosSdk.setMuted(muted)
}
