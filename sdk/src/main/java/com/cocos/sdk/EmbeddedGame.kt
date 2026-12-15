package com.cocos.sdk

import android.app.Activity
import android.app.Application
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ProgressBar
import com.cocos.lib.CocosHelper
import com.cocos.lib.EmbeddedEngine
import com.cocos.lib.JsbBridge

internal class EmbeddedGame(private val host: Activity) : FrameLayout(host), GameEndpoint,
    TextureView.SurfaceTextureListener, Application.ActivityLifecycleCallbacks {
    private val main = Handler(Looper.getMainLooper())
    private val texture = TextureView(host)
    private val progress = ProgressBar(host)
    private var surface: Surface? = null
    private var engine: EmbeddedEngine? = null
    @Volatile private var closed = false
    private val lifecycle = EmbeddedLifecycle(::resumeEngine, { engine?.pause() })

    init {
        texture.surfaceTextureListener = this
        addView(texture, LayoutParams(-1, -1))
        addView(progress, LayoutParams(-2, -2, Gravity.CENTER))
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!lifecycle.running) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> parent?.requestDisallowInterceptTouchEvent(true)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
        }
        engine?.input(event)
        if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (closed) return
        host.application.registerActivityLifecycleCallbacks(this)
        lifecycle.visible = isShown && windowVisibility == View.VISIBLE
        update()
    }

    override fun onDetachedFromWindow() {
        dispose(true)
        super.onDetachedFromWindow()
    }

    fun start() {
        lifecycle.installed = true
        update()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        lifecycle.visible = isVisible
        update()
    }

    private fun update() {
        if (closed) return
        CocosSdk.foreground(this, lifecycle.foreground)
        try {
            lifecycle.sync()
        } catch (error: RuntimeException) {
            fail(error)
        } catch (error: LinkageError) {
            fail(error)
        }
    }

    private fun fail(error: Throwable) {
        main.post { if (!closed) CocosSdk.failed(this, error) }
    }

    private fun resumeEngine() {
        val target = checkNotNull(surface)
        val runtime = engine ?: EmbeddedEngine(host).also { runtime ->
            engine = runtime
            JsbBridge.setCallback { event, data ->
                if (!closed) main.post {
                    if (!closed) CocosSdk.message(this, event, data)
                }
            }
            runtime.initialize(this)
        }
        runtime.resume(target)
    }

    override fun onSurfaceTextureAvailable(source: SurfaceTexture, width: Int, height: Int) {
        if (closed) return
        surface = Surface(source)
        lifecycle.hasSurface = true
        update()
    }

    override fun onSurfaceTextureSizeChanged(source: SurfaceTexture, width: Int, height: Int) {
        engine?.resize(width, height)
    }

    override fun onSurfaceTextureDestroyed(source: SurfaceTexture): Boolean {
        lifecycle.hasSurface = false
        update()
        engine?.detach()
        surface?.release()
        surface = null
        return true
    }

    override fun onSurfaceTextureUpdated(source: SurfaceTexture) = Unit

    override fun showProgress(visible: Boolean) {
        progress.visibility = if (visible) View.VISIBLE else View.GONE
    }

    override fun dispatchToGame(event: String, data: String) {
        CocosHelper.runOnGameThreadAtForeground {
            if (!closed) JsbBridge.sendToScript(event, data)
        }
    }

    override fun endGame() = dispose(false)

    private fun dispose(detaching: Boolean) {
        if (closed) return
        closed = true
        host.application.unregisterActivityLifecycleCallbacks(this)
        texture.surfaceTextureListener = null
        parent?.requestDisallowInterceptTouchEvent(false)
        try {
            lifecycle.close()
            engine?.dispose()
        } finally {
            engine = null
            JsbBridge.setCallback(null)
            surface?.release()
            surface = null
            main.removeCallbacksAndMessages(null)
            val owner = parent as? ViewGroup
            if (detaching) main.post { if (parent === owner) owner?.removeView(this) }
            else owner?.removeView(this)
            CocosSdk.destroyed(this, abandoned = detaching || host.isDestroyed)
        }
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity === host) {
            lifecycle.resumed = true
            update()
        }
    }

    override fun onActivityPaused(activity: Activity) {
        if (activity === host) {
            lifecycle.resumed = false
            update()
        }
    }

    override fun onActivityDestroyed(activity: Activity) {
        if (activity === host) dispose(true)
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
}
