package com.cocos.sdk

import org.cocos2dx.okhttp3.Call
import org.cocos2dx.okhttp3.OkHttpClient
import org.cocos2dx.okhttp3.Request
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
import java.util.concurrent.TimeUnit

class GameTask internal constructor() {
    @Volatile internal var cancelled = false
        private set
    @Volatile internal var call: Call? = null

    fun cancel() {
        cancelled = true
        call?.cancel()
    }

    internal fun checkActive() {
        if (cancelled) throw CancellationException()
    }
}

internal fun interface Source {
    fun read(url: String, task: GameTask, consume: (InputStream) -> Unit)
}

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
                if (response.code() != 200) throw IOException("HTTP " + response.code())
                consume(response.body()?.byteStream() ?: throw IOException("Empty body"))
            }
        } finally {
            task.call = null
        }
    }
}

internal class BundleStore(private val root: File, private val source: Source = HttpsSource) {
    private val buffer = ByteArray(64 * 1024)

    private fun copy(input: InputStream, limit: Long, task: GameTask, chunk: (Int) -> Unit): Long {
        var count = 0L
        while (true) {
            task.checkActive()
            val size = input.read(buffer)
            if (size < 0) return count
            count += size
            require(count <= limit) { "Response larger than expected" }
            chunk(size)
        }
    }

    private fun directory(file: File): File {
        if (!file.mkdirs() && !Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)) {
            throw IOException("Cannot create cache directory")
        }
        return file
    }

    fun list(url: String, cached: Boolean, task: GameTask): List<Game> {
        baseUrl(url)
        val target = File(directory(root), sha256(url.toByteArray()) + ".json")
        val output = ByteArrayOutputStream()
        val read: (InputStream) -> Unit = { input ->
            copy(input, MAX_JSON.toLong(), task) { size -> output.write(buffer, 0, size) }
        }
        if (cached) target.inputStream().use(read) else source.read(url, task, read)
        val bytes = output.toByteArray()
        val result = catalog(url, bytes)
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
        return result
    }

    fun prepare(game: Game, task: GameTask, progress: (Int) -> Unit): File {
        task.checkActive()
        val stage = File(directory(root), "staging")
        removeTree(stage)
        val target = File(root, game.cacheKey)
        val installed = File(target, game.id)
        val found = Files.isDirectory(target.toPath(), NOFOLLOW_LINKS) &&
            Files.isDirectory(installed.toPath(), NOFOLLOW_LINKS)
        if (found && matches(installed, game, task)) {
            validateConfig(game, File(installed, game.configName).readText())
            task.checkActive()
            progress(100)
            return installed
        }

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
                source.read(game.bundleUrl + path, task) { input ->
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

    fun clear() = removeTree(root)

    private fun removeTree(file: File) {
        val path = file.toPath()
        if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
            val entries = file.listFiles() ?: throw IOException("Cannot inspect cache")
            entries.forEach(::removeTree)
        }
        Files.deleteIfExists(path)
    }
}
