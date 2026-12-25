# Mishka

基于 miuix 与 mihomo 的 Android VPN 客户端。仓库包含单应用模块 `:app`（`com.android.application`，AGP 9 内置 Kotlin，源码位于 `src/main`）与 `:baselineprofile`（`com.android.test`，仅生成 Baseline Profile，不打入 APK）。UI 使用 AndroidX Compose 与 miuix `-android` 发布件。

VPN 会话边界、托管 Tailscale 与发布验收见 [Android VPN 运行时设计](docs/vpn-runtime.md)；修改 `ui/` 前必须阅读 [Mishka UI 规范](docs/ui-guidelines.md)。

## 1. 工作规程

- 每次改动至少运行 `git diff --check` 与变更范围匹配的 Gradle 任务。
- 修改 Kotlin 代码使用 `./gradlew :app:compileDebugKotlin -x buildMihomo`（跳过 Go cgo，秒级反馈）；修改 native / overlay 时构建对应 ABI（如 `:app:buildMihomo_x86_64`）或 `:app:assembleDebug`；真机部署用 `:app:installDebug`。
- 新增 Composable 后临时配置 `composeCompiler { reportsDestination.set(layout.buildDirectory.dir("compose_reports")) }` 并加 `--rerun-tasks` 生成报告，确认 restartable 全部 skippable、0 个 unstable 参数，验证后移除临时配置。
- `mihomo/` 是 git submodule，`scripta/` 是 `includeBuild` 复合构建；触及前先确认确有必要。首次 clone 后执行 `git submodule update --init --recursive`。
- 保留用户已有的未提交改动；禁止破坏性 `reset`/`checkout`；禁止修改或输出 `local.properties`。
- 完成后先汇报变更与验证结果。**除非用户在当前请求中明确授权，不得执行 `git add` / `commit` / `push`**。
- Commit 规范：`<scope>: <summary>`，scope 取 `home` / `proxy` / `subscription` / `settings` / `service` / `native` / `build` / `docs` / `fix` / `chore(deps)`；主题行 ≤ 72 字符、sentence case、无句尾句号；body 保持简洁，只陈述代码里看不出的根因与取舍，不逐文件复述 diff。

## 2. 技术栈与编码约定

- **版本与配置唯一真源**：依赖版本与 `[bundles]` 在 `gradle/libs.versions.toml`，mihomo 版本在 `gradle.properties`，包名与 SDK 版本在 `build-logic/src/main/kotlin/ProjectConfig.kt`。文档不复述版本号，运行时版本统一读取 `BuildConfig.VERSION_NAME` / `VERSION_CODE`。`scripta:editor` 通过 `includeBuild("scripta")` 引入，其插件由 `scripta` 自身的 `pluginManagement` 解析。
- **Compose 稳定性配置**（[compose_compiler_config.conf](app/compose_compiler_config.conf)）：只保留经报告证实起作用的条目；三方/平台字段导致 unstable 时优先收口至该文件，避免散落 `@Stable`。三条常见陷阱：
  1. 条目对**子类生效**：`androidx.lifecycle.ViewModel` 一行覆盖所有 ViewModel，其内部字段稳定性不影响 Composable 参数。
  2. FQN 必须与真实依赖一致：Room 3 包名为 `androidx.room3.*`（误写 `androidx.room.*` 会静默失配）。
  3. 仅识别整行 `//` 注释，行尾注释会被当作 matcher 内容解析。
- **代码注释**：只写读代码看不出来的信息——踩坑根因、并发/内核时序约束、为何不能改成另一种写法。不写复述下一行的标签、外部参考来源或版本沿革。`// === X ===` 仅用于在 200 行以上的文件中分组**多个**声明，不给单个函数作标题。删除注释前先确认它不是某条「删掉不报错但会静默出 bug」不变式的唯一记录。

## 3. 代码地图与分层

分层按包名约束（非 Gradle 强制）：`domain.model` 仅放 `@Serializable` 数据模型，`domain.repository` 仅放仓库接口，两者不依赖 Android / Compose / Ktor / Room。

```text
build-logic/  ProjectConfig（坐标/SDK）与 GoBuildTask（overlay + Go 交叉编译）
mihomo/       submodule（MetaCubeX/mihomo，固定提交）
scripta/      includeBuild 复合构建（YAML 编辑器），:app 依赖 scripta:editor
app/
├── schemas/  Room 3 导出的历史 schema（1.json..5.json）
└── src/
    ├── main/
    │   ├── kotlin/.../mishka/  App / MainActivity / MishkaApplication（startKoin + 全局初始化）
    │   │   ├── appfunctions/   Android 16+ AppFunctions 门面与按领域拆分的 Handler
    │   │   ├── domain/{model,repository}
    │   │   ├── data/{api（REST/WS + MihomoConnectionManager）,bridge（MishkaCoreBridge）,database,repository（*Impl + ProfileProcessor + OverrideJsonStore + SubscriptionProxyResolver）,backup}
    │   │   ├── platform/  service/  viewmodel/  util/  di/（4 个 Koin 模块）
    │   │   └── ui/{navigation,component,platform,theme,screen,util}
    │   ├── res/values{,-ru,-zh-rCN,-zh-rTW,-night}/   assets/（构建时下载 Geo 数据）
    │   ├── cpp/      mishka_jni.c + vpn_jni.c + CMakeLists.txt
    │   ├── jniLibs/<ABI>/libmihomo.so（arm64-v8a / armeabi-v7a / x86_64 / x86）
    │   └── native/mishka_core/（Go cgo 源码 + overlay/*.patch + overlay.py）
    └── release/generated/baselineProfiles/（Baseline Profile 产物，需提交）
```

## 4. 核心架构与装配

```text
MishkaApplication.startKoin ─ Koin（dataModule + androidPlatformModule + androidAppModule + viewModelModule）
  MainActivity（Koin get 取图）→ App → AppNavigation → HorizontalPager(4/5 Tab) + NavDisplay(二级页)
    → Screen → ViewModel → domain.repository 接口 → data.repository.*Impl
        ├→ MihomoApiClient(Ktor HTTP) + MihomoWebSocket(WS) → mihomo 控制 API（127.0.0.1:9090）
        └→ Room 3（ImportedDao / PendingDao / SelectionDao）
```

- **Koin 四模块（`di/`）**：
  - `dataModule`：`appScope`（含 `CoroutineExceptionHandler`）、三张 DAO、`OverrideJsonStore`、`ProfileWorkerClient`、`SubscriptionProxyResolver`、`RuleLatencyTester`、`MihomoConnectionManager`、`SubscriptionRepositoryImpl` + 接口绑定、`factory { ProfileProcessor }`。
  - `androidPlatformModule`（绑定 `androidContext()`）：`AppDatabase`、`PlatformStorage`、`PlatformSystemInfo`、`ProxyServiceController`、`AppListProvider`、`WifiPolicyController`、`BootStartManager`、`AppFunctionsController`、`BackupManager`、`ProfileUpdateScheduler`。
  - `androidAppModule`：`single<ProfileFileManager>`。
  - `viewModelModule`：14 个 ViewModel（单 Activity 应用，统一 `single`）。
  - **组合根注入**：`MainActivity` 通过 `get()` 取图后透传给 `App(...)`，屏幕保持参数化、不使用 `koinViewModel`；依赖 Activity 的 `FilePicker` 与 VPN 授权 launcher 不进入 Koin。仓库实现必配接口，ViewModel 依赖接口（`ProfileProcessor` 因需实体级方法而依赖具体类）。
- **双进程边界**：`MishkaTunService` 在主进程通过 JNI 托管转发会话；订阅下载与校验在私有 `:profiles` 进程执行，两者加载同一份 Go 共享库。UI 通过共享 Ktor REST/WS 客户端读取核心数据。
- **mihomo 客户端所有权**：`MihomoConnectionManager`（`dataModule` 单例）订阅 `ProxyServiceBridge.state`，`Running` 时构造新 `MihomoRepositoryImpl`，其余状态置 `null` 并同步 `close()` 旧实例——不做 endpoint 比对（重建开销 < 50ms，避免状态机竞态）。消费方一律观察 `connectionManager.repository`：`HomeViewModel` 与 `DynamicNotificationManager` 自行 collect，`MainActivity` collect 后经 `setRepository` 转发给 Proxy / Log / Provider / Connection / DnsQuery 五个 VM。禁止任何模块直接 `new MihomoApiClient` / `MihomoWebSocket`；仅 `RuleLatencyTester` 等独立探测场景可建短生命周期 client 且必须 `use {}` 或 `try/finally` 关闭。
- **`MishkaCoreBridge`**：`init(homeDir, userAgent)` 在 `MishkaApplication.onCreate` 一次性调用，`homeDir` 指向共享 Geo 目录 `files/mihomo/geodata/`；`fetchAndValid` 内部维护 token 并按 150ms 轮询进度。
- **导航与进程死亡恢复**：miuix `NavDisplay` + 自定义 `Navigator`（push/replace/pop/popUntil）+ `LocalNavigator`，back stack 经 `NavBackStackSaver` 做多态序列化持久化。**`sealed interface Route` 基类必须保留 `@Serializable`**——缺失时编译通过，但恢复 back stack 时会在运行时抛出 `SerializationException`。
- **深色模式、Monet 与冷启动交接**：
  - `ThemeConfig.resolveIsDark(systemDark)` 是 `colorMode → isDark` 的唯一实现，组合树内一律读取 `LocalAppDarkMode.current`，**禁止在屏幕/组件中直接调用 `isSystemInDarkTheme()`**。主题枚举用户可见名统一走 [ThemeLabels.kt](app/src/main/kotlin/top/yukonga/mishka/ui/theme/ThemeLabels.kt)。
  - XML 主题层仅认系统 `uiMode`：`values-night/themes.xml` 必须与 `values/` 成对，避免深色冷启动闪白帧。`MainActivity` 声明 `Theme.Mishka.Starting`，`installSplashScreen()` 必须早于 `super.onCreate`（确保 `postSplashScreenTheme` 切回 `Theme.Mishka`），并以 `setKeepOnScreenCondition { !contentReady }` 保持启动画面至 Compose 首帧。
  - `LocalAppMonetEnabled` 控制 Monet 动态取色：开启后首页运行/停止态改用主题容器色与前景色，进行中保留警示黄，浅深色预览与真实界面共用同一套配色逻辑。底栏毛玻璃无独立开关，跟随全局 `blurEnabled`。

## 5. 数据持久化、订阅管线与备份

### 5.1 存储与数据库（Room 3）

- **四类持久化**：Room 3（结构化订阅与节点选择）+ `PlatformStorage`（偏好键值）+ `StorageKeys`（键常量）+ `OverrideJsonStore`（`override.user.json` + `ConfigurationOverride`）。
- **`OverrideJsonStore` 内存权威**：`state: StateFlow` 为唯一权威值，`load()` 直接读内存，落盘由 `appScope` 串行异步执行（排队期间被新值取代的旧快照直接丢弃）。因此 **Service 与 `ProfileWorker` 必须注入 Koin 单例，严禁各自 `new`**。
- **Room 三表**：`imported`（已发布订阅）、`pending`（编辑草稿）、`selections`（每订阅的代理组选择）。`ProfileType` 经 `ProfileTypeConverter` 映射为 `TEXT`，订阅 UUID 为 36 字符 UUID v4。`updatedAt` 不落库，由 `resolveProfile` 读取 `pending → imported` 目录 mtime 并以 `createdAt` 兜底。
- **Schema 迁移**：当前 `AppDatabase` 为 **v5**，含 `MIGRATION_1_2`（加 `userAgent`）、`MIGRATION_2_3`（加 `ageSecretKey`）、`MIGRATION_3_4`（加 `overrideIds` / `overrideSortPreference`）与 `MIGRATION_4_5`（移除该两列），全部注册在 `AppDatabaseBuilder`。改 `version` 必须三步同步：写 Migration → 注册 `addMigrations(...)` → 跑 `:app:assembleDebug` 让 KSP 导出新 schema 至 [app/schemas](app/schemas/) 并提交。

### 5.2 订阅三阶段沙箱（`ProfileProcessor`）

```text
CREATE → Pending ✓, Imported ∅
  → APPLY（进程级 processLock 串行）：
      ① snapshot（profileLock 内）：读 Pending + enforceFieldValid + prepareProcessing（新建 processing/<random-uuid>/ 与 .mishka/lock，拷入 imported/ 及活动 profile-cache 的 .geodata，fromPending 时再叠加 pending/{uuid}/）
      ② fetchAndValid（锁外、可取消、:profiles 进程 JNI）：Url 型重新拉取 config.yaml，File 型跳过拉取；两者均以并发度 5、单源 60s 超时预拉取 provider 后 Parse 校验
      ③ commit（profileLock 内、withContext(NonCancellable) 原子）：一致性检查 → ProfileFileOps.commit（imported/{uuid} 原子移至 commit.old.{uuid}、stage 原子换入 imported/{uuid} → 执行 Room persist，任一步失败双向回滚）→ 清理 commit.old.{uuid} 与 pending/{uuid}/
  → 结束/失败：finally（NonCancellable）清理本次 stage 目录，pending/ 与 imported/ 保持不动
  → RELEASE：删 Pending 行与 pending/{uuid}/
PATCH（编辑已导入）→ APPLY → 更新 Imported, Pending ∅
UPDATE（手动/自动）→ 等价 APPLY，snapshot 取自 Imported
DELETE → 先删 Room 三表，再删 profile-cache/{uuid}/、imported/{uuid}/ 与 pending/{uuid}/
```

- **进程级 `processLock` 与锁序**：`ProfileProcessor.processLock` 必须为 `companion` 进程级 Mutex，串行化前台、后台更新与备份恢复；Mutex 不可重入，提交与备份统一遵循 `processLock → profileLock`，锁内禁止重复加锁。
- **`imported/` 原子换入与启动清理**：一律通过 `ProfileFileOps.commit` 做原子移出（`commit.old.{uuid}`）+ 换入 + Room `persist()`，严禁先删后拷；持久化失败时先将新 `imported/` 移回 `stage` 再还原 `commit.old.{uuid}`。启动清理必须经 `ProfileProcessor.cleanupResidual()`（持 `processLock`）：先 `cleanupProcessing` 还原 `commit.old.{uuid}` 并清残留暂存，再经 `deleteOrphanProfileDirs` 按 DB 现存 UUID 反扫回收 `imported/`、`pending/` 与 `profile-cache/` 孤儿目录。
- **导入取消语义**：阻塞 JNI 不响应协程取消，不能靠 `invokeOnCompletion`。`fetchAndValid` 在进入阻塞调用前挂一条 `awaitCancellation()` watcher 协程，取消瞬间调 `nativeCancel`，并用 `nativeDone` 避免正常返回后的多余调用，`finally` 中取消 watcher 防止 `coroutineScope` 挂死。`cancelCurrentUpdate` 先同步 `clearProgress()` 立即关弹窗再 cancel。
- **深链一键导入**：`clash://install-config`（兼容 `clashmeta://`）由透明且 `noHistory` + `excludeFromRecents` 的 `ExternalImportActivity` 承接，校验 `http(s)` 后带随机 nonce 转发至 `MainActivity` 预填表单，**不静默导入**。两项防御：① 用 nonce 去重而非 `savedInstanceState` 判空；② 跳板 exported，对 `intent.data` 先 `takeIf { isHierarchical }` 再取 query。
- **订阅 HTTP、自动命名与加密**：订阅拉取使用 Go 侧自建 `http.Client`（60s 超时，不用 `clashHttp.HttpRequest`），默认 UA 为 `ClashMetaForAndroid/{version}`，支持每订阅自定义 UA；非 2xx 或空 body 抛类型化 `MishkaCoreError`，不做 base64/V2Ray 转换。URL 订阅允许名称留空，按「`Content-Disposition` 文件名（去 `.yaml`/`.yml`）> URL host > 调用方按 locale 注入的默认名」在 commit 时刻兜底；刷新更新绝不改名。`age` 加密订阅原样存密文，密钥随快照透传并在内存中解密。
- **导入不自动切换活跃**：`addSubscription` / `addFromFile` 成功后不主动调 `setActive`，仅首次导入（`importedDao.count() == 1`）由 `SubscriptionRepositoryImpl.commitPending` 自动激活。

### 5.3 应用内出站代理划分

Mishka 自身始终绕过 TUN，直连境外资源极慢，所有应用内出网需明确区分通路（**绝不依赖 `HTTP_PROXY`/`HTTPS_PROXY` 环境变量**）：

- **订阅更新与校验**：开启「通过代理更新」且 VPN 运行中时，由 `SubscriptionProxyResolver.prepareProfileEgress` 准备运行中内核的内部出站（`profile_egress.go`），订阅 YAML、远程 provider 与缺失 Geo 数据直接按运行中内核的规则与模式拨号，不依赖 mixed-port 或系统 HTTP 入口，且复用自定义信任证书。
- **图标加载与主页测速**：
  - [IconLoader](app/src/main/kotlin/top/yukonga/mishka/ui/platform/IconLoader.kt)：经 `SubscriptionProxyResolver.resolveMixedPort()` 读取本机 `mixed-port`；内存 LRU(64) → 磁盘缓存（`Dispatchers.IO` 解码）→ 网络（3 并发、5s/15s 超时），失败负缓存 10s 并在代理启动时清空自愈，代理 URL 缓存 10s、变更时关闭旧 client。
  - [RuleLatencyTester](app/src/main/kotlin/top/yukonga/mishka/data/api/RuleLatencyTester.kt)：主页延迟测速由 `HomeViewModel` 直接从 `repo.getConfig()` 取 `mixedPort`（缺失时回退 `port`）走真实规则，而非 `/proxies/{name}/delay`（后者绕过规则引擎）。三条硬约束：① 每次测量新建 client 避免连接池复用拉低耗时；② `followRedirects = false`；③ 两种端口均不可用时退回 `GLOBAL` 组拨测并置 `latencyViaRules = false`，界面标注「未走规则」。代理页节点/组测速仍走 `/proxies/{name}/delay`。
- **Geo 自动更新**：在内核进程内走 `updater.RegisterGeoUpdater()` 按核心自身配置出网。

### 5.4 WebDAV 与本地备份恢复

见 [BackupManager](app/src/main/kotlin/top/yukonga/mishka/data/backup/BackupManager.kt) 与 [WebDavClient](app/src/main/kotlin/top/yukonga/mishka/data/backup/WebDavClient.kt)。固定文件名覆盖式归档：zip 包含 `backup.json`（三表 JSON 导出重放，绕开 WAL 与跨 schema 问题）+ `imported/`、`pending/`、`profile-cache/` 目录树 + `override.user.json`。

- **并发与事务**：**备份与恢复均前置校验代理已停止（`ProfileRevision.requireStopped()`）**并持 `withProcessLock`；文件换入与三表重放再包一层 `withProfileLock` 并走 `withWriteTransaction` 保证整体原子。
- **同主机重定向**：集合 URL 一律带尾斜杠，`davRequest` 手动跟随 301/302/307/308 并保留方法与 body，**严格限制同主机**，防止 Basic 凭据泄露。
- **两阶段落地与全程流式**：先全量解压至临时 `.restore-*` 目录（兼作 zip-slip 基准）再校验版本并 rename 换入，失败从 `.restore-old-*` 回滚，严禁先删后写。全程流式读写（仅 KB 级 `backup.json` 入内存）；SAF 仅向 data 层传 `Uri`，**本地导出与 WebDAV 均经 `cacheDir` 中转文件（`withTransferFile`）**：WebDAV 用于提供 `Content-Length`，SAF 用于避免导出中途失败把目标文件截断清空；SAF 写用 `"wt"` 截断旧尾，读不按 MIME 过滤。
- **白名单与默认值**：geodata 按名单 + `isSymbolicLink` 双重排除；偏好采用显式**白名单**（`STRING_PREFS` + `SET_PREFS`），天然排除设备/运行态、WebDAV 凭据与 Tailscale 身份/授权密钥，并**显式导出所有常规 Tailscale 偏好的默认值**，保证恢复能清掉目标设备上的旧覆写（同时兼容旧版部分归档）。恢复后强制重启进程；开机自启走快照独立字段，Wi‑Fi 策略组件与监控服务由重启后 `MainActivity` 幂等 reconcile。

## 6. 关键架构与运行时约束

### 6.1 VPN 会话、JNI 与托管 Tailscale

- **服务所有权与串行队列**：所有入口经 `ProxyServiceController` 校验会话与 VPN 授权；不支持旧 ROOT 版迁移。`VpnRuntimeHandoff` 串联实例，`MishkaTunService` 单队列串行处理启动、停止、重载与 `onRevoke`，原生会话排空后才解除屏障；`onDestroy` 保留已有 `Error`。停止与撤销优先于排队重载；被动重载（`restartWhenReady`）仅在 `Running` 后重建会话、`Stopped`/`Error` 时放弃、无可用会话时停止，并在旧会话排空后按最新持久配置重新解析目标，配置切换不终止 Android 进程。`RESTART_AFTER_PROFILE_UPDATE` 控制订阅更新后的自动重启，批量与后台更新仅在整批完成后重启一次（不在中途打断其余下载）。启动前台服务失败时撤销本次启动并发布失败，不降级运行。
- **JNI 合同**：必须先加载 `libmihomo.so` 再加载 `libmishka_jni.so`；cgo 字符串由导出方释放；回调自行获取当前线程 `JNIEnv`，释放 global reference 前必须先排空回调。应用路由始终排除自身 UID，`AllowSelected` 无有效应用时拒绝启动，逐 socket `protect` 必须保留。
- **托管 Tailscale 不变式**：
  - 状态目录独立于订阅沙箱；`newTailscaleSession` 在启动 `tsnet` 前调用 `tailscaleEnrolled(stateDir)` 检查 `<StateDir>/tailscaled.state` 中的 `_current-profile`（文件损坏/符号链接按 fail-closed 视为已注册），并将 `enrolled` 与本次会话 `authenticated` 分离：已注册节点正常重启的 `Starting` 阶段保持 `exitPending`（仍 `RejectDrop`、不误报错误），若因密钥过期进入 `NeedsLogin` 则直接 `exitError`（`RejectDrop`），绝不回退 `exitLogin`（`DIRECT`）。
  - UDP NAT 在查找缓存前隔离主机/托管目的地，禁止用随机 hosts 采样决定复用；`respect-rules` DNS 与 DoQ/HTTP3 DNS 必须保留选路确定的 IP 与托管出站；MagicDNS AAAA 按作用域独立放行，不改写订阅 DNS IPv6；Direct/Global 日志对托管流量记录实际出站链；真实托管入站 IP 须在 TCP/UDP 嗅探覆写后保留（不把 Fake-IP 别名当真实地址）。
  - `TailscaleRuntime` 按会话 `generation` 过滤迟到快照；设备详情弹窗退场期间冻结最后一次探测状态，不让迟到结果改写退场画面。
- **Wi‑Fi 自动策略**：`WifiPolicyMonitorService` 精确匹配 active SSID（去 Android 外层引号、忽略 `<unknown ssid>`），权限不足不触发。两种动作：停止服务（记录 `WIFI_POLICY_PENDING_RESTART` 并在离开时仅恢复一次）与 Direct 模式（写 `WIFI_POLICY_RUNTIME_MODE=direct`，由 `RuntimeOverrideBuilder` 优先于 `override.user.json` 注入、不污染持久配置，离开清除并热重载；仅 Tailscale 会话下仍落盘/清理运行时模式以供下次订阅生效，但**不触发重启、不发切换通知**）。Starting 窗口内排队待 Running 后补一次重启；关闭开关恢复被策略改动的状态；监控与切换通知分 channel；`WifiPolicyBootReceiver` 默认 disabled 随开关动态启用。

### 6.2 ViewModel、Flow 与 mihomo API

- **`setRepository` 取消竞态**：mihomo 重启或切订阅时，消费方必须先 `loadJob?.cancel()` 再替换字段，协程内写状态前再验 `if (repository !== repo) return@launch`——Ktor `client.close()` 只让 in-flight 请求抛异常而不取消协程，WebSocket 无限重连循环更会变成僵尸协程。
- **WebSocket 健壮性**：`MihomoWebSocket.webSocketFlow` 自实现无限重连 + 指数退避（1s→30s）+ 20s 心跳；`CancellationException` 必须先于通用 catch 重抛；末尾 `flowOn(Dispatchers.Default)` 不可删；`emit` 必须位于解析 `try` 之外；消费侧禁止挂 `.catch`。`connectionState` 按 `@Synchronized` 引用计数表达「任意一条流在线」（握手失败未计数则 `finally` 不减），不能用来判断单条流死活。
- **`Flow.catch` 终结陷阱**：长生命周期 UI/通知 Flow 的瞬态异常（如 `notify()` 的 `RemoteServiceException`）必须在 `collect` 内部 `runCatching` 消化，不得在顶层 `.catch` 终止流。
- **CMFA embed mode 限制**：`PATCH/PUT /configs`、`POST /restart`、`POST /configs/geo`、`PUT/PATCH /rules`、`POST /upgrade` 全部 404。禁止添加配置修改或重启 HTTP 方法，一律走 `OverrideJsonStore.update {}` + `serviceController.restart()` 并配 `RestartRequiredHint`。
- **代理组语义**：`/proxies` 不含 proxy-provider 节点，详情须合并 `/providers/proxies`（runtime 优先），单节点测速走 `/providers/proxies/{provider}/{node}/healthcheck`。`hidden: true` 的组不展示（`GLOBAL` 在 `mode == "global"` 时无视 `hidden` 强制置顶，其余模式未隐藏时沉底），`orderMap` 始终取自 `globalGroup.all`。Direct/Global 模式下仍保留全量组供预选与测速，仅通过顶部提示卡告知当前出站模式（mode 常量收敛在 `ProxyViewModel.Companion`）。
- **订阅流量三层合并与标题同步**：`SubscriptionRepositoryImpl` 由 Koin 单例共享，`resolveProfile` 合并 `pending > live provider snapshot > imported DB`（`_liveProvider` 绑定 `subscriptionId`）。`HomeViewModel` 为唯一 runtime producer：`updateAllProviders` 必须逐 provider 先 `PUT` 再 `GET`（mihomo 的 `subscriptionInfo` 仅在 provider 更新时刷新，纯 `GET` 永远读到旧快照），`aggregateProviderInfo` 汇总所有 `Total > 0` 的 provider 并取最近非零 `Expire`；请求前取消旧请求并校验 repository identity / active UUID / request ID 三元组，失败仅更新错误态、**绝不清空已确认的 live snapshot**（仅 disconnect 或 active UUID 变更时清空失效）。`commitPending` 与 `updateImported` 改名后必须调用 `syncActiveNameIfActive` 同步通知栏缓存名。
- **后台开销与帧率节流**：
  - Koin single VM 永不触发 `onCleared`，重操作（如分应用列表加载）挂在 `onStart` + `WhileSubscribed`，禁止在 `init {}` 执行；分应用列表禁止 `getInstalledPackages(GET_PERMISSIONS)`（防 `TransactionTooLargeException`），改用持 `INTERNET` 权限包名集合 + `getInstalledApplications`。
  - `HomeViewModel` 的系统采样（IO）、`/configs` 轮询与 uptime 统一收敛到 `pollWhileVisible(interval)`，由 `MainActivity.onStart/onStop` 驱动。
  - 连接速率由 `SpeedDetailSheet` / `updateConnectionRates` 对 `/connections` 相邻快照按 `id` 差分计算（首轮留基准、`null` 区分未完成与空列表、不依赖 `process` 字段），详情与连接页订阅均由 `DisposableEffect` 门控。
  - 日志列表 `appendLog` 只写缓冲置 dirty，独立 `flushJob` 每 120ms 发射一次；自动滚动 `LaunchedEffect` key 必须用单调递增的 `logs.lastOrNull()?.id`，禁止用 `logs.size`。
- **任务收尾、调度与系统能力**：
  - `ProfileWorker` 在 `synchronized(stateLock)` 下维护 `inFlight`、`latestStartId` 与 `updatedUuids`，整批并发任务归零后先统一触发更新后重启，再调用 `stopSelfResult(latestStartId)`——既避免乱序完成用旧 `startId` 滞留前台服务，又防止新到达的 `onStartCommand` 被前一批收尾提前掐断。
  - 订阅自动更新闹钟由 `ProfileUpdateScheduler` 订阅 `getAllFlow()` 统一对账，开机借 `ProfileReceiver → ProfileWorker → reconcileNow()` 对账。
  - `AUTO_CONNECT_ON_LAUNCH` 每进程仅消费一次；独立开机自启控制 `SERVICE_WAS_RUNNING` 恢复。
  - `AppFunctions`（Android 16+）静态 `isEnabled = false` 且运行时复核 `APP_FUNCTIONS_ENABLED`，双保险默认关闭。
  - 后台卡片隐藏（`HIDE_TASK_CARD`）经 `AppTask.setExcludeFromRecents()` 动态生效，禁止写死 manifest 属性；当前实现依赖单 Activity task（`appTasks.firstOrNull()`），若引入 multi-task 入口须改为按 `taskId` 匹配。
  - 异常描述走 `Throwable.describe()`，类型化错误仅带英文技术信息，UI 层按 locale 映射文案与前缀。
  - 国际化覆盖 4 语言（英文、`zh-rCN`、`zh-rTW` 台湾用语、`ru`），data 层不持有 Context，面向用户的兜底文案由调用方注入。
  - 通知 ID 严格分区：`1..99` 固定前台通知、`100..999` 更新结果环形复用、`0x10000+` 按 UUID 低 16 位散列的单订阅进度；3 个 `specialUse` 前台服务（`MishkaTunService`、`ProfileWorker`、`WifiPolicyMonitorService`）均须声明 `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`。`MainActivity` 配 `configChanges=uiMode`；预测性返回走 HiddenApiBypass；`network_security_config.xml` 全局 `cleartextTrafficPermitted=true`。

## 7. 构建与 Baseline Profile

- **`downloadGeoFiles`**：`outputs.upToDateWhen { false }`（上游 `latest` tag 原地覆盖，保证显式执行时抓取最新文件）。校验 HTTP 200 与体积下限，先落 `.part` 再原子 rename；因输出直指 `src/main/assets`，对 `merge*Assets` 声明 `mustRunAfter`。
- **[GoBuildTask](build-logic/src/main/kotlin/GoBuildTask.kt)**：先执行 `python3 overlay.py` 应用 `app/src/main/native/mishka_core/overlay/*.patch`，再以 `-overlay` 按 4 个 ABI（`arm64-v8a` / `armeabi-v7a` / `x86_64` / `x86`）交叉编译 `libmihomo.so`（CGO_ENABLED=1，NDK clang 取自 `androidComponents.sdkComponents.ndkDirectory`）。三条硬约束：
  1. `mihomo/` submodule 整棵纳入 `replacedModuleSources`（采用反向排除而非扩展名白名单，防 `go:embed` 的 `.crt` 等文件漏检导致 UP-TO-DATE 产出陈旧 `.so`）。
  2. `libmihomo.h` 与 `.so` 一并声明为任务输出，避免 stale-output 清理后引发 CMake 找不到头文件。
  3. 固定传 `-trimpath` 与 `-buildvcs=false`，保证可复现且不受容器 Git 属主限制。
- **CMake 与打包**：CMake 链接 `libmihomo.so` 生成 `libmishka_jni.so`，`IMPORTED_SONAME` 须与 c-shared 的 `-Wl,-soname` 一致。`jniLibs.useLegacyPackaging = true` 让 `.so` 在 APK 内保持压缩存储、安装时解压至 `nativeLibraryDir`，属于净体积收益。
- **Baseline Profile**：`:baselineprofile` 采集冷启动及 4/5 Tab 路径（含自动在「设置 → 通用」开启 Tailscale 并覆盖「组网」页，通过 `main_navigation` / `settings_list` semantic tag 兼容宽屏分栏），经 `:app:generateReleaseBaselineProfile` 回写至 `app/src/release/generated/baselineProfiles/` 并提交；CI 只消费不生成（`automaticGenerationDuringBuild = false`），本地可在真机或 x86_64 模拟器采集。
  - 三条配置约束：① 必须保留 `androidx.profileinstaller` 以便侧载安装生效；② 在 `finalizeDsl` 中关闭 `nonMinifiedRelease` 的 `optimization.enable`（AGP 9 新开关，防止类名提前混淆导致 profile 静默失效；判据为 `mapping/nonMinifiedRelease/mapping.txt` 不存在且 APK 保留未混淆的 `top/yukonga/mishka` 类名）；③ `androidx.benchmark` 需保持 AGP 9 兼容版本（`1.5.0-alpha07+`）。
  - 生成器必需 workaround：① `cmd package compile -f -m verify` 强制降级回解释执行（应对 HyperOS 安装即 AOT）；② 预授 `POST_NOTIFICATIONS` 避免首帧被系统弹窗遮挡；③ `startup` 末尾等待 ART profile saver 延迟（`-Xps-save-resolved-classes-delay-ms`）；④ UI 切换后通过 `settle()`（`SystemClock.sleep`）等待动画收敛（Compose 动画不向 accessibility 报告 busy，`waitForIdle()` 会提前返回）。
