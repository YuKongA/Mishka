# Mishka UI 规范

修改 `app/src/main/kotlin/top/yukonga/mishka/ui/` 下任何文件前先阅读本规范。

## 1. 基础组件与形状

- **组件与图标**：统一使用 miuix 组件及 `AppSymbols` 提供的 `28.dp` 符号图标；主页状态水印复用既有矢量路径；返回键与顶栏操作复用 `BackNavigationIcon` 与 `TopBarIconButton`。
- **玻璃交互控件**：玻璃弹出菜单在触发按钮与图标上分别挂 `.glassPopupAnchor` 和 `.glassPopupAnchorContent`，由 `TopLayer` 承接展示；分段切换使用 `GlassSegmentedTabRow`，下拉选择使用 `GlassDropdownPreference`。
- **连续圆角表面**：自定义纯色背景使用 `squircleBackground`；需要裁切的图片使用 `squircleClip`；可点击表面使用 `squircleSurface` 裁切涟漪；条件可点击容器在禁用态回退至 `squircleBackground`。

## 2. 页面骨架、背景采样与自适应导航

- **标准页面结构**：页面采用 `Scaffold` + `BlurredBar` 内嵌 `AdaptiveTopAppBar` + `LazyColumn`，列表接入 `scrollEndHaptic`、`overScrollVertical` 与顶栏 nested scroll。
- **首尾留白**：页首直接为卡片或表单时留 `12.dp` 顶距；页首为 `SmallTitle` 或 `RestartRequiredHint` 时沿用组件自带间距。二级页底部保留 `24.dp` 与导航栏 inset；主 Tab 页面将外层底栏间距透传给列表 `contentPadding`。
- **背景采样（Backdrop）**：主页面与每个二级页各自独立采样背景。开启模糊时顶栏使用透明背景，否则使用 `surface`。根列表的 `layerBackdrop` 须置于 `fillMaxSize()` 之后、`horizontalCutoutPadding()` 之前，确保在横向刘海与侧栏缩进之前完成全宽采样。页面级浮层通过 `PageBackdropBox` 或顶层宿主采样，采样层必须排除浮层自身。About 页顶栏与正文分别避让：顶栏的 `horizontalCutoutPadding` 传 `applySidebarInset = false`，侧栏缩进由 `AdaptiveTopAppBar` 统一处理。
- **宽屏与窄屏导航**：
  - 宽屏按未缩放容器宽度判定，达到 `600.dp` 时切换为 `GlassNavigationRail`。侧栏保留在 `NavDisplay` 外层，页面背景与内容保持全宽；进入二级页时清除侧栏选中态，从二级页点击侧栏切换 Tab 时先立即返回主页面；折叠胶囊与展开态下的顶栏避让由 `AdaptiveTopAppBar` 统一处理。
  - 窄屏使用 `GlassNavigationBar` 或 `IosLiquidGlassNavigationBar`，均展示图标与文字标签。
- **搜索浮层**：使用 `GlassSearchOverlay` 与 `rememberGlassSearchBarAlpha`。底层 `Scaffold` 通过 `graphicsLayer` 控制透明度并在搜索展开时清除语义；`glassSearchBarTransition` 挂接到 `AdaptiveTopAppBar.contentModifier`。搜索层与结果列表均应用 `horizontalCutoutPadding()`；结果列表通过延迟计算的 `PaddingValues` 避让搜索框与顶栏，并将滚动偏移透传给顶栏，在查询词变更时自动滚回顶部。

## 3. 列表、卡片与浮层

- **卡片分组与惰性拆分**：卡片水平外边距与分组底距统一为 `12.dp`，表单直接复用同等间距。多行交互卡片使用 `groupedCardItems`，保持每行独立惰性组合；`CardSegment` 在圆角端裁切涟漪，在直角衔接边保留 `seamBleed`。通用分组卡片默认不加位移动画，仅需位移反馈的页面在各行按需开启。静态文本卡片与 About 视差卡片保持单个 `Card`；About 内容以视口高度为最小高度，超出时保持可滚动。
- **弹窗与玻璃浮层（GlassDialog）**：玻璃浮层内统一使用 `GlassCard`。编辑类弹窗使用 `GlassDialog` 与 `GlassTextField`，操作按钮顺序统一为「不修改、取消、确认」。长内容限定最大高度并独立滚动，底部操作区固定不随内容滚走。选项列表采用全宽涟漪，入口行通过 `holdDownState` 在弹窗展示期间维持按压态并在关闭时复位；单选控件置于行尾，点击当前已选项直接关闭；弹窗内部回调通过 `rememberUpdatedState` 读取最新引用。
- **底部面板（GlassBottomSheet）**：根内容使用 `sheetContentSafePadding()` 消费 `systemBars`（含小窗标题栏）与 `displayCutout` 底部区域，键盘与水平边距交由宿主处理；内容高度随数据动态变化时使用 `sheetHeightTransition()`。
- **列表细节**：下拉刷新偏移计入列表首项顶部间距，列表自身仍负责常规留白；分应用页标题中的「已选数 / 总数」必须基于同一展示集合计算，隐藏系统应用时保留其原有选中状态。

## 4. 状态管理、性能与动效

- **状态与主题色**：屏幕一律使用 `collectAsStateWithLifecycle()` 收集流；UI 状态采用真实不可变的 `@Immutable` 模型，集合字段在生产端固化为 `ImmutableList`、`ImmutableMap` 或 `PersistentSet`。颜色只从 `MiuixTheme.colorScheme` 或 `StatusColors` 取值，禁止在屏幕内直接调用 `isSystemInDarkTheme()`（深浅色统一读取 `LocalAppDarkMode.current`）。
- **帧率级读取与生命周期控制**：滚动偏移与动画进度以 `State` 或 provider lambda 下沉至测量或绘制阶段，仅离散状态档位允许在组合阶段读取。持续运行的背景动画通过绘制时的 `alpha()` 与协程内的 `snapshotFlow` 在不可见时暂停。派生状态使用 `computedStateOf`，条件显隐使用 `CapturedAnimatedVisibility`。文本输入使用 `TextFieldState` 并以编辑对象 ID 作为 `key` 重置，单行与长度限制复用 `TextFieldLineLimits.SingleLine` 与 `maxLengthReject`，无外部捕获的 `InputTransformation` 须提取至文件顶层。
- **代理页（ProxyScreen）布局与动画**：
  - 在列表外按 `groups` 与排序选项缓存节点分块，单列与双列共用 `chunked(2)` 及行 key，行内通过自定义 `Layout` 在测量阶段读取列宽进度并连续插值。节点名称保留跑马灯；组头底角跟随目标展开态；网络图标与占位统一为 `32.dp`。
  - 展开状态由屏幕持有：收起时保留行至动画结束，按行高从末行向上裁切，内容按原高度测量，底距随行高同步收起；组头与节点上的 `animateItem(placementSpec = null)` 仅承担淡入淡出，连续位移由行高动画负责；快速反复切换时取消上一轮动画并由接手动画清理行状态；恢复已保存展开记录时直接全高渲染。
- **首页图表与地址展示**：
  - 首页流量图以 `TrafficHistory.seq` 作为动画 key 与绝对目标，滚动进度与纵轴范围在绘制阶段读取；`1100ms` 动画跨越采样周期，横轴步长以 `capacity - 2` 为分母保持左边缘连续。速度卡与用量条复用 `HomeShared.kt` 水印常量，绘制层使用 `matchParentSize()` 并裁切至边界，卡片高度始终由正文决定。
  - 首页默认显示与 VPN Builder 网关同源的接口地址（优先 IPv4，其次 IPv6），缺失时地址、网卡与 Badge 统一显示 `--`；仅 Tailscale 运行时地址改显示本机 Tailscale IP，Badge 标注 `Tailscale`，接口仍展示实际系统网卡；接口分类由平台层随地址一并发布。
