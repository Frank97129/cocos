# Cocos Android 游戏加载 SDK

`io.github.frank97129:cocos-sdk:1.1.0` · Kotlin · Android 8.0+（API 26）· `arm64-v8a` · Creator 3.8.7

直播间通过 `CocosSdk.openIn(host, container, game, listener)` 把游戏嵌入指定的 `FrameLayout`。宿主决定位置、宽高和覆盖层。SDK 内置原生引擎、Java 桥和 Bootstrap，无需 Flutter。原有 `open` 全屏入口仍可用。两种模式共享一个游戏会话。

**接入前确认**　当前 AAR 只内置 Bootstrap 和默认引擎模块。远端仅接收与它匹配的纯资源 Asset Bundle。带自定义脚本的游戏需要先把组件编进启动工程并重建 AAR。独立游戏的完整 `data`、Web 构建、JS/JSB 补丁、APK 或 ZIP 无法直接加载。

## Android 接入

在宿主 `settings.gradle.kts` 的 `dependencyResolutionManagement.repositories` 中添加此 Maven 仓库。保留项目已有的 `google()` 和 `mavenCentral()`。

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://raw.githubusercontent.com/Frank97129/cocos/main/maven") {
            content { includeGroup("io.github.frank97129") }
        }
    }
}
```

在宿主模块的 `build.gradle.kts` 中按版本引入 SDK。

```kotlin
dependencies {
    implementation("io.github.frank97129:cocos-sdk:1.1.0")
}
```

Gradle 会下载 SDK 和 Kotlin 标准库，宿主无需安装 Creator 或 NDK。仓库由本项目的 GitHub 仓库托管。切换到 Maven 时请移除旧的本地 AAR 依赖和 `libs/cocos-sdk.aar`，避免重复类。无法访问该仓库时，可将 [Maven 目录](maven/) 镜像到内部制品库，或单独使用[离线 AAR](release/cocos-sdk.aar)。

工程验证版本为 Kotlin 2.2.10、AGP 8.10.1、JDK 17、compileSdk 36。AAR 已声明 Activity、网络权限和混淆规则，并包含引擎依赖的 4 个 JAR。不要重复引入 Cocos、同名 GameActivity 库、`libcocos.so` 或覆盖 `assets/main.js`、`application.js`、`src/`、`jsb-adapter/`、`assets/{internal,main}/`。宿主若同时支持其他 ABI，请仅在 arm64 进程展示此入口。

## 直播间内嵌

在直播间布局中放一个专用 `FrameLayout`。例如父布局为 `FrameLayout` 时，下面的容器在底部显示，高度由宿主决定。

```xml
<FrameLayout
    android:id="@+id/gameContainer"
    android:layout_width="match_parent"
    android:layout_height="320dp"
    android:layout_gravity="bottom" />
```

在前台 Activity 的布局上屏后调用，Fragment 可使用 `requireActivity()` 和自己的容器。容器需在该 Activity 的硬件加速窗口中。目录、下载及游戏回调在主线程执行。请替换域名和游戏 ID。

```kotlin
import com.cocos.sdk.*

val host = this
val container = host.findViewById<android.widget.FrameLayout>(R.id.gameContainer)
val listener = object : GameListener {
    override fun onProgress(game: Game, phase: Phase, percent: Int) {
        android.util.Log.d("Cocos", "$phase $percent%")
    }
    override fun onReady(game: Game) {
        CocosSdk.send("language", "zh-CN")
    }
    override fun onEvent(game: Game, name: String, data: Any?) {
        android.util.Log.d("Cocos", name)
    }
    override fun onError(game: Game, error: Throwable) {
        android.util.Log.e("Cocos", game.id, error)
    }
    override fun onClosed() {}
}

val query = CocosSdk.listGames(host, "https://cdn.example.com/games/games.json") { result ->
    result.onSuccess { games ->
        games.find { it.id == "puzzle" }?.let { game ->
            if (!CocosSdk.openIn(host, container, game, listener)) {
                android.util.Log.w("Cocos", "请检查容器、硬件加速、页面状态和已有会话")
            }
        }
    }.onFailure { android.util.Log.e("Cocos", "读取目录失败", it) }
}
```

- `listGames(..., cached = true)` 只读上次成功的本地目录。游戏文件也已完整缓存时可离线打开。默认联网读取目录，失败不会自动回退。
- `prepare(context, game, onProgress = { percent -> ... }) { result -> ... }` 可独立预下载。目录和预下载返回的 `GameTask` 可在页面销毁时调用 `cancel()`，取消后不再回调。
- `openIn` 在容器最底层添加 SDK 的游戏视图。游戏画面通过 `TextureView` 输出，触摸以容器内坐标转发。调整容器布局可改变显示区域，游戏场景自身须适配相应宽高比。直播画面、聊天、礼物和关闭按钮由宿主控制。RTC 使用置顶 SurfaceView 时需在真机检查遮挡。
- 内嵌模式不跳转 Activity、不锁定方向、不申请音频焦点，也不接管返回键。游戏音效仍可能与直播混音，按业务需要通过宿主事件让游戏静音。宿主暂停、容器隐藏时暂停游戏，重新可见后恢复。移除容器或销毁宿主会结束会话。离开直播间时取消 `query`，并对当前房间已打开的游戏调用 `CocosSdk.close()`，只移除 SDK 自己的视图。Fragment 应在 `onDestroyView` 解绑。
- 在主线程调用 `openIn`、`switchGame(nextGame)`、`send` 和 `close()`。前三者返回是否受理。等 `onReady` 再切换。加载期间拒绝重叠请求。切换失败保留原场景，启动失败或加载超时关闭会话。同名包更新版本请先关闭，等 `onClosed` 后再打开。
- 宿主可展示 `Phase.DOWNLOAD` 和 `Phase.LOAD` 两段进度。初次下载时可用 `close()` 取消。游戏侧 `closeGame()` 同样会退出。监听器持有至会话结束，避免捕获短生命周期的 View。需要独立横屏全屏页面时调用 `CocosSdk.open(host, game, listener)`。
- `CocosSdk.send(name, data)` 支持 JSON 基本类型、`JSONObject`、`JSONArray`，消息不超过 65,536 个字符。内置组件从 `Bootstrap.ts` 导入 `hostEvents`、`sendGameEvent`、`closeGame`。用 `hostEvents.on('HOST_EVENT', handler, this)` 接收 `{name,data}`，销毁时调用对应的 `off`。不要覆盖 `native.bridge.onNative`。
- 按文件清单和版本缓存到 `filesDir/cocos-sdk/v1`，每次打开都复核大小和 SHA-256。旧版本保留到手动清理。关闭会话后，在主线程用 `CocosSdk.clearCache(context) { result -> ... }` 清除目录和资源缓存。

## 导出和发布资源

1. 用 Creator 3.8.7 打开 `creator/`。将游戏组件放在远端包目录之外，保留脚本和资源的 `.meta`、UUID、类名及依赖。组件须随主包编译。让游戏场景和资源位于独立 Asset Bundle 中，名称以字母或数字开头，后续仅用字母、数字、下划线或连字符，最长 64 位。各游戏避免 UUID 冲突。共享依赖必须已随启动工程加载，当前默认有 `internal` 和 `main`。
2. 设置该 Bundle 为远程包，在 Android 构建中包含需要的游戏场景，保持 Bootstrap 为启动场景。确认生成 `build/android/remote/<包名>/cc.config[.hash].json` 及其完整 `import/`、`native/` 资源。不要删除脚本来伪造纯资源包。若生成脚本，请调整组件归属后重建。
3. 用 Node.js 20+ 发布。多场景时按包指定唯一入口，单场景可省略 `--scene`。

```powershell
node tools/publish.mjs --remote creator/build/android/remote --version 1.0.0 --base-url https://cdn.example.com/games --scene puzzle=Start
```

先上传 `dist/1.0.0/` 到同一 HTTPS 根目录，再上传 `dist/games.json`。每次变更使用新版本。只信任自有 HTTPS 域名，SDK 不跟随重定向。SHA-256 校验以目录为准，不能防止目录和资源同时被替换。`--serve` 的 HTTP 回环服务只供工具自查，SDK 不接受明文 URL。

每包最多 10,000 个非空文件、单文件 128 MiB、总计 512 MiB，目录和单份配置各不超过 8 MiB。文件扩展名受白名单约束。脚本、原生模块、引擎裁剪配置或内置依赖有变化时，重新交付 AAR 并区分不同宿主版本的发布目录。

## SDK 维护者构建和发布

Windows 下按本机安装位置调整 `creator/android.json`、`sdk/build.gradle.kts` 的 `cocosNative` 路径及下面的环境变量。原生编译中间文件默认写到 `D:\cocosSdk-build`，可通过 `-WorkDir` 更改。

```powershell
$env:JAVA_HOME = 'D:\jdk17'
$env:ANDROID_HOME = 'D:\Android\sdk'
$editor = 'D:\CocosEditor\Creator\3.8.7'
$proc = Start-Process -WindowStyle Hidden -FilePath "$editor\CocosCreator.exe" -ArgumentList @('--project', "`"$pwd\creator`"", '--build', "`"configPath=$pwd\creator\android.json`"") -Wait -PassThru
if ($proc.ExitCode -ne 36) { throw "Creator export failed: $($proc.ExitCode)" }
node "$editor\resources\resources\3d\engine\node_modules\typescript\bin\tsc" -p creator --noEmit
node --test tools/publish.test.mjs tools/bootstrap.test.mjs
.\tools\build-native.ps1
.\gradlew.bat :sdk:publish
```

使用 CMake 3.22.1 和 NDK 27.0.12077973，关闭 Swappy，静态链接 C++ 运行库。构建脚本检查 ELF LOAD 段 16 KB 对齐。`:sdk:deliver` 运行单测、Lint 并核对 AAR 内的启动资源，输出 `release/cocos-sdk.aar`。

发布新版时先递增 `gradle.properties` 的 `cocosSdkVersion`。`:sdk:publish` 自动执行交付任务，再把 AAR、POM、Gradle 模块元数据和校验文件写入 `maven/`。将版本配置、产物和更新后的接入说明一起提交到 GitHub 的 `main`。保留旧版本目录，宿主按需更新依赖版本。仅本机联调可用 `:sdk:publishReleasePublicationToMavenLocal` 和 `mavenLocal()`。

正式上线前还需在宿主最终 APK/AAB 和真机上验证包对齐、真实 CDN、游戏组件、直播视频叠层和音频共存、容器缩放与触摸、反复进入退出、切换和前后台恢复。
