# Android VPN 运行时

Mishka 以 [ClashMetaForAndroid](https://github.com/MetaCubeX/ClashMetaForAndroid) 为 Android VPN 的主要实现参考，以 [MetaCubeX/mihomo](https://github.com/MetaCubeX/mihomo) 为内核上游。TUN 接入、出站 socket `protect`、连接 UID 查询和物理网络 DNS 同步分别对照 CMFA 的 [TunModule](https://github.com/MetaCubeX/ClashMetaForAndroid/blob/main/service/src/main/java/com/github/kr328/clash/service/clash/module/TunModule.kt) 和 [NetworkObserveModule](https://github.com/MetaCubeX/ClashMetaForAndroid/blob/main/service/src/main/java/com/github/kr328/clash/service/clash/module/NetworkObserveModule.kt)。

## VPN 会话

- `ProxyServiceController` 统一处理 UI、磁贴、自动化和开机入口。`MishkaTunService` 串行处理启停、重启和系统撤销，启动任务可被停止命令取消。
- Android `VpnService.Builder` 管 TUN 地址、MTU、路由、DNS 和分应用名单。原生 TUN 使用 Android 提供的 fd 副本。Go 管转发、监听器和连接，通过 JNI 回调应用执行 `protect` 和 UID 查询。
- TUN、已启用的系统 HTTP 入口和本地控制 API 就绪后才发布 `Running`。停机排空当前会话后释放回调和订阅目录，再允许下一次启动。物理网络切换更新系统 DNS，跨网络切换会关闭旧连接。
- 首页启动和重启按钮显示内核当前阶段，包括解析配置、GEO 下载与加载、规则应用、DNS、监听器以及代理集和规则集初始化。代理集和规则集按完成数显示，有名称时对应仍在初始化的项。不依赖日志级别；启动结束或取消后清除进度。
- 订阅配置经解密、全局覆写和 Android 平台约束后交给 mihomo。共用配置编译逻辑可对照 [CMFA 的配置加载](https://github.com/MetaCubeX/ClashMetaForAndroid/blob/main/core/src/main/golang/native/config/load.go)。Mishka 的宿主适配放在构建 overlay，子模块固定到官方源码。
- 本地 HTTP、SOCKS 和 mixed-port 沿用合并后的配置。
- 代理组手动测速使用组内 provider 的健康检查，可等待正在运行的自动检查，并沿用各 provider 的测速配置。代理页读内核的测速历史，测速期间保留组的固定选择。
- 代理集载入后，内核恢复当前订阅保存的代理组选择，再允许规则转发。主页首轮按站点等待规则命中的自动择优组出现可用节点，随后通过 mixed-port 从发出请求计时至收到响应头。关闭 mixed-port 时使用 GLOBAL 组拨测，并标明未经规则。

## 订阅与 Geo 数据

- VPN 在主进程转发，`ProfileProcessingService` 在私有 `:profiles` 进程下载并校验订阅。两者共用打包的原生库，各自持有 Go 配置和 age 密钥。
- 「通过代理更新」开启且 VPN 正在运行时，订阅 YAML、远程 provider 预下载及校验期间缺失的 Geo 数据都交给运行中内核按当前模式和规则拨号，不依赖 mixed-port 或系统 HTTP 入口。HTTPS 使用该会话的自定义信任证书。内部通道不可用不影响 VPN 启动或纯本地校验；需要拨号时才报错，不改走直连。没有运行会话或关闭开关时直连。
- 下载和校验使用暂存目录。`ProfileProcessor` 持 `processLock` 串行处理订阅，文件和 Room 发布由 `profileLock` 保护。VPN 只取 `profileLock` 获取已发布版本，下载期间可以启动已有订阅。
- 会话使用独立的订阅版本目录，支持在下一次启动时启用更新后的配置。导入失败或取消保留原订阅。
- 声明 `proxy` 的 HTTP provider 由 VPN 内核在出站就绪后加载。显式 provider 路径绑定到 URL 指纹，来源改变后重新获取内容。
- 远程规则集没有缓存且 HTTP 获取失败时，订阅仍可导入；VPN 启动时重试。规则集无法初始化且没有可用的内联兜底时，启动失败并提示规则集名称，不启用转发。内容非法、超出大小限制或本地写入失败仍是校验错误。
- 删除订阅先提交 Room 事务，再清理文件。启动清理会回收剩余的孤儿目录。
- 导入与 VPN 启动共用本地 GeoSite 库，优先使用 APK 预置或已经更新的数据库。只有库缺失或损坏才按 `geox-url.geosite` 下载；启用自动更新后也用该地址刷新这份共用库。其他校验下载的 Geo 数据随订阅版本保留，可供离线启动使用。

## 验证

- 改 TUN、DNS 或拨号路径时，用另一应用通过 Android VPN 验证 TCP、UDP 和 DNS。覆盖受影响的协议栈、地址族和分应用设置。
- 改会话或订阅发布时，验证启动中停止、重启，以及更新已有订阅期间启动 VPN。改网络观察时，验证 Wi-Fi 与蜂窝切换后流量恢复。
