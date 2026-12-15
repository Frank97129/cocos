# Cocos Android 游戏加载 SDK

`io.github.frank97129:cocos-sdk:1.3.0` · Kotlin · Android 8.0+（API 26）· `arm64-v8a` · Creator 3.8.7

直播间通过 `CocosSdk.createSession(activity, gameContainer, listener)` 创建内嵌会话，调用 `session.open(config)` 打开或切换游戏。宿主决定位置、宽高和覆盖层。SDK 内置原生引擎、Java 桥和 Bootstrap，无需 Flutter。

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
    implementation("io.github.frank97129:cocos-sdk:1.3.0")
}
```

Gradle 会下载 SDK 和 Kotlin 标准库，宿主无需安装 Creator 或 NDK。仓库由本项目的 GitHub 仓库托管。切换到 Maven 时请移除旧的本地 AAR 依赖和 `libs/cocos-sdk.aar`，避免重复类。无法访问该仓库时，可将 [Maven 目录](maven/) 镜像到内部制品库，或单独使用[离线 AAR](release/cocos-sdk.aar)。

工程验证版本为 Kotlin 2.2.10、AGP 8.10.1、JDK 17、compileSdk 36。AAR 已声明 Activity、网络权限和混淆规则，并包含引擎依赖的 4 个 JAR。不要重复引入 Cocos、同名 GameActivity 库、`libcocos.so` 或覆盖 `assets/main.js`、`application.js`、`src/`、`jsb-adapter/`、`assets/{internal,main}/`。宿主若同时支持其他 ABI，请仅在 arm64 进程展示此入口。

## 每个房间只显示一个游戏

宿主决定当前房间是否有游戏、何时换游戏和容器大小。SDK 进程内只允许一个活动会话。游戏选择列表由业务管理，SDK 只接收当前选中的游戏。房间业务 JSON 可以任意命名，例如有游戏时返回

```json
{
  "game": {
    "id": "slot",
    "url": "https://cdn.example.com/games/game-slot.json"
  }
}
```

无游戏时可返回 `{"game":null}`。只处理当前选中的房间。进房和 IM 更新都先核对房间 ID，避免旧房的网络响应被当成新房的配置。

### VoiceView 创建后再打开

在游戏区域放一个专用的 `FrameLayout`。容器需要有实际宽高，初始为 GONE 时，收到游戏配置后由宿主设置为可见。

```xml
<FrameLayout
    android:id="@+id/gameContainer"
    android:layout_width="match_parent"
    android:layout_height="320dp"
    android:layout_gravity="bottom" />
```

以下片段放在宿主 Activity 中。每次进房只创建一个 GameSession，Activity 可以复用同一个 GameListener。示例域名需替换。

```kotlin
import android.widget.FrameLayout
import com.cocos.sdk.*

private var session: GameSession? = null

private val listener = object : GameListener {
    override fun onReady(game: Game) {
        session?.send("language", "zh-CN")
    }
    override fun onManifestError(config: GameConfig, error: GameException) {
        android.util.Log.e("Cocos", "启动失败 ${error.code}", error)
    }
    override fun onError(game: Game, error: Throwable) {
        android.util.Log.e("Cocos", game.id, error)
    }
}

// 当前房间首次拿到游戏容器及配置时调用
private fun openGame(gameContainer: FrameLayout, id: String, url: String) {
    val current = session ?: CocosSdk.createSession(this, gameContainer, listener)
        .also { session = it }
    gameContainer.visibility = android.view.View.VISIBLE
    current.open(GameConfig(gameId = id, manifestUrl = url))
}

// 离房、切换房间或销毁页面时调用
private fun leaveRoom() {
    session?.release()
    session = null
}
```

`createSession` 只创建会话。**`session.open(config)` 表示在当前容器里显示 config 指定的游戏**，不会打开新页面。首次打开会异步读取清单、校验缓存、补齐资源并加载场景。返回 true 表示已受理，等 `onReady` 后再发送业务消息。

| 情况 | 调用 |
| --- | --- |
| 同一房间切换游戏 | `session?.open(nextConfig)` 或 `session?.switchGame(nextConfig)`，二者等效 |
| 同一个配置反复下发 | 自动去重。需要强制重读相同地址的清单时，先 close 再 open |
| 只关闭游戏，暂时留在房内 | `session?.close()`，可再次 open |
| VoiceView 在本房间重建 | `session?.bind(newContainer)`，旧容器可以调用 `session?.unbind(oldContainer)` |
| 切换到任意其他房间，包括无游戏房 | 先调用上面的 `leaveRoom()`，旧会话永久失效 |
| 接收事件、查看状态 | `listener.onEvent`、`listener.onStateChanged`、`session?.state`、`session?.currentGame` |
| 提前设置静音 | `session?.setMuted(true)`，场景就绪后发出 setMuted 事件，需游戏组件配合 |

**容器晚于配置到达时**，也可以先 `CocosSdk.createSession(this, listener)`，然后调 `session.open(config)`，最后在 VoiceView 创建时调 `session.bind(gameContainer)`。未绑定、未挂载、不可见或宽高为零时处于 WAITING_FOR_CONTAINER，不启动下载或引擎。不要等 onReady 才显示容器。首次挂载需使用 Activity 的硬件加速窗口，窗口不匹配会通过 onManifestError 报告 CONTAINER。

- 在主线程创建和操作会话。新选择会替换旧清单请求或下载。若引擎正切换场景，SDK 仅保留最后一次选择，当前切换结束后处理。普通切换失败保留原场景。同名包挂载版本冲突时，会话自动重开。
- 已启动的容器临时隐藏时暂停，重新显示时恢复。容器从窗口移除后释放本次渲染，重新挂载或绑定新容器时加载最后选择。离房请显式 release，避免重新挂载时恢复旧游戏。release 会静默取消等待、移除监听并清空回调。已打开或等待中的会话在 Activity 销毁时自动释放。
- 游戏就绪、进度、错误和业务消息通过 GameListener 通知。onStateChanged 合并主线程同一轮快速变化，只报告最新状态。当前端主动退出时，在 onClosed 中隐藏业务容器。
- `session.send(name, data)` 支持 JSON 基本类型、JSONObject、JSONArray，消息不超过 65,536 个字符。游戏组件从 Bootstrap.ts 导入 `hostEvents`、`sendGameEvent`、`closeGame`，通过 `hostEvents.on('HOST_EVENT', handler, this)` 接收 `{name,data}`，禁用时调用对应的 `off`。不要覆盖 `native.bridge.onNative`。
- 内嵌通过 TextureView 显示，不锁定方向、不申请音频焦点、不接管返回键。游戏需要适配容器，直播画面叠层和触摸需在真机验证。

### 已使用 1.2.0 的项目

原来的 `CocosSdk.openIn(activity, container, config, listener)`、`CocosSdk.switchGame(next, listener)`、`CocosSdk.close(listener)` 仍可使用，需要已挂载的容器和每次进房独立的监听器。使用 GameSession 后请在对应会话上操作，避免和全局接口混用。全屏入口仍为 `CocosSdk.open(activity, config, listener)`。

## 清单适配、预加载与缓存

房间接口的数据结构由宿主映射到 `GameConfig`。发布工具生成的 `game-slot.json` 直接包含一项游戏对象，文件名、对象 id 和 gameId 必须一致。旧版 `games.json` 仍支持按 gameId 选取。新增无关字段不影响解析。

若 CDN 上的清单也变了，例如 `payload.item` 包含游戏对象，且 `id` 改名为 `game_key`，可在宿主提供适配器，SDK 继续执行相同的安全校验。

```kotlin
val parser = GameManifestParser { json ->
    val item = org.json.JSONObject(json).getJSONObject("payload").getJSONObject("item")
    item.put("id", item.getString("game_key"))
}
val config = GameConfig("slot", "https://cdn.example.com/games/slot-v2.json", parser)
```

解析器在 IO 线程运行，返回标准的单游戏对象或包含 `games` 数组的对象。请勿持有页面。单游戏对象要求有 `id`、`title`、`version`、`engineVersion`、`scene`、`md5Version`、`bundleUrl`、`files`。文件记录包含相对路径 `path`、字节数 `size` 和 64 位小写 `sha256`。资源地址必须为清单同级的 `<版本>/<id>`。适配器可使用自定义 .json 文件名，不能跳过路径、扩展名、大小、引擎和文件摘要校验。缓存按 URL 保存原始清单，离线读取时仍传同一个解析器。

可选配置在 Application 的 onCreate 中调用，不会启动引擎或联网。上线时建议限定自有域名。日志回调可能运行在工作线程，请使用应用级对象。

```kotlin
CocosSdk.init(this, SdkOptions(
    allowedHosts = setOf("cdn.example.com"),
    maxCacheBytes = 512L * 1024 * 1024,
    maxRetries = 1,
    logger = { android.util.Log.d("Cocos", it) }
))
```

- `CocosSdk.preload(config) { result -> ... }` 返回可取消的 GameTask，成功得到已缓存的 Game。预加载不会启动引擎，离开页面时调用 `task.cancel()`。未调用 init 时可用 `preload(context, config)` 和 `clearCache(context) { ... }`。
- 默认联网检查清单，`config.copy(cached = true)` 只读取本地清单。游戏文件也已完整缓存时才可离线打开。网络中断或暂时性 HTTP 错误按文件有限重试，默认重试 1 次，可设 0 到 3 次。校验失败不重试。
- 缓存位于 `filesDir/cocos-sdk/v1`，每次打开复核大小和 SHA-256。新包校验安装成功后回收同 ID 的旧缓存，超过预算按最近使用时间清理。游戏 ID 应在所有清单中唯一。运行中、正在挂载和本次刚安装的包受保护，缓存可以暂时超过预算。无活动会话时可调用 `clearCache()`。
- 清单加载失败时回调 `onManifestError`，已定位游戏后失败回调 `onError`。GameException 的 code 区分 MANIFEST、GAME_NOT_FOUND、NETWORK、STORAGE、RESOURCE、ENGINE、TIMEOUT、REOPEN_REQUIRED。进度通过 DOWNLOAD 和 LOAD 分别报告，回调在主线程执行。
- 保留 `listGames(context, catalogUrl)`、`prepare(context, game)`、`openIn(host, container, game, listener)` 和全屏 `open`。旧版传入 Game 的打开方式在已有会话时仍返回 false。

## 导出和发布资源

1. 用 Creator 3.8.7 打开 `creator/`。将游戏组件放在远端包目录之外，保留脚本和资源的 `.meta`、UUID、类名及依赖。组件须随主包编译。让游戏场景和资源位于独立 Asset Bundle 中，名称以字母或数字开头，后续仅用字母、数字、下划线或连字符，最长 64 位。各游戏避免 UUID 冲突。共享依赖必须已随启动工程加载，当前默认有 `internal` 和 `main`。
2. 设置该 Bundle 为远程包，在 Android 构建中包含需要的游戏场景，保持 Bootstrap 为启动场景。确认生成 `build/android/remote/<包名>/cc.config[.hash].json` 及其完整 `import/`、`native/` 资源。不要删除脚本来伪造纯资源包。若生成脚本，请调整组件归属后重建。
3. 用 Node.js 20+ 发布。多场景时按包指定唯一入口，单场景可省略 `--scene`。

```powershell
node tools/publish.mjs --remote creator/build/android/remote --version 1.0.0 --base-url https://cdn.example.com/games --scene puzzle=Start
```

先上传 `dist/1.0.0/` 到同一 HTTPS 根目录，再上传对应的 `dist/game-puzzle.json`。仍使用总目录时一并上传 `dist/games.json`。总目录包含这次输入目录的全部包，不合并旧清单。每次变更使用新版本。只信任自有 HTTPS 域名，SDK 不跟随重定向。SHA-256 校验以目录为准，不能防止目录和资源同时被替换。`--serve` 的 HTTP 回环服务只供工具自查，SDK 不接受明文 URL。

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
