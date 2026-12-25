package com.cocos.sdk

import org.json.JSONObject

/** All distances are measured inward from the embedded surface, in physical pixels. */
internal data class GameSafeArea(val left: Int = 0, val top: Int = 0, val right: Int = 0, val bottom: Int = 0) {
    fun fit(width: Int, height: Int): GameSafeArea {
        // A resize can reach us before the room remeasures its overlays. Keep a positive
        // content size even then: Creator's SafeArea divides by it when updating the anchor.
        val x = left.coerceAtMost(width - 1)
        val y = top.coerceAtMost(height - 1)
        return GameSafeArea(x, y, right.coerceAtMost(width - 1 - x), bottom.coerceAtMost(height - 1 - y))
    }

    // CocosHelper.getSafeArea() uses top, left, bottom, right, unlike Android Rect.
    fun nativeEdges() = floatArrayOf(top.toFloat(), left.toFloat(), bottom.toFloat(), right.toFloat())
}

internal data class GameViewInfo(val width: Int, val height: Int, val safeArea: GameSafeArea) {
    fun toJson(): JSONObject = JSONObject().put("width", width).put("height", height)
        .put("safeArea", JSONObject().put("left", safeArea.left).put("top", safeArea.top)
            .put("right", safeArea.right).put("bottom", safeArea.bottom))
}
