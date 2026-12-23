package com.cocos.sdk

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.util.Base64

class Game internal constructor(
    val id: String,
    val title: String,
    val version: String,
    val scene: String,
    internal val bundleUrl: String,
    internal val md5Version: String,
    internal val files: List<Resource>,
    internal val hasGameScript: Boolean = false
) {
    internal val configName = if (md5Version.isEmpty()) "cc.config.json" else "cc.config.$md5Version.json"
    internal val bytes = files.sumOf { it.size }
    internal val cacheKey = sha256(buildString {
        appendLine(bundleUrl)
        if (hasGameScript) appendLine("native:$id:$md5Version")
        for (file in files.sortedBy { it.path }) appendLine("${file.path}:${file.size}:${file.sha256}")
    }.toByteArray())
}

internal data class Resource(val path: String, val size: Long, val sha256: String)

internal const val ENGINE = "3.8.7"
internal const val MAX_JSON = 8 * 1024 * 1024
internal val assetExtensions = setOf(
    "json", "bin", "cconb", "ccon", "png", "jpg", "jpeg", "webp", "bmp", "gif", "tga",
    "pvr", "pkm", "astc", "ktx", "ktx2", "hdr", "mp3", "ogg", "wav", "m4a", "aac", "flac",
    "mp4", "webm", "mov", "ttf", "otf", "woff", "woff2", "fnt", "txt", "xml", "plist",
    "atlas", "skel", "tmx", "csv", "bytes", "mesh", "gltf", "glb"
)
private val namePattern = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
private val versionPattern = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
private val hashPattern = Regex("[A-Za-z0-9_-]{0,64}")
private val digestPattern = Regex("[a-f0-9]{64}")
private val forbiddenPath = Regex("""[\\:?#%\x00-\x1f\x7f]""")
private val builtins = setOf("main", "internal", "resources")
private val singleGameFile = Regex("game-([A-Za-z0-9][A-Za-z0-9_-]{0,63})[.]json")

internal fun validGameId(id: String) = namePattern.matches(id) && id !in builtins && id != "start-scene"
internal fun validVersion(version: String) = versionPattern.matches(version) && !version.endsWith('.')

internal fun GameConfig.validateReference(options: SdkOptions) {
    if (fetchGameData) {
        require(gameId.isEmpty() && version == null && nativeBundle == null && parser == null &&
            manifestJson == null && !cached)
        require(options.allowedHosts.isNotEmpty()) { "Configure trusted game hosts before opening a game URL" }
        require(manifestUrl.length in 1..4096)
        val uri = URI(manifestUrl)
        require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
            uri.rawFragment == null && uri.port in -1..65535 && uri.port != 0 && uri.normalize() == uri &&
            uri.rawPath.endsWith(".json", ignoreCase = true)) { "Expected an HTTPS game JSON URL" }
        options.checkHost(manifestUrl)
        return
    }
    require(validGameId(gameId)) { "Invalid game id" }
    require(version == null || validVersion(version)) { "Invalid game version" }
    if (nativeBundle != null) {
        require(manifestUrl.isEmpty() && manifestJson == null && parser == null && !cached)
        require(version != null && hashPattern.matches(version) && namePattern.matches(nativeBundle.entryScene))
        require(namePattern.matches(nativeBundle.businessId) && nativeBundle.orientation in setOf("portrait", "landscape"))
        require(nativeBundle.engineVersion in setOf(ENGINE, "3.8.8")) { "Unsupported Creator export" }
        val uri = URI(nativeBundle.bundleUrl)
        require(uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() &&
            uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
            uri.port in -1..65535 && uri.port != 0 && uri.normalize() == uri &&
            Regex("(/[A-Za-z0-9_.-]+)*").matches(uri.rawPath)) { "Invalid native bundle URL" }
        options.checkHost(nativeBundle.bundleUrl)
        return
    }
    require(manifestJson == null || !cached) { "Choose either an inline or a cached manifest" }
    baseUrl(manifestUrl, parser != null)
    val singleId = singleGameFile.matchEntire(manifestUrl.substringAfterLast('/'))?.groupValues?.get(1)
    if (singleId != null && singleId != gameId) {
        throw GameException(GameErrorCode.GAME_NOT_FOUND, "Game id must match the manifest file name")
    }
    options.checkHost(manifestUrl)
}

internal fun ByteArray.hex(): String = buildString(size * 2) {
    val digits = "0123456789abcdef"
    for (byte in this@hex) {
        append(digits[(byte.toInt() and 255) shr 4])
        append(digits[byte.toInt() and 15])
    }
}

internal fun sha256(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data).hex()

internal fun JSONObject.string(key: String): String = get(key) as? String
    ?: throw IllegalArgumentException("Expected string: $key")

private fun validPath(path: String): Boolean =
    path.length in 1..512 && !forbiddenPath.containsMatchIn(path) && path.split('/').all {
        it.isNotEmpty() && !it.endsWith('.') && !it.endsWith(' ') && it.toByteArray().size <= 255
    }

internal fun baseUrl(catalogUrl: String, custom: Boolean = false): String {
    val address = URI(catalogUrl)
    val fileName = address.rawPath?.substringAfterLast('/').orEmpty()
    require(address.scheme == "https" && !address.host.isNullOrBlank() && address.rawUserInfo == null &&
        address.rawQuery == null && address.rawFragment == null && address.port in -1..65535 &&
        address.normalize() == address && (fileName == "games.json" || singleGameFile.matches(fileName) ||
            custom && Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,127}[.]json").matches(fileName)) &&
        !Regex("%(?:2f|5c|2e|00)", RegexOption.IGNORE_CASE).containsMatchIn(address.rawPath)) {
        "Expected a trusted HTTPS catalog URL"
    }
    return catalogUrl.substringBeforeLast('/')
}

internal fun catalog(catalogUrl: String, data: ByteArray, parser: GameManifestParser? = null): List<Game> {
    val base = baseUrl(catalogUrl, parser != null)
    require(data.size <= MAX_JSON)
    val raw = data.toString(Charsets.UTF_8)
    val normalized = if (parser == null) raw else parser.parse(raw).toString().also {
        require(it.toByteArray().size <= MAX_JSON) { "Normalized catalog exceeds 8 MiB" }
    }
    val root = JSONObject(normalized)
    val singleId = singleGameFile.matchEntire(catalogUrl.substringAfterLast('/'))?.groupValues?.get(1)
    val games = if (root.has("games")) root.getJSONArray("games") else JSONArray().put(root)
    require(games.length() in 1..100)
    if (singleId != null) {
        require(games.length() == 1 && games.getJSONObject(0).string("id") == singleId) {
            "Single-game manifest must match its file name"
        }
    }
    val seen = mutableSetOf<String>()
    return List(games.length()) { index ->
        val entry = games.getJSONObject(index)
        val id = entry.string("id")
        val version = entry.string("version")
        val hash = entry.string("md5Version")
        val scene = entry.string("scene")
        require(validGameId(id) && seen.add(id)) { "Invalid game id" }
        require(validVersion(version) && hashPattern.matches(hash))
        require(entry.string("engineVersion") == ENGINE && validPath(scene) && scene.isNotBlank())
        val url = entry.string("bundleUrl")
        require(url == "$base/$version/$id") { "Unexpected bundle origin or path" }
        verifiedGame(id, entry.string("title"), version, scene, url, hash, entry.getJSONArray("files"))
    }
}

internal fun verifiedGame(
    id: String, title: String, version: String, scene: String, url: String, hash: String,
    inventory: JSONArray, hasGameScript: Boolean = false
): Game {
    require(inventory.length() in 2..10000)
    val paths = mutableSetOf<String>()
    val files = List(inventory.length()) { position ->
        val item = inventory.getJSONObject(position)
        val path = item.string("path")
        val size = item.get("size")
        val digest = item.string("sha256")
        require(validPath(path) && paths.add(path) && digestPattern.matches(digest)) { "Invalid resource record" }
        require(size is Int || size is Long)
        val bytes = (size as Number).toLong()
        require(bytes in 1..128L * 1024 * 1024)
        if ('/' in path) {
            require((path.startsWith("import/") || path.startsWith("native/")) &&
                path.substringAfterLast('.', "").lowercase() in assetExtensions) { "Unsupported resource: $path" }
        }
        Resource(path, bytes, digest)
    }
    val game = Game(id, title, version, scene, url, hash, files, hasGameScript)
    require(game.bytes <= 512L * 1024 * 1024 && files.any { it.path.startsWith("import/") })
    val roots = files.filter { '/' !in it.path }.associateBy { it.path }
    require(roots[game.configName]?.let { it.size <= MAX_JSON } == true) { "Missing or oversized Android config" }
    if (hasGameScript) {
        require(hash.isNotEmpty() && roots.size == 2 &&
            roots["index.$hash.js"]?.let { it.size <= 32L * 1024 * 1024 } == true) {
            "Expected only the versioned bundle script and Android config"
        }
    } else {
        require(roots.size == 1) { "Unexpected root file in resource bundle" }
    }
    return game
}

internal fun validateConfig(game: Game, contents: String) {
    val config = JSONObject(contents.removePrefix("\uFEFF"))
    val preload = if (config.has("hasPreloadScript")) config.get("hasPreloadScript") else false
    require(config.string("name") == game.id && config.string("importBase") == "import" &&
        config.string("nativeBase") == "native" && preload == game.hasGameScript &&
        (!config.has("encrypted") || config.get("encrypted") == false)) {
        "Unexpected Android bundle configuration for ${game.id}"
    }
    val deps = if (config.has("deps")) config.getJSONArray("deps") else JSONArray()
    require((0 until deps.length()).all { deps.get(it) in builtins }) { "Unsupported bundle dependency" }
    val extensions = config.getJSONObject("extensionMap")
    require(extensions.keys().asSequence().all { it.startsWith('.') && it.drop(1).lowercase() in assetExtensions })
    val uuids = config.getJSONArray("uuids")
    val scenes = config.getJSONObject("scenes")
    val name = scenes.keys().asSequence().singleOrNull { it.endsWith("/${game.scene}.scene") }
        ?: throw IllegalArgumentException("Missing or ambiguous entry scene")
    val ref = scenes.get(name)
    if (config.opt("debug") == false) {
        require(ref is Int && ref in 0 until uuids.length() && uuids.get(ref) is String)
    } else {
        require(ref is String && (0 until uuids.length()).any { uuids.get(it) == ref })
    }
    val scene = assetId(uuids, ref)
    val packs = config.optJSONObject("packs")
    val keys = packs?.keys()?.asSequence()?.filter { key ->
        val entries = packs.getJSONArray(key)
        (0 until entries.length()).any { assetId(uuids, entries.get(it)) == scene }
    }?.toList().orEmpty().ifEmpty { listOf(scene) }
    val hashes = mutableMapOf<String, String>()
    val versions = config.optJSONObject("versions")?.optJSONArray("import") ?: JSONArray()
    for (index in 0 until versions.length() step 2) {
        val hash = versions.get(index + 1)
        require(hash is String && hashPattern.matches(hash))
        hashes[assetId(uuids, versions.get(index))] = hash
    }
    val paths = game.files.mapTo(mutableSetOf()) { it.path }
    require(keys.any { key ->
        val hash = hashes[key].orEmpty()
        val stem = "import/" + key.take(2) + "/" + key + if (hash.isEmpty()) "" else ".$hash"
        "$stem.json" in paths || "$stem.bin" in paths || "$stem.cconb" in paths
    }) { "Entry scene data missing or wrong version" }
}

private val compressedId = Regex("^([0-9a-fA-F]{2})([A-Za-z0-9+/]{20})(?=@|$)")

private fun assetId(uuids: JSONArray, ref: Any): String {
    val value = if (ref is Int) uuids.get(ref) else ref
    require(value is String && value.isNotEmpty())
    val match = compressedId.find(value) ?: return value
    val hex = match.groupValues[1] + Base64.getDecoder().decode(match.groupValues[2]).hex()
    return listOf(hex.take(8), hex.substring(8, 12), hex.substring(12, 16), hex.substring(16, 20),
        hex.substring(20)).joinToString("-") + value.drop(22)
}
