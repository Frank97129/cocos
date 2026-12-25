package com.cocos.sdk

import org.json.JSONObject
import java.util.Locale

/** The optional business request id is independent of the JSB scene generation. */
internal class HostQuery(val name: String, data: Any?) {
    private val id = (data as? JSONObject)?.opt("requestId")?.takeIf {
        it is String && it.length <= 128 || it is Int || it is Long
    }

    fun error(code: String): JSONObject = JSONObject()
        .put("requestId", id).put("ok", false).put("error", code)

    fun reply(
        game: Game, room: String?, options: SdkOptions, viewInfo: GameViewInfo?, params: GameLoadParams?
    ): JSONObject {
        val value = try {
            when (name) {
                "GET_GAME_INFO" -> JSONObject().put("id", game.id).put("title", game.title)
                    .put("version", game.version).put("scene", game.scene).put("engineVersion", ENGINE)
                "GET_GAME_VIEW_INFO" -> viewInfo?.toJson()
                // Missing data in an explicit launch means guest/no room, even with legacy providers installed.
                "GET_USER_INFO" -> if (params != null) params.user?.toJson() else options.getUserInfo?.invoke()
                "GET_ROOM_INFO" -> if (params != null) params.roomId?.let { JSONObject().put("roomId", it) }
                    else room?.let { JSONObject(it) }
                "GET_EXTRAS" -> if (params != null) JSONObject(params.extras) else JSONObject()
                "GET_ENV" -> options.getEnv?.invoke()
                "GET_LANGUAGE" -> params?.language ?: options.getLanguage?.invoke() ?: Locale.getDefault().toLanguageTag()
                else -> null
            }
        } catch (_: Exception) {
            return error("PROVIDER_FAILED")
        } ?: return error("NOT_CONFIGURED")
        return JSONObject().put("requestId", id).put("ok", true).put("value", value)
    }

    companion object {
        val names = setOf("GET_GAME_INFO", "GET_GAME_VIEW_INFO", "GET_USER_INFO", "GET_ROOM_INFO",
            "GET_ENV", "GET_LANGUAGE", "GET_EXTRAS")
    }
}
