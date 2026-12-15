package com.cocos.sdk

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.FrameLayout
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

object CocosSdk {
    private val main = Handler(Looper.getMainLooper())
    private val worker = ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue()) { action ->
        Thread(action, "CocosSdk-IO")
    }
    private var session: Session? = null
    private var generation = 0L

    private fun ui() = check(Looper.myLooper() == Looper.getMainLooper()) { "Call on the Android main thread" }

    private fun store(context: Context) = BundleStore(File(context.applicationContext.filesDir, "cocos-sdk/v1"))

    private fun <Value> submit(callback: (Result<Value>) -> Unit, operation: (GameTask) -> Value): GameTask {
        val task = GameTask()
        worker.execute {
            if (task.cancelled) return@execute
            val result = try {
                Result.success(operation(task))
            } catch (error: Exception) {
                Result.failure(error)
            } catch (error: LinkageError) {
                Result.failure(error)
            }
            main.post { if (!task.cancelled) callback(result) }
        }
        return task
    }

    fun listGames(
        context: Context,
        catalogUrl: String,
        cached: Boolean = false,
        callback: (Result<List<Game>>) -> Unit
    ): GameTask {
        val cache = store(context)
        return submit(callback) { cache.list(catalogUrl, cached, it) }
    }

    fun prepare(
        context: Context,
        game: Game,
        onProgress: (Int) -> Unit = {},
        callback: (Result<Unit>) -> Unit
    ): GameTask {
        val cache = store(context)
        return submit(callback) { task ->
            cache.prepare(game, task) { percent ->
                main.post { if (!task.cancelled) onProgress(percent) }
            }
            Unit
        }
    }

    fun clearCache(context: Context, callback: (Result<Unit>) -> Unit): GameTask {
        ui()
        check(session == null) { "Close the game before clearing the cache" }
        val cache = store(context)
        return submit(callback) { task ->
            task.checkActive()
            cache.clear()
        }
    }

    fun open(host: Activity, game: Game, listener: GameListener): Boolean {
        return start(host, null, game, listener)
    }

    fun openIn(host: Activity, container: FrameLayout, game: Game, listener: GameListener): Boolean {
        return start(host, container, game, listener)
    }

    private fun start(host: Activity, container: FrameLayout?, game: Game, listener: GameListener): Boolean {
        ui()
        if (session != null || host.isFinishing || host.isDestroyed) return false
        if (container != null && (!container.isAttachedToWindow || !container.isHardwareAccelerated ||
                container.windowToken != host.window.decorView.windowToken)) return false
        val embedded = container?.let { EmbeddedGame(host) }
        val next = Session(++generation, store(host), listener)
        session = next
        if (container != null && embedded != null) {
            next.endpoint = embedded
            try {
                container.addView(embedded, 0, FrameLayout.LayoutParams(-1, -1))
            } catch (error: RuntimeException) {
                next.close()
                listener.onError(game, error)
                return false
            }
        }
        return next.load(game, WeakReference(host))
    }

    fun switchGame(game: Game): Boolean {
        ui()
        return session?.load(game, null) ?: false
    }

    fun send(name: String, data: Any? = null): Boolean {
        ui()
        return session?.bridge?.send(name, data) ?: false
    }

    fun close() {
        ui()
        session?.close()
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
        val current = session ?: return
        if (current.endpoint === endpoint && !current.closing) current.bridge.receive(event, data)
    }

    internal fun foreground(endpoint: GameEndpoint, resumed: Boolean) {
        val current = session ?: return
        if (current.endpoint === endpoint && !current.closing) current.foreground(resumed)
    }

    internal fun failed(endpoint: GameEndpoint, error: Throwable) {
        val current = session ?: return
        if (current.endpoint === endpoint && !current.closing) current.bridge.fail(error, true)
    }

    internal fun destroyed(endpoint: GameEndpoint) {
        val current = session ?: return
        if (current.endpoint !== endpoint) return
        current.endpoint = null
        current.close()
        current.release()
    }

    private class Session(val token: Long, val cache: BundleStore, val listener: GameListener) {
        var endpoint: GameEndpoint? = null
        var closing = false
        var launching = false
        private var paused = false
        private var timeoutMillis = 0L
        private var task: GameTask? = null
        private val timeout = Runnable {
            if (launching) launching = false
            if (closing) release() else bridge.fail(TimeoutException("Cocos startup or scene load timed out"), true)
        }
        val bridge: GameBridge = GameBridge(listener,
            { event, data -> endpoint?.dispatchToGame(event, data) },
            { loading ->
                endpoint?.showProgress(loading)
                watch(if (loading) 90_000 else 0)
            }, ::close)

        fun load(game: Game, host: WeakReference<Activity>?): Boolean {
            if (closing || !bridge.begin(game)) return false
            task = submit<File>({ result ->
                task = null
                result.fold({ folder ->
                    bridge.installed(folder)
                    if (host != null) launch(host.get())
                }, { bridge.fail(it) })
            }) { job ->
                if (host != null) System.loadLibrary("cocos")
                cache.prepare(game, job) { percent ->
                    main.post {
                        if (!job.cancelled && !closing) {
                            if (host != null && host.get()?.isDestroyed != false) close()
                            else listener.onProgress(game, Phase.DOWNLOAD, percent)
                        }
                    }
                }
            }
            return true
        }

        private fun launch(host: Activity?) {
            if (host == null || host.isFinishing || host.isDestroyed) {
                close()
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
                host.startActivity(Intent(host, GameActivity::class.java).putExtra("session", token))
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

        fun close() {
            if (closing) return
            closing = true
            task?.cancel()
            task = null
            bridge.stop()
            if (launching) return
            main.removeCallbacks(timeout)
            val current = endpoint
            if (current == null) release() else current.endGame()
        }

        fun release() {
            if (session !== this) return
            main.removeCallbacks(timeout)
            session = null
            main.post { listener.onClosed() }
        }
    }
}
