# Android VPN 运行时

Mishka 以 [ClashMetaForAndroid](https://github.com/MetaCubeX/ClashMetaForAndroid) 为 Android VPN 的主要实现参考，以 [MetaCubeX/mihomo](https://github.com/MetaCubeX/mihomo) 为内核上游。TUN 接入、出站 socket `protect`、连接 UID 查询和物理网络 DNS 同步分别对照 CMFA 的 [TunModule](https://github.com/MetaCubeX/ClashMetaForAndroid/blob/main/service/src/main/java/com/github/kr328/clash/service/clash/module/TunModule.kt) 和 [NetworkObserveModule](https://github.com/MetaCubeX/ClashMetaForAndroid/blob/main/service/src/main/java/com/github/kr328/clash/service/clash/module/NetworkObserveModule.kt)。

## VPN 会话

- `ProxyServiceController` 统一处理 UI、磁贴、自动化和开机入口。`MishkaTunService` 串行处理启停、重启和系统撤销，启动任务可被停止命令取消。
- Android `VpnService.Builder` 管 TUN 地址、MTU、路由、DNS 和分应用名单。原生 TUN 使用 Android 提供的 fd 副本。Go 管转发、监听器和连接，通过 JNI 回调应用执行 `protect` 和 UID 查询。
- TUN、已启用的系统 HTTP 入口和本地控制 API 就绪后才发布 `Running`。停机排空当前会话后释放回调和订阅目录，再允许下一次启动。物理网络切换更新系统 DNS，跨网络切换会关闭旧连接。
- 首页启动和重启按钮显示内核当前阶段，包括解析配置、GEO 下载与加载、规则应用、DNS、监听器以及代理集和规则集初始化。代理集和规则集按完成数显示，有名称时对应仍在初始化的项。不依赖日志级别；启动结束或取消后清除进度。
- 导入与启动共用配置校验。读取订阅并合并持久覆写，启动时再应用 Wi-Fi 策略的会话模式。覆写解码失败时记日志并继续校验。配置必须包含代理节点或代理集，`clash-for-android.ui-subtitle-pattern` 必须是有效正则。DNS 未启用时采用 CMFA 的 Fake-IP、预设 DNS 和系统 DNS。
- Android 会话独立提供 TUN 参数，栈由用户设置控制，未设置用 `mips`，未知值回退到 `system`。控制 API 由应用绑定到回环地址，密钥依次采用用户设置、订阅值和会话随机值。
- 本地 HTTP、SOCKS 和 mixed-port 沿用合并后的配置。
- 启用 DNS 时保留合并后的 `dns.listen`。监听随 VPN 会话启动和关闭，节点解析可使用配置中指向该监听的本地 DNS 地址。
- 导入和启动都过滤 `listeners` 中的 `tun`、`tproxy`、`redir`。其余命名入站、`tunnels` 和 `ss-config`、`vmess-config`、`tuic-server` 沿用合并后的配置。省略监听地址时仅绑定回环地址。要绑定非回环地址，必须在应用设置中显式开启「允许局域网」。
- 本地控制 API、系统 HTTP 入口和常规代理端口优先占用端口。订阅入站绑定失败时记录入口名称并释放它已占用的端口。停止 VPN 会关闭已接收且尚未完成握手的入站连接。
- 代理组手动测速使用组内 provider 的健康检查，可等待正在运行的自动检查，并沿用各 provider 的测速配置。代理页读内核的测速历史，测速期间保留组的固定选择。
- 代理集载入后，内核恢复当前订阅保存的代理组选择，再允许规则转发。主页首轮按站点等待规则命中的自动择优组出现可用节点，经 mixed-port 或 HTTP 代理端口按规则测速。两种入口均关闭时使用 GLOBAL 组拨测，并标明未经规则。

## Tailscale

- 在「Tailscale」标签页连接和登录，点击右上角设置可填写授权密钥或调整路由。主页显示 VPN 是否运行，Tailscale 页显示 tailnet 连接状态和当前可见的设备。点击设备即可复制地址或测试连通性；在线状态不代表设备一定能从本机访问。
- 「设置 → 通用」的 Tailscale 总开关默认关闭；关闭时不显示 Tailscale 底栏页，内核配置不载入 Tailscale，正在使用 Tailscale 的会话会立即停用（独立会话停止 VPN，共存会话重建为仅订阅）。总开关与 Tailscale 页内的连接开关相互独立，断开连接不会隐藏页面。
- 在 Tailscale 页断开会保留登录身份和配置；仅 Tailscale 会话会停止 VPN，共存时 VPN 会重建为仅订阅代理。Android 17 可在 Tailscale 设置页授予本地网络权限，以直连局域网设备或自建控制服务器。应用备份包含普通设置，身份文件和授权密钥保留在原设备。
- 本机有已保存的身份时，Tailscale 设置页提供「退出登录」，断开后仍可使用。退出会清除本机身份和已保存的身份验证密钥，保留订阅和其余设置。下次连接可用另一个账号登录；旧设备记录可在原 tailnet 的管理后台移除。
- 没有订阅或开启「仅使用 Tailscale」时，默认只有 tailnet 地址和启用的家庭子网走 VPN，普通流量使用系统网络。指定出口节点后，首次登录期间浏览器可直连；登录完成后，公网流量和普通 DNS 走已生效的出口。出口不可用时不回退直连。
- 与订阅一起使用时，tailnet 地址、已配置的家庭子网和 MagicDNS 域名优先走 Tailscale，其余流量继续使用订阅当前的模式。配置的家庭子网会穿过「绕过私有网络」，但仍遵循分应用设置。
- 通过子网访问 NAS 时，先在 tailnet 中批准路由设备发布的网段，再在 Mishka 填入该 CIDR。访问设备时可用 tailnet IP 或完整的 MagicDNS 域名。自建控制服务器需填写自己的 MagicDNS 后缀。

## 订阅与 Geo 数据

- VPN 在主进程转发，`ProfileProcessingService` 在私有 `:profiles` 进程下载并校验订阅。两者共用打包的原生库，各自持有 Go 配置和 age 密钥。
- 「通过代理更新」开启且 VPN 正在运行时，订阅 YAML、远程 provider 预下载及校验期间缺失的 Geo 数据都交给运行中内核按当前模式和规则拨号，不依赖 mixed-port 或系统 HTTP 入口。HTTPS 使用该会话的自定义信任证书。内部通道不可用不影响 VPN 启动或纯本地校验；需要拨号时才报错，不改走直连。没有运行会话或关闭开关时直连。
- 下载和校验使用暂存目录。`ProfileProcessor` 持 `processLock` 串行处理订阅，文件和 Room 发布由 `profileLock` 保护。VPN 只取 `profileLock` 获取已发布版本，下载期间可以启动已有订阅。
- 自动更新间隔支持 15 分钟至 30 天。首次导入 URL 订阅时，间隔填 0 或留空可采用 `Profile-Update-Interval` 响应头给出的小时数；超过 30 天则忽略该响应头。编辑与刷新不采用响应头覆盖已设置的间隔。
- 会话使用独立的订阅版本目录，支持在下一次启动时启用更新后的配置。导入失败或取消保留原订阅。
- 声明 `proxy` 的 HTTP provider 由 VPN 内核在出站就绪后加载。显式 provider 路径绑定到 URL 指纹，来源改变后重新获取内容。
- 远程规则集没有缓存且 HTTP 获取失败时，订阅仍可导入；VPN 启动时重试。规则集无法初始化且没有可用的内联兜底时，启动失败并提示规则集名称，不启用转发。内容非法、超出大小限制或本地写入失败仍是校验错误。
- 删除订阅先提交 Room 事务，再清理文件。启动清理会回收剩余的孤儿目录。
- 导入与 VPN 启动共用本地 GeoSite 库，优先使用 APK 预置或已经更新的数据库。只有库缺失或损坏才按 `geox-url.geosite` 下载；启用自动更新后也用该地址刷新这份共用库。其他校验下载的 Geo 数据随订阅版本保留，可供离线启动使用。
- 规则集声明 `path-in-bundle` 且没有可用缓存时，导入与 VPN 启动优先使用共用的预置规则包。规则包不存在、缺少指定条目或条目不可用时，仍按规则集的配置加载。主动刷新已有缓存的规则集不受影响。

## 验证

- 改 TUN、DNS 或拨号路径时，用另一应用通过 Android VPN 验证 TCP、UDP 和 DNS。覆盖受影响的协议栈、地址族和分应用设置。
- 改会话或订阅发布时，验证启动中停止、重启，以及更新已有订阅期间启动 VPN。改网络观察时，验证 Wi-Fi 与蜂窝切换后流量恢复。
