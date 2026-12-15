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
