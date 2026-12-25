package com.cocos.sdk

import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections

/** Public profile for a signed-in player. Omit the whole profile for a guest. */
data class GameUser @JvmOverloads constructor(
    val userId: String,
    val nickname: String? = null,
    val avatar: String? = null
) {
    @JvmOverloads
    constructor(userId: Int, nickname: String? = null, avatar: String? = null) :
        this(userId.toString(), nickname, avatar)

    internal fun toJson() = JSONObject().put("userId", userId).apply {
        nickname?.let { put("nickname", it) }
        avatar?.let { put("avatar", it) }
    }

    override fun toString() = "GameUser(redacted)"
}

/** The HTTPS descriptor URL stays on Android. The SDK snapshots the public fields at open time. */
data class GameLoadParams @JvmOverloads constructor(
    val url: String,
    val language: String? = null,
    val user: GameUser? = null,
    val roomId: String? = null,
    val extras: Map<String, Any?> = emptyMap()
) {
    // Source-compatible constructors for hosts using the flat 1.7 launch fields.
    constructor(url: String, roomId: String, userId: String, nickname: String = "", avatar: String = "", language: String) :
        this(url, language, GameUser(userId, nickname, avatar), roomId)

    constructor(url: String, roomId: String, userId: Int, nickname: String = "", avatar: String = "", language: String) :
        this(url, language, GameUser(userId, nickname, avatar), roomId)

    internal fun snapshot(appLanguage: String): GameLoadParams {
        require(roomId == null || roomId.isNotBlank())
        require(user == null || user.userId.isNotBlank())
        require(language == null || language.isNotBlank())
        val languageTag = language ?: appLanguage
        require(listOfNotNull(languageTag, roomId, user?.userId, user?.nickname, user?.avatar)
            .all { it.length <= MAX_PUBLIC_CHARS })
        val result = copy(language = languageTag, extras = ExtraSnapshot().map(extras))
        require(result.publicFields().toString().length <= MAX_PUBLIC_CHARS)
        return result
    }

    internal fun publicFields() = JSONObject().put("language", language).put("extras", JSONObject(extras)).apply {
        roomId?.let { put("roomId", it) }
        user?.let {
            put("user", it.toJson())
            // Older games read these keys directly from GAME_LOAD_PARAMS.
            put("userId", it.userId)
            put("nickname", it.nickname.orEmpty())
            put("avatar", it.avatar.orEmpty())
        }
    }

    override fun toString() = "GameLoadParams(redacted)"
}

private const val MAX_PUBLIC_CHARS = 60_000

/** Copy JSON data before comparing selections. Never keep mutable host objects or stringify arbitrary values. */
private class ExtraSnapshot {
    // Bound the traversal before encoding. The final check also counts escapes and JSON syntax.
    private var remaining = MAX_PUBLIC_CHARS

    private fun consume(size: Int) {
        require(size <= remaining)
        remaining -= size
    }

    fun map(source: Map<*, *>, depth: Int = 0): Map<String, Any> {
        val result = linkedMapOf<String, Any>()
        for ((key, item) in source) {
            require(key is String)
            consume(key.length)
            result[key] = value(item, depth + 1)
        }
        return Collections.unmodifiableMap(result)
    }

    private fun value(item: Any?, depth: Int): Any {
        require(depth <= 24)
        consume(1)
        if (item == null || item === JSONObject.NULL) return JSONObject.NULL
        return when (item) {
            is String -> item.also { consume(it.length) }
            is Boolean, is Int, is Long -> item
            is Byte, is Short -> (item as Number).toInt()
            is Float -> item.also { require(it.isFinite()) }
            is Double -> item.also { require(it.isFinite()) }
            is Map<*, *> -> map(item, depth)
            is List<*> -> {
                require(item.size <= remaining)
                Collections.unmodifiableList(item.map { value(it, depth + 1) })
            }
            is JSONObject -> {
                val result = linkedMapOf<String, Any>()
                for (key in item.keys()) {
                    consume(key.length)
                    result[key] = value(item.get(key), depth + 1)
                }
                Collections.unmodifiableMap(result)
            }
            is JSONArray -> {
                require(item.length() <= remaining)
                Collections.unmodifiableList(List(item.length()) { value(item.get(it), depth + 1) })
            }
            else -> {
                require(item.javaClass.isArray)
                val size = java.lang.reflect.Array.getLength(item)
                require(size <= remaining)
                Collections.unmodifiableList(List(size) { value(java.lang.reflect.Array.get(item, it), depth + 1) })
            }
        }
    }
}
