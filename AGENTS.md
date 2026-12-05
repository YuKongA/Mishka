# Mishka

miuix + mihomo 的 Android 代理客户端。单模块 `:app`（`com.android.application`，AGP 9 内置 Kotlin，源码全在 `src/main`）+ `:baselineprofile`（`com.android.test`，只产 Baseline Profile 不进 APK）。UI 用 AndroidX Compose，miuix 走其 `-android` 发布件。

进程边界、VPN 会话所有权和发布条件见 [VPN-only 设计](docs/vpn-only-design.md)。改 UI 前读 [UI 规范](docs/ui-guidelines.md)。

## 工作规程

- 每次改动至少跑 `git diff --check` + 与变更匹配的 Gradle 任务。
- 改 Kotlin 用 `./gradlew :app:compileDebugKotlin -x buildMihomo`（秒级，跳过 Go cgo）；验证 native / 打包才 `:app:assembleDebug`（分钟级）；真机 `:app:installDebug`。
- 新增 composable 后临时加 `composeCompiler { reportsDestination.set(layout.buildDirectory.dir("compose_reports")) }` + `--rerun-tasks` 跑报告，确认 restartable 全部 skippable、0 unstable 参数（当前 101 个），验完删掉临时配置。
- `mihomo/` 是 submodule、`scripta/` 是 includeBuild 复合构建，改前先确认确需触及；首次 clone 后跑 `git submodule update --init --recursive`。
- 保留用户已有的未提交改动；不用破坏性 reset/checkout；不修改或输出 `local.properties`。
- 完成后先报告变更与验证结果。**除非用户在当前请求中明确授权，不执行 `git add`/`commit`/`push`**。
- Commit 用 `<scope>: <summary>`，scope 取 `home`/`proxy`/`subscription`/`settings`/`service`/`native`/`build`/`docs`/`fix`/`chore(deps)`；主题行 ≤ 72 字符、sentence case、无句尾句号；**body 简洁**，只讲代码里看不出的根因与取舍，绝不逐文件复述 diff。

## 技术栈

Kotlin（AGP 9 内置）+ KSP。UI 使用 Compose、miuix、navigation3。数据使用 Room 3、Ktor、kotlinx 和 Koin。核心来自官方 mihomo。

**版本与坐标唯一真源 = `gradle/libs.versions.toml`**（含 `[bundles]`），mihomo 版本在 `gradle.properties`，坐标/SDK 在 `build-logic/src/main/kotlin/ProjectConfig.kt`；**文档不复述版本号**，版本信息走 `BuildConfig.VERSION_NAME`/`VERSION_CODE`。`scripta:editor` 经 `includeBuild("scripta")` 引入，插件由 scripta 自己的 `pluginManagement` 解析。

**Compose 稳定性**走 [compose_compiler_config.conf](app/compose_compiler_config.conf)，**只保留实测起作用的条目**（加之前先跑报告确认确有 unstable 参数），新增 unstable 的三方/平台字段优先进该文件而非散落 `@Stable`。三条易踩：① 条目对**子类生效**——`androidx.lifecycle.ViewModel` 一行覆盖全部 ViewModel，其内部字段稳定性因此完全不影响 composable 参数；② FQN 须与实际依赖一致，Room 3 是 `androidx.room3.*`（写 `androidx.room.*` 静默失配）；③ 只认整行 `//` 注释，行尾注释会被当成 matcher 内容。

**注释写什么**：只写读代码看不出来的——踩坑根因、内核/并发时序约束、为什么不能改成另一种写法。**不写**复述下一行的标签、外部参考来源（「参考 xx example」）、版本沿革（「旧版…」「不再…」）。`// === X ===` 用于给 200 行以上的文件分组**多个**声明，不给单个函数当标题。删注释前先判断它是不是唯一记录某条不变式的地方——本仓有十余处「删掉不会编译报错、但会静默出 bug」的注释。

## 代码地图

分层靠**包名**，跨层即普通包引用。约定（非 Gradle 强制）：`domain.model` 只放 `@Serializable` 模型、`domain.repository` 只放仓库接口，二者不引 android/compose/ktor/room。

```
build-logic/  ProjectConfig（坐标/SDK）+ GoBuildTask（Go 交叉编译）
mihomo/    submodule（MetaCubeX/mihomo，固定提交）
scripta/   includeBuild 复合构建（YAML 编辑器），app 依赖 scripta:editor
app/src/main/
├── kotlin/.../mishka/  App / MainActivity / MishkaApplication（startKoin + 全局初始化）
│   ├── domain/{model,repository}
│   ├── data/{api（REST/WS + MihomoConnectionManager）,bridge（MishkaCoreBridge）,database,repository（*Impl + ProfileProcessor + OverrideJsonStore + SubscriptionProxyResolver）,backup}
│   ├── platform/  service/  viewmodel/  util/  di/（4 个 Koin 模块）
│   └── ui/{navigation,navigation3,component,platform,theme,screen}
├── res/values{,-zh-rCN,-zh-rTW}/   assets/（构建时下载 GeoIP）   schemas/（Room）
├── cpp/  mishka_jni.c + vpn_jni.c + CMakeLists.txt
├── jniLibs/arm64-v8a/libmihomo.so   native/mishka_core/（Go cgo 源）
└── src/release/generated/baselineProfiles/（生成产物，需提交）
```

路由清单（`ui/navigation/Route.kt`，均实现 `NavKey`）、屏幕↔ViewModel 对应、`platform`/`ui.platform`/`service` 三个包内各组件的名字与职责都能从文件名读出，此处不复述；名字不自明的那些，约束写在下方对应条目里。

## 架构

```
MishkaApplication.startKoin ─ Koin（dataModule + androidPlatformModule + androidAppModule + viewModelModule）
  MainActivity（Koin get 取图）→ App → AppNavigation → HorizontalPager(4 Tab) + NavDisplay(二级页)
    → Screen → ViewModel → domain.repository 接口 → data.repository.*Impl
        ├→ MihomoApiClient(Ktor HTTP) + MihomoWebSocket(WS) → mihomo 进程 127.0.0.1:9090
        └→ Room（ImportedDao / PendingDao / SelectionDao）
```

**Koin**（4 模块按职责拆分，均在 `di/`）：`dataModule` = appScope、DAO、OverrideJsonStore、SubscriptionProxyResolver、RuleLatencyTester、MihomoConnectionManager、`SubscriptionRepositoryImpl` + 接口绑定、`factory { ProfileProcessor }`；`androidPlatformModule`（绑 `androidContext()`）= AppDatabase、PlatformStorage、ProxyServiceController、AppListProvider、WifiPolicyController、BootStartManager、BackupManager、ProfileUpdateScheduler；`androidAppModule` = `single<ProfileFileManager>`；`viewModelModule` = 13 个 ViewModel（单 Activity 用 `single`）。**组合根注入**：MainActivity `get()` 取图后透传给 `App(...)`，屏幕保持参数化、不用 koinViewModel；仅需 Activity 上下文的 FilePicker / VPN 授权 launcher 不入 Koin。**repo 实现必配接口**，ViewModel 依赖接口；`ProfileProcessor` 需实体级方法故依赖具体类。

- **通信方案**：`MishkaTunService` 通过 JNI 托管转发会话。UI 通过共享的 Ktor REST/WS 客户端读取核心数据；订阅校验在私有 `:profiles` 进程使用同一份 Go 共享库。
- **mihomo 客户端共享**：`MihomoConnectionManager`（`dataModule` single）订阅 `ProxyServiceBridge.state`，Running 时造新 `MihomoRepositoryImpl`、其他状态置 null，切换前同步 close 旧实例。消费方一律经 `connectionManager.repository: StateFlow<MihomoRepository?>`：HomeViewModel 与 `DynamicNotificationManager` 自行 collect，MainActivity collect 后 `setRepository` 转发给 Proxy/Log/Provider/Connection/DnsQuery 五个 VM。
- **MishkaCoreBridge**：`init(homeDir, userAgent)` 在 `MishkaApplication.onCreate` 一次性调用，homeDir 指向共享 GeoIP 目录 `files/mihomo/geodata/`；`fetchAndValid` 内部分 token、150ms 轮询进度。
- **导航**：miuix NavDisplay + 自定义 Navigator（push/replace/pop/popUntil）+ LocalNavigator；back stack 经 Route sealed 多态序列化持久化（`NavBackStackSaver`），新增路由只需 `@Serializable` 即获得进程死亡恢复；**`sealed interface Route` 自身必须保留 `@Serializable`**——缺失编译通过但恢复时运行时 `SerializationException`。
- **深色判定单点**：`ThemeConfig.resolveIsDark(systemDark)` 是 colorMode→isDark 的唯一实现，组合树内一律读 `LocalAppDarkMode.current`；**屏幕/组件禁止直接 `isSystemInDarkTheme()`**，否则用户强制深/浅色时该处不跟随（AboutScreen OS3 背景 / YAML 编辑器配色都栽过）。主题枚举的用户可见名走 [ThemeLabels.kt](app/src/main/kotlin/top/yukonga/mishka/ui/theme/ThemeLabels.kt)，禁止各自 when 映射。**XML 主题层不认 `colorMode`**：splash 与 windowBackground 走资源限定符、只认系统 uiMode，`values-night/themes.xml` 必须与 `values/` 成对（缺失即深色冷启动闪白帧）。冷启动的背景交接交给 core-splashscreen：MainActivity 挂 `Theme.Mishka.Starting`，`installSplashScreen()` 必须先于 `super.onCreate`（`postSplashScreenTheme` 靠它换回 `Theme.Mishka`，漏了就停在 splash 主题上），`setKeepOnScreenCondition { !contentReady }` 把 splash 留到 Compose 首帧，中间那层窗口背景不再露脸。用户在 app 内强制深色而系统为浅色时 XML 层仍对不齐，只有 `UiModeManager.setApplicationNightMode` 能根治。`LocalAppMonetEnabled` 标记 Monet：StatusColors 仅 Running 态跟随动态取色，Pending/Stopped 警示黄/红固定。底栏毛玻璃无独立开关，跟随全局 `blurEnabled`。
- **隧道**：Android Builder 是路由、地址、DNS 和分应用规则的所有者。Go 使用平台提供的 TUN fd；socket protect 及 UID 查询通过 JNI 回调。
- **Wi-Fi 自动切换**：`WifiPolicyMonitorService` 前台监控 active Wi-Fi SSID（精确匹配、去 Android 外层引号、忽略 `<unknown ssid>`），权限不足不触发。两种动作：**停止服务**（进入匹配 Wi-Fi 且运行中时记 `WIFI_POLICY_PENDING_RESTART` 后停止，离开时仅在 pending 存在时自动启动一次）；**Direct 模式**（进入写 `WIFI_POLICY_RUNTIME_MODE=direct`，离开清 override 回退用户持久 mode，统一经 `ProxyServiceController.restart()` 热重载，三模式行为一致；runtime mode 由 `RuntimeOverrideBuilder` 优先于 `override.user.json` 注入，不污染持久配置）。Starting 窗口内的切换排队待 Running 后补一次 restart；关闭功能时恢复被策略改动的状态。监控通知与切换通知用独立 channel。开机/包替换后 `WifiPolicyBootReceiver`（默认 disabled，随开关动态启用）恢复监控。
- **状态桥接**：`ProxyServiceBridge` 在主进程内向 UI 与通知发布会话和启动进度。订阅 worker 不发布 VPN 状态。
- **数据持久化**：Room 3（结构化）+ PlatformStorage（简单偏好）+ StorageKeys（key 常量）+ OverrideJsonStore（`override.user.json` + `ConfigurationOverride`）；store 自带 `state: StateFlow` + `update(transform)`，Settings 三个切片 VM 共享同一实例。**OverrideJsonStore 的内存 state 是权威值**：`load()` 返回内存值不读盘，落盘由 appScope 串行异步完成（排队期间被新值取代的快照直接放弃）。因此 **Service / ProfileWorker 必须注入 Koin 单例，不得各自 `new`**——自建实例读的是盘上旧值，用户改完设置立刻启动就会用到改前的配置。
- **订阅管理**：Pending → Processing → Imported 三阶段沙箱，`ProfileProcessor` 编排 snapshot → fetchAndValid（JNI 一次完成 fetch + provider prefetch + Parse）→ commit；processLock 串行，profileLock 守护 DB 一致性。
- **深链一键导入**：`clash://install-config?url=&name=&update-interval=`（兼容 `clashmeta://`）由 ExternalImportActivity（透明 + noHistory + excludeFromRecents）承接，校验 url 为 http(s) 后带随机 nonce 转发 MainActivity，经 `deepLinkImport` 驱动 popUntil Main → pager 切订阅 Tab → push 预填 `Route.SubscriptionAddUrl`。**不静默导入**，用户确认后走常规 Pending → APPLY 管线。两个防御点：① 用 **nonce 去重**而非 `savedInstanceState` 判空——进程死亡恢复会重放旧 intent（需跳过），而「任务存活但进程被杀」时新深链可能带恢复态送达（需接受），判空无法区分；② 跳板 exported，`intent.data` 先 `takeIf { isHierarchical }` 再取 query——非层级 URI 上 `getQueryParameter` 直接抛异常。
- **订阅 HTTP**：自建 `http.Client`（in-process cgo，`fetch.go` 的 `newFetchClient`），60s timeout；**不用 `clashHttp.HttpRequest`**——它构造的 Transport 不设 `Proxy`，需要代理的订阅走不了；UA 默认 `ClashMetaForAndroid/{version}`，用户可在订阅 Add/Edit 页填自定义 UA 持久化到 `ImportedEntity.userAgent`/`PendingEntity.userAgent`，经 PendingSnapshot 透传到 Go `runFetchAndValid` 内 `effectiveUA = trim(userAgent) ?: currentUserAgent()`；非 2xx / 空 body → `MishkaCoreError`；不做 base64/V2Ray 转换。**名字留空自动命名**：Url 型允许名字留空（`enforceFieldValid` 放行），fetch 响应的 `Content-Disposition` filename（Go 侧 `mime.ParseMediaType` 原生解 RFC 5987，去 .yaml/.yml 后缀）经 `FetchResult.FileName` 回传，`commitPending(fallbackName)` 仅在 **commit 时刻** `pending.name` 仍为空才采用——用户输入（含深链 `name` 参数）永远优先，兜底链 disposition > URL host > 调用方注入的默认名；更新订阅（isUpdate）不走此路径、绝不改名。
- **age 加密订阅**：密钥随订阅快照交给对应进程。加密原样落盘，运行时在内存中解密、变换并解析；用户覆盖优先于订阅设置。
- **app 内下载一律走 mixed-port**：Mishka 自身永远绕过 TUN，直连境外资源极慢——这是「图标加载慢」的根因模式，**任何新增的外网下载都要走 mixed-port**。`SubscriptionProxyResolver` 按「开关 + 代理运行中 + 可解析 mixed-port」返回 proxy URL 或 null，`resolve(requireUserToggle)` 控制是否受用户开关约束（订阅下载传 true，图标等通用资源传 false）。订阅侧由 `runFetchAndValid` 把 proxy URL 透传到 `fetchURL` / `prefetchProviders` → `fetchProvider`，各自用 `newFetchClient` 建 Transport 并 `http.ProxyURL` 显式挂代理——**绝不能靠 `os.Setenv("HTTPS_PROXY"/"HTTP_PROXY")`**：mihomo 的 `clashHttp` 构造的 Transport 不设 `Proxy`，其 dialer 也不读这两个变量，设了等于直连。GeoIP 自动下载不在此路径，走 `runtime.go` 的 `updater.RegisterGeoUpdater()`（内核进程内，按内核配置出网）。[IconLoader](app/src/main/kotlin/top/yukonga/mishka/ui/platform/IconLoader.kt)：内存 LRU(64) → 磁盘缓存 → 网络（限流 3 并发 + 5s/15s 超时），失败 URL 负缓存 10s、代理启动自动清空自愈，磁盘读取/解码在 `Dispatchers.IO`，proxy 解析结果缓存 10s、随 URL 变化 close 旧建新。
- **GeoIP 预制**：构建时下载资产，运行时在应用私有目录发布，导入与转发各自使用已就绪的文件。
- **WebDAV / 本地备份恢复**（设置 →「备份与恢复」）：固定文件名覆盖式。zip = `backup.json`（三表 **JSON 导出重放**而非拷 db 文件，绕开 WAL 一致性、跨 schema 由字段默认值兜底）+ imported/、pending/ 目录树 + override.user.json。备份与恢复都持 `ProfileProcessor.withProcessLock`，**文件换入与三表重放另包一层 `withProfileLock`**——processLock 挡不住只持 profileLock 的 create/patch/delete；三表重放走 `withWriteTransaction` 整体原子，逐条 insert 各自一个隐式事务，中途撞上 `ImportedDao` 的 ABORT 就会留下半张表而文件已经换完。恢复前置校验代理已停止。见 [BackupManager](app/src/main/kotlin/top/yukonga/mishka/data/backup/BackupManager.kt) / [WebDavClient](app/src/main/kotlin/top/yukonga/mishka/data/backup/WebDavClient.kt)。
  - **重定向手动跟随**：Ktor 默认只对 GET/HEAD 跟 3xx，而服务器常把无尾斜杠目录 301 到带斜杠版本，MKCOL/PUT 收到 301 直接失败。集合 URL 一律带尾斜杠 + `davRequest` 手动跟随 301/302/307/308 并保持方法与 body，**仅限同主机**——Basic 凭据跨主机跟随会泄露密码。
  - **恢复两阶段落地**：先全写进 `.restore/`（zip-slip 基准也是它），正式目录直到 rename 换入才被触碰，失败从 `.restore-old/` 回滚。**绝不能先删再逐条校验/写盘**——非法归档或 ENOSPC 会让订阅目录永久消失。版本过新的校验排在解包之后（单遍读归档才知道 backup.json 内容），此时只有 staging 被写过。
  - **全程流式**：zip 直接写进目标流、边读边落 staging，只有 `backup.json`（KB 级）进内存。provider 缓存能让备份到几十 MB，「先攒完整 zip」+「全量解压进 `Map<String, ByteArray>`」两头叠加正是最容易 OOM 的组合。SAF 侧只传 `Uri`（读写在 data 层的 IO 上做，不在主线程回调里搬内容），WebDAV 走 cacheDir 中转文件以带上 Content-Length。
  - **排除项**：geodata 符号链接与实体拷贝不进备份（名单 + isSymbolicLink 双重排除，否则 readBytes 追链接把几十 MB 实体化进 zip）；prefs 黑名单排除设备/运行时态与 WebDAV 凭据自身。
  - **恢复后强制重启进程**（内存热状态不随磁盘刷新）。开机自启是 PackageManager 组件位而非 pref，走快照独立字段；Wi-Fi 策略组件位与监控服务由重启后 MainActivity 按 `WIFI_POLICY_ENABLED` 幂等 reconcile。
  - **本地备份**复用同一 zip 与恢复管线：SAF `CreateDocument`（`"wt"` 截断写防旧文档尾部残留）+ `OpenDocument`（不按 MIME 过滤——网盘流转后常报 octet-stream）。
- **国际化**：英文 + 简体中文（zh-rCN）+ 繁体中文（zh-rTW，台湾用语：設定/檔案/匯入/連線/連接埠/快取/伺服器/金鑰/還原/套用/群組/逾時，非简转繁），Composable 用 `stringResource`、非 Composable 用 `context.getString`；日志英文，代码注释中文。**data 层拿不到资源**：会被用户看见的兜底值（如订阅自动命名的最后一环）由调用方按 locale 注入，别在 data 层写字面量，也别为此把 Context 拉进去。

## 数据库（Room 3）

三表：`imported`（已导入的稳定订阅）/ `pending`（编辑中草稿，提交后移入 imported）/ `selections`（代理组选择记录，per 订阅）。

- **ProfileType enum**（`File`/`Url`/`External`）经 `ProfileTypeConverter` 映射为 TEXT 列；订阅 UUID 完整 36 字符（UUID v4，不做冲突检测）。
- **updatedAt 动态计算**：`ImportedEntity` 无此字段，`resolveProfile` 读 pending→imported 目录 mtime，fallback `createdAt`；commit/update 自然更新 mtime，无需主动写 DB。
- **Schema 版本**：v1→v2 `MIGRATION_1_2` 加 `userAgent`；v2→v3 `MIGRATION_2_3` 加 `ageSecretKey`（均 `TEXT NOT NULL DEFAULT ''`）。新增列时 schema 须由 KSP 导出到 [app/schemas](app/schemas/)（跑一次 `:app:assembleDebug` 落盘），且 **MIGRATION 必须在 `AppDatabaseBuilder` 的 `addMigrations(...)` 注册，遗漏不影响全新安装、升级用户首启即 crash**。

**三阶段流程**（ProfileProcessor）：

```
CREATE → Pending ✓, Imported ∅
  → APPLY（processLock 串行）：
      ① snapshot（profileLock 内）：query Pending + enforceFieldValid + prepareProcessing（清 processing/ + 复制 pending/{uuid}/ → processing/）
      ② fetchAndValid（锁外、可取消、JNI in-process）：Url 型 force=true 重新下载 config.yaml；File 型 force=false 跳过 fetch；两者均 prefetch provider（**并发度 5**、每源 60s 超时、无总时限）后 Parse 校验；httpProxy 由 SubscriptionProxyResolver 决定
      ③ commit（profileLock 内，`withContext(NonCancellable)` 原子）：一致性检查 → commitProcessingToImported（拷到 commit.new/ 再 rename 换入）→ DB 更新
  → 失败：cleanupProcessing（NonCancellable）；pending/ 与 imported/ 都不动，可 retry
  → RELEASE：删 Pending DB + pending/{uuid}/
PATCH（编辑已导入）→ APPLY → Imported 更新, Pending ∅
UPDATE（手动/自动）→ 等价 APPLY，snapshot 取自 Imported
DELETE → 三表清理 + imported/{uuid}/ + pending/{uuid}/ 删除
```

**目录**：`files/mihomo/` 保存 `geodata/`、`imported/`、`pending/`、校验暂存和 `override.user.json`。配置快照在会话内合并。保持换入、回滚与恢复目录的原子提交合同。

**imported/ 一律「先拷后 rename」，不得删了再拷**：拷进 `commit.new/` 再两次 rename 换入，删除全排在拷贝之后——失败时 `imported/{uuid}/` 仍完整（update 路径下它是唯一副本）。rename 只要父目录可写，不受 root:root 残留影响。两次 rename 之间的窗口由 `commit.old.{uuid}` 兜底，`cleanupProcessing` 启动时按它还原。

## 构建

Gradle 按 ABI 交叉编译官方 mihomo，产物落在 `app/src/main/jniLibs/<ABI>/`。`assemble` 自动触发 Go 与 CMake。GeoIP 资产由 `downloadGeoFiles` 生成。

**`downloadGeoFiles` 是 `outputs.upToDateWhen { false }`**：上游 `latest` tag 原地重发布，URL 与本地文件都不变，Gradle 只会一直判 UP-TO-DATE，本地永远停在第一次抓到的那份（CI 全新 clone 没有任务历史，察觉不到）。它没有下游依赖、只在被点名时才跑，「调了就去取最新」正是该有的语义。任务本身：URL 表是 `@Input`、连接与读取都有超时、响应必须 200 且体积过下限（404 / 限流的 HTML 会被原样写成 `geoip.metadb`，构建全绿而运行时加载失败）、先落 `.part` 再 rename。它的 `@OutputDirectory` 就是 `src/main/assets`，同时是 `mergeAssets` 的输入源，故对 `merge*Assets` 声明 `mustRunAfter`——否则两者出现在同一次调用里，Gradle 会以「消费了未声明依赖的任务输出」中止。

[GoBuildTask](build-logic/src/main/kotlin/GoBuildTask.kt) 产 `libmihomo.so`（CGO_ENABLED=1，需 NDK clang，从 `androidComponents.sdkComponents.ndkDirectory` 读）。三条硬约束：

- **mihomo submodule 必须整棵声明进 `replacedModuleSources`**——它经 go.mod `replace` 引入，被编译的代码绝大部分在那里而不在 `goSourceDir`；漏声明会让 rebase / 改 patch 后任务判 UP-TO-DATE、`go build` 根本不执行，静默产出陈旧 .so，现象与「patch 没生效」无法区分（`mihomo.version` 是 gradle.properties 里的手写字面量，指望它兜底就是指望每次都记得手改）。过滤用**反向排除**而非扩展名白名单：`component/ca` 有 `go:embed` 嵌 `.crt`，白名单漏一种后缀就是同一个坑；宁可多收（多重建一次）也不能漏（错误发不出信号）。
- **`libmihomo.h` 必须与 .so 一起声明成任务输出**——它由 c-shared 一并生成、被 CMake 的 `target_include_directories` 消费；不声明则 stale-output 清理可以删掉它，报错是 CMake 的 `No such file`、与真实原因隔了一层。
- **`-buildvcs=false`** 与 `-trimpath` 同源：VCS stamp 让产物不可复现，且在没有 git / 仓库属主不匹配的容器里直接构建失败。

CMake 链接 `libmihomo.so` 并生成 `libmishka_jni.so`。保持 `IMPORTED_SONAME` 与 c-shared 的链接参数一致。

## 关键架构约束

**服务所有权**：应用启动入口统一通过 `ProxyServiceController` 校验订阅与 VPN 授权，系统启动也须校验。只支持 VPN 版，不为旧 ROOT 版增加升级或运行目录迁移。`VpnRuntimeHandoff` 串联实例，命令队列串行处理启动、停止、重启和 revoke；在原生会话已清理后才能解除屏障。`onDestroy` 保留已有 `Error`。

**Ktor HttpClient 所有权**：禁止任何模块直接 `MihomoApiClient(...)` / `MihomoWebSocket(...)`，统一从 `connectionManager.repository` 订阅。`MihomoConnectionManager` 是唯一持 `close()` 责任方，按 bridge state 自动 connect/disconnect、原子 close 旧 + new 新——不做 endpoint 比对（attach 重连多一次重建 < 50ms，胜过状态机比对出 race）。ViewModel 的 `setRepository` 仅传信号、不担 close。例外：`SubscriptionProxyResolver` / `RuleLatencyTester` 因探测场景独立于实时连接，可自建短生命周期 client，但必须 `use{}` 或 try/finally close。订阅 fetch 走 JNI 不经 Ktor。

**ViewModel `setRepository` 必须 cancel 旧拉取协程**：mihomo 重启 / 切订阅时 manager 会 close 旧 client 并 emit 新 repo，消费方必须先 `loadJob?.cancel()` 再切字段，协程内再用 `if (repository !== repo) return@launch` 双保险——Ktor `client.close()` 让 in-flight 请求抛异常**但不取消协程**，旧响应的 onSuccess 仍会跑到末尾把 `_uiState` 写成旧订阅数据。WS 流更甚：无限重连且吞掉非取消异常，`close()` 后只进入退避循环，cancel 是唯一终止手段，漏 cancel 等于留一条僵尸协程。ProxyViewModel / ProviderViewModel / LogViewModel / ConnectionViewModel / DnsQueryViewModel 均按此模式（一次性请求同样要——DNS 查询会连 `isQuerying` 一起卡住）。**切订阅后 ProxyScreen 显示旧组**就是这条 race。

**运行时配置**：先解密并执行一次订阅变换，再合并用户设置和 Android VPN 平台约束。controller secret 按用户、订阅、随机值的顺序选择。MTU、地址和 DNS 与 Builder 同源，独立系统 HTTP 入口不依赖 mixed-port。

**`/proxies` 不含 provider 节点**：mihomo 的 `GET /proxies` 与 `findProxyByName` 中间件只覆盖 runtime proxies（`proxies:` 段 + 代理组），proxy-provider 节点在这套命名空间里**查不到 / 404**。故节点详情需把 `/providers/proxies` 各 provider 的 `proxies` 合并进结果（runtime 优先补缺，`ProxyViewModel` 维护 `nodeProviderMap`）；provider 节点单测走 `GET /providers/proxies/{provider}/{node}/healthcheck`；组测速与组选择不受影响。仅 provider 型（模板）订阅命中。

**代理组 hidden 遵循与 GLOBAL 排序**：`GET /group` 输出的代理组遵循 `hidden` 属性，`hidden: true` 的组（如均衡子组、规则别名组）不展示到代理页。GLOBAL 组同样遵循 `hidden`，默认不隐藏时在非全局模式沉底（保留一键全量测速入口）、`mode == "global"` 置顶；若配置声明 `hidden: true`，在非全局模式下隐藏，**全局模式无视该标记强制显示**（否则生效出口不可选）。`orderMap` 始终从 `globalGroup.all` 计算。

**出站模式提示而非隐藏代理组**：`GET /group` / `GET /proxies` 的返回与 `mode` 无关；direct 模式 mihomo 在 `resolveMetadata` 直接返回 DIRECT、根本不查组，global 模式只有 GLOBAL 决定出口。两种模式仍显示全量组是**正确**的：`PUT /proxies/{group}` 在任何模式下都被接受并记住，切回 rule 立即生效，延迟测试照常有效——隐藏会砍掉「先挑好节点再切回规则模式」的正常用法。缺的只是告知，故 `ProxyUiState.mode` 携带小写 mode，`ProxyScreen` 据此在首个 lazy item 渲染提示卡；mode 常量在 `ProxyViewModel.companion`，禁止屏幕里裸写字符串。

**主页延迟测试按规则走 mixed-port，不用 `/proxies/{name}/delay`**：后者对指定组的**当前选中节点直接拨测、绕过规则引擎**，测出的数字与该域名实际命中的分流规则无关；且该 API 必须收一个 proxy 名，这个实现约束会泄露到 UI 上变成「代理组选择器」。正确做法是经本机 mixed-port 发真实 HTTP 请求（[RuleLatencyTester](app/src/main/kotlin/top/yukonga/mishka/data/api/RuleLatencyTester.kt)），出口由规则引擎决定——**Mishka 自身流量始终绕过 TUN，mixed-port 是唯一能让自己的请求经过 mihomo 的入口**。三条实现约束：① 每次测量新建 client，复用连接池会让重复刷新逐次偏低；② `followRedirects = false`，跟随 3xx 会把跳转往返计进耗时；③ mixed-port 未必存在，解析不到时退回 `GLOBAL` 组拨测并置 `latencyViaRules = false`，UI 标注「未走规则」——**不静默给误导性数字**。代理页的节点/组测速仍该用 `/proxies/{name}/delay`。

**连接速率必须自行差分**：`/connections`（WS，1Hz 全量列表）每条只给**累计** `upload`/`download`，按累计量排序会让长连接永远压在前面。[SpeedDetailSheet](app/src/main/kotlin/top/yukonga/mishka/ui/screen/home/SpeedDetailSheet.kt) + `updateConnectionRates` 对相邻两次快照按 `id` 差分再除以实际间隔。① 首轮只留基准；② `topConnectionRates=null` 区分首轮未完成与确实无活跃连接；③ 详情的订阅由 `DisposableEffect` start/stop，disconnect 也要 stop。**不能假设 process 恒有值**：VPN 的 strict 模式只在规则需要时查询包名；速率列表不能依赖它聚合。连接页自己的订阅同样只在本页存续：Koin single VM 的 `setRepository` 只在 `observing` 时接上，由 `ConnectionScreen` 的 `DisposableEffect` 驱动。

**Koin single VM 的重初始化挂订阅、不挂 `init{}`**：ViewModel 随冷启动构造、`onCleared` 永不触发，`init { load() }` 等于每次启动都替一个多数会话不会打开的页面付账。分应用代理的 PackageManager 全量枚举（加逐包 `loadLabel`，几百毫秒 CPU + 常驻全量列表）因此挂在 `filteredAppsFlow` 的 `onStart` 上，`stateIn` 用 `WhileSubscribed`。同理**分应用列表禁止 `getInstalledPackages(GET_PERMISSIONS)`**——完整权限数组过 Binder 是 `TransactionTooLargeException` 的经典触发点，改用「持 INTERNET 权限的包名集合 + `getInstalledApplications`」两次窄查询。

**viewModelScope 的轮询循环必须门控 UI 可见性**：`HomeViewModel` 的系统信息采样（`NetworkInterface` 枚举 + `/proc/<pid>/stat`，均阻塞、须在 IO）、`/configs` 轮询、uptime 计数都挂在 `viewModelScope` 上，不感知生命周期。三者收敛到 `pollWhileVisible(interval)`，由 `MainActivity.onStart/onStop` 经 `setUiVisible` 驱动——不门控就是后台每天数万次本地 HTTP 与 `/proc` 读。

**CMFA embed mode 禁 HTTP 配置 API**：`PATCH/PUT /configs`、`POST /restart`、`POST /configs/geo`、`PUT/PATCH /rules`、`POST /upgrade` 全 404。**绝不添加** `patchConfig`/`restart` 方法，配置修改一律走 `OverrideJsonStore.update{}` + `serviceController.restart()`，UI 用 `RestartRequiredHint` 提示。

**订阅校验**：完整配置解析在 `:profiles` 进程执行，主进程负责提交。不要在转发期间让导入操作覆盖活跃核心的 home、cache 或 age 密钥。

**导入管线的取消语义**：外层 `runProcess` 可取消，仅 commit 阶段包 `withContext(NonCancellable)` 保证文件 swap + DB 更新原子；catch 块的 `cleanupProcessing` 同样 NonCancellable。阻塞 JNI 调用不响应协程取消，`withContext` 要等它返回才抛 `CancellationException`——那时 Go 侧 defer 已清空 `cancelRegistry`，`nativeCancel` 成 no-op，processLock 会被占到 60s 超时。故 `fetchAndValid` 在**阻塞调用之前**挂一条停在 `awaitCancellation()` 的 watcher 协程，被取消的瞬间就调 `nativeCancel`；`nativeDone` 标记避免正常返回后多余调用，`finally` 里必须 cancel 掉它，否则 `coroutineScope` 永不返回。**不能改用 `invokeOnCompletion`**——`coroutineScope` 的 Job 要等子协程收敛才算完成，同样太晚。`cancelCurrentUpdate` 先同步 `clearProgress()` 让 Dialog 立即消失再 cancel。

**JNI 合同**：先加载 `libmihomo.so` 再加载 `libmishka_jni.so`；cgo 字符串由导出方释放。回调自行取得所在线程的 JNIEnv，必须在释放 global reference 前排空回调。启动、取消和停止共享一份会话所有权。

**应用路由**：始终排除 Mishka 自身 UID；AllowSelected 没有有效应用时拒绝启动。逐 socket protect 仍然必需。

**协程锁规则**：Mutex 不可重入，提交与备份保持 `processLock → profileLock` 的锁序。已经在锁内的调用不得重复取同一把锁。

**processing/ 单例目录必须进程级串行**：`processing/` 是进程内单例沙箱（路径不带 uuid），`prepareProcessing` 每次清空后重填、`commitProcessingToImported(uuid)` 再换入 imported/。因此 `ProfileProcessor.processLock` 必须是 **companion 进程级** Mutex——前台 `SubscriptionViewModel.processor` 与后台 `ProfileWorker.processor`（每个 `ACTION_UPDATE_PROFILE` 都新建）是不同实例；锁若实例级，两个并发 update 会交错清空同一 `processing/`，把 B 下载的 config 提交进 `imported/A/`，造成「界面显示订阅 A、点击启动实际运行 B」的偶发 Bug。启动清理走 `ProfileProcessor.cleanupResidual()`（持同一把锁），不能直接 `ProfileFileOps.cleanupProcessing`；它同时按 DB 现存 uuid 反扫 `imported/`、`pending/` 删孤儿目录（删除订阅是「先删 DB 行 → 再删目录」两步，中间进程死亡会留下无人认领的目录），顺序必须排在 `cleanupProcessing` 之后——后者会把 `commit.old.{uuid}` 还原回 imported/。

**配置变更**：`ProxyServiceController.restartWhenReady` 根据 bridge 状态在 Running 后重建会话，Stopped/Error 时放弃。无可用订阅时停止。配置切换不终止 Android 进程。

**订阅更新后自动重启**：`RESTART_AFTER_PROFILE_UPDATE` 控制。手动、批量和后台更新成功后由 controller 判断是否影响当前订阅，批量更新只在整轮完成后重启一次。

**订阅导入不自动切换活跃**：`addSubscription`/`addFromFile` 成功后**不**调 `setActive`；仅首次导入（`count() == 1`）由 `commitProcessingToImported` 自动激活。

**SubscriptionRepository 单例 + 订阅流量数据合并**：`SubscriptionRepositoryImpl` 由 Koin `single` 提供，SubscriptionViewModel 与 HomeViewModel 共用同一实例（`ProfileWorker` 例外，后台独立构建）；禁止 ViewModel 内 new。订阅页与主页流量栏的数据语义必须**强一致**——`resolveProfile` 在 combine 内合并三层 `pending > live provider snapshot > imported DB`，`_liveProvider` 携带 `subscriptionId` 做归属校验。三层缺一不可：模板订阅 DB.total=0 但 provider 各自有 header → live 覆盖；常规单源订阅 providers 为空 → fallback DB；File 型两边都为 0 → UI 显示 "--"。[HomeViewModel](app/src/main/kotlin/top/yukonga/mishka/viewmodel/HomeViewModel.kt) 是唯一 runtime producer：`refreshProviderTraffic` 取 GET 快照、`updateAllProviders` 逐 provider PUT 后再 GET（mihomo 的 `subscriptionInfo` 仅在 provider 更新时刷新，纯 GET 读到的永远是旧快照），`aggregateProviderInfo` 把所有 `Total > 0` 的 provider 求和、Expire 取最近非零后经 `onLiveProviderInfo` 推回 Repository——**必须聚合**，因为 `subscriptionInfo` 是 per-provider 解析 header 得来，多源 yaml 下 `values.firstOrNull()` 取到的是 Map 迭代顺序的随机 provider。该请求先取消前一次，并同时捕获 repository identity、active UUID 与递增 request ID，响应后每次写 UI 前重验三者；disconnect 或 UUID 改变时 cancel + 清空 + 使旧 ID 失效；失败仅更新错误态，不清空已确认的 live snapshot。

**Active 订阅名缓存同步**：通知栏启动时一次性读 storage `ACTIVE_PROFILE_NAME` snapshot，不订阅 DB Flow。`commitPending` 与 `updateImported` 末尾必须调 `syncActiveNameIfActive(uuid, name)`，否则编辑/更新 active 订阅时通知栏标题会停在旧名。辅助函数内部短路 active 检查 + 同名短路（避免周期性流量更新打断通知动画）；`updateImported` 调用方还需在 `name != null && name != existing.name` 时才调。

**VPN 数据面验证**：必须使用另一个应用经 Android 分配的 TUN 实际访问 TCP/UDP/DNS。核心自行拨号的节点测速不能证明 fd 转发可用；验证时检查实际打包的 ABI 与内核。

**WebSocket 重连**：Ktor `for (frame in incoming)` graceful close 静默退出。`MihomoWebSocket.webSocketFlow` 自实现无限重连 + 指数退避（1s→30s）+ 20s 心跳；`CancellationException` 必须先于通用 catch 并 rethrow，吞掉它重连循环就再也停不下来。末尾 **`flowOn(Dispatchers.Default)` 不能删**——消费点全在 Main，不切走则每帧反序列化都占主线程；它引入的缓冲要求消费方除 cancel 外再做 `repository !== repo` 校验。**`emit` 必须留在解析的 try 之外**：一起包住会把下游抛的异常当成坏帧吞掉，下一次 emit 撞上 flow 异常透明性检查，最终表现成一次「服务端断了」的重连。反过来，消费侧**不要给这些流挂 `.catch`**——除取消外的一切都在流内被吞进重连循环，`.catch` 永远不会执行，只会让读者以为存在一条错误通路。`connectionState` 由四条流共享，语义是「**有任意一条**连着」，按引用计数发布——计数与发布必须一起原子（`@Synchronized`），否则并发增减会留下与实际相反的终值；握手失败的那次没计过数，`finally` 里不能无条件减。它**仍不能用来判断单条流**的死活。

**Flow.catch 是终结型操作**：`.catch` 捕获后流结束、不会重订阅。长生命周期 UI/通知 Flow 的瞬态异常（如 `notify()` 偶发 `RemoteServiceException`）应包到 `collect` 内部用 `runCatching` 处理；`.catch` 只留给真正需要终结的失败。DynamicNotificationManager 曾因顶层 `.catch` 让整条 trafficJob 永久死亡。

**前台服务**：启动前台失败时撤销本次启动并发布失败，不降级运行。

**ProfileWorker 收尾按 startId**：每件任务完成时 `stopSelfResult(自己的 startId)`——有更新的 start 已投递时它返回 false，那条请求由它自己的任务再试。**不能改回「延时 drain 队列 + stopSelf()」**：`poll()` 返回 null 与停止生效之间到达的 `ACTION_UPDATE_PROFILE` 入队后无人 join，`onDestroy` 的 `scope.cancel()` 直接把它掐掉，更新静默失败。计数用 `AtomicInteger`（onStartCommand 在主线程、完成回调在 IO 协程）。

**订阅自动更新闹钟是 imported 表的派生态**：唯一调度点 [ProfileUpdateScheduler](app/src/main/kotlin/top/yukonga/mishka/service/ProfileUpdateScheduler.kt)，`MishkaApplication.onCreate` 起 collector 跟 `getAllFlow()` 对账——新增订阅、改间隔立即生效，删除自动撤闹钟。**不要退回「在各增删改路径上分别调 scheduleNext」**：那样只有开机与后台更新成功后才布置，本会话新增的订阅要等下次重启才自动更新，删掉的订阅闹钟则无人撤销。开机路径 app 进程可能只为收广播而起，`ProfileReceiver` → ProfileWorker → `reconcileNow()` 借前台服务的存活窗口做一次对账。进程重启后 `armed` 为空，DB 里已不存在的孤儿闹钟无从枚举——它至多空跑一次 ProfileWorker（uuid 查不到即返回）且不会续期，不值得为此再持久化一份状态。

**打开应用时自动连接**：`AUTO_CONNECT_ON_LAUNCH` 每进程只消费一次，无可用订阅时静默跳过。独立的开机自启开关控制是否恢复 `SERVICE_WAS_RUNNING`，VPN 授权必须由 Activity 发起。

**日志列表按显示帧率发射**：日志风暴下可达数百行/秒。`appendLog` **只写 buffer + 置 `logsDirty`，不 emit**；独立 `flushJob` 每 120ms 才 `_logs.value = buffer.toPersistentList()`，把重组 + 500 条 key diff 从「日志行速率」降到「显示帧率」。**禁止**改回每行 emit。autoScroll 的 `LaunchedEffect` key 必须用 `logs.lastOrNull()?.id`（单调递增），**不能用 `logs.size`**——缓冲写满后 size 恒为 `MAX_LOGS`，跟随会永久停摆。

**错误兜底**：用户面向异常走 `Throwable.describe()`（`message ?: simpleName ?: "Unknown error"`），避免 Ktor `ConnectException()` 等无参异常漏到 UI 显示 "null"；`SubscriptionFetcher` 显式检查 `response.status.isSuccess` + 空 body 抛 typed `ImportError`。**类型化错误的 message 只写英文技术描述**（供日志），用户可见文案由 UI 层按类型映射（`SubscriptionViewModel.localizedMessage`）——data 层拿不到 locale。ViewModel 的 `error` 字段同理只存原因，「加载失败: 」这类前缀由屏幕 `stringResource` 拼。

**后台卡片隐藏**：`HIDE_TASK_CARD` 由 `MainActivity` 读取并经 `ActivityManager.AppTask.setExcludeFromRecents()` 应用，运行时切换经 callback 透传即时生效。不要写成 manifest `android:excludeFromRecents="true"`，否则失去用户可切换语义；App/屏幕暴露 callback、不直接调 Android API。当前实现依赖单 Activity task（`appTasks.firstOrNull()`）；若引入 document/multi-task 入口，必须改为按当前 `taskId` 匹配。

**Baseline Profile 只能本地真机生成**：`:baselineprofile` 采集冷启动 + 4 Tab 路径，`:app:generateReleaseBaselineProfile` 回写 `app/src/release/generated/baselineProfiles/`，**产物必须提交**——CI 只消费不生成（APK 仅 arm64-v8a 且 libmihomo.so 无 x86 产物，x86_64 模拟器装不上；GitHub ARM runner 不提供 KVM），故 `automaticGenerationDuringBuild = false`，绝不能挂到 `assembleRelease`。三条配置约束：① **`androidx.profileinstaller` 是必需依赖**——侧载分发拿不到 Play 云端 profile，没有它打进 APK 的 `baseline.prof` 不会被 ART 安装；② **必须在 `finalizeDsl` 里关掉 `nonMinifiedRelease` 的 `optimization.enable`**——插件只关旧 DSL 的 `isMinifyEnabled`，管不到 AGP 9 的新开关；不关则 generator 采集混淆后的类名、release 再按自己的 mapping 重写一遍就全部错位，构建全绿而 profile 静默失效（判据：`mapping/nonMinifiedRelease/mapping.txt` 不该存在，APK 内 `top/yukonga/mishka` 类名应有数千个）；③ **benchmark 不能降到 stable**（`1.4.1` 在 AGP 9 下 apply 即失败，需 `1.5.0-alpha07+`）。generator 里三段 workaround 都是实测根因，删任何一段都退回「Generated Profile is empty」：**`cmd package compile -f -m verify` 强制降级**（HyperOS 装包时就按 APK 内 prof AOT 成 speed-profile，benchmark 自己的 `compile --reset` 只回到这个已 AOT 状态，运行期不再 JIT）；**先 `pm grant POST_NOTIFICATIONS`**（首帧前的授权框会挡住 MainActivity，ROM 弹窗按钮没有 AOSP 的 resource-id、按文案点会随 locale 碎掉）；**`startup` 末尾等够 ART profile saver 延迟**（`-Xps-save-resolved-classes-delay-ms` 默认 5s，`startActivityAndWait()` 一返回就结束等于什么都没记）。切 Tab 走 `HorizontalPager` 横滑而非按文案定位控件，`swipe` 后 `SystemClock.sleep` 等动画收敛（Compose 动画不向 accessibility 报告 busy，`waitForIdle()` 会在切换途中返回）。收益要打折：`System.loadLibrary("mihomo")` 加载 56MB 库属 native 固定开销，Baseline Profile 只优化 Compose 首帧、Koin 图构建这类字节码路径。

**其他**：通知 id 按用途分区（1..99 固定前台通知 / 100..999 更新结果环形复用 / `0x10000+` per 订阅进度，散列 uuid 低 16 位），新增通知按区取号——不分区就会像旧的「固定 id + uuid 散列」那样跨到 Wi-Fi 监控前台通知与结果通知头上，特定 uuid 把别人的通知覆盖再取消掉；四个 `specialUse` 前台服务都要带 `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`（分发审核会看）；`Activity configChanges=uiMode` 防深浅色切换重建；预测性返回走 HiddenApiBypass 反射 `setEnableOnBackInvokedCallback`；`network_security_config.xml` 全局 `cleartextTrafficPermitted=true`（订阅源常用 HTTP；CMFA 因 fetch 在 Go 侧绕过 Java 网络栈而无需此设置，Mishka 的 Ktor 走 OkHttp 必须显式放行）；`jniLibs.useLegacyPackaging = true` 让 libmihomo.so 解压到 nativeLibraryDir，同时在 APK 内保持压缩存储（实测 59 MB → 19.3 MB），是净收益而非体积代价。

## VPN 运行时

会话协议与发布验收见 [VPN-only 设计](docs/vpn-only-design.md)。

## UI 规范

全部在 [docs/ui-guidelines.md](docs/ui-guidelines.md)：miuix 组件用法、页面骨架与毛玻璃、宽屏与刘海适配、卡片拆 lazy item、ProxyScreen 两条动画约束、Dialog / BottomSheet、语义色 token、Compose 状态形状与帧率级读取。**改 `ui/` 下任何文件前先读它**——其中十余条属于「不读就会写错、写错了编译器不报错」。
