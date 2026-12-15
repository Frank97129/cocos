package com.cocos.sdk

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

internal class CacheUsage {
    @Volatile var active: String? = null
    @Volatile var pending: String? = null
    // Only the serialized IO worker updates this index. Integrity is still checked on every open.
    val sizes = mutableMapOf<String, Long>()

    fun inUse(key: String) = key == active || key == pending
}

internal fun removeTree(file: File) {
    val path = file.toPath()
    if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
        val entries = file.listFiles() ?: throw java.io.IOException("Cannot inspect cache")
        entries.forEach(::removeTree)
    }
    Files.deleteIfExists(path)
}

private val cacheDirectory = Regex("[0-9a-f]{64}")
private val catalogName = Regex("[0-9a-f]{64}[.]json")

internal class CachePolicy(
    private val root: File,
    private val options: SdkOptions,
    private val usage: CacheUsage
) {
    private data class Entry(val path: File, val game: String?, val bytes: Long)

    fun used(path: File, bytes: Long, task: GameTask) {
        usage.sizes[path.name] = bytes
        path.setLastModified(System.currentTimeMillis())
        trim(path, task)
    }

    fun trim(latest: File?, task: GameTask) {
        try {
            val files = root.listFiles() ?: return
            usage.sizes.keys.retainAll(files.mapTo(hashSetOf()) { it.name })
            val entries = files.mapNotNull { file ->
                task.checkActive()
                val path = file.toPath()
                when {
                    file.name.matches(catalogName) && Files.isRegularFile(path, NOFOLLOW_LINKS) ->
                        Entry(file, null, file.length())
                    file.name.matches(cacheDirectory) && Files.isDirectory(path, NOFOLLOW_LINKS) -> {
                        val id = file.list()?.singleOrNull()
                        val bytes = usage.sizes.getOrPut(file.name) {
                            Files.walk(path).use { paths ->
                                paths.mapToLong {
                                    task.checkActive()
                                    if (Files.isRegularFile(it, NOFOLLOW_LINKS)) Files.size(it) else 0L
                                }.sum()
                            }
                        }
                        Entry(file, id, bytes)
                    }
                    else -> null
                }
            }.sortedWith(compareByDescending<Entry> { it.path == latest }.thenByDescending { it.path.lastModified() })
            val seen = mutableSetOf<String>()
            var remaining = options.maxCacheBytes
            val candidates = mutableListOf<Entry>()
            for (entry in entries) {
                val obsolete = entry.game != null && !seen.add(entry.game)
                if (entry.path == latest || usage.inUse(entry.path.name)) {
                    remaining -= entry.bytes
                } else if (obsolete) {
                    discard(entry, task)
                } else candidates.add(entry)
            }
            for (entry in candidates) {
                if (entry.bytes > remaining) discard(entry, task) else remaining -= entry.bytes
            }
        } catch (error: Exception) {
            task.checkActive()
            options.log("Cache cleanup skipped: " + error.javaClass.simpleName)
        }
    }

    private fun discard(entry: Entry, task: GameTask) {
        task.checkActive()
        if (!usage.inUse(entry.path.name)) {
            removeTree(entry.path)
            usage.sizes.remove(entry.path.name)
            options.log("Evicted cache entry")
        }
    }
}
