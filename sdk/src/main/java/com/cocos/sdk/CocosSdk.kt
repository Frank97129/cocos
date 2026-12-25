package com.cocos.sdk

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.FrameLayout
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.TimeoutException

object CocosSdk {
    private val main = Handler(Looper.getMainLooper())
    private val io = SdkIo(main)
    private val usage = CacheUsage()
    @Volatile private var application: Application? = null
    @Volatile internal var options = SdkOptions()
        private set
    private var session: Session? = null
    @Volatile private var selected: GameSession? = null
    private var pendingClose: GameListener? = null
    internal var generation = 0L
        private set

    internal fun embeddedSafeArea(): FloatArray = selected?.viewInfo?.safeArea?.nativeEdges() ?: FloatArray(4)

    private fun ui() = check(Looper.myLooper() == Looper.getMainLooper()) { "Call on the Android main thread" }

    fun init(application: Application, options: SdkOptions = SdkOptions()) {
        ui()
        check(session == null && selected == null) { "Close the game before changing SDK options" }
        this.options = options.copy(allowedHosts = options.allowedHosts.toSet())
        this.application = application
    }

    private fun app() = checkNotNull(application) { "Call CocosSdk.init or use the Context overload" }

    private fun store(context: Context) = BundleStore(
        File(context.applicationContext.filesDir, "cocos-sdk/v1"), options = options, usage = usage,
        openAsset = context.applicationContext.assets::open
    )

    fun listGames(
        context: Context,
        catalogUrl: String,
        cached: Boolean = false,
        callback: (Result<List<Game>>) -> Unit
    ) = listGames(context, catalogUrl, null, cached, callback)

    fun listGames(
        context: Context,
        catalogUrl: String,
        parser: GameManifestParser?,
        cached: Boolean = false,
        callback: (Result<List<Game>>) -> Unit
    ): GameTask {
        val cache = store(context)
        return io.submit(GameErrorCode.MANIFEST, callback) { task, _ ->
            cache.list(catalogUrl, cached, task, parser)
        }
    }

    fun prepare(
        context: Context,
        game: Game,
        onProgress: (Int) -> Unit = {},
        callback: (Result<Unit>) -> Unit
    ): GameTask {
        val cache = store(context)
        return io.submit(GameErrorCode.RESOURCE, callback, onProgress) { task, report ->
            cache.prepare(game, task, progress = report)
            Unit
        }
    }

    fun preload(
        config: GameConfig,
        onProgress: (Int) -> Unit = {},
        callback: (Result<Game>) -> Unit = {}
    ) = preload(app(), config, onProgress, callback)

    fun preload(
        context: Context,
        config: GameConfig,
        onProgress: (Int) -> Unit = {},
        callback: (Result<Game>) -> Unit = {}
    ): GameTask {
        val cache = store(context)
        return io.submit(GameErrorCode.RESOURCE, callback, onProgress) { task, report ->
            val game = try {
                cache.resolve(config, task)
            } catch (error: Exception) {
                throw error.asGameError(GameErrorCode.MANIFEST)
            }
            cache.prepare(game, task, progress = report)
            game
        }
    }

    fun clearCache(callback: (Result<Unit>) -> Unit = {}) = clearCache(app(), callback)

    fun clearCache(context: Context, callback: (Result<Unit>) -> Unit): GameTask {
        ui()
        check(session == null) { "Close the game before clearing the cache" }
        val cache = store(context)
        return io.submit(GameErrorCode.STORAGE, callback) { task, _ ->
            task.checkActive()
            cache.clear()
        }
    }

    fun createSession(activity: Activity, listener: GameListener): GameSession =
        createSession(activity, null, listener)

    fun createSession(activity: Activity, container: FrameLayout?, listener: GameListener): GameSession {
        ui()
        check(!activity.isDestroyed && !activity.isFinishing) { "Activity is closing" }
        return GameSession(activity, listener).also { if (container != null) it.bind(container) }
    }

    internal fun select(owner: GameSession, host: Activity): Boolean {
        if (selected === owner) return true
        if (selected?.belongsTo(host) == false) return false
        session?.let {
            if (it.host.get() !== host || it.endpoint !is EmbeddedGame || it.closing) return false
        }
        selected?.release()
        session?.close(notify = false)
        if (session != null) return false
        pendingClose = null
        generation++
        selected = owner
        return true
    }

    internal fun deselect(owner: GameSession) {
        if (selected === owner) selected = null
    }

    fun open(host: Activity, game: Game, listener: GameListener) =
        start(host, null, listener, false) { it.load(game) }

    fun open(host: Activity, config: GameConfig, listener: GameListener) =
        start(host, null, listener, false) { it.load(config) }

    fun openIn(host: Activity, container: FrameLayout, game: Game, listener: GameListener) =
        start(host, container, listener, false) { it.load(game) }

    fun openIn(host: Activity, container: FrameLayout, config: GameConfig, listener: GameListener) =
        start(host, container, listener, true) { it.load(config) }

    private fun start(
        host: Activity,
        container: FrameLayout?,
        listener: GameListener,
        replace: Boolean,
        load: (GameLoad) -> Boolean
    ): Boolean {
        ui()
        if (host.isFinishing || host.isDestroyed) return false
        if (container != null && (!container.isAttachedToWindow || !container.isHardwareAccelerated ||
                container.windowToken != host.window.decorView.windowToken)) return false
        if (listener !is SessionEvents) {
            selected?.let { owner ->
                if (!replace || !owner.belongsTo(host)) return false
                owner.release()
            }
        }
        session?.let { old ->
            if (!replace || old.host.get() !== host || old.endpoint !is EmbeddedGame || old.closing) return false
            old.close(notify = false)
            if (session != null) return false
        }
        val embedded = container?.let { EmbeddedGame(host) }
        pendingClose = null
        val next = Session(++generation, store(host), WeakReference(host), listener)
        session = next
        if (container != null && embedded != null) {
            next.endpoint = embedded
            try {
                container.addView(embedded, 0, FrameLayout.LayoutParams(-1, -1))
            } catch (error: RuntimeException) {
                next.close(notify = false)
                options.log("Container rejected game view: " + error.javaClass.simpleName)
                return false
            }
        } else next.observeHost(host.application)
        return !next.closing && load(next.load)
    }

    fun switchGame(game: Game): Boolean {
        ui()
        if (selected != null) return false
        return session?.load?.load(game) ?: false
    }

    fun switchGame(config: GameConfig): Boolean {
        ui()
        selected?.let { return it.switchGame(config) }
        return session?.load?.load(config) ?: false
    }

    fun switchGame(config: GameConfig, listener: GameListener): Boolean {
        ui()
        return session?.load?.switch(config, listener) ?: false
    }

    fun getCurrentGame(): Game? {
        ui()
        return session?.bridge?.active
    }

    fun getState(): GameState {
        ui()
        return selected?.state ?: session?.load?.state ?: GameState.IDLE
    }

    fun send(name: String, data: Any? = null): Boolean {
        ui()
        return session?.bridge?.send(name, data) ?: false
    }

    fun setMuted(muted: Boolean): Boolean {
        ui()
        return session?.bridge?.setMuted(muted) ?: false
    }

    fun detachListener(listener: GameListener): Boolean {
        ui()
        if (pendingClose === listener) {
            pendingClose = null
            return true
        }
        return session?.detach(listener) ?: false
    }

    fun close() {
        ui()
        selected?.close() ?: session?.close()
    }

    /** A previous page cannot tear down the next page's session. */
    fun close(listener: GameListener): Boolean {
        ui()
        if (pendingClose === listener) return detachListener(listener)
        val current = session ?: return false
        if (current.bridge.listener !== listener) return false
        current.close(notify = false)
        return true
    }

    internal fun attach(activity: GameActivity): Boolean {
        val current = session ?: return false
        if (!current.launching || current.token != activity.intent.getLongExtra("session", -1)) return false
        current.launching = false
        current.endpoint = activity
        if (current.closing) return false
        current.watch(45_000)
        return true
    }

    internal fun message(endpoint: GameEndpoint, event: String, data: String?) {
        session?.takeIf { it.endpoint === endpoint && !it.closing }?.bridge?.receive(event, data)
    }

    internal fun foreground(endpoint: GameEndpoint, resumed: Boolean) {
        session?.takeIf { it.endpoint === endpoint && !it.closing }?.foreground(resumed)
    }

    internal fun failed(endpoint: GameEndpoint, error: Throwable) {
        session?.takeIf { it.endpoint === endpoint && !it.closing }?.bridge?.fail(error, true)
    }

    internal fun destroyed(endpoint: GameEndpoint, abandoned: Boolean = false) {
        val current = session ?: return
        if (current.endpoint !== endpoint) return
        current.endpoint = null
        current.close(notify = !abandoned)
        current.release()
    }

    private class Session(
        val token: Long,
        private val cache: BundleStore,
        val host: WeakReference<Activity>,
        listener: GameListener
    ) {
        var endpoint: GameEndpoint? = null
        var launching = false
        private var paused = false
        private var timeoutMillis = 0L
        private var closingListener: GameListener? = null
        private var observer: HostObserver? = null
        val load = GameLoad(listener, usage,
            { config, complete ->
                io.submit(GameErrorCode.MANIFEST, complete) { task, _ -> cache.resolve(config, task) }
            },
            { game, report, complete ->
                io.submit(GameErrorCode.RESOURCE, complete, report) { task, progress ->
                    System.loadLibrary("cocos")
                    cache.prepare(game, task, forSession = true, progress = progress)
                }
            }, ::launch,
            { event, data -> endpoint?.dispatchToGame(event, data) },
            { loading -> watch(if (loading) 90_000 else 0) }, { close() })
        val bridge get() = load.bridge
        val closing get() = load.state == GameState.CLOSING
        private val timeout = Runnable {
            if (launching) launching = false
            if (closing) release() else bridge.fail(TimeoutException("Cocos startup or scene load timed out"), true)
        }

        fun observeHost(app: Application) {
            observer = HostObserver(app, host) { close(notify = false) }
        }

        fun detach(listener: GameListener): Boolean {
            if (closingListener === listener) {
                closingListener = null
                return true
            }
            return bridge.detach(listener)
        }

        private fun launch() {
            val owner = host.get()
            if (owner == null || owner.isFinishing || owner.isDestroyed) {
                close(notify = false)
                return
            }
            val embedded = endpoint as? EmbeddedGame
            if (embedded != null) {
                watch(45_000)
                embedded.start()
                return
            }
            launching = true
            watch(30_000)
            try {
                owner.startActivity(Intent(owner, GameActivity::class.java).putExtra("session", token))
            } catch (error: RuntimeException) {
                launching = false
                bridge.fail(error, true)
            }
        }

        fun watch(millis: Long) {
            timeoutMillis = millis
            main.removeCallbacks(timeout)
            if (!paused && millis > 0) main.postDelayed(timeout, millis)
        }

        fun foreground(resumed: Boolean) {
            paused = !resumed
            watch(timeoutMillis)
        }

        fun close(notify: Boolean = true) {
            if (closing) {
                if (!notify) closingListener = null
                return
            }
            val target = load.stop()
            if (notify) closingListener = target
            if (launching) return
            main.removeCallbacks(timeout)
            val current = endpoint
            if (current == null) release() else current.endGame()
        }

        fun release() {
            if (session !== this) return
            main.removeCallbacks(timeout)
            observer?.unregister()
            observer = null
            val hadScene = usage.active != null
            load.released()
            session = null
            if (hadScene) scheduleTrim(cache)
            pendingClose = closingListener
            closingListener = null
            if (pendingClose != null) postClosed(token, host)
        }
    }

    private fun scheduleTrim(cache: BundleStore) {
        io.submit<Unit>(GameErrorCode.STORAGE, {}) { task, _ -> cache.trim(task) }
    }

    private fun postClosed(token: Long, host: WeakReference<Activity>) {
        main.post {
            if (generation != token) return@post
            val target = pendingClose
            pendingClose = null
            val owner = host.get()
            if (owner != null && !owner.isDestroyed && !owner.isFinishing) target?.onClosed()
        }
    }

    internal class HostObserver(
        private val app: Application,
        private val host: WeakReference<Activity>,
        private val destroyed: () -> Unit
    ) : Application.ActivityLifecycleCallbacks {
        init { app.registerActivityLifecycleCallbacks(this) }
        fun unregister() = app.unregisterActivityLifecycleCallbacks(this)
        override fun onActivityDestroyed(activity: Activity) {
            if (activity === host.get()) destroyed()
        }
        override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    }
}
