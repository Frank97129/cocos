package com.cocos.sdk

import org.junit.Assert.*
import org.junit.Test

class EmbeddedLifecycleTest {
    private val events = mutableListOf<String>()
    private val lifecycle = EmbeddedLifecycle({ events.add("resume") }, { events.add("pause") })

    @Test fun waitsForResourcesAndVisibleSurfaceInEitherOrder() {
        for (downloadFirst in listOf(true, false)) {
            var starts = 0
            val state = EmbeddedLifecycle({ starts++ }, {})
            state.installed = downloadFirst
            state.hasSurface = !downloadFirst
            state.visible = true
            state.sync()
            assertEquals(0, starts)
            state.visible = false
            state.installed = true
            state.hasSurface = true
            state.sync()
            assertEquals(0, starts)
            state.visible = true
            repeat(3) { state.sync() }
            assertEquals(1, starts)
            state.close()
        }
    }

    @Test fun hiddenOrBackgroundPausesOnlyOnceAndRestoresOnNewSurface() {
        lifecycle.installed = true
        lifecycle.visible = true
        lifecycle.hasSurface = true
        lifecycle.sync()
        lifecycle.resumed = false
        lifecycle.sync()
        lifecycle.visible = false
        lifecycle.sync()
        lifecycle.hasSurface = false
        lifecycle.sync()
        lifecycle.resumed = true
        lifecycle.visible = true
        lifecycle.sync()
        assertFalse(lifecycle.running)
        lifecycle.hasSurface = true
        lifecycle.sync()
        assertTrue(lifecycle.running)
        lifecycle.close()
        lifecycle.close()
        lifecycle.sync()
        assertFalse(lifecycle.running)
        assertEquals(listOf("resume", "pause", "resume", "pause"), events)
    }

    @Test fun detachedDuringDownloadNeverStartsEngine() {
        lifecycle.visible = true
        lifecycle.hasSurface = true
        lifecycle.sync()
        lifecycle.close()
        lifecycle.installed = true
        lifecycle.sync()
        assertTrue(events.isEmpty())
    }

    @Test fun surfaceRecreationDoesNotRestartWhileHostIsPaused() {
        lifecycle.installed = true
        lifecycle.visible = true
        lifecycle.hasSurface = true
        lifecycle.sync()
        lifecycle.hasSurface = false
        lifecycle.sync()
        lifecycle.resumed = false
        lifecycle.hasSurface = true
        lifecycle.sync()
        assertFalse(lifecycle.running)
        lifecycle.resumed = true
        lifecycle.sync()
        assertEquals(listOf("resume", "pause", "resume"), events)
    }
}
