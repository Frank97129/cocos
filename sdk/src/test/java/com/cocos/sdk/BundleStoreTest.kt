package com.cocos.sdk

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

class BundleStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val base = "https://cdn.example.org/assets"
    private val url = "$base/games.json"
    private val config = JSONObject("""{
        "name":"unit","importBase":"import","nativeBase":"native","uuids":["ab123"],
        "scenes":{"db://assets/unit/Start.scene":0},"debug":false,
        "extensionMap":{},"deps":["internal"],"hasPreloadScript":false
    }""")
    private val root get() = File(temp.root, "cache")
    private val files = linkedMapOf(
        "cc.config.dd.json" to config.toString().toByteArray(),
        "import/ab/ab123.json" to "[]".toByteArray(),
        "native/音 频.bin" to ByteArray(130000) { 11 }
    )
    private val entry get() = JSONObject().put("id", "unit").put("title", "Unit")
        .put("version", "1.0").put("scene", "Start").put("md5Version", "dd")
        .put("engineVersion", ENGINE).put("bundleUrl", "$base/1.0/unit")
        .put("files", JSONArray(files.map { (path, bytes) ->
            JSONObject().put("path", path).put("size", bytes.size).put("sha256", sha256(bytes))
        }))

    private fun data(item: JSONObject = entry) = JSONObject().put("games", JSONArray().put(item)).toString().toByteArray()
    private val game get() = catalog(url, data()).single()
    private var hits = 0
    private val source = Source { address, _, consume ->
        hits++
        val bytes = if (address == url) data() else {
            assertTrue(address.startsWith("$base/1.0/unit/"))
            val path = address.removePrefix("$base/1.0/unit/")
            if (path.startsWith("native/")) assertTrue(path.contains("%20"))
            files.getValue(java.net.URI(path).path)
        }
        bytes.inputStream().use(consume)
    }

    @Test fun roomReferencesAndCreatorBundleNames() {
        val expected = GameConfig("unit", "$base/game-unit.json")
        val short = JSONObject().put("game", JSONObject().put("id", "unit").put("url", expected.manifestUrl))
        assertEquals(expected, GameConfig.fromJson(short))
        val bundle = JSONObject().put("manifest_url", url).put("game_version", "1.0")
            .put("cocos_engine_version", ENGINE)
        val business = JSONObject().put("game_id", 17).put("game_key", "unit")
            .put("game_conf", JSONObject().put("bundle", bundle))
        val cache = BundleStore(root, source)
        val request = GameConfig.fromJson(business)
        assertEquals(GameConfig("unit", url, version = "1.0"), request)
        assertEquals(game.cacheKey, cache.resolve(request, GameTask()).cacheKey)
        bundle.put("game_version", "1.1")
        assertThrows(IllegalArgumentException::class.java) { cache.resolve(GameConfig.fromJson(business), GameTask()) }
        bundle.remove("manifest_url")
        bundle.put("bundle_url", "$base/1.0/unit")
        assertThrows(IllegalArgumentException::class.java) { GameConfig.fromJson(business) }
        bundle.put("manifest_url", url).put("cocos_engine_version", "3.6.2")
        assertThrows(IllegalArgumentException::class.java) { GameConfig.fromJson(business) }
    }

    @Test fun unexpectedVersionDoesNotReplaceOfflineCatalog() {
        var payload = data()
        val cache = BundleStore(root, Source { _, _, consume -> payload.inputStream().use(consume) })
        val expected = GameConfig("unit", url, version = "1.0")
        cache.resolve(expected, GameTask())
        payload = data(entry.put("version", "2.0").put("bundleUrl", "$base/2.0/unit"))
        assertThrows(IllegalArgumentException::class.java) { cache.resolve(expected, GameTask()) }
        assertEquals("1.0", cache.resolve(expected.copy(cached = true), GameTask()).version)
    }

    @Test fun inlineManifestIsIsolatedAndReusesTheOrdinaryVerifiedCache() {
        val data = entry.put("token", "private")
        data.getJSONArray("files").getJSONObject(0).put("extra", "private")
        val request = GameConfig.fromJson(data)
        assertEquals(GameConfig.fromJson(entry), request)
        assertFalse(request.manifestJson!!.contains("private"))
        assertFalse(request.toString().contains("sha256"))
        data.getJSONArray("files").getJSONObject(0).put("path", "../bad")
        val cache = BundleStore(root, source, SdkOptions(allowedHosts = setOf("cdn.example.org")))
        val selected = cache.resolve(request, GameTask())
        assertEquals(game.cacheKey, selected.cacheKey)
        assertEquals(0, hits)
        assertFalse(root.exists())
        val folder = cache.prepare(selected, GameTask()) {}
        assertEquals(folder, cache.prepare(game, GameTask()) {})
        assertEquals(files.size, hits)
        assertThrows(CancellationException::class.java) { cache.resolve(request, GameTask().also { it.cancel() }) }
    }

    @Test fun inlineManifestCannotBypassOriginFileOrEngineRules() {
        val cache = BundleStore(root, source, SdkOptions(allowedHosts = setOf("cdn.example.org")))
        fun rejected(item: JSONObject) {
            assertThrows(IllegalArgumentException::class.java) { cache.resolve(GameConfig.fromJson(item), GameTask()) }
        }
        rejected(entry.put("bundleUrl", "https://other.example/1.0/unit"))
        rejected(entry.put("manifestUrl", "$base/elsewhere/game-unit.json"))
        rejected(entry.put("bundleUrl", "http://cdn.example.org/assets/1.0/unit"))
        rejected(entry.put("engineVersion", "3.6.2"))
        rejected(entry.also { it.getJSONArray("files").getJSONObject(1).put("path", "import/code.js") })
        rejected(entry.also { it.getJSONArray("files").getJSONObject(1).put("sha256", "z".repeat(64)) })
        rejected(entry.also { it.getJSONArray("files").getJSONObject(1).put("size", Long.MAX_VALUE) })
        assertEquals(0, hits)
    }

    @Test fun downloadOfflineReuseRepairAndClear() {
        val cache = BundleStore(root, source)
        val selected = cache.list(url, false, GameTask()).single()
        val progress = mutableListOf<Int>()
        val folder = cache.prepare(selected, GameTask()) { progress.add(it) }
        assertEquals(progress.distinct().sorted(), progress)
        assertEquals(100, progress.last())
        assertEquals(4, hits)
        val offline = cache.list(url, true, GameTask()).single()
        assertEquals(folder, cache.prepare(offline, GameTask()) {})
        assertEquals(4, hits)
        File(folder, "import/ab/ab123.json").writeText("{}")
        cache.prepare(offline, GameTask()) {}
        assertEquals("[]", File(folder, "import/ab/ab123.json").readText())
        assertEquals(7, hits)
        File(folder, "index.js").writeText("x")
        cache.prepare(offline, GameTask()) {}
        assertFalse(File(folder, "index.js").exists())
        cache.clear()
        assertFalse(root.exists())
    }

    @Test fun cancellationAndCorruptionNeverCommit() {
        val cache = BundleStore(root, source)
        val selected = game
        val task = GameTask()
        assertThrows(CancellationException::class.java) {
            cache.prepare(selected, task) { if (it > 1) task.cancel() }
        }
        for (bad in listOf("{}", "[]x", "[")) {
            files["import/ab/ab123.json"] = bad.toByteArray()
            assertThrows(IllegalArgumentException::class.java) { cache.prepare(selected, GameTask()) {} }
        }
        assertTrue(root.list()!!.isEmpty())
    }

    @Test fun failedUpdatePreservesInstalledGameAndOfflineCatalog() {
        val cache = BundleStore(root, source)
        val current = cache.list(url, false, GameTask()).single()
        val folder = cache.prepare(current, GameTask()) {}
        val update = catalog(url, data(entry.put("version", "2").put("bundleUrl", "$base/2/unit"))).single()
        val down = BundleStore(root, Source { _, _, _ -> throw IOException("unavailable") })
        assertThrows(IOException::class.java) { down.prepare(update, GameTask()) {} }
        assertThrows(IOException::class.java) { down.list(url, false, GameTask()) }
        assertEquals("1.0", down.list(url, true, GameTask()).single().version)
        assertEquals(folder, down.prepare(current, GameTask()) {})
        assertFalse(File(root, "staging").exists())
    }

    @Test fun untrustedCatalogIsRejectedBeforeDownload() {
        for (address in listOf("http://cdn.example.org/games.json", "https://user@cdn.example.org/games.json",
            "$base/../games.json", "$url?key=1", "$base/%2e/games.json")) {
            assertThrows(IllegalArgumentException::class.java) { baseUrl(address) }
        }
        for ((key, value) in mapOf("engineVersion" to "3.7", "version" to "../bad", "scene" to "/Start",
            "bundleUrl" to "https://other.example/1.0/unit", "id" to "main", "md5Version" to "abc")) {
            assertThrows(IllegalArgumentException::class.java) { catalog(url, data(entry.put(key, value))) }
        }
        for (path in listOf("native/a.JSC", "import/x.dex", "native/evil.wasm", "native/a%2fb.png",
            "/file.bin", "import/../bad.json", "native/a\\b.bin", "native//x.png", "import/ab/ab123.json")) {
            val bad = entry
            bad.getJSONArray("files").getJSONObject(2).put("path", path)
            assertThrows(IllegalArgumentException::class.java) { catalog(url, data(bad)) }
        }
        for (size in listOf(0L, -1L, 134217729L, 4294967296L)) {
            val bad = entry
            bad.getJSONArray("files").getJSONObject(2).put("size", size)
            assertThrows(IllegalArgumentException::class.java) { catalog(url, data(bad)) }
        }
    }

    @Test fun scriptOrInvalidConfigWithMatchingHashIsRejected() {
        for ((key, value) in mapOf("name" to "other", "hasPreloadScript" to true, "nativeBase" to "..",
            "deps" to JSONArray().put("bad"), "extensionMap" to JSONObject().put(".js", JSONArray()),
            "scenes" to JSONObject(), "uuids" to JSONArray(), "packs" to JSONObject("""{"missing":[0]}"""))) {
            files["cc.config.dd.json"] = JSONObject(config.toString()).put(key, value).toString().toByteArray()
            assertThrows(IllegalArgumentException::class.java) {
                BundleStore(root, source).prepare(game, GameTask()) {}
            }
            assertTrue(root.list()!!.isEmpty())
        }
    }

    @Test fun singleGameManifestBindsFileNameAndSelectionToOneVerifiedEntry() {
        val manifest = "$base/game-unit.json"
        val payload = entry.toString().toByteArray()
        val cache = BundleStore(root, Source { _, _, consume -> payload.inputStream().use(consume) })
        val selection = GameConfig("unit", manifest)
        assertEquals(game.cacheKey, cache.resolve(selection, GameTask()).cacheKey)
        assertEquals(game.cacheKey, cache.resolve(selection.copy(cached = true), GameTask()).cacheKey)
        assertThrows(IllegalArgumentException::class.java) { catalog("$base/game-other.json", payload) }
        assertThrows(IllegalArgumentException::class.java) {
            catalog(manifest, JSONObject().put("games", JSONArray().put(entry).put(entry)).toString().toByteArray())
        }
        assertEquals(GameErrorCode.GAME_NOT_FOUND, assertThrows(GameException::class.java) {
            cache.resolve(selection.copy(gameId = "other"), GameTask())
        }.code)
    }

    @Test fun customEnvelopeAndKeysResolveOnlineAndOfflineWithFullValidation() {
        val customUrl = "$base/catalog-v2.json"
        val original = entry
        original.put("game_key", original.remove("id"))
        var body = JSONObject().put("payload", JSONObject().put("items", JSONArray().put(original)))
        val parser = GameManifestParser { raw ->
            val items = JSONObject(raw).getJSONObject("payload").getJSONArray("items")
            val item = items.getJSONObject(0)
            item.put("id", item.remove("game_key"))
            JSONObject().put("games", items)
        }
        val config = GameConfig("unit", customUrl, parser)
        val store = BundleStore(root, Source { address, _, consume ->
            hits++
            assertEquals(customUrl, address)
            body.toString().byteInputStream().use(consume)
        })
        assertEquals(game.cacheKey, store.resolve(config, GameTask()).cacheKey)
        val offline = config.copy(cached = true)
        assertEquals("Unit", store.resolve(offline, GameTask()).title)
        assertEquals(1, hits)
        assertEquals(GameErrorCode.GAME_NOT_FOUND, assertThrows(GameException::class.java) {
            store.resolve(offline.copy(gameId = "absent"), GameTask())
        }.code)
        assertThrows(IllegalArgumentException::class.java) { baseUrl(customUrl) }
        original.put("bundleUrl", "https://other.example/1.0/unit")
        assertThrows(IllegalArgumentException::class.java) { store.resolve(config, GameTask()) }
        original.put("bundleUrl", "$base/1.0/unit")
        original.getJSONArray("files").getJSONObject(1).put("path", "import/exec.js")
        assertThrows(IllegalArgumentException::class.java) { store.resolve(config, GameTask()) }
        body = JSONObject()
        assertThrows(org.json.JSONException::class.java) { store.resolve(config, GameTask()) }
        assertEquals(game.cacheKey, store.resolve(offline, GameTask()).cacheKey)
    }

    @Test fun allowedHostsAndUrlsAreCheckedBeforeNetworkOrParsing() {
        val cache = BundleStore(root, source, SdkOptions(allowedHosts = setOf("assets.example")))
        assertThrows(IllegalArgumentException::class.java) { cache.resolve(GameConfig("unit", url), GameTask()) }
        assertThrows(IllegalArgumentException::class.java) { cache.prepare(game, GameTask()) {} }
        assertEquals(0, hits)
        for (path in listOf("/../index.json", "/index.json?x=1", "/%2e/index.json", "/foo.js", "/a//a.json")) {
            assertThrows(IllegalArgumentException::class.java) { baseUrl(base + path, true) }
        }
        assertThrows(IllegalArgumentException::class.java) { SdkOptions(maxRetries = 10) }
        assertThrows(IllegalArgumentException::class.java) { SdkOptions(maxCacheBytes = 0) }
    }

    @Test fun partialReadRetryRestartsDigestAndProgressWithoutRedownloadingOtherFiles() {
        var attempts = 0
        val retry = Source { address, task, consume ->
            if (address.contains("/native/") && attempts++ == 0) {
                object : java.io.InputStream() {
                    var first = true
                    override fun read(): Int = throw IOException("dropped connection")
                    override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                        if (!first) throw IOException("dropped connection")
                        first = false
                        return count
                    }
                }.use(consume)
            } else source.read(address, task, consume)
        }
        val progress = mutableListOf<Int>()
        val store = BundleStore(root, retry, SdkOptions(logger = { throw IllegalStateException() }))
        val folder = store.prepare(game, GameTask()) { progress.add(it) }
        assertArrayEquals(files.getValue("native/音 频.bin"), File(folder, "native/音 频.bin").readBytes())
        assertEquals(3, hits)
        assertEquals(2, attempts)
        assertEquals(progress.distinct().sorted(), progress)
        assertEquals(100, progress.last())
    }

    @Test fun retryStopsOnCancellationAndDoesNotRetryBadHashes() {
        val job = GameTask()
        val store = BundleStore(root, Source { _, _, _ -> hits++; throw IOException("timeout") },
            SdkOptions(maxRetries = 3, logger = { if (it.startsWith("Retry")) job.cancel() }))
        assertThrows(CancellationException::class.java) { store.list(url, false, job) }
        assertEquals(1, hits)
        val selected = game
        files["cc.config.dd.json"] = "wrong".toByteArray()
        assertThrows(IllegalArgumentException::class.java) { BundleStore(root, source).prepare(selected, GameTask()) {} }
        assertEquals(2, hits)
        assertFalse(File(root, "staging").exists())
    }

    @Test fun cleanupProtectsActiveAndPendingVersionsAndEvictsObsoleteAfterUse() {
        val usage = CacheUsage()
        val cache = BundleStore(root, source, SdkOptions(maxCacheBytes = 1), usage)
        val old = cache.prepare(game, GameTask()) {}
        usage.active = game.cacheKey
        val update = catalog(url, data(entry.put("version", "2").put("bundleUrl", "$base/2/unit"))).single()
        val store = BundleStore(root, Source { address, task, consume ->
            source.read(address.replace("/2/", "/1.0/"), task, consume)
        }, SdkOptions(maxCacheBytes = 1), usage)
        usage.pending = update.cacheKey
        val current = store.prepare(update, GameTask(), forSession = true) {}
        File(current, "import/ab/ab123.json").writeText("{}")
        assertThrows(IllegalStateException::class.java) { store.prepare(update, GameTask()) {} }
        File(current, "import/ab/ab123.json").writeText("[]")
        store.trim(GameTask())
        assertTrue(old.exists())
        assertTrue(current.exists())
        usage.active = update.cacheKey
        usage.pending = null
        store.trim(GameTask())
        assertFalse(old.exists())
        assertTrue(current.exists())
        File(current, "index.js").writeText("bad")
        assertThrows(IllegalStateException::class.java) { store.prepare(update, GameTask()) {} }
        assertTrue(current.exists())
    }

    @Test fun reorderingManifestFilesDoesNotDownloadIdenticalAssets() {
        val store = BundleStore(root, source)
        val first = store.prepare(game, GameTask()) {}
        val inventory = entry.getJSONArray("files")
        val reversed = JSONArray((inventory.length() - 1 downTo 0).map(inventory::getJSONObject))
        val gameAgain = catalog(url, data(entry.put("files", reversed))).single()
        assertEquals(first, store.prepare(gameAgain, GameTask()) {})
        assertEquals(3, hits)
    }

    @Test fun automaticallyEvictsLeastRecentlyUsedAndObsoleteVersions() {
        fun installed(key: String, id: String, age: Long): File {
            val folder = File(root, sha256(key.toByteArray()))
            File(folder, id).mkdirs()
            File(folder, "$id/test").writeBytes(ByteArray(16))
            assertTrue(folder.setLastModified(age * 1000))
            return folder
        }
        val stale = installed("old", "one", 10)
        val other = installed("other", "two", 20)
        val replaced = installed("stale", "three", 30)
        val fresh = installed("fresh", "three", 40)
        val store = BundleStore(root, source, SdkOptions(maxCacheBytes = 32))
        store.trim(GameTask())
        assertFalse(stale.exists())
        assertTrue(other.exists())
        assertFalse(replaced.exists())
        assertTrue(fresh.exists())
    }

    @Test fun retriesAreBoundedAndNetworkErrorsHaveStableCodes() {
        val store = BundleStore(root, Source { _, _, _ -> hits++; throw IOException("offline") },
            SdkOptions(maxRetries = 1))
        val failure = assertThrows(IOException::class.java) { store.list(url, false, GameTask()) }
        assertEquals(2, hits)
        assertEquals(GameErrorCode.NETWORK, failure.asGameError(GameErrorCode.MANIFEST).code)
    }

    @Test fun packedSceneAndCompressedIdMatchAndroidOutput() {
        val scene = "74oZSAdY1FsIQ/P3nr/2Mw"
        config.put("uuids", JSONArray().put(scene))
        files["import/74/74a19480-758d-45b0-843f-3f79ebff6330.json"] = "[]".toByteArray()
        validateConfig(game, config.toString())
        config.put("packs", JSONObject("""{"ab456":[0]}"""))
        config.put("versions", JSONObject("""{"import":["ab456","9a9b"]}"""))
        assertThrows(IllegalArgumentException::class.java) { validateConfig(game, config.toString()) }
        files["import/ab/ab456.9a9b.json"] = "[]".toByteArray()
        validateConfig(game, config.toString())
    }
}
