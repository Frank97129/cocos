package com.cocos.lib

import android.app.Activity
import android.content.Context
import android.content.res.AssetManager
import android.os.Build
import android.view.MotionEvent
import android.view.Surface
import android.widget.FrameLayout

internal class EmbeddedEngine(private val host: Activity) {
    private var handle = 0L
    private var batteryRegistered = false
    private var sensors: CocosSensorHandler? = null
    private var video: CocosVideoHelper? = null
    private var surface: Surface? = null
    private val points = FloatArray(8 * 4)

    fun initialize(layout: FrameLayout) {
        val context = host.applicationContext
        GlobalObject.init(context, host)
        CocosHelper.registerBatteryLevelReceiver(host)
        batteryRegistered = true
        CocosHelper.init()
        CanvasRenderingContext2DImpl.init(host)
        sensors = CocosSensorHandler(host)
        CocosWebViewHelper(layout)
        video = CocosVideoHelper(host, layout)
        handle = create(host, context, host.assets, host.filesDir.absolutePath, Build.VERSION.SDK_INT)
        check(handle != 0L) { "Cannot initialize embedded Cocos engine" }
    }

    fun resume(target: Surface) {
        setRunning(handle, true)
        if (surface !== target) {
            check(setSurface(handle, target)) { "Cannot attach game surface" }
            surface = target
        }
        sensors?.onResume()
    }

    fun pause() {
        sensors?.onPause()
        setRunning(handle, false)
    }

    fun detach() {
        if (surface != null) {
            setSurface(handle, null)
            surface = null
        }
    }

    fun resize(width: Int, height: Int) {
        if (surface != null && width > 0 && height > 0) resize(handle, width, height)
    }

    fun input(event: MotionEvent) {
        val count = minOf(event.pointerCount, points.size / 4)
        for (index in 0 until count) {
            val offset = index * 4
            points[offset] = event.getPointerId(index).toFloat()
            points[offset + 1] = event.getToolType(index).toFloat()
            points[offset + 2] = event.getX(index)
            points[offset + 3] = event.getY(index)
        }
        touch(handle, event.action, count, points, event.eventTime, event.downTime, event.deviceId)
    }

    fun dispose() {
        if (handle != 0L) {
            destroy(handle)
            handle = 0L
            surface = null
        }
        if (batteryRegistered) CocosHelper.unregisterBatteryLevelReceiver(host)
        sensors?.disable()
        CocosSensorHandler.resetStaticVariables()
        video?.destroy()
        CocosWebViewHelper.resetStaticVariables()
        CanvasRenderingContext2DImpl.destroy()
        CocosHelper.destroy()
        GlobalObject.destroy()
    }

    private external fun create(host: Activity, context: Context, assets: AssetManager, files: String, sdkVersion: Int): Long
    private external fun setRunning(handle: Long, running: Boolean)
    private external fun setSurface(handle: Long, surface: Surface?): Boolean
    private external fun resize(handle: Long, width: Int, height: Int)
    private external fun touch(handle: Long, action: Int, count: Int, points: FloatArray, eventTime: Long, downTime: Long, deviceId: Int)
    private external fun destroy(handle: Long)
}
