package com.cocos.lib

import com.cocos.sdk.CocosSdk

/** Called from the Creator launcher and Android engine helper. */
internal object EngineOptions {
    @JvmStatic fun getSafeArea(): FloatArray = CocosSdk.embeddedSafeArea()
    @JvmStatic fun showSplashScreen(): Boolean = CocosSdk.options.showSplashScreen
}
