package com.cocos.sdk

import org.json.JSONArray
import org.json.JSONObject

private fun JSONObject.field(vararg keys: String): String? {
    val key = keys.firstOrNull { !isNull(it) } ?: return null
    return string(key).also { require(it.length <= 4096) { "Oversized game field: $key" } }
}

private val nativeFields = listOf("gameId", "engineVersion", "bundleName", "bundleUrl", "version", "entryScene", "orientation")

internal fun parseGameData(input: JSONObject): GameConfig {
    val item = if (input.has("game")) input.getJSONObject("game") else input
    if (nativeFields.all(item::has)) {
        return nativeBundleConfig(item)
    }
    val bundle = item.optJSONObject("game_conf")?.optJSONObject("bundle") ?: item
    // A business game_id can be numeric. The Creator bundle name takes precedence.
    val id = requireNotNull(item.field("game_key", "gameId", "id", "game_id")) { "Missing game id" }
    val version = bundle.field("version", "game_version") ?: item.field("version", "game_version")
    val engine = bundle.field("engineVersion", "cocos_engine_version")
    require(engine == null || engine == ENGINE) { "Unsupported Creator version" }
    val manifest = bundle.field("manifestUrl", "manifest_url") ?:
        item.field("manifestUrl", "manifest_url", "gameUrl", "game_url", "url")
    if (!bundle.has("files")) {
        return GameConfig(id, requireNotNull(manifest) { "Expected manifestUrl or a complete resource manifest" },
            version = version)
    }

    // Copy just the publisher fields. Never retain the room response, credentials or mutable arrays.
    val url = requireNotNull(bundle.field("bundleUrl", "bundle_url")) { "Missing bundleUrl" }
    require(version != null && url.endsWith("/$version/$id")) { "Expected bundleUrl ending in /version/id" }
    val location = manifest ?: url.removeSuffix("/$version/$id") + "/game-$id.json"
    val files = bundle.getJSONArray("files")
    require(files.length() in 2..10000) { "Invalid resource count" }
    val records = JSONArray()
    for (i in 0 until files.length()) {
        val file = files.getJSONObject(i)
        val path = file.string("path")
        val size = file.get("size")
        val sha = file.string("sha256")
        require(path.length <= 512 && sha.length == 64 && (size is Int || size is Long)) { "Invalid resource record" }
        records.put(JSONObject().put("path", path).put("size", size).put("sha256", sha))
    }
    val record = JSONObject()
        .put("id", id).put("title", item.field("title", "name") ?: id)
        .put("version", version).put("engineVersion", requireNotNull(engine))
        .put("scene", requireNotNull(bundle.field("scene") ?: item.field("scene")))
        .put("md5Version", requireNotNull(bundle.field("md5Version", "md5_version")))
        .put("bundleUrl", url).put("files", records)
    return GameConfig(id, location, version = version, manifestJson = record.toString())
}

internal fun nativeBundleConfig(item: JSONObject): GameConfig {
    fun required(key: String) = requireNotNull(item.field(key)) { "Missing $key" }
    val native = GameConfig.NativeBundle(
        required("gameId"), required("engineVersion"), required("bundleUrl").removeSuffix("/"),
        required("entryScene"), required("orientation")
    )
    return GameConfig(required("bundleName"), "", version = required("version"), nativeBundle = native)
        .also { it.validateReference(SdkOptions()) }
}
