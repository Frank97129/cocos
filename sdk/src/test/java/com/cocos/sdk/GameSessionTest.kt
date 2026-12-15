package com.cocos.sdk

import android.app.Activity
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class GameSessionTest {
    private lateinit var controller: ActivityController<Activity>
    private lateinit var host: Activity
    private lateinit var root: FrameLayout
    private lateinit var session: GameSession
    private val actions = mutableListOf<String>()
    private val received = mutableListOf<String>()
    private val states = mutableListOf<GameState>()
    private lateinit var callbacks: SessionEvents
    private val listener = object : GameListener {
        override fun onReady(game: Game) { received.add(game.id) }
        override fun onError(game: Game, error: Throwable) { received.add("error") }
        override fun onManifestError(config: GameConfig, error: GameException) { received.add(error.code.name) }
        override fun onClosed() { received.add("closed") }
        override fun onStateChanged(state: GameState) { states.add(state) }
    }
    private val runtime = object : SessionRuntime {
        override fun start(activity: Activity, view: FrameLayout, config: GameConfig, events: SessionEvents): Boolean {
            assertSame(host, activity)
            assertTrue(view.isAttachedToWindow && view.isShown && view.width > 0 && view.height > 0)
            actions.add("start " + config.gameId)
            callbacks = events
            return true
        }
        override fun switch(config: GameConfig, events: SessionEvents): Boolean {
            assertSame(callbacks, events)
            actions.add("switch " + config.gameId)
            return true
        }
        override fun close(events: SessionEvents) { actions.add("stop") }
        override fun send(name: String, data: Any?) = actions.add("send " + name)
        override fun mute(muted: Boolean) = actions.add("mute " + muted)
    }

    private fun config(id: String) = GameConfig(id, "https://cdn.example/game-$id.json")
    private fun game(id: String) = Game(id, id, "1", "Start", "", "", emptyList())
    private fun flush() = shadowOf(Looper.getMainLooper()).idle()

    @Before fun create() {
        controller = Robolectric.buildActivity(Activity::class.java).setup()
        host = controller.get()
        root = FrameLayout(host)
        host.setContentView(root)
        session = GameSession(host, listener, runtime)
        flush()
    }

    @After fun destroy() {
        session.release()
        if (!host.isDestroyed) controller.pause().stop().destroy()
    }

    private fun attach(view: FrameLayout) {
        root.addView(view, FrameLayout.LayoutParams(400, 300))
        view.layout(0, 0, 400, 300)
        view.viewTreeObserver.dispatchOnGlobalLayout()
        flush()
    }

    @Test fun openBeforeViewCreationOnlyStartsLatestAfterVisibleLayout() {
        session.open(config("first"))
        session.switchGame(config("second"))
        val view = FrameLayout(host)
        session.bind(view)
        session.setMuted(true)
        flush()
        assertEquals(GameState.WAITING_FOR_CONTAINER, session.state)
        assertTrue(actions.isEmpty())
        view.visibility = View.GONE
        attach(view)
        assertTrue(actions.isEmpty())
        view.visibility = View.VISIBLE
        view.layout(0, 0, 400, 300)
        view.viewTreeObserver.dispatchOnGlobalLayout()
        flush()
        assertEquals(listOf("start second", "mute true"), actions)
        assertTrue(states.contains(GameState.WAITING_FOR_CONTAINER))
        repeat(4) {
            session.bind(view)
            session.open(config("second"))
            view.viewTreeObserver.dispatchOnGlobalLayout()
        }
        flush()
        assertEquals(2, actions.size)
    }

    @Test fun boundBeforeOpeningAndZeroSizeDoNotStartUntilLayout() {
        val view = FrameLayout(host)
        session.bind(view)
        root.addView(view, FrameLayout.LayoutParams(0, 0))
        flush()
        assertTrue(actions.isEmpty())
        session.open(config("one"))
        view.viewTreeObserver.dispatchOnGlobalLayout()
        flush()
        assertTrue(actions.isEmpty())
        view.layout(0, 0, 400, 300)
        view.viewTreeObserver.dispatchOnGlobalLayout()
        flush()
        assertEquals(listOf("start one"), actions)
    }

    @Test fun closeCancelsPostedStartAndAllowsReuse() {
        val view = FrameLayout(host)
        attach(view)
        session.bind(view)
        session.open(config("first"))
        session.close()
        flush()
        assertTrue(actions.isEmpty())
        assertEquals(GameState.IDLE, session.state)
        assertEquals(listOf("closed"), received)
        session.open(config("second"))
        flush()
        assertEquals(listOf("start second"), actions)
    }

    @Test fun newRoomInvalidatesEvenAnUnattachedSessionSharingTheSameListener() {
        val view = FrameLayout(host)
        session.bind(view)
        session.open(config("old"))
        val next = GameSession(host, listener, runtime)
        next.open(config("new"))
        attach(view)
        assertTrue(actions.isEmpty())
        next.bind(view)
        flush()
        assertEquals(GameState.RELEASED, session.state)
        assertFalse(session.bind(view))
        assertFalse(session.switchGame(config("old")))
        session.close()
        session.release()
        callbacks.onReady(game("new"))
        assertTrue(next.send("hello"))
        assertEquals(listOf("start new", "send hello"), actions)
        next.release()
    }

    @Test fun immediatelyOpeningAnotherRoomDropsOldClosedNotificationForSharedListener() {
        session.open(config("old"))
        session.close()
        val next = GameSession(host, listener, runtime)
        next.open(config("new"))
        flush()
        assertTrue(received.isEmpty())
        assertEquals(listOf(GameState.WAITING_FOR_CONTAINER), states)
        next.release()
    }

    @Test fun viewCanBeBoundBeforeThereIsAGameAndActiveRoomReleasesOnDestroy() {
        val view = FrameLayout(host)
        session.bind(view)
        attach(view)
        assertTrue(actions.isEmpty())
        session.open(config("one"))
        flush()
        callbacks.onReady(game("one"))
        controller.pause().stop().destroy()
        callbacks.onClosed()
        flush()
        assertEquals(GameState.RELEASED, session.state)
        assertEquals(listOf("start one", "stop"), actions)
        assertEquals(listOf("one"), received)
    }

    @Test fun pendingGameIsNotReopenedWhenClosedBeforeAttach() {
        val view = FrameLayout(host)
        session.open(config("one"))
        session.bind(view)
        session.close()
        attach(view)
        assertEquals(GameState.IDLE, session.state)
        assertTrue(actions.isEmpty())
        assertEquals(listOf("closed"), received)
    }

    @Test fun removingAndReplacingContainerDoesNotDeliverStaleCallbacks() {
        val old = FrameLayout(host)
        session.bind(old)
        session.open(config("one"))
        attach(old)
        val past = callbacks
        root.removeView(old)
        assertEquals(GameState.WAITING_FOR_CONTAINER, session.state)
        val next = FrameLayout(host)
        session.bind(next)
        assertFalse(session.unbind(old))
        attach(old)
        attach(next)
        past.onReady(game("old"))
        past.onClosed()
        callbacks.onReady(game("one"))
        flush()
        assertEquals(listOf("start one", "stop", "start one"), actions)
        assertEquals(listOf("one"), received)
        assertTrue(session.unbind(next))
        session.release()
        root.removeView(next)
        attach(next)
        assertEquals(4, actions.size)
        assertFalse(session.setMuted(false))
    }

    @Test fun onlyLatestSceneSelectionIsDeliveredAndSwitchFailureKeepsLastGame() {
        val view = FrameLayout(host)
        session.open(config("one"))
        session.bind(view)
        attach(view)
        callbacks.onStateChanged(GameState.LOADING)
        session.open(config("two"))
        session.open(config("three"))
        callbacks.onReady(game("one"))
        callbacks.onReady(game("three"))
        assertEquals("three", session.currentGame?.id)
        assertEquals(listOf("start one", "switch three"), actions)
        assertEquals(listOf("three"), received)
        session.switchGame(config("missing"))
        callbacks.onManifestError(config("missing"), GameException(GameErrorCode.GAME_NOT_FOUND, "missing"))
        assertEquals("three", session.currentGame?.id)
        assertEquals(GameState.READY, session.state)
        session.open(config("three"))
        assertEquals("switch missing", actions.last())
        assertEquals("GAME_NOT_FOUND", received.last())
    }

    @Test fun destructionCancelsUnattachedOpenAndRemovesCallbacks() {
        val view = FrameLayout(host)
        session.open(config("one"))
        session.bind(view)
        controller.pause().stop().destroy()
        flush()
        assertEquals(GameState.RELEASED, session.state)
        assertFalse(session.open(config("two")))
        assertTrue(received.isEmpty())
        assertTrue(actions.isEmpty())
        assertEquals(GameState.IDLE, CocosSdk.getState())
    }

    @Test fun invalidContainerReportsErrorAndDoesNotLoadNativeLibrary() {
        session.release()
        val view = object : FrameLayout(host) {
            override fun isHardwareAccelerated() = false
        }
        session = CocosSdk.createSession(host, view, listener)
        session.open(config("first"))
        attach(view)
        assertEquals(listOf("CONTAINER"), received)
        assertEquals(GameState.IDLE, session.state)
        assertEquals(0, view.childCount)
    }
}
