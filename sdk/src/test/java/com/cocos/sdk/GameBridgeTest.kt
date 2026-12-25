package com.cocos.sdk

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class GameBridgeTest {
    private val sent = mutableListOf<Pair<String, JSONObject>>()
    private val received = mutableListOf<String>()
    private val first = Game("first", "First", "1", "Start", "", "abc", emptyList())
    private val second = Game("second", "Second", "1", "Next", "", "", emptyList())
    private val listener = object : GameListener {
        override fun onProgress(game: Game, phase: Phase, percent: Int) { received.add(percent.toString()) }
        override fun onReady(game: Game) { received.add(game.id) }
        override fun onError(game: Game, error: Throwable) { received.add(error.message!!) }
        override fun onEvent(game: Game, name: String, data: Any?) { received.add("$name=$data") }
    }
    private fun bridge() = GameBridge(listener, { event, json -> sent.add(event to JSONObject(json)) },
        {}, { received.add("close") })

    @Test fun waitsForBothReadyAndInstallIgnoresOldAcksAndStops() {
        val bridge = bridge()
        assertTrue(bridge.begin(first))
        bridge.installed(File("first").absoluteFile)
        assertTrue(sent.isEmpty())
        repeat(2) { bridge.receive("READY", "{}") }
        val (event, payload) = sent.single()
        assertEquals("OPEN_GAME", event)
        assertFalse(payload.has("roomSafeArea"))
        assertEquals("abc", payload.getString("md5Version"))
        assertEquals(File("first").absolutePath, payload.getString("bundleUrl"))
        assertFalse(bridge.begin(second))
        bridge.receive("PROGRESS", """{"requestId":1,"percent":42}""")
        bridge.receive("PROGRESS", """{"requestId":1,"percent":5}""")
        bridge.receive("GAME_READY", """{"requestId":1}""")
        assertTrue(bridge.send("ping", 17))
        assertEquals("HOST_EVENT", sent.last().first)
        bridge.receive("GAME_EVENT", """{"name":"pong","data":17}""")
        assertTrue(bridge.begin(second))
        bridge.installed(File("second").absoluteFile)
        assertEquals("SWITCH_GAME", sent.last().first)
        bridge.receive("CLOSE_GAME", """{"requestId":1}""")
        bridge.receive("GAME_EVENT", """{"requestId":1,"name":"past"}""")
        bridge.receive("GAME_ERROR", """{"requestId":1,"message":"old"}""")
        bridge.receive("GAME_READY", """{"requestId":1}""")
        bridge.receive("GAME_READY", """{"requestId":2}""")
        bridge.receive("GAME_EVENT", """{"requestId":1,"name":"old"}""")
        bridge.receive("CLOSE_GAME", """{"requestId":1}""")
        bridge.receive("CLOSE_GAME", "{}")
        bridge.stop()
        bridge.receive("CLOSE_GAME", "{}")
        assertFalse(bridge.send("ping", null))
        assertEquals(listOf("42", "first", "pong=17", "second", "close"), received)
    }

    @Test fun roomLayoutIsSelectedBeforeOpeningAndSwitchingScenes() {
        val owner = object : SessionEvents, GameListener by listener {
            override val roomSafeArea = true
        }
        val bridge = GameBridge(owner, { event, json -> sent.add(event to JSONObject(json)) }, {}, {})
        bridge.receive("READY", null)
        bridge.begin(first)
        bridge.installed(File("first").absoluteFile)
        bridge.receive("GAME_READY", """{"requestId":1}""")
        bridge.begin(second)
        bridge.installed(File("second").absoluteFile)
        assertEquals(listOf("OPEN_GAME", "SWITCH_GAME"), sent.map { it.first })
        assertTrue(sent.all { it.second.getBoolean("roomSafeArea") })
    }

    @Test fun onlyPublicLaunchFieldsCrossTheBridgeBeforeSceneActivation() {
        val owner = object : SessionEvents, GameListener by listener {
            override var loadParams: GameLoadParams? = GameLoadParams(
                "https://rooms.example/g.json?token=private", "room-7", "9007199254740993", language = "zh-TW"
            )
        }
        val bridge = GameBridge(owner, { event, json -> sent.add(event to JSONObject(json)) }, {}, {})
        bridge.receive("READY", null)
        bridge.begin(first)
        bridge.installed(File("first").absoluteFile)
        val fields = sent.single().second.getJSONObject("loadParams")
        assertEquals(7, fields.length())
        assertEquals("9007199254740993", fields.getJSONObject("user").getString("userId"))
        assertEquals(0, fields.getJSONObject("extras").length())
        assertEquals("9007199254740993", fields.getString("userId"))
        assertEquals("room-7", fields.getString("roomId"))
        assertEquals("zh-TW", fields.getString("language"))
        assertFalse(sent.toString().contains("private"))
        bridge.receive("GAME_READY", """{"requestId":1}""")
        owner.loadParams = null
        bridge.begin(second)
        bridge.installed(File("second").absoluteFile)
        assertFalse(sent.last().second.has("loadParams"))
    }

    @Test fun failedSwitchKeepsPreviousSceneAndAllowsRetry() {
        val bridge = bridge()
        bridge.receive("READY", null)
        bridge.begin(first)
        bridge.installed(File("first").absoluteFile)
        bridge.receive("GAME_READY", """{"requestId":1}""")
        bridge.begin(second)
        bridge.installed(File("second").absoluteFile)
        bridge.receive("GAME_ERROR", """{"requestId":2,"message":"missing"}""")
        assertEquals(listOf("first", "missing"), received)
        assertTrue(bridge.send("ping", null))
        assertTrue(bridge.begin(second))
    }

    @Test fun sessionQueriesRequireTheExactSceneGenerationEvenDuringSwitch() {
        val owner = object : SessionEvents, GameListener by listener {}
        val bridge = GameBridge(owner, { _, _ -> }, {}, { received.add("close") })
        bridge.receive("READY", null)
        bridge.begin(first)
        bridge.installed(File("first").absoluteFile)
        bridge.receive("GAME_READY", """{"requestId":1}""")
        bridge.begin(second)
        bridge.installed(File("second").absoluteFile)
        bridge.receive("CLOSE_GAME", "{}")
        bridge.receive("GAME_EVENT", """{"name":"GET_USER_INFO"}""")
        bridge.receive("GAME_EVENT", """{"name":"GET_USER_INFO","requestId":1}""")
        bridge.receive("GAME_EVENT", """{"name":"GET_USER_INFO","requestId":2.5}""")
        bridge.receive("GAME_EVENT", """{"name":"GET_ROOM_INFO","requestId":2}""")
        bridge.receive("GAME_READY", """{"requestId":2}""")
        assertEquals(listOf("first", "GET_ROOM_INFO=null", "second"), received)
    }

    @Test fun scriptedBundleRequiresReadyAndNeverSendsTheServerUrlToJs() {
        val bridge = bridge()
        val game = Game("game_2048", "2048", "7518e", "Game2048", "http://example.org", "7518e",
            emptyList(), hasGameScript = true)
        bridge.begin(game)
        assertThrows(IllegalArgumentException::class.java) { bridge.installed(File("assets/game_2048")) }
        val folder = File("cache/game_2048").absoluteFile
        bridge.installed(folder)
        assertTrue(sent.isEmpty())
        bridge.receive("READY", null)
        val payload = sent.single().second
        assertEquals("game_2048", payload.getString("scriptBundle"))
        assertEquals(folder.absolutePath, payload.getString("bundleUrl"))
        assertEquals("Game2048", payload.getString("scene"))
        assertEquals("7518e", payload.getString("md5Version"))
    }

    @Test fun independentSessionsDropLateMessages() {
        repeat(100) {
            val bridge = bridge()
            bridge.begin(first)
            bridge.receive("READY", null)
            bridge.installed(File("first").absoluteFile)
            bridge.stop()
            bridge.receive("GAME_READY", """{"requestId":1}""")
            bridge.receive("GAME_EVENT", """{"name":"late"}""")
            assertFalse(bridge.begin(second))
        }
        assertEquals(100, sent.size)
        assertTrue(received.isEmpty())
    }
}
