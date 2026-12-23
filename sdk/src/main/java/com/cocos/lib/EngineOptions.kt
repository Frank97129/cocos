package com.cocos.lib

import com.cocos.sdk.CocosSdk

/** Called via JSB reflection before Creator initializes either Android launch mode. */
internal object EngineOptions {
    @JvmStatic fun showSplashScreen(): Boolean = CocosSdk.options.showSplashScreen
}
