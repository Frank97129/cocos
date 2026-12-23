package com.cocos.sdk

import org.cocos2dx.okhttp3.Call
import org.cocos2dx.okhttp3.OkHttpClient
import org.cocos2dx.okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException

class GameTask internal constructor() {
    private val signal = CountDownLatch(1)
    internal val cleanup = AtomicReference<(() -> Unit)?>(null)
    @Volatile internal var cancelled = false
        private set
    @Volatile internal var call: Call? = null

    fun cancel() {
        cancelled = true
        signal.countDown()
        cleanup.getAndSet(null)?.invoke()
        call?.cancel()
    }

    internal fun backoff(millis: Long) {
        signal.await(millis, TimeUnit.MILLISECONDS)
        checkActive()
    }

    internal fun checkActive() {
        if (cancelled) throw CancellationException()
    }
}

internal fun interface Source {
    fun read(url: String, task: GameTask, consume: (InputStream) -> Unit)
}

private class HttpFailure(val status: Int) : IOException("HTTP " + status)

internal object HttpsSource : Source {
    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(180, TimeUnit.SECONDS).build()

    override fun read(url: String, task: GameTask, consume: (InputStream) -> Unit) {
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity").build()
        val call = client.newCall(request)
        task.call = call
        try {
            task.checkActive()
            call.execute().use { response ->
                if (response.code() != 200) throw HttpFailure(response.code())
                consume(response.body()?.byteStream() ?: throw IOException("Empty body"))
            }
        } finally {
            task.call = null
        }
    }
}

internal class BundleStore(
    private val root: File,
    private val source: Source = HttpsSource,
    private val options: SdkOptions = SdkOptions(),
    private val usage: CacheUsage = CacheUsage(),
    private val openAsset: (String) -> InputStream = { error("APK assets unavailable") }
) {
    private val buffer = ByteArray(64 * 1024)
    private val policy = CachePolicy(root, options, usage)

    private fun fetch(url: String, task: GameTask, consume: (InputStream) -> Unit) {
        var retries = 0
        while (true) {
            task.checkActive()
            try {
                source.read(url, task, consume)
                return
            } catch (error: IOException) {
                task.checkActive()
                if (error is java.nio.file.FileSystemException || error is java.io.FileNotFoundException) throw error
                val transient = when (error) {
                    is SSLException -> false
                    is HttpFailure -> error.status == 408 || error.status == 429 || error.status in 500..599
                    else -> true
                }
                if (!transient || retries >= options.maxRetries) {
                    throw NetworkFailure(error)
                }
                options.log("Retry download " + (retries + 1))
                task.backoff(200L shl retries++)
            }
        }
    }

    private fun copy(input: InputStream, limit: Long, task: GameTask, chunk: (Int) -> Unit): Long {
        var count = 0L
        while (true) {
            task.checkActive()
            val size = input.read(buffer)
            if (size < 0) return count
            count += size
            require(count <= limit) { "Response larger than expected" }
            try {
                chunk(size)
            } catch (error: IOException) {
                throw error.asGameError(GameErrorCode.STORAGE)
            }
        }
    }

    private fun directory(file: File): File {
        if (!file.mkdirs() && !Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)) {
            throw IOException("Cannot create cache directory")
        }
        return file
    }

    fun list(url: String, cached: Boolean, task: GameTask, parser: GameManifestParser? = null): List<Game> =
        readCatalog(url, cached, task, parser) { it }

    private fun <T> readCatalog(
        url: String,
        cached: Boolean,
        task: GameTask,
        parser: GameManifestParser?,
        select: (List<Game>) -> T
    ): T {
        task.checkActive()
        baseUrl(url, parser != null)
        options.checkHost(url)
        val target = File(directory(root), sha256(url.toByteArray()) + ".json")
        val output = ByteArrayOutputStream()
        val read: (InputStream) -> Unit = { input ->
            output.reset()
            copy(input, MAX_JSON.toLong(), task) { size -> output.write(buffer, 0, size) }
        }
        if (cached) target.inputStream().use(read) else fetch(url, task, read)
        task.checkActive()
        val bytes = output.toByteArray()
        // Check the requested game and version before replacing the last usable offline copy.
        val result = select(catalog(url, bytes, parser))
        task.checkActive()
        if (!cached) {
            val temp = File(root, "catalog.tmp")
            try {
                temp.writeBytes(bytes)
                task.checkActive()
                Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                temp.delete()
            }
        }
        target.setLastModified(System.currentTimeMillis())
        policy.trim(target, task)
        return result
    }

    private fun descriptor(url: String?, asset: String?, task: GameTask): JSONObject {
        val bytes = ByteArrayOutputStream()
        val read: (InputStream) -> Unit = { input ->
            bytes.reset()
            copy(input, MAX_JSON.toLong(), task) { bytes.write(buffer, 0, it) }
        }
        if (url != null) {
            options.checkHost(url)
            fetch(url, task, read)
        } else {
            openAsset(requireNotNull(asset)).use(read)
        }
        task.checkActive()
        val data = JSONObject(bytes.toString("UTF-8").removePrefix("\uFEFF"))
        return if (data.has("game")) data.getJSONObject("game") else data
    }

    // File hashes for executable content must come from a trusted HTTPS descriptor
    // or a packaged test inventory. Never trust a file list supplied by a room payload.
    private fun resolveNative(input: GameConfig, task: GameTask): Game {
        val url = input.manifestUrl.takeIf { input.fetchGameData }
        val data = url?.let { descriptor(it, null, task) }
        val config = data?.let(::nativeBundleConfig) ?: input
        config.validateReference(options)
        val native = requireNotNull(config.nativeBundle)
        val name = config.gameId
        val version = requireNotNull(config.version)
        val companion = "$name.$version.files.json"
        val inventory = when {
            data == null -> descriptor(null, companion, task)
            data.has("files") -> data
            else -> descriptor(URI(requireNotNull(url)).resolve(companion).toASCIIString(), null, task)
        }
        require(nativeBundleConfig(inventory) == config) { "Mismatched game inventory" }
        return verifiedGame(name, native.businessId, version, native.entryScene, native.bundleUrl,
            version, inventory.getJSONArray("files"), hasGameScript = true)
    }

    fun resolve(config: GameConfig, task: GameTask): Game {
        task.checkActive()
        config.validateReference(options)
        if (config.fetchGameData || config.nativeBundle != null) return resolveNative(config, task)
        fun select(games: List<Game>): Game {
            task.checkActive()
            val game = games.firstOrNull { it.id == config.gameId }
                ?: throw GameException(GameErrorCode.GAME_NOT_FOUND, "Game not found in manifest")
            require(config.version == null || game.version == config.version) { "Unexpected game version" }
            return game
        }
        val inline = config.manifestJson
            ?: return readCatalog(config.manifestUrl, config.cached, task, config.parser, ::select)
        require(inline.length <= MAX_JSON) { "Inline manifest exceeds 8 MiB" }
        return select(catalog(config.manifestUrl, inline.toByteArray(), config.parser))
    }

    fun prepare(game: Game, task: GameTask, forSession: Boolean = false, progress: (Int) -> Unit): File {
        task.checkActive()
        options.checkHost(game.bundleUrl)
        val stage = File(directory(root), "staging")
        removeTree(stage)
        val target = File(root, game.cacheKey)
        val installed = File(target, game.id)
        val found = Files.isDirectory(target.toPath(), NOFOLLOW_LINKS) &&
            Files.isDirectory(installed.toPath(), NOFOLLOW_LINKS)
        if (found && matches(installed, game, task)) {
            validateConfig(game, File(installed, game.configName).readText())
            task.checkActive()
            options.log("Bundle cache hit")
            policy.used(target, game.bytes, task)
            progress(100)
            return installed
        }

        check(usage.active != game.cacheKey && (!found || forSession || usage.pending != game.cacheKey)) {
            "Cannot repair a mounted bundle"
        }
        options.log("Installing bundle")
        var received = 0L
        var previous = -1
        try {
            val folder = directory(File(stage, game.id))
            for (record in game.files.sortedBy { it.path != game.configName }) {
                task.checkActive()
                val path = URI(null, null, "/" + record.path, null).toASCIIString()
                val destination = File(folder, record.path)
                directory(destination.parentFile!!)
                val hash = MessageDigest.getInstance("SHA-256")
                val before = received
                fetch(game.bundleUrl + path, task) { input ->
                    received = before
                    hash.reset()
                    destination.outputStream().use { output ->
                        val length = copy(input, record.size, task) { size ->
                            output.write(buffer, 0, size)
                            hash.update(buffer, 0, size)
                            received += size
                            val percent = (received * 99 / game.bytes).toInt()
                            if (percent > previous) {
                                previous = percent
                                progress(percent)
                            }
                        }
                        require(length == record.size && hash.digest().hex() == record.sha256) {
                            "Size or SHA-256 mismatch: ${record.path}"
                        }
                    }
                }
                if (record.path == game.configName) validateConfig(game, destination.readText())
            }
            task.checkActive()
            removeTree(target)
            Files.move(stage.toPath(), target.toPath(), ATOMIC_MOVE)
            policy.used(target, game.bytes, task)
            progress(100)
            return installed
        } finally {
            removeTree(stage)
        }
    }

    private fun matches(folder: File, game: Game, task: GameTask): Boolean {
        val expected = game.files.associateBy { it.path }
        var count = 0
        Files.walk(folder.toPath()).use { paths ->
            for (path in paths.iterator()) {
                task.checkActive()
                if (Files.isDirectory(path, NOFOLLOW_LINKS)) continue
                if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return false
                val file = path.toFile()
                val entry = expected[file.relativeTo(folder).invariantSeparatorsPath] ?: return false
                if (file.length() != entry.size) return false
                val hash = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    copy(input, entry.size, task) { size -> hash.update(buffer, 0, size) }
                }
                if (hash.digest().hex() != entry.sha256) return false
                count++
            }
        }
        return count == expected.size
    }

    fun clear() {
        removeTree(root)
        usage.sizes.clear()
    }

    fun trim(task: GameTask) = policy.trim(null, task)
}
