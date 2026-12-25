# Android VPN 运行时设计

Mishka 以 [ClashMetaForAndroid](https://github.com/MetaCubeX/ClashMetaForAndroid) 为 Android VPN 实现参考，以 [MetaCubeX/mihomo](https://github.com/MetaCubeX/mihomo) 为转发核心。TUN 接入、出站 socket `protect`、连接 UID 查询和物理网络 DNS 同步分别对照 CMFA 的 [TunModule](https://github.com/MetaCubeX/ClashMetaForAndroid/blob/main/service/src/main/java/com/github/kr328/clash/service/clash/module/TunModule.kt) 与 [NetworkObserveModule](https://github.com/MetaCubeX/ClashMetaForAndroid/blob/main/service/src/main/java/com/github/kr328/clash/service/clash/module/NetworkObserveModule.kt)。

## 1. VPN 会话与生命周期

- **统一调度与串行命令队列**：`ProxyServiceController` 统一承接界面、快捷磁贴、自动化入口与开机恢复；`MishkaTunService` 在单一命令队列内串行处理启动、停止、配置重载和系统撤销（`onRevoke`）。进行中的启动可被停止命令取消；停止与撤销始终高于排队中的被动重载；配置重载在旧会话排空后按最新持久设置重新解析目标会话，避免切换期间路由落到旧配置。
- **职责边界**：Android `VpnService.Builder` 拥有 TUN 地址、MTU、路由表、DNS 和分应用规则；原生层使用 Android 提供的 TUN 文件描述符副本。Go 侧负责连接转发、监听器与核心生命周期，经 JNI 回调应用侧执行出站 socket `protect` 与连接 UID 查询。
- **就绪发布与停机排空**：仅当 TUN、已启用的系统 HTTP 入口及本地控制 API 全部就绪后才发布 `Running`；停止时先排空当前原生会话、释放 JNI 回调与订阅版本目录，再解除会话屏障以允许下一次启动。
- **物理网络变化**：监听系统默认网络并同步物理 DNS、接口与网关信息；跨网络切换时主动关闭陈旧连接并触发托管 Tailscale 套接字重绑。
- **启动阶段进度**：首页启动与重启按钮实时展示内核初始化阶段（配置解析、Geo 下载与加载、规则应用、DNS、监听器以及代理集/规则集加载）。代理集与规则集展示完成计数，并附带当前仍在加载的项名；进度事件不依赖日志级别，在启动完成或取消后清空。

## 2. 配置合并、入站与测速

- **共用校验管线**：订阅导入与 VPN 启动共用配置编译与校验逻辑。读取订阅后先合并用户持久覆写（`override.user.json`），启动阶段再按优先级叠加 Wi‑Fi 策略的运行时模式；覆写文件损坏时记录日志并继续按基线校验。订阅必须包含有效代理节点或代理集，`clash-for-android.ui-subtitle-pattern` 须为合法正则；未显式开启 DNS 时自动应用 CMFA 风格的 Fake-IP、预设 DNS 与系统 DNS 兜底。
- **平台参数与控制 API**：Android 会话独立提供 TUN 参数，协议栈由用户设置决定（未设置默认为 `mips`，未知值回退 `system`）。本地控制 API 固定绑定回环地址，访问密钥按「用户设置 > 订阅配置 > 会话随机值」顺序选取。
- **入站与 DNS 监听**：
  - 本地 HTTP、SOCKS 及 mixed-port 沿用合并配置。
  - 启用 DNS 时保留合并后的 `dns.listen`，监听器随 VPN 会话启停，节点域名解析可指向该本地监听地址。
  - 导入与启动均过滤 `listeners` 中的 `tun`、`tproxy`、`redir`；其余命名入站、`tunnels` 及 `ss-config`、`vmess-config`、`tuic-server` 沿用合并配置。未指定监听地址时仅绑定回环；绑定非回环地址必须在应用设置中显式开启「允许局域网」。
  - 本地控制 API、系统 HTTP 入口与常规代理端口优先占用端口；订阅入站绑定失败时记录入口名并回收其已占用的端口。停止会话时同步关闭已接收但尚未完成握手的入站连接。
- **代理测速与选路恢复**：
  - 代理组手动测速复用组内 provider 的健康检查，可等待进行中的自动检查并沿用各 provider 的测速配置；代理页展示内核测速历史，测速期间不改动组的固定选择。
  - 代理集就绪后先恢复当前订阅保存的代理组选择，再开放规则转发。主页首轮测速按目标站点等待命中自动择优组的可用节点，经 mixed-port 或 HTTP 代理端口按真实规则拨测；两种入口均关闭时降级为 `GLOBAL` 组拨测，并在界面标注「未走规则」。

## 3. 托管 Tailscale 组网

- **总开关与页面入口**：「设置 → 通用」提供 Tailscale 总开关（默认关闭）。关闭时隐藏底栏「组网」页（副标题 `Tailscale`）、内核不载入 Tailscale，并立即停用当前托管会话（独立会话停止 VPN，共存会话重建为仅订阅）。总开关与「组网」页内的连接开关相互独立，断开连接不会隐藏页面。
- **连接、设备与权限**：在「组网」页管理连接与浏览器登录，右上角进入设置页配置授权密钥、主机名、自建控制服务器与路由。主页反映 VPN 运行状态，「组网」页展示 tailnet 连接状态与实时可见设备；点击设备可复制地址或发起 TSMP 连通性测试（在线标记不代表本机一定可达）。Android 17 可在设置页授予本地网络权限，以直连局域网内节点或自建控制服务器。
- **身份存储与退出登录**：Tailscale 状态目录独立于订阅沙箱，断开连接保留身份与配置（独立会话停止 VPN，共存会话重建为仅订阅）。本机存在已保存身份时，设置页展示「退出登录」（断开后仍可用），执行后清除本机状态目录与已保存的授权密钥，保留订阅及其他配置；旧设备记录需在原 tailnet 后台清理。应用备份仅导出常规 Tailscale 偏好（含显式默认值），身份文件与授权密钥保留在原设备。
- **独立模式与出口节点**：无可用订阅或开启「仅使用 Tailscale」时，默认仅 tailnet 地址与已启用的家庭子网走 VPN，其余流量直连系统网络。配置出口节点后：
  - 仅在**从未完成注册的身份**首次进入 `NeedsLogin` 时放行浏览器直连登录；
  - 登录完成后，公网流量与普通 DNS 统一经已生效出口转发，出口不可用时不回退直连；
  - **已注册节点**重启后若因密钥过期或撤销再次进入 `NeedsLogin`，同样保持 fail-closed（`RejectDrop`），禁止回退直连。
- **共存模式、子网与 MagicDNS**：与订阅共存时，tailnet 地址、已配置家庭子网与 MagicDNS 域名优先走托管 Tailscale，其余流量继续遵循订阅模式。家庭子网需先在 tailnet 管理端批准路由设备通告的网段，再在 Mishka 中填入 CIDR；已配置子网可穿过「绕过私有网络」，但仍受分应用规则约束。访问节点可使用 tailnet IP 或完整 MagicDNS 域名（自建控制服务器需填写对应 MagicDNS 后缀）；托管域名的 AAAA 解析按域名作用域独立放行，不改写订阅自身的 DNS IPv6 策略。

## 4. 订阅校验与 Geo 数据

- **双进程隔离**：主进程承载 VPN 转发，`ProfileProcessingService` 在私有 `:profiles` 进程执行订阅下载与完整配置校验。两个进程加载同一份原生共享库，各自维护独立的 Go 配置与 `age` 解密密钥，导入操作不得覆写运行中核心的目录、缓存或密钥。
- **经运行中内核代理更新**：开启「通过代理更新」且 VPN 处于 `Running` 时，订阅 YAML 下载、远程 provider 预拉取以及校验缺失的 Geo 数据均经运行中内核的内部出站按当前模式与规则拨号，不依赖 mixed-port 或系统 HTTP 入口，并复用会话的自定义信任证书。内部通道不可用时不影响 VPN 启动与纯本地校验，仅在实际需要拨号时报错且不降级直连；未运行或关闭开关时直连。
- **并发与发布语义**：下载与校验在暂存目录执行，`ProfileProcessor` 通过进程级 `processLock` 串行编排，文件换入与 Room 持久化由 `profileLock` 保护。VPN 启动仅获取 `profileLock` 读取已发布版本，不阻塞正在进行的下载。会话使用独立版本目录，新版本在下一次启动时生效；导入失败或取消保留原订阅。删除订阅先提交 Room 事务再删目录，启动清理负责回收残留孤儿目录。
- **自动更新间隔**：支持 15 分钟至 30 天。首次导入 URL 订阅且未指定间隔（0 或留空）时，可采用 `Profile-Update-Interval` 响应头的小时数（超过 30 天则忽略）；编辑与后续刷新不以响应头覆盖用户已设定的间隔。
- **延迟加载的 Provider 与规则集**：声明 `proxy` 的 HTTP provider 在 VPN 核心出站就绪后加载，显式 provider 路径绑定 URL 指纹并在来源变更时重新拉取。远程规则集无缓存且拉取失败时允许先完成导入、由 VPN 启动时重试；若启动阶段仍无法初始化且无内联兜底，则中止启动并报告规则集名称，不开启转发；内容非法、超限或落盘失败仍直接视为校验失败。
- **GeoSite 与预置规则包**：导入与 VPN 启动共享本地 GeoSite 数据库，优先使用 APK 预置或已更新副本，仅在缺失或损坏时按 `geox-url.geosite` 下载，启用自动更新时同样刷新该共享副本；其余校验阶段下载的 Geo 文件随订阅版本保留以支持离线启动。规则集声明 `path-in-bundle` 且无可用缓存时，优先读取共享预置规则包；包不存在、缺少指定条目或条目不可用时回退其常规加载路径，主动刷新缓存不受影响。

## 5. 变更验证基线

- **数据面变更**（TUN、DNS、选路或拨号路径）：必须通过**另一应用**经 Android 分配的 TUN 实际验证 TCP、UDP 与 DNS，覆盖受影响的协议栈、地址族及分应用模式；核心自拨测速不足以证明 TUN 转发可用。
- **会话与订阅发布变更**：验证启动中取消/停止、配置重载与重启、以及更新已有订阅期间启动 VPN。
- **网络监听与托管 Tailscale 变更**：验证 Wi‑Fi 与蜂窝切换后的连接恢复；涉及出口节点时额外验证出口停机与已注册节点重认证时的 fail-closed 行为。
