package com.cocos.sdk

import android.os.Handler
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import java.lang.ref.WeakReference

/** Wait for an attached, visible viewport without polling or changing the host's layout. */
internal class GameContainer(
    private val main: Handler,
    private val ready: (FrameLayout) -> Unit,
    private val detached: () -> Unit,
    private val resized: (FrameLayout) -> Unit
) : View.OnAttachStateChangeListener, ViewTreeObserver.OnGlobalLayoutListener {
    private var target = WeakReference<FrameLayout>(null)
    private var observer: ViewTreeObserver? = null
    private var watching = false
    private var posted = false
    private val layoutListener = View.OnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
        if (watching && view === target.get()) resized(view as FrameLayout)
    }
    private val start = Runnable {
        posted = false
        val view = target.get() ?: return@Runnable
        if (watching && view.usable()) {
            stopLayoutObserver()
            ready(view)
        }
    }

    fun matches(view: FrameLayout) = target.get() === view

    fun bind(view: FrameLayout?) {
        stop()
        target = WeakReference(view)
    }

    fun watch() {
        val view = target.get() ?: return
        if (watching) return
        watching = true
        view.addOnAttachStateChangeListener(this)
        view.addOnLayoutChangeListener(layoutListener)
        if (view.isAttachedToWindow) onViewAttachedToWindow(view)
    }

    fun stop() {
        watching = false
        target.get()?.removeOnAttachStateChangeListener(this)
        target.get()?.removeOnLayoutChangeListener(layoutListener)
        stopLayoutObserver()
    }

    private fun stopLayoutObserver() {
        main.removeCallbacks(start)
        posted = false
        observer?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(this)
        observer = null
    }

    override fun onViewAttachedToWindow(view: View) {
        if (!watching || view !== target.get()) return
        stopLayoutObserver()
        observer = view.viewTreeObserver.also { it.addOnGlobalLayoutListener(this) }
        onGlobalLayout()
    }

    override fun onViewDetachedFromWindow(view: View) {
        if (!watching || view !== target.get()) return
        stopLayoutObserver()
        detached()
    }

    override fun onGlobalLayout() {
        if (!posted && watching && target.get()?.usable() == true) {
            posted = main.post(start)
        }
    }

    private fun View.usable() = isAttachedToWindow && isShown && isLaidOut && width > 0 && height > 0
}
