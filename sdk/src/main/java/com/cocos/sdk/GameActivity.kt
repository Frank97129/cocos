package com.cocos.sdk

import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.window.OnBackInvokedDispatcher
import com.cocos.lib.CocosActivity
import com.cocos.lib.CocosHelper
import com.cocos.lib.JsbBridge

internal interface GameEndpoint {
    fun showProgress(visible: Boolean)
    fun dispatchToGame(event: String, data: String)
    fun endGame()
}

internal class GameActivity : CocosActivity(), GameEndpoint {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var connected = false
    private lateinit var progress: ProgressBar

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(null)
        if (!CocosSdk.attach(this)) {
            finish()
            return
        }
        connected = true
        JsbBridge.setCallback { event, data ->
            if (connected) main.post {
                if (connected && !isFinishing) CocosSdk.message(this, event, data)
            }
        }
        progress = ProgressBar(this)
        addContentView(progress, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
                CocosSdk.close()
            }
        }
    }

    override fun endGame() = finish()

    override fun showProgress(visible: Boolean) {
        progress.visibility = if (visible) View.VISIBLE else View.GONE
    }

    override fun dispatchToGame(event: String, data: String) {
        CocosHelper.runOnGameThreadAtForeground {
            if (connected) JsbBridge.sendToScript(event, data)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_UP && !event.isCanceled && connected) CocosSdk.close()
        return true
    }

    override fun onPause() {
        CocosSdk.foreground(this, false)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        CocosSdk.foreground(this, true)
    }

    override fun onDestroy() {
        connected = false
        try {
            super.onDestroy()
        } finally {
            JsbBridge.setCallback(null)
            main.removeCallbacksAndMessages(null)
            CocosSdk.destroyed(this)
        }
    }
}
