package com.cocos.sdk

internal class EmbeddedLifecycle(private val resume: () -> Unit, private val pause: () -> Unit) {
    var installed = false
    var hasSurface = false
    var visible = false
    var resumed = true
    private var closed = false
    val foreground get() = visible && resumed && !closed
    var running = false
        private set

    fun sync() {
        val ready = installed && hasSurface && foreground
        if (running == ready) return
        if (ready) resume() else pause()
        running = ready
    }

    fun close() {
        closed = true
        sync()
    }
}
