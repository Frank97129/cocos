package com.cocos.sdk

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class GameLoadTest {
    private val events = mutableListOf<String>()
    private val commands = mutableListOf<Pair<String, JSONObject>>()
    private val manifests = mutableListOf<(Result<Game>) -> Unit>()
    private val downloads = mutableListOf<(Result<File>) -> Unit>()
    private val updates = mutableListOf<(Int) -> Unit>()
    private val tasks = mutableListOf<GameTask>()
    private val usage = CacheUsage()
    private val owner = object : GameListener {
        override fun onReady(game: Game) { events.add(game.id) }
        override fun onEvent(game: Game, name: String, data: Any?) { events.add(name) }
        override fun onProgress(game: Game, phase: Phase, percent: Int) { events.add("progress $percent") }
        override fun onError(game: Game, error: Throwable) { events.add((error as GameException).code.name) }
        override fun onManifestError(config: GameConfig, error: GameException) { events.add(error.code.name) }
    }

    private val load: GameLoad = GameLoad(owner, usage,
        { _, complete -> manifests.add(complete); GameTask().also(tasks::add) },
        { _, report, complete ->
            downloads.add(complete)
            updates.add(report)
            GameTask().also(tasks::add)
        }, { events.add("launch") },
        { name, value -> commands.add(name to JSONObject(value)) }, {}, ::finish
    )

    private fun finish() {
        events.add("close")
        load.stop()
        load.released()
    }

    private fun game(id: String, version: String = "1") =
        Game(id, id, version, "Start", "https://cdn.example/$version/$id", "", emptyList())
    private fun config(id: String) = GameConfig(id, "https://cdn.example/games.json")
    private fun installed(id: String) = Result.success(File(id).absoluteFile)

    private fun ready() {
        assertTrue(load.load(config("one")))
        assertEquals(GameState.RESOLVING, load.state)
        manifests.single()(Result.success(game("one")))
        assertEquals(GameState.DOWNLOADING, load.state)
        assertEquals(game("one").cacheKey, usage.pending)
        downloads.single()(installed("one"))
        assertEquals(GameState.LOADING, load.state)
        load.bridge.receive("READY", "{}")
        assertFalse(load.load(config("overlap")))
        load.bridge.receive("GAME_READY", """{"requestId":1}""")
        assertEquals(GameState.READY, load.state)
        assertEquals(game("one").cacheKey, usage.active)
        assertNull(usage.pending)
    }

    @Test fun sessionCanReplaceInitialRequestBeforeEngineStart() {
        val states = mutableListOf<GameState>()
        val observer = object : SessionEvents, GameListener by owner {
            override fun onStateChanged(state: GameState) { states.add(state) }
        }
        val current = GameLoad(observer, usage,
            { _, complete -> manifests.add(complete); GameTask().also(tasks::add) },
            { _, _, complete -> downloads.add(complete); GameTask().also(tasks::add) },
            { events.add("launch") }, { name, _ -> events.add(name) }, {}, {})
        current.load(config("old"))
        assertTrue(current.switch(config("second"), observer))
        assertTrue(tasks.first().cancelled)
        manifests.first()(Result.success(game("old")))
        assertTrue(downloads.isEmpty())
        manifests.last()(Result.success(game("second")))
        assertTrue(current.switch(config("latest"), observer))
        assertTrue(tasks[2].cancelled)
        downloads.first()(installed("second"))
        assertTrue(events.isEmpty())
        manifests.last()(Result.success(game("latest")))
        downloads.last()(installed("latest"))
        assertEquals(GameState.LOADING, states.last())
        current.bridge.receive("READY", "{}")
        current.bridge.receive("GAME_READY", """{"requestId":2}""")
        assertEquals(listOf("launch", "OPEN_GAME", "latest"), events)
        assertEquals(GameState.READY, states.last())
        current.stop()
        current.released()
    }

    @Test fun newestSwitchCancelsEarlierLookupsAndDownloadsAndIgnoresLateCallbacks() {
        ready()
        load.load(config("old"))
        load.load(config("past"))
        assertTrue(tasks[2].cancelled)
        manifests[1](Result.failure(IllegalStateException("late")))
        manifests[2](Result.success(game("past")))
        assertEquals(game("one").cacheKey, usage.active)
        load.load(config("next"))
        assertTrue(tasks[4].cancelled)
        updates[1](77)
        downloads[1](installed("past"))
        manifests.last()(Result.success(game("next")))
        updates.last()(30)
        downloads.last()(installed("next"))
        assertEquals("SWITCH_GAME", commands.last().first)
        load.bridge.receive("GAME_READY", """{"requestId":2}""")
        assertEquals(GameState.LOADING, load.state)
        load.bridge.receive("GAME_READY", """{"requestId":3}""")
        assertEquals(game("next").cacheKey, usage.active)
        assertEquals(listOf("launch", "one", "progress 30", "next"), events)
    }

    @Test fun onlyCurrentOwnerCanSwitchAndExactlyOneGameIsActive() {
        val past = object : GameListener { override fun onError(game: Game, error: Throwable) = Unit }
        ready()
        assertFalse(load.switch(config("other"), past))
        assertEquals(1, manifests.size)
        assertTrue(load.switch(config("next"), owner))
        assertEquals("one", load.bridge.active?.id)
        manifests.last()(Result.success(game("next")))
        downloads.last()(installed("next"))
        assertEquals("one", load.bridge.active?.id)
        load.bridge.receive("GAME_READY", """{"requestId":2}""")
        assertEquals("next", load.bridge.active?.id)
        assertEquals(1, events.count { it == "launch" })
        assertEquals(listOf("OPEN_GAME", "SWITCH_GAME"), commands.map { it.first })
    }

    @Test fun listenerDetachesByIdentityAndReleasesOnStop() {
        ready()
        val stranger = object : GameListener { override fun onError(game: Game, error: Throwable) = Unit }
        assertFalse(load.bridge.detach(stranger))
        assertTrue(load.bridge.detach(owner))
        assertNull(load.bridge.listener)
        load.load(config("missing"))
        manifests.last()(Result.failure(IllegalStateException()))
        assertEquals(listOf("launch", "one"), events)
        assertEquals(GameState.READY, load.state)
        assertNull(load.stop())
    }

    @Test fun closingCancelsDownloadAndSuppressesEveryLateCompletion() {
        load.load(game("one"))
        assertSame(owner, load.stop())
        assertTrue(tasks.single().cancelled)
        assertNull(load.bridge.listener)
        assertNull(load.stop())
        updates.single()(54)
        downloads.single()(installed("one"))
        load.bridge.receive("READY", "{}")
        load.released()
        assertTrue(events.isEmpty())
        assertNull(usage.pending)
        assertEquals(GameState.CLOSING, load.state)
        assertFalse(load.load(game("two")))
    }

    @Test fun manifestFailureDoesNotFabricateAGameOrLeaveListenerAttached() {
        load.load(config("one"))
        manifests.single()(Result.failure(IllegalArgumentException()))
        assertEquals(listOf("close", "MANIFEST"), events)
        assertNull(load.bridge.listener)
        assertTrue(downloads.isEmpty())
    }

    @Test fun errorKeepsOldSceneAndReopeningVersionIsExplicit() {
        ready()
        load.load(game("one", "2"))
        assertEquals("REOPEN_REQUIRED", events.last())
        load.load(config("missing"))
        manifests.last()(Result.failure(GameException(GameErrorCode.GAME_NOT_FOUND, "missing")))
        assertEquals("GAME_NOT_FOUND", events.last())
        load.load(game("two"))
        downloads.last()(Result.failure(IllegalArgumentException("broken")))
        assertEquals("RESOURCE", events.last())
        assertEquals(GameState.READY, load.state)
        assertEquals(game("one").cacheKey, usage.active)
        assertNull(usage.pending)
    }

    @Test fun oldSceneCannotDeliverEventsOrCloseAReplacementDuringResolutionOrDownload() {
        ready()
        fun oldEvents() {
            load.bridge.receive("GAME_EVENT", """{"requestId":1,"name":"score"}""")
            load.bridge.receive("CLOSE_GAME", """{"requestId":1}""")
        }
        load.load(GameConfig("", "https://cdn.example/two.json", fetchGameData = true))
        oldEvents()
        manifests.last()(Result.success(game("two")))
        oldEvents()
        downloads.last()(Result.failure(IllegalArgumentException("bad bundle")))
        assertEquals(listOf("launch", "one", "RESOURCE"), events)
        oldEvents()
        assertEquals(listOf("score", "close"), events.takeLast(2))
    }

    @Test fun switchingBackToAnUpdatedScriptNeedsANewRuntime() {
        fun scripted(version: String) =
            Game("one", "One", version, "Start", "https://cdn.example/one", version, emptyList(), true)
        load.load(scripted("dd"))
        downloads.single()(installed("one"))
        load.bridge.receive("READY", "{}")
        load.bridge.receive("GAME_READY", """{"requestId":1}""")
        load.load(game("two"))
        downloads.last()(installed("two"))
        load.bridge.receive("GAME_READY", """{"requestId":2}""")
        load.load(scripted("ee"))
        assertEquals("REOPEN_REQUIRED", events.last())
        assertEquals(2, downloads.size)
        assertEquals("two", load.bridge.active?.id)
        load.load(scripted("dd"))
        assertEquals(3, downloads.size)
    }

    @Test fun muteRequestedBeforeReadyIsReplayedOnEachScene() {
        assertTrue(load.bridge.setMuted(true))
        ready()
        assertEquals("setMuted", commands.last().second.getString("name"))
        assertTrue(commands.last().second.getBoolean("data"))
        assertTrue(load.bridge.setMuted(false))
        load.load(game("two"))
        downloads.last()(installed("two"))
        load.bridge.receive("GAME_READY", """{"requestId":2}""")
        assertEquals("HOST_EVENT", commands.last().first)
        assertFalse(commands.last().second.getBoolean("data"))
        load.stop()
        assertFalse(load.bridge.setMuted(true))
    }
}
