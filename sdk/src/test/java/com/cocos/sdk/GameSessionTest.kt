package com.cocos.sdk

import android.app.Activity
import android.os.Looper
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import org.json.JSONObject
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
    private val replies = mutableListOf<Pair<String, JSONObject>>()
    private lateinit var callbacks: SessionEvents
    private val listener = object : GameListener {
        override fun onReady(game: Game) { received.add(game.id) }
        override fun onGameDataError(error: GameException) { received.add("invalid") }
        override fun onEvent(game: Game, name: String, data: Any?) { received.add(name) }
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
        override fun send(name: String, data: Any?): Boolean {
            if (data is JSONObject) {
                if (data.toString().length > 65536) return false
                replies.add(name to data)
            }
            return actions.add("send " + name)
        }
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

    @Test fun embeddedDownloadLeavesRoomVisibleAndInteractiveUntilStart() {
        val game = EmbeddedGame(host)
        assertNull(game.background)
        assertEquals(0, game.childCount)
        val down = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
        try {
            assertFalse(game.dispatchTouchEvent(down))
        } finally {
            down.recycle()
        }

        // Keep the view detached so no native surface or engine is created.
        game.start()
        val texture = game.getChildAt(0)
        assertTrue(texture is TextureView)
        game.start()
        assertEquals(1, game.childCount)
        assertSame(texture, game.getChildAt(0))
    }

    @Test fun engineCanReadSplashChoiceBeforeTheFirstScene() {
        val getter = Class.forName("com.cocos.lib.EngineOptions").getMethod("showSplashScreen")
        assertEquals(Boolean::class.javaPrimitiveType, getter.returnType)
        CocosSdk.init(host.application)
        assertEquals(true, getter.invoke(null))
        CocosSdk.init(host.application, SdkOptions(showSplashScreen = false))
        assertEquals(false, getter.invoke(null))
        CocosSdk.init(host.application, SdkOptions(showSplashScreen = true))
        assertEquals(true, getter.invoke(null))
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

    private fun startGame(): Game {
        val view = FrameLayout(host)
        session.bind(view)
        session.open(config("one"))
        attach(view)
        callbacks.onStateChanged(GameState.LOADING)
        return game("one")
    }

    @Test fun roomInsetsReachCreatorBeforeReadyAndQueriesUseTheLatestSnapshot() {
        assertTrue(session.setSafeArea(left = 10, top = 60, right = 20, bottom = 30))
        val one = startGame()
        assertTrue(callbacks.roomSafeArea)
        assertArrayEquals(floatArrayOf(60f, 10f, 30f, 20f), com.cocos.lib.CocosHelper.getSafeArea(), 0f)
        callbacks.onEvent(one, "GET_GAME_VIEW_INFO", JSONObject().put("requestId", "layout-1"))
        assertTrue(session.setSafeArea(left = 10, top = 75, right = 20, bottom = 30))
        assertTrue(replies.isEmpty())
        callbacks.onReady(one)
        assertEquals(listOf("GAME_VIEW_INFO_CHANGED", "GET_GAME_VIEW_INFO"), replies.map { it.first })
        val info = replies.first().second
        assertEquals(400, info.getInt("width"))
        assertEquals(300, info.getInt("height"))
        val area = info.getJSONObject("safeArea")
        assertEquals(listOf(10, 75, 20, 30), listOf("left", "top", "right", "bottom").map(area::getInt))
        val reply = replies.last().second
        assertEquals("layout-1", reply.getString("requestId"))
        assertTrue(reply.getBoolean("ok"))
        assertEquals(info.toString(), reply.getJSONObject("value").toString())
        assertTrue(session.setSafeArea(10, 75, 20, 30))
        assertFalse(session.setSafeArea(top = -1))
        assertEquals(2, replies.size)
        assertArrayEquals(floatArrayOf(75f, 10f, 30f, 20f), com.cocos.lib.CocosHelper.getSafeArea(), 0f)
        assertTrue(session.setSafeArea())
        assertArrayEquals(FloatArray(4), com.cocos.lib.CocosHelper.getSafeArea(), 0f)
        assertEquals(3, replies.size)
    }

    @Test fun resizeKeepsTheFullViewClampsEdgesAndRestoresTheRequestedDistances() {
        val view = FrameLayout(host)
        view.setPadding(3, 5, 7, 15)
        session.bind(view)
        session.open(config("one"))
        attach(view)
        val one = game("one")
        callbacks.onReady(one)
        assertFalse(callbacks.roomSafeArea)
        assertTrue(replies.isEmpty())
        callbacks.onEvent(one, "GET_GAME_VIEW_INFO", null)
        val initial = replies.single().second.getJSONObject("value")
        assertEquals(390, initial.getInt("width"))
        assertEquals(280, initial.getInt("height"))
        assertEquals(0, initial.getJSONObject("safeArea").getInt("left"))
        assertTrue(session.setSafeArea(20, 60, 30, 40))
        assertEquals(400, view.width)
        assertEquals(300, view.height)
        assertEquals(3, view.paddingLeft)
        assertEquals(5, view.paddingTop)
        view.layout(0, 0, 45, 100)
        assertArrayEquals(floatArrayOf(60f, 20f, 19f, 14f), com.cocos.lib.CocosHelper.getSafeArea(), 0f)
        assertEquals(35, replies.last().second.getInt("width"))
        view.layout(0, 0, 400, 300)
        assertArrayEquals(floatArrayOf(60f, 20f, 40f, 30f), com.cocos.lib.CocosHelper.getSafeArea(), 0f)
        assertEquals(4, replies.size)
        assertTrue(session.setSafeArea(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE))
        assertArrayEquals(floatArrayOf(279f, 389f, 0f, 0f), com.cocos.lib.CocosHelper.getSafeArea(), 0f)
        assertEquals(1, actions.count { it.startsWith("start") })
    }

    @Test fun roomInsetsSurviveSwitchAndRebindButNeverLeakToTheNextRoom() {
        session.setSafeArea(top = 90)
        val old = FrameLayout(host)
        session.bind(old)
        session.open(config("one"))
        attach(old)
        callbacks.onReady(game("one"))
        session.switchGame(config("two"))
        session.setSafeArea(top = 80)
        assertEquals(1, replies.size)
        callbacks.onManifestError(config("two"), GameException(GameErrorCode.GAME_NOT_FOUND, "missing"))
        assertEquals(80, replies.last().second.getJSONObject("safeArea").getInt("top"))
        session.switchGame(config("three"))
        callbacks.onReady(game("three"))
        assertEquals(3, replies.size)
        val replacement = FrameLayout(host)
        session.bind(replacement)
        assertArrayEquals(FloatArray(4), com.cocos.lib.CocosHelper.getSafeArea(), 0f)
        attach(replacement)
        callbacks.onReady(game("three"))
        old.layout(0, 0, 50, 20)
        assertEquals(4, replies.size)
        assertArrayEquals(floatArrayOf(80f, 0f, 0f, 0f), com.cocos.lib.CocosHelper.getSafeArea(), 0f)
        session.release()
        replacement.layout(0, 0, 50, 20)
        assertEquals(4, replies.size)
        assertFalse(session.setSafeArea(top = 1))
        assertArrayEquals(FloatArray(4), com.cocos.lib.CocosHelper.getSafeArea(), 0f)
        session = GameSession(host, listener, runtime)
        val next = startGame()
        callbacks.onReady(next)
        assertArrayEquals(FloatArray(4), com.cocos.lib.CocosHelper.getSafeArea(), 0f)
        assertFalse(callbacks.roomSafeArea)
        assertEquals(4, replies.size)
    }

    @Test fun rawGameDataOpensAndSwitchesWithoutReplacingAGameOnInvalidInput() {
        CocosSdk.init(host.application, SdkOptions(allowedHosts = setOf("cdn.example")))
        val view = FrameLayout(host)
        session.bind(view)
        val raw = JSONObject().put("gameId", "one").put("manifestUrl", config("one").manifestUrl)
        assertTrue(session.open(raw))
        assertTrue(session.open(config("one")))
        attach(view)
        callbacks.onReady(game("one"))
        assertFalse(session.open("{"))
        assertFalse(session.open("""{"game":null}"""))
        assertFalse(session.open(raw.put("manifestUrl", "https://other.example/games.json")))
        assertFalse(session.open(raw.put("manifestUrl", config("two").manifestUrl)))
        assertEquals(listOf("one") + List(4) { "invalid" }, received)
        assertEquals("one", session.currentGame?.id)
        assertTrue(session.switchGame("""{"game":{"id":"two","url":"https://cdn.example/game-two.json"}}"""))
        callbacks.onReady(game("two"))
        assertTrue(session.switchGame(JSONObject().put("game_key", "two")
            .put("manifest_url", config("two").manifestUrl).put("game_version", "2")))
        assertEquals(listOf("start one", "switch two", "switch two"), actions)
        session.release()
        assertFalse(session.open(raw))
        assertEquals("two", received.last())
    }

    @Test fun descriptorUrlHonorsHostChecksDeduplicationEventsAndClose() {
        CocosSdk.init(host.application, SdkOptions(allowedHosts = setOf("rooms.example")))
        val view = FrameLayout(host)
        session.bind(view)
        val url = "https://rooms.example/2048.json"
        assertFalse(session.openUrl("http://rooms.example/2048.json"))
        assertFalse(session.openUrl("https://untrusted.example/2048.json"))
        assertFalse(session.openUrl("https://rooms.example/index.js"))
        assertTrue(session.openUrl(url))
        attach(view)
        assertTrue(session.openUrl(url))
        assertEquals(1, actions.size)
        val selected = game("game_2048")
        callbacks.onReady(selected)
        callbacks.onEvent(selected, "score", null)
        session.close()
        callbacks.onEvent(selected, "stale", null)
        flush()
        assertEquals(listOf("invalid", "invalid", "invalid", "game_2048", "score", "closed"), received)
        session.release()
        assertFalse(session.openUrl(url))
    }

    @Test fun customGameDataParserCanAdaptTheBusinessEnvelope() {
        CocosSdk.init(host.application, SdkOptions(gameDataParser = GameDataParser {
            config(it.getJSONObject("payload").getString("slug"))
        }))
        val view = FrameLayout(host)
        session.bind(view)
        assertFalse(session.open("{}"))
        assertTrue(session.open("""{"payload":{"slug":"one"}}"""))
        attach(view)
        assertEquals(listOf("start one"), actions)
        assertEquals(listOf("invalid"), received)
    }

    @Test fun earlyQueriesReceiveCurrentRoomAndGameAfterReadyAndCustomEventsStillPassThrough() {
        var user = "u1"
        CocosSdk.init(host.application, SdkOptions(
            getUserInfo = { JSONObject().put("id", user) }, getLanguage = { "en" }, getEnv = { "test" }
        ))
        val room = JSONObject().put("roomId", "r1")
        assertTrue(session.setRoomInfo(room))
        room.put("roomId", "r2")
        val one = startGame()
        callbacks.onEvent(one, "GET_ROOM_INFO", JSONObject().put("requestId", "abc"))
        callbacks.onEvent(one, "GET_USER_INFO", null)
        user = "u2"
        assertTrue(replies.isEmpty())
        callbacks.onReady(one)
        callbacks.onEvent(one, "GET_GAME_INFO", null)
        callbacks.onEvent(one, "GET_ENV", null)
        callbacks.onEvent(one, "GET_LANGUAGE", null)
        callbacks.onEvent(one, "custom", null)
        assertEquals(listOf("one", "custom"), received)
        assertEquals("GET_ROOM_INFO", replies.first().first)
        assertEquals("abc", replies[0].second.getString("requestId"))
        assertEquals("r1", replies[0].second.getJSONObject("value").getString("roomId"))
        assertEquals("u2", replies[1].second.getJSONObject("value").getString("id"))
        val info = replies[2].second.getJSONObject("value")
        assertEquals("one", info.getString("id"))
        assertFalse(info.has("bundleUrl"))
        assertEquals("test", replies[3].second.getString("value"))
        assertEquals("en", replies[4].second.getString("value"))
        assertTrue(replies.all { it.second.getBoolean("ok") })
    }

    @Test fun abandonedScenesAndRoomsCannotResolveQueries() {
        var calls = 0
        CocosSdk.init(host.application, SdkOptions(getUserInfo = { calls++; JSONObject() }))
        val one = startGame()
        val old = callbacks
        old.onEvent(one, "GET_USER_INFO", null)
        session.switchGame(config("two"))
        old.onReady(one)
        val two = game("two")
        callbacks.onReady(two)
        callbacks.onEvent(one, "GET_USER_INFO", null)
        session.release()
        old.onEvent(two, "GET_USER_INFO", null)
        assertFalse(session.setRoomInfo(JSONObject()))
        assertEquals(0, calls)
        assertTrue(replies.isEmpty())
    }

    @Test fun missingOversizedOrFailingProvidersReturnErrorsAndReentrantReleaseDropsReplies() {
        CocosSdk.init(host.application, SdkOptions(
            getUserInfo = { error("private details") },
            getLanguage = { "x".repeat(65536) },
            getEnv = { session.release(); "test" }
        ))
        val one = startGame()
        callbacks.onReady(one)
        for (name in listOf("GET_ROOM_INFO", "GET_USER_INFO", "GET_LANGUAGE", "GET_ENV")) {
            callbacks.onEvent(one, name, JSONObject().put("requestId", 3))
        }
        assertEquals(listOf("NOT_CONFIGURED", "PROVIDER_FAILED", "RESPONSE_TOO_LARGE"),
            replies.map { it.second.getString("error") })
        assertTrue(replies.all { !it.second.getBoolean("ok") && it.second.getInt("requestId") == 3 })
        assertFalse(replies.toString().contains("private details"))
        assertEquals(GameState.RELEASED, session.state)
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
