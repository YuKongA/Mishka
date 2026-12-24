# Mishka UI 规范

改 `ui/` 前先读本文件。

## 页面与导航

- 使用 miuix 组件和 `AppSymbols` 提供的 `28.dp` 符号图标。主页状态水印使用已有矢量路径。返回和顶栏操作复用 `BackNavigationIcon`、`TopBarIconButton`。玻璃菜单在按钮和图标分别挂 `.glassPopupAnchor` 和 `.glassPopupAnchorContent`，通过 `TopLayer` 展示。分段标签用 `GlassSegmentedTabRow`，玻璃下拉用 `GlassDropdownPreference`。
- 自定义纯色背景用 `squircleBackground`，需要裁剪的图片用 `squircleClip`，交互面用 `squircleSurface` 裁住涟漪，条件可点击的背景在无交互时用 `squircleBackground`。
- 页面使用 `Scaffold`、`BlurredBar` 内的 `AdaptiveTopAppBar` 和 `LazyColumn`。列表接入 `scrollEndHaptic`、`overScrollVertical` 和顶栏 nested scroll。页首是卡片或表单时留 `12.dp`，有 `SmallTitle` 或 `RestartRequiredHint` 时沿用组件间距。二级页用末尾的 `24.dp` 间距和导航栏 inset，主 Tab 将外层底栏间距传给列表的 `contentPadding`。
- 主页面和每个二级页各自采样背景。启用模糊时顶栏用透明色，其他情况用 `surface`。根列表的 `layerBackdrop` 放在 `fillMaxSize()` 后、`horizontalCutoutPadding()` 前，保证横向缺口和侧栏缩进前已采样全宽。页面浮层通过 `PageBackdropBox` 或顶层宿主采样，采样层须排除浮层自身。About 顶栏与正文分别避让，顶栏的 `horizontalCutoutPadding` 使用 `applySidebarInset = false`，侧栏缩进由 `AdaptiveTopAppBar` 自行应用。
- 以未缩放的容器宽度判定宽屏，达到 `600.dp` 使用 `GlassNavigationRail`。侧栏保留在 `NavDisplay` 外层，背景与内容保留全宽布局。进入二级页时清除侧栏选中态，从二级页切 Tab 时先立即返回主页面。折叠胶囊和展开态的顶栏避让由 `AdaptiveTopAppBar` 处理。
- 窄屏使用 `GlassNavigationBar` 或 `IosLiquidGlassNavigationBar`，显示图标和文字。
- 搜索使用 `GlassSearchOverlay` 和 `rememberGlassSearchBarAlpha`。`Scaffold` 用 `graphicsLayer` 应用透明度，搜索展开时清除其语义。`glassSearchBarTransition` 接到 `AdaptiveTopAppBar.contentModifier`。搜索层与结果列表都用 `horizontalCutoutPadding()`。结果列表以延迟计算的 `PaddingValues` 避让搜索框和顶栏，列表状态上提供顶栏取滚动偏移，查询变化时回顶。

## 列表与浮层

- 卡片水平间距和组间底距为 `12.dp`，表单直接应用相同间距。多行交互卡片用 `groupedCardItems`，每行独立惰性组合。`CardSegment` 的圆角端裁住涟漪，直角段保留 `seamBleed`。通用分组卡片默认无动画，需要位移动画的页面在各行启用。静态文本卡片和 About 视差卡片保留单个 `Card`。About 内容使用视口高度作为最小高度，超出部分仍可滚动。
- 编辑弹窗用 `GlassDialog` 和 `GlassTextField`，按钮顺序为「不修改、取消、确认」。长内容限高后独立滚动，按钮固定在底部。选项列表采用全宽涟漪，入口通过 `holdDownState` 保持按压样式，关闭时复位。玻璃浮层内用 `GlassCard`。单选控件置于行尾，点击当前项直接关闭，回调用 `rememberUpdatedState` 读取。
- `GlassBottomSheet` 的根内容使用 `sheetContentSafePadding()` 消费 `systemBars`（含小窗标题栏）与 `displayCutout` 的底部。键盘与水平边距由宿主管理。内容高度随数据变化时用 `sheetHeightTransition()`。
- 下拉刷新偏移计入列表首项的顶部间距，列表仍自行负责布局留白。分应用标题的已选数和总数来自同一个展示集合，隐藏系统应用时保留其选中状态。

## 状态与绘制

- 屏幕使用 `collectAsStateWithLifecycle()`。UI 状态用真实不可变的 `@Immutable` 模型传递，集合在生产端使用 `ImmutableList`、`ImmutableMap` 或 `PersistentSet`。屏幕颜色取 `MiuixTheme.colorScheme` 或 `StatusColors`。
- 滚动偏移和动画进度以 `State` 或 lambda 传到测量或绘制阶段。离散档位可在组合阶段读。持续背景动画通过绘制时的 `alpha()` 以及协程中的 `snapshotFlow` 在不可见时暂停。派生状态用 `computedStateOf`，条件显隐用 `CapturedAnimatedVisibility`。输入框用 `TextFieldState`，以编辑对象 ID 为 `key` 重置，单行与长度限制沿用 `TextFieldLineLimits.SingleLine` 和 `maxLengthReject`。无捕获的 `InputTransformation` 提取到文件顶层。
- `ProxyScreen` 在列表外按 `groups` 和排序选项缓存节点分块，单双列共用 `chunked(2)` 与行 key，行内 `Layout` 在测量时读取进度并连续插值。节点名保留跑马灯。组头底角跟随目标展开态，网络图标与占位均为 `32.dp`。
- 展开状态由屏幕持有。收起时保留行至动画完成，按行高从末行向上裁剪，内容按原高度测量，底距随行高收起。组头和节点的 `animateItem(placementSpec = null)` 保留淡入淡出，由行高动画负责连续位移。反复切换时取消上一轮动画，接手的动画负责清理行状态。恢复展开记录时按全高显示。
- 首页流量图以 `TrafficHistory.seq` 为动画 key 和绝对目标，滚动进度与纵轴范围在绘制时读取。`1100ms` 动画跨过采样周期，横轴步长以 `capacity - 2` 为分母，保持左边缘连续。速度卡与用量条复用 `HomeShared.kt` 的水印常量，绘制层用 `matchParentSize()` 并裁到边界，卡片仍由正文决定高度。
- 首页默认显示与 VPN Builder 网关同源的接口地址，优先 IPv4，其次 IPv6；接口或地址缺失时地址、网卡和 Badge 显示 `--`。仅使用 Tailscale 时地址改显示本机 Tailscale IP，Badge 标 `Tailscale`，接口仍为实际系统接口。接口分类由平台一起发布。
