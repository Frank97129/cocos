# Cocos Android 游戏加载 SDK

Kotlin · Android 8.0+（API 26）· `arm64-v8a` · Creator 3.8.7

**1.8.0** 内置 Cocos 运行时、Android 桥和启动场景。宿主传入一条游戏 JSON 地址，SDK 下载该版本的脚本和资源，按文件检查大小和 SHA-256，安装到应用私有目录后加载场景。新增兼容的游戏只需要发布服务器文件。AAR 不含各款游戏的脚本。

## 用一个 JSON 地址打开游戏

在 `Application.onCreate()` 调用一次初始化。将示例域名替换为自己控制的配置和资源域名。初始化只保存选项，打开游戏时才联网并启动引擎。

```kotlin
CocosSdk.init(this, SdkOptions(
    allowedHosts = setOf("rooms.example.com", "cdn.example.com"),
    showSplashScreen = false,
    isDebug = false
))
```

`isDebug` 默认关闭。开启后以 `CocosSdk` 标签输出会话状态和缓存诊断信息，日志不包含 URL 或用户参数。自定义 `logger` 仍可单独使用。

`showSplashScreen` 默认是 `true`。设为 `false` 会跳过新引擎启动时的 Creator 标志。两种启动方式都生效，游戏内的过场和 Android 系统启动画面不受影响。已有会话时请勿再次初始化。

SDK 静默下载和校验，嵌入房间时会等文件就绪后再添加游戏画面。嵌入和全屏模式均不显示 SDK 转圈或进度条。`onProgress` 仍分别上报下载和场景加载进度。游戏可以在入口场景中自行展示专属加载界面。

### 只有 URL 必填

`GameLoadParams` 不依赖房间和登录账号。传入接口返回的 HTTPS 地址即可按游客身份启动，语言默认取当前 Activity 的应用语言。

```kotlin
val session = CocosSdk.createSession(activity, gameContainer, listener)
session.open(GameLoadParams(url = gameJsonUrl))
```

语聊房可在打开时提供公开的用户资料、房间 ID 和游戏自定义参数。用户 ID 支持 String 和 Int，游戏端收到字符串。以下示例复用上面创建的会话。

```kotlin
val params = GameLoadParams(
    url = gameJsonUrl,
    language = currentLanguageTag,
    user = GameUser(userId = userId, nickname = nickname, avatar = avatar),
    roomId = roomId,
    extras = mapOf(
        "roundId" to roundId,
        "gameMode" to 2,
        "isRoomOwner" to true
    )
)
session.open(params)
```

| 字段 | 省略时的行为 |
| --- | --- |
| `language` | 打开时读取 Activity 当前语言，如 `zh-CN`。宿主自行管理语言时可显式传入 |
| `user` | 游客模式。提供 GameUser 时仅 userId 必填，昵称和头像可省略 |
| `roomId` | 无房间，适合独立游戏 |
| `extras` | 默认空对象，业务字段始终位于 extras 内部 |

### 运行时更新

在主线程调用。使用 `open(GameLoadParams(...))` 后，下面的方法会更新最近选择的游戏，等待容器和加载期间的变更会在场景就绪时一起下发。更新语言或用户不会重启游戏。宿主负责报告变化，游戏负责刷新文本和界面。

```kotlin
session.updateLanguage("ar-SA")
session.updateLanguage(null) // 重新读取当前 Activity 的语言
session.updateUser(GameUser("123", nickname = "New name"))
session.updateUser(null)     // 清空用户，切回游客
session.updateExtras(mapOf("score" to 100)) // 保留 roundId 等其他字段
session.updateExtras(emptyMap(), replace = true) // 清空全部扩展字段
```

- `updateExtras` 默认按顶层键合并。同名键的值整体替换，传入 null 会保留该键且值为 JSON null。使用 `replace = true` 可替换整份扩展数据。
- 支持字符串键的 Map、List、数组、JSONObject、JSONArray、字符串、布尔值、常用整数、有限浮点数和 null。嵌套深度最多 24 层。SDK 在调用时复制数据，之后修改原始集合不会影响游戏。长整型业务 ID 建议传字符串。
- 显式设置的语言、用户 ID 和房间 ID 不得为空白。整份公开参数序列化后最多 60,000 个字符，包含兼容字段。无效数据返回 `false`，触发 `onGameDataError`，保留原参数。没有选中 GameLoadParams、会话关闭或释放时，更新方法返回 `false`。
- 同一 URL 再次调用 `open(params)` 会替换全部参数，完全相同的内容会去重。同房间换游戏使用 `session.switchGame(nextParams)`，为新游戏传入它自己的完整参数。若切换失败且原场景仍运行，SDK 恢复原参数。离房或切换账号时调用 `session.release()`。
- 游戏配置 URL 和查询签名不会作为启动参数发给游戏，用户信息和 extras 不进入资源缓存键。只传游戏需要的公开数据，勿将登录凭据或完整接口响应放入 extras。
- 老入口 `session.openUrl(url)` 仍沿用初始化回调和 `setRoomInfo`。同一 URL 改用老入口时，之前显式传入的参数会清空。使用 GameLoadParams 时不会读回旧用户或旧房间。

### 游戏接收参数

独立下载的游戏在入口组件中监听 Creator 的 `game` 事件。场景就绪后会收到首次通知，后续每次有效更新都会收到完整的只读快照。

```ts
import { game } from 'cc';

type LaunchInfo = Readonly<{
    language: string;
    roomId?: string;
    user?: Readonly<{ userId: string; nickname?: string; avatar?: string }>;
    extras: Readonly<Record<string, unknown>>;
}>;

// 以下方法放入游戏组件类
onEnable() {
    game.on('GAME_LOAD_PARAMS', this.onParams, this);
}

onDisable() {
    game.off('GAME_LOAD_PARAMS', this.onParams, this);
}

private onParams(params: LaunchInfo | null) {
    const nickname = params?.user?.nickname ?? '';
    const score = params?.extras.score ?? 0;
    // 更新语言、昵称和分数。用户或房间缺省时请清除对应的旧界面数据。
}
```

共用启动工程的组件也可从 `Bootstrap.ts` 导入 `getGameLoadParams()`，在场景 `onLoad` 同步读取快照。请勿在模块顶层读取。加载中发生的更新以场景就绪后的通知为准。`hostEvents` 也会收到同名通知，选择一种监听即可。

宿主用专用的 `FrameLayout` 决定显示位置和大小。需要铺满房间时设置宽高为 `match_parent`，将游戏容器放在背景之后、座位和聊天之前。打开操作异步完成，通过 `onProgress`、`onReady`、`onGameDataError`、`onManifestError` 和 `onError` 接收结果。活动会话内连续传同一地址会复用当前游戏，发布新版本时可更换 URL 或加版本查询参数。重新打开时需联网获取配置，校验通过的本地文件会复用。

### 语聊房全屏游戏与四边安全距离

从 1.6.0 起，宿主可在当前房间的 `GameSession` 上设置安全距离。将专用的 `gameContainer` 设为全屏、无 padding，放在麦位和公屏下层。SDK 保持渲染画面和触摸坐标覆盖整个容器。游戏背景可延伸到麦位和聊天背后，交互内容按安全区布局。游戏 JSON 保持原有七个字段。

```kotlin
val session = CocosSdk.createSession(activity, gameContainer, listener)
val density = gameContainer.resources.displayMetrics.density
fun dp(value: Int) = (value * density + 0.5f).toInt()

// 示例尺寸。建议在房间完成布局后按实际遮挡范围设置。
session.setSafeArea(left = dp(12), top = dp(208), right = dp(12), bottom = dp(160))
session.open(params)  // 使用上面的 GameLoadParams
```

四个参数是相对游戏画面四条边向内的距离，单位均为 **px**。每次调用替换全部四边，省略的边为 0。系统栏、刘海和业务控件的遮挡由宿主一起计算，重叠部分只计一次。建议先设置再打开游戏，确保首帧适配。麦位展开、公屏收起或屏幕方向变化时，在布局完成后再次调用，无需重新打开游戏。例如，下面的示例假定麦位和公屏可见，且游戏容器无 padding。

```kotlin
fun updateRoomInsets() {
    val surface = IntArray(2)
    val seat = IntArray(2)
    val chat = IntArray(2)
    gameContainer.getLocationInWindow(surface)
    lastSeat.getLocationInWindow(seat)
    chatList.getLocationInWindow(chat)
    session.setSafeArea(
        left = dp(12),
        top = (seat[1] + lastSeat.height - surface[1]).coerceAtLeast(0),
        right = dp(12),
        bottom = (surface[1] + gameContainer.height - chat[1]).coerceAtLeast(0)
    )
}
```

隐藏某个控件后请去掉它的遮挡值。公屏若有自动避让功能，请使用实际玩法区或独立锚点，避免用全屏游戏容器底边定位公屏。

- 在主线程调用。负数或会话已释放时返回 `false`。容器缩小时，SDK 优先保留左、上并限制四边，保证至少剩余 1 × 1 px，容器恢复后重新使用传入值。若房间没有足够空间，宿主应调整遮挡控件。
- SDK 自动监听游戏容器尺寸，宿主负责报告麦位、公屏等其他控件的位置变化。同房间切换游戏和重新绑定容器保留设置，离房 `release()` 清空。调用 `session.setSafeArea()` 清零四边并保留全屏适配。从未调用时沿用原有显示策略。

**Creator 场景布局**

```text
Canvas
├─ Background     Widget 四边贴齐 Canvas，背景铺满
└─ Content        SafeArea + Widget
   ├─ Board       相对 Content 居中并等比适配
   └─ Controls    Widget 相对 Content 对齐
```

在 Canvas 直属的内容节点上挂 Creator 自带的 `SafeArea`，关闭 `Symmetric`。运行时创建的预制体和后续场景也请这样设置。背景放在同级。SDK 按竖版设计定宽、横版设计定高，让 Canvas 适应整个游戏画面。启动场景会对当前场景的 SafeArea 组件关闭对称处理，并在安全距离变化时刷新。内容下的 Widget 可用默认的 `ON_WINDOW_RESIZE` 或 `ALWAYS` 模式，`ONCE` 只在初次布局时对齐。普通布局无需额外发送查询。安全区只改变内容节点的布局范围，固定尺寸的子节点仍需用 Widget、Layout 或游戏自己的等比缩放逻辑适配，不要在外层容器或子节点重复扣边距。

自定义布局可以用 `sys.getSafeAreaRect(false)` 获取以左下为原点的 Creator 设计坐标。需要原始物理像素时，可在游戏组件的 `onEnable` 注册 `game.on('GAME_VIEW_INFO_CHANGED', this.onViewInfo, this)`，在 `onDisable` 对应解除。启用安全区后，每个场景就绪时和有效尺寸或距离变化时各推送最新快照。已有的 `hostEvents` 通道也能收到同名消息，选择一种监听即可。示例数据如下。

```json
{"width":1080,"height":2400,"safeArea":{"left":36,"top":624,"right":36,"bottom":480}}
```

其中可用宽高为 `width - left - right` 和 `height - top - bottom`，示例为 1008 × 1296 px。需要主动读取时可用下文的 `GET_GAME_VIEW_INFO`，返回同样的快照。

### 服务端文件

例如 `https://rooms.example.com/games/game-17.json` 只需要以下七个字段。

```json
{
  "gameId": "17",
  "engineVersion": "3.8.8",
  "bundleName": "game_puzzle",
  "bundleUrl": "https://cdn.example.com/puzzle/abc12",
  "version": "abc12",
  "entryScene": "Start",
  "orientation": "portrait"
}
```

`gameId` 是业务标识，回调的 `Game.id` 对应 Creator 的 `bundleName`。`version` 是导出文件名中的版本标记。方向字段可填 `portrait` 或 `landscape`，宿主控制页面方向。引擎固定为 3.8.7，接受 3.8.7 和 3.8.8 的 Android 导出配置，跨版本兼容性需要逐包验证。

用 Node.js 20+ 从可信的 Creator Android Asset Bundle 目录发布。目录名与 `bundleName` 相同，包含未加密的 `index.<version>.js`、`cc.config.<version>.json`、`import/` 和用到的 `native/`。场景依赖的脚本须随该 Bundle 导出。游戏之间使用唯一的包名、模块名、组件和资源 UUID。只支持运行时已包含的引擎模块和内置依赖。

```powershell
node tools/publish-native.mjs game-17.json export/game_puzzle dist/puzzle-abc12
```

| 输出 | 上传位置 |
| --- | --- |
| `bundle/` 的内容 | `bundleUrl` 指向的目录，保持原路径，不额外套一层目录 |
| `game_puzzle.abc12.files.json` | 主 JSON 同一 HTTPS 目录，包含配置、全部文件及其大小和摘要 |
| `game-17.json` | 最后上传，接口只需返回这个文件的完整 HTTPS 地址 |

SDK 从主 JSON 所在的目录按 `<bundleName>.<version>.files.json` 查找清单，不转发主 URL 的查询参数。也可让接口直接返回完整清单的 HTTPS 地址，节省一次请求。包含脚本的清单最多 8 MiB，最多 10,000 个文件，单个入口脚本最多 32 MiB，整包最多 512 MiB。换版本或地址时重新生成清单。游戏可通过 `game.emit('<bundleName>:exit')` 通知宿主退出。

`open(params)` 和 `openUrl` 要求显式配置 `allowedHosts`，配置和资源域名都需列入。使用自有 HTTPS 服务，禁止重定向。HTTP 资源目录仅建议用于允许明文流量的测试环境，摘要必须来自可信 HTTPS 配置或本地测试清单。校验可以发现内容不匹配，不能防止可信发布端被替换。脚本具有原生 JSB 访问能力，请限定发布权限，勿使用用户上传的脚本。上线前核对目标渠道的[动态代码加载要求](https://developer.android.com/privacy-and-security/risks/dynamic-code-loading)。

### 缓存与校验

1. `open(params)` 和 `openUrl` 在 SDK 工作线程读取配置和文件清单，检查来源、包名、版本、入口、文件路径及大小上限。清单中的脚本必须是唯一且与版本匹配的 `index.<version>.js`。
2. SDK 用资源地址、包名、版本和按路径排序的文件记录计算缓存键。实际目录为 `filesDir/cocos-sdk/v1/<缓存键>/<bundleName>/`，配置 URL 的查询参数不参与计算。
3. 命中时复核目录内的文件集合、大小、SHA-256 和场景配置，全部通过就从本地启动。文件缺失、被改动或多出未知文件时，重新下载整包。正在挂载的包受保护。
4. 首次下载或换版本时先写入 `staging/`。先检查 Creator 配置，再逐个下载文件，边写边计算 SHA-256。全部通过后才原子移动目录并把本地路径交给引擎。校验错误或取消会清理临时文件，下载失败不会用半包启动。
5. 默认缓存预算为 512 MiB。优先淘汰同一包名的旧版本，再根据最近使用时间回收其他缓存。当前使用、待加载和刚安装的包可能使缓存暂时超过预算。

### 本地调试

将发布工具生成的两份 JSON 放在 `app/src/debug/assets/`，保留远端 `bundleUrl`。宿主只读七字段文件，SDK 从 APK 取得匹配的校验清单。脚本和资源仍从服务器下载。接口上线后改用 `openUrl`，APK 无需保留这两份 JSON。

```kotlin
val data = withContext(Dispatchers.IO) {
    activity.assets.open("game-17.json").bufferedReader().use { JSONObject(it.readText()) }
}
session.open(data)
```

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
    implementation("io.github.frank97129:cocos-sdk:1.8.0")
}
```

Gradle 会下载 SDK 和 Kotlin 标准库，宿主无需安装 Creator 或 NDK。仓库由本项目的 GitHub 仓库托管。切换到 Maven 时请移除旧的本地 AAR 依赖和 `libs/cocos-sdk.aar`，避免重复类。无法访问该仓库时，可将 [Maven 目录](maven/) 镜像到内部制品库，或单独使用[离线 AAR](release/cocos-sdk.aar)。

工程验证版本为 Kotlin 2.2.10、AGP 8.10.1、JDK 17、compileSdk 36。AAR 已声明 Activity、网络权限和混淆规则，并包含引擎依赖的 4 个 JAR。不要重复引入 Cocos、同名 GameActivity 库、`libcocos.so` 或覆盖 `assets/main.js`、`application.js`、`src/`、`jsb-adapter/`、`assets/{internal,main}/`。宿主若同时支持其他 ABI，请仅在 arm64 进程展示此入口。

## 纯资源包接入

下文使用 `tools/publish.mjs` 与预置组件，适用于只下载资源的游戏。需要下载每款游戏自己的脚本时，使用上面的 `openUrl` 和 `tools/publish-native.mjs`。

宿主决定当前房间是否有游戏、何时换游戏和容器大小。SDK 进程内只允许一个活动会话。游戏选择列表由业务管理，SDK 只接收当前选中的游戏。推荐房间接口返回如下结构。

```json
{
  "game": {
    "id": "slot",
    "url": "https://cdn.example.com/games/game-slot.json",
    "version": "1.0.0"
  }
}
```

`id` 为 Creator 包名，`url` 指向发布工具生成的 HTTPS 清单。`version` 可省略。提供时必须与清单一致，版本变化会触发重新检查，同一版本重复下发会去重。资源文件按清单和 SHA-256 校验复用。无游戏时可返回 `{"game":null}`。进房和 IM 更新都先核对当前房间 ID，避免把旧房响应传给新房间。

### VoiceView 创建后再打开

在游戏区域放一个专用的 `FrameLayout`。容器需要有实际宽高，初始为 GONE 时，收到游戏配置后由宿主设置为可见。

```xml
<FrameLayout
    android:id="@+id/gameContainer"
    android:layout_width="match_parent"
    android:layout_height="320dp"
    android:layout_gravity="bottom" />
```

以下片段放在宿主 Activity 中。每个有游戏的房间创建一个 GameSession，Activity 可以复用同一个 GameListener。只关心已定位游戏的运行错误时，也可简写为 `CocosSdk.createSession(this, gameContainer) { game, error -> android.util.Log.e("Cocos", game.id, error) }`。正式接入建议一并处理配置和清单错误。

```kotlin
import android.widget.FrameLayout
import com.cocos.sdk.*
import org.json.JSONObject

private var session: GameSession? = null

private val listener = object : GameListener {
    override fun onGameDataError(error: GameException) {
        android.util.Log.e("Cocos", "房间游戏配置无效 ${error.code}")
    }
    override fun onManifestError(config: GameConfig, error: GameException) {
        android.util.Log.e("Cocos", "启动失败 ${error.code}", error)
    }
    override fun onError(game: Game, error: Throwable) {
        android.util.Log.e("Cocos", game.id, error)
    }
}

// 仅在当前房间的 VoiceView 已就绪时调用，gameData 取 room.optJSONObject("game")
private fun showGame(gameContainer: FrameLayout, roomId: String, gameData: JSONObject?) {
    if (gameData == null) {
        session?.close()
        gameContainer.visibility = android.view.View.GONE
        return
    }
    val current = session ?: CocosSdk.createSession(this, gameContainer, listener)
        .also { session = it }
    current.bind(gameContainer) // 容器重建时重新绑定，同一容器会自动去重
    current.setRoomInfo(JSONObject().put("roomId", roomId)) // 可选，只提供公开字段
    gameContainer.visibility = android.view.View.VISIBLE
    current.open(gameData)
}

// 离房、切换房间或销毁页面时调用
private fun leaveRoom() {
    session?.release()
    session = null
}
```

`createSession` 只创建会话。`session.open(gameData)` 在当前容器里显示游戏，不打开新页面。返回 true 表示已受理，首次打开会异步读取清单、校验缓存、补齐资源并加载场景。等 `onReady` 后再主动发送业务消息。无效的房间数据返回 false 并触发 `onGameDataError`，不会替换正在显示的游戏。已释放或正在关闭的会话拒绝新请求。

| 情况 | 调用 |
| --- | --- |
| 同一房间切换游戏 | `session?.open(nextGameData)` 或 `session?.switchGame(nextGameData)`，二者等效 |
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

### 从旧版本升级

1.3.0 的 `session.open(GameConfig("slot", url))`、`switchGame(config)` 等源码可继续使用。升级时请重新编译依赖 SDK 的模块。1.4.0 开始 GameSession 自动处理宿主查询，1.6.0 新增查询 `GET_GAME_VIEW_INFO` 和通知 `GAME_VIEW_INFO_CHANGED`，1.7.0 新增通知 `GAME_LOAD_PARAMS`，1.8.0 新增查询 `GET_EXTRAS`。请避免将这些名称用于其他业务。

1.8.0 保留 1.7.0 的平铺参数构造方式，推荐改用 `user = GameUser(...)`。原先对参数调用 `copy(nickname = ...)` 的地方改用 `session.updateUser(...)` 或 `params.copy(user = ...)`。已登录时游戏仍能读取顶层的 `userId`、`nickname`、`avatar`，新游戏请使用 `params.user`。

原来的 `CocosSdk.openIn(activity, container, config, listener)`、`CocosSdk.switchGame(next, listener)`、`CocosSdk.close(listener)` 仍可使用，需要已挂载的容器和每次进房独立的监听器。使用 GameSession 后请在对应会话上操作，避免和全局接口混用。全屏入口仍为 `CocosSdk.open(activity, config, listener)`。

## 游戏主动获取宿主参数

使用 `GameLoadParams` 时，用户、房间和语言查询直接读取当前场景的参数。环境名等全局信息仍可放在 `Application.onCreate()` 的 `SdkOptions` 中。旧版入口可以继续使用 `getUserInfo` 和 `getLanguage` 回调，请避免在全局回调里持有 Activity、View 或房间对象。

```kotlin
CocosSdk.init(application = this, options = SdkOptions(
    allowedHosts = setOf("cdn.example.com"),
    getEnv = { "test" }
))
```

游戏组件通过 Bootstrap 导出的 `sendGameEvent` 发起查询。SDK 使用同名 `HOST_EVENT` 回复。以下七个查询由 GameSession 自动处理，其他业务消息继续交给 `listener.onEvent`。

| 事件名 | 成功时的 `data.value` |
| --- | --- |
| `GET_GAME_INFO` | 当前已加载游戏的 `id`、`title`、`version`、`scene`、`engineVersion` |
| `GET_GAME_VIEW_INFO` | 游戏画面的 `width`、`height` 和 `safeArea`，单位 px。未设置时四边均为 0 |
| `GET_USER_INFO` | `user` 中的公开字段。游客返回 `NOT_CONFIGURED`。旧入口使用 `getUserInfo` 回调 |
| `GET_EXTRAS` | 当前游戏自定义字段，未配置时返回空对象 |
| `GET_ROOM_INFO` | 含 `roomId` 的对象。无房间时返回 `NOT_CONFIGURED`。旧入口使用 `session.setRoomInfo(json)` 保存的快照，最多 60,000 个字符。传 null 清空，离房 release 时自动清空 |
| `GET_ENV` | `getEnv` 返回的环境名 |
| `GET_LANGUAGE` | 当前启动参数的 `language`。旧入口使用 `getLanguage` 回调，默认使用系统语言标签 |

示例放在游戏组件中。先注册监听，再发送请求。组件禁用时解除监听。下方的 `requestId` 是自选的业务标识，建议使用 128 字符以内的字符串。Bootstrap 会独立管理场景编号。

```ts
// 在文件顶部从启动工程的 Bootstrap.ts 导入 hostEvents 和 sendGameEvent。
// 以下方法写在组件类内。
private onHostEvent(message: { name: string, data: any }) {
    if (message.name !== 'GET_ROOM_INFO' || message.data?.requestId !== 'room-1') return;
    if (message.data.ok) {
        const roomId = message.data.value.roomId;
        // 使用 roomId 初始化当前房间
    } else {
        console.warn(message.data.error);
    }
}

onEnable() {
    hostEvents.on('HOST_EVENT', this.onHostEvent, this);
    sendGameEvent('GET_ROOM_INFO', { requestId: 'room-1' });
}

onDisable() {
    hostEvents.off('HOST_EVENT', this.onHostEvent, this);
}
```

- 成功回复形如 `{"name":"GET_ROOM_INFO","data":{"requestId":"room-1","ok":true,"value":{"roomId":"r1"}}}`。未配置、回调异常、回复过大时返回 `ok:false` 和 `error`，依次为 `NOT_CONFIGURED`、`PROVIDER_FAILED`、`RESPONSE_TOO_LARGE`。
- 场景加载中最多暂存 16 个查询，等场景就绪后回复。切换或退出时丢弃失效查询。查询回调在主线程同步读取，请只读取内存中的公开数据，避免联网或返回登录凭证、签名密钥、完整房间响应。
- 游戏退出调用 Bootstrap 的 `closeGame()`。游戏想请求切换时可发送自定义事件，由宿主确认该房间允许的游戏后调用 `session.switchGame(nextGameData)`。场景切换和关闭使用 SDK 内置协议。

## 对接不同的房间 JSON

- 默认支持 `JSONObject` 或最多 65,536 个字符的 JSON 字符串。可传单个游戏对象，或带非空 `game` 的外层对象。包名可用 `game_key`、`gameId`、`id`、`game_id` 字符串，按此顺序选择。清单地址支持 `manifestUrl`、`manifest_url`、`gameUrl`、`game_url`、`url`。
- 兼容 `game_key` 配合 `game_conf.bundle.manifest_url` 和可选的 `game_version`。只有 `bundle_url` 和 `md5_version` 无法校验资源，需要补充清单地址或完整文件记录。旧引擎的包需要按 Creator 3.8.7 重新导出。
- 也可传发布工具生成的完整单游戏对象。SDK 按 `bundleUrl` 推导清单所在目录并校验资源，省去额外的清单请求。此方式只缓存已校验的资源，重新打开时仍需传入完整清单。文件较多时请在工作线程调用 `val config = GameConfig.fromJson(JSONObject(raw))`，回到主线程调用 `session.open(config)`，避免在界面线程复制长文件列表。

房间接口结构不同，可以把下面的映射加入同一次 `SdkOptions` 配置。配置了 `gameDataParser` 后，会话的 JSON 入口会将原始对象交给它。直接传 `GameConfig` 不经过该映射。解析器运行在主线程，只做字段读取。

```kotlin
val options = SdkOptions(
    allowedHosts = setOf("cdn.example.com"),
    gameDataParser = GameDataParser { raw ->
        val item = raw.getJSONObject("payload")
        GameConfig(gameId = item.getString("slug"), manifestUrl = item.getString("manifest"))
    }
)
```

## 清单适配、预加载与缓存

发布工具生成的 `game-slot.json` 直接包含一项游戏对象，文件名、对象 id 和 gameId 必须一致。旧版 `games.json` 仍支持按 gameId 选取。新增无关字段不影响解析。

若 CDN 上的清单也变了，例如 `payload.item` 包含游戏对象，且 `id` 改名为 `game_key`，可在宿主提供适配器，SDK 继续执行相同的安全校验。

```kotlin
val parser = GameManifestParser { json ->
    val item = org.json.JSONObject(json).getJSONObject("payload").getJSONObject("item")
    item.put("id", item.getString("game_key"))
}
val config = GameConfig("slot", "https://cdn.example.com/games/slot-v2.json", parser)
```

解析器在 IO 线程运行，返回标准的单游戏对象或包含 `games` 数组的对象。请勿持有页面。单游戏对象要求有 `id`、`title`、`version`、`engineVersion`、`scene`、`md5Version`、`bundleUrl`、`files`。文件记录包含相对路径 `path`、字节数 `size` 和 64 位小写 `sha256`。资源地址必须为清单同级的 `<版本>/<id>`。适配器可使用自定义 .json 文件名，不能跳过路径、扩展名、大小、引擎和文件摘要校验。缓存按 URL 保存原始清单，离线读取时仍传同一个解析器。

缓存预算 `maxCacheBytes` 默认 512 MiB，可在 `SdkOptions` 中调整。上线时建议用 `allowedHosts` 限定自有域名。日志回调 `logger` 可能运行在工作线程，请使用应用级对象。

- `CocosSdk.preload(config) { result -> ... }` 返回可取消的 GameTask，成功得到已缓存的 Game。预加载不会启动引擎，离开页面时调用 `task.cancel()`。未调用 init 时可用 `preload(context, config)` 和 `clearCache(context) { ... }`。
- 默认联网检查清单，`config.copy(cached = true)` 只读取本地清单。游戏文件也已完整缓存时才可离线打开。网络中断或暂时性 HTTP 错误按文件有限重试，默认重试 1 次，可设 0 到 3 次。校验失败不重试。
- 缓存位于 `filesDir/cocos-sdk/v1`，每次打开复核大小和 SHA-256。新包校验安装成功后回收同 ID 的旧缓存，超过预算按最近使用时间清理。游戏 ID 应在所有清单中唯一。运行中、正在挂载和本次刚安装的包受保护，缓存可以暂时超过预算。无活动会话时可调用 `clearCache()`。
- 清单加载失败时回调 `onManifestError`，已定位游戏后失败回调 `onError`。GameException 的 code 区分 MANIFEST、GAME_NOT_FOUND、NETWORK、STORAGE、RESOURCE、ENGINE、TIMEOUT、REOPEN_REQUIRED。进度通过 DOWNLOAD 和 LOAD 分别报告，回调在主线程执行。
- 保留 `listGames(context, catalogUrl)`、`prepare(context, game)`、`openIn(host, container, game, listener)` 和全屏 `open`。旧版传入 Game 的打开方式在已有会话时仍返回 false。

## 导出和发布纯资源包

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
node --test tools/publish.test.mjs tools/bootstrap.test.mjs tools/publish-native.test.mjs
.\tools\build-native.ps1
.\gradlew.bat :sdk:publish
```

使用 CMake 3.22.1 和 NDK 27.0.12077973，关闭 Swappy，静态链接 C++ 运行库。构建脚本检查 ELF LOAD 段 16 KB 对齐。`:sdk:deliver` 运行单测、Lint 并核对 AAR 内的启动资源，输出 `release/cocos-sdk.aar`。

发布新版时先递增 `gradle.properties` 的 `cocosSdkVersion`。`:sdk:publish` 自动执行交付任务，再把 AAR、POM、Gradle 模块元数据和校验文件写入 `maven/`。将版本配置、产物和更新后的接入说明一起提交到 GitHub 的 `main`。保留旧版本目录，宿主按需更新依赖版本。仅本机联调可用 `:sdk:publishReleasePublicationToMavenLocal` 和 `mavenLocal()`。

正式上线前还需在宿主最终 APK/AAB 和真机上验证包对齐、真实 CDN、游戏组件、直播视频叠层和音频共存、容器缩放与触摸、反复进入退出、切换和前后台恢复。
