<div align="center">

# Mishka

**基于 [miuix](https://github.com/miuix-kotlin-multiplatform/miuix) 与 [mihomo](https://github.com/MetaCubeX/mihomo) 的 Android VPN 客户端**

[![Kotlin](https://img.shields.io/badge/Kotlin-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![minSdk](https://img.shields.io/badge/minSdk-31-3DDC84?logo=android&logoColor=white)](#)
[![License](https://img.shields.io/badge/License-GPL--3.0-blue)](LICENSE)

</div>

---

## 简介

Mishka 是一款面向 Android 的 VPN 代理与组网客户端。转发核心基于官方 [mihomo](https://github.com/MetaCubeX/mihomo)，界面使用 [miuix](https://github.com/miuix-kotlin-multiplatform/miuix) 与 Jetpack Compose 构建，数据与网络层使用 Room、Ktor 与 Koin。

## 主要特性

### VPN 与代理内核

- **内置 mihomo 核心**：以 Android `VpnService` 托管 TUN 会话，支持 `mips` / `mixed` / `gvisor` / `system` 栈、IPv4/IPv6、系统 HTTP 代理、按应用包名匹配规则以及本地 DNS 监听。
- **分应用代理**：支持允许名单与绕过名单模式，始终排除 Mishka 自身流量。
- **物理网络与系统 DNS 同步**：随网络切换实时更新系统 DNS，跨网络切换时自动清理陈旧连接。

### Tailscale 组网

- **按需启用**：在「设置 → 通用」开启总开关（默认关闭）后显示「组网」页，支持**独立运行**（无订阅或开启「仅使用 Tailscale」）或**与订阅代理共存**。
- **私网访问与出口节点**：支持 tailnet 设备访问、MagicDNS（含自定义后缀）、已批准的家庭子网路由、实时设备列表与 TSMP 连通性测试；独立模式下支持指定出口节点，登录完成后及重启重认证场景均保持 fail-closed，出口不可用时不回退直连。
- **本机身份隔离**：登录身份与授权密钥独立保存于本机并支持在设置页随时退出登录，应用备份仅同步常规组网配置。

### 订阅与配置管理

- **多入口导入**：支持链接、`clash://` / `clashmeta://` 深链、本地文件与扫码导入；校验过程可取消，失败或取消保留原订阅。
- **隔离校验与版本化存储**：下载与解析在独立 `:profiles` 进程完成，已发布订阅按独立版本目录隔离；「通过代理更新」时复用运行中内核的内部出站，不依赖 mixed-port。
- **age 加密订阅**：每份订阅使用独立密钥，磁盘原样保留密文，运行时在内存中解密并解析，内置密钥生成。
- **灵活更新与编辑**：支持每订阅自定义 `User-Agent`、定时自动更新与批量刷新；内置基于 [scripta](https://github.com/YuKongA/scripta) 的 YAML 配置编辑器。

### 可观测性与日常体验

- **运行观测**：主页提供实时网速图、按规则延迟测速、本机/Tailscale 地址及进程资源占用；内置活跃连接、实时日志、DNS 查询与外部资源（Provider）管理。
- **场景适配**：动态流量通知与快捷设置磁贴一键启停；Wi‑Fi 自动策略支持在匹配 SSID 时自动停止服务或切为 Direct 模式（不误重启仅 Tailscale 会话）；支持开机自启与隐藏最近任务卡片。
- **备份与恢复**：支持 WebDAV 与本地（SAF）流式导出和原子恢复，涵盖订阅、覆写与常规偏好。
- **界面与多语言**：支持宽屏自适应侧栏、玻璃模糊效果、深浅色主题与 Monet 动态取色；提供简体中文、繁體中文、English 与 Русский。

## 自动化与系统集成

### 外部 Intent 控制

Tasker、快捷方式与 `adb` 等外部工具可通过 `ExternalControlActivity` 启停会话，跳板使用无转场透明窗口，不会将主界面带到前台。

- **默认关闭**：需在「设置 → 自动化」开启「允许外部应用控制」，关闭时所有外部 intent 一律静默返回 `RESULT_CANCELED`；磁贴、通知等用户主动入口不受此开关限制。
- **支持的 Action**：
  - `top.yukonga.mishka.action.START_PROXY`
  - `top.yukonga.mishka.action.STOP_PROXY`
  - `top.yukonga.mishka.action.TOGGLE_PROXY`
  - `top.yukonga.mishka.action.RESTART_PROXY`（仅在会话运行中生效；未运行时仅提示，不触发启动）

```bash
adb shell am start -a top.yukonga.mishka.action.TOGGLE_PROXY \
    -n top.yukonga.mishka/.ExternalControlActivity
```

运行状态判定、VPN 授权与会话选择（含独立 Tailscale 模式）均与界面按钮保持一致。

### Android AppFunctions（Android 16+）

在 Android 16（API 36）及以上系统提供 AppFunctions 集成，同样**默认关闭**，需在「设置 → 自动化」启用。开启后可向系统代理暴露启停控制、路由模式、分应用配置、代理组/订阅管理以及连接、日志与 DNS 诊断接口。

## 设计文档

- [Android VPN 与 Tailscale 运行时设计](docs/vpn-runtime.md)
- [Mishka UI 规范](docs/ui-guidelines.md)

## 构建

### 环境要求

- JDK 21
- Android SDK 与 NDK（含 clang），SDK 版本见 `build-logic/src/main/kotlin/ProjectConfig.kt`
- Go，版本见 `app/src/main/native/mishka_core/go.mod`
- Python 3（运行 `overlay.py` 生成 Go 构建 overlay）
- Git（submodule 与版本号计算）及 `patch`（应用 mihomo 构建补丁）

### 构建步骤

```bash
# 1. 克隆仓库
git clone https://github.com/YuKongA/Mishka.git
cd Mishka

# 2. 初始化 mihomo 与 scripta 子模块
git submodule update --init --recursive

# 3. 首次构建前下载预置 Geo 数据（写入 app/src/main/assets）
./gradlew :app:downloadGeoFiles

# 4. 构建 APK（自动按 ABI 交叉编译 Go 共享库并触发 CMake JNI 链接）
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease

# 5. 仅修改 Kotlin 时跳过 Go 编译（秒级验证）
./gradlew :app:compileDebugKotlin -x buildMihomo
```

> `mihomo` 通过 git submodule 固定至 [MetaCubeX/mihomo](https://github.com/MetaCubeX/mihomo) 的指定提交，并在构建期通过 `app/src/main/native/mishka_core/overlay/` 以 `-overlay` 方式应用补丁。Gradle 面向 `arm64-v8a`、`armeabi-v7a`、`x86_64` 与 `x86` 生成分 ABI APK。

## 致谢

- [mihomo](https://github.com/MetaCubeX/mihomo) —— 代理与网络核心
- [miuix](https://github.com/miuix-kotlin-multiplatform/miuix) —— UI 组件库
- [ClashMetaForAndroid](https://github.com/MetaCubeX/ClashMetaForAndroid) —— Android VPN 实现参考
- [scripta](https://github.com/YuKongA/scripta) —— 内置代码编辑器

## 许可证

本项目基于 [GPL-3.0](LICENSE) 许可证开源，与核心 [mihomo](https://github.com/MetaCubeX/mihomo) 保持一致。
