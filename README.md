# InPalm

> **Control stays in your palm.**

把 Android 平板或手机变成 Windows 电脑的**低延迟远程控制器**与**无线扩展副屏**，在同一套界面里完成设备配对、桌面操控、无线副屏扩展与双向文件传输。

InPalm turns your Android tablet or phone into a low-latency Windows remote desktop and wireless extended display, with unified file transfer and manual clipboard sync.

[核心功能](#核心功能) · [界面预览](#界面预览) · [快速上手](#快速上手) · [工程结构](#工程结构) · [从源码构建](#从源码构建) · [后续优化与限制](#后续优化与限制) · [安全与许可](#安全与许可)

---

## 核心功能

- **远程控制与无线副屏双模式**：一键操控 Windows 主桌面，或将 Android 平板/手机直接作为 Windows 无线扩展副屏；支持在控流期间动态切换分辨率、刷新率、横竖屏方向，以及最高 `400%` 的局部画面放大与触控隔离微调。
- **为触控与键鼠重构的控制面板**：远控界面内置右侧悬浮磨砂控制面板，高频快捷键（`Alt+Tab`、`Win+Tab`、复制粘贴、任务管理器）一键触发；支持桌面兼容触控、原生多点触控与触控板鼠标模式；次级设置采用面板内联手风琴展开或 `‹ 返回` 子页呈现，并可查看全链路毫秒级首帧连接诊断。
- **双向跨端文件直连**：电脑端按设备粒度与目录授予读写或删除权限，控制端可直接浏览电脑磁盘目录、断点拉取或上传文件，传输记录清理不误删源文件。
- **把隐私与隔离当成默认底线**：首次绑定采用 `局域网 / USB IP + 6 位动态短码`（3 分钟有效）与双端校验码核对；支持开启 **远控隐私保护**（远控期间自动遮蔽主机物理显示器、`Ctrl+Alt+F12` 紧急恢复）、**退出自动锁屏** 以及独立 Windows 服务 ACL 隔离，并支持手动同步双端文本 / HTML / PNG 剪贴板（单次上限 `1 MiB`）。
- **双端统一极光磨砂视觉**：Windows（WPF）与 Android 采用一致的深色/浅色极光渲染与玻璃磨砂设计语言，平板横屏采用居中悬浮胶囊侧栏，竖屏自适应底部悬浮胶囊栏，桌面端支持鼠标随动流光与自定义极光调色。

---

## 界面预览

### 1. 远控实时桌面与悬浮控制面板

在桌面远控画面中，右侧悬浮毛玻璃面板提供高频快捷键、输入模式与画面控制；点击细分项可直接在面板内部展开或进入子页切换 `1280 × 800`、`1920 × 1200`、`2560 × 1600 @ 90 FPS` 分辨率，并可排查首帧链路各阶段耗时。

<p align="center">
  <img src="docs/images/tablet-stream-panel.png" alt="Android 平板远控实时桌面与悬浮磨砂控制面板" width="88%">
</p>

<table align="center">
  <tr>
    <td align="center" width="50%">
      <img src="docs/images/tablet-stream-resolution.png" alt="远控面板内联分辨率与帧率切换子页" width="100%">
      <br>
      <sub><b>面板内联 · 实时分辨率与帧率切换</b></sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/images/tablet-stream-diagnostics.png" alt="远控面板内联全链路首帧诊断子页" width="100%">
      <br>
      <sub><b>面板内联 · 全链路毫秒级首帧耗时诊断</b></sub>
    </td>
  </tr>
</table>

### 2. Android 平板双主题与横竖屏自适应

横屏时导航收拢在左侧居中悬浮胶囊栏，竖屏或单手握持时切换为底部居中悬浮导航栏；浅色与深色极光主题保持双端一致。

<table align="center">
  <tr>
    <td align="center" width="50%">
      <img src="docs/images/tablet-home-dark.png" alt="Android 平板横屏深色极光主界面" width="100%">
      <br>
      <sub><b>横屏 · 深色极光与居中悬浮胶囊栏</b></sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/images/tablet-home-light.png" alt="Android 平板横屏浅色极光主界面" width="100%">
      <br>
      <sub><b>横屏 · 浅色极光与远程控制 / 用作副屏入口</b></sub>
    </td>
  </tr>
</table>

<p align="center">
  <img src="docs/images/tablet-home-portrait.png" alt="Android 平板竖屏底部悬浮导航栏" width="360">
  <br>
  <sub><b>竖屏自适应 · 底部居中悬浮导航栏</b></sub>
</p>

### 3. Windows 桌面控制台与极光定制

桌面端（WPF）管理本机服务状态、已绑定设备授权与外接副屏邀请，并提供实时极光取色板与闪烁/流动参数微调。

<table align="center">
  <tr>
    <td align="center" width="50%">
      <img src="docs/images/desktop-home-dark.jpg" alt="Windows 桌面端全部设备管理与鼠标随动流光" width="100%">
      <br>
      <sub><b>桌面端 · 设备状态集中管控与鼠标随动流光</b></sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/images/desktop-aurora-tuning.jpg" alt="Windows 桌面端极光玻璃美化实时调色与参数调节" width="100%">
      <br>
      <sub><b>桌面端 · 实时极光取色与浓淡/流动呼吸调节</b></sub>
    </td>
  </tr>
</table>

### 4. 双向文件共享与短码配对

<table align="center">
  <tr>
    <td align="center" width="50%">
      <img src="docs/images/desktop-files-dark.jpg" alt="Windows 桌面端跨端文件目录授权与发送队列" width="100%">
      <br>
      <sub><b>Windows 端 · 设备读写授权与文件发送</b></sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/images/tablet-files-dark.png" alt="Android 端直连浏览 Windows 电脑磁盘目录" width="100%">
      <br>
      <sub><b>Android 端 · 直连浏览电脑目录与传输任务</b></sub>
    </td>
  </tr>
</table>

<p align="center">
  <img src="docs/images/tablet-pairing-shortcode.png" alt="Android 端使用电脑 IPv4 与六位短码进行绑定" width="76%">
  <br>
  <sub><b>六位短码快速绑定 · 支持局域网 / USB 与异地连接入口</b></sub>
</p>

---

## 快速上手

1. **绑定设备**：在电脑端点击「`+ 绑定设备`」，在平板或手机端点击「`+ 添加电脑`」，填入对应网络的电脑 IPv4 地址与 **6 位短码**（3 分钟内有效），核对两端校验码后确认授权。
2. **开始控制或扩展副屏**：在移动端首页设备卡片直接选择「`远程控制`」或「`用作副屏`」；也可在桌面端主动邀请已授权设备接入副屏。
3. **跨端文件与网络扩展**：在电脑端设备权限中指定允许访问的目录并开启读取/写入权限，即可在移动端「`文件`」页直接存取；异地使用时需在两端选择同一组网通道并完成节点配置后验证连接。

更多日常操作、实体键盘系统键（辅助功能接管）、防休眠与隐私屏快捷键细节，见 [连接使用手册](docs/连接使用手册.md)。

---

## 工程结构

维护仓的 `dev_feature/streamhub` 是完整产品源码根目录。Windows UI 与 Android 资源已归并，构建和源码导出不再从 `dev_ui` 或旧候选包叠加文件。旧审阅记录中的路径仅用于追溯。

| 目录 | 职责说明 |
| --- | --- |
| `host/` | Windows WPF 桌面控制界面、极光光学渲染、托盘与设备交互入口，参见 [host 说明](host/README.md) |
| `service/` | Windows 后台守护服务（`StreamHubHost`）、引擎生命周期、副屏调度、隐私屏管控与 IPC 会话清理 |
| `installer/` | Windows 安装与卸载器，处理系统服务注册、权限配置与升级回滚边界 |
| `common/` | Windows 主程序与系统服务共用的数据契约、策略校验与版本定义 |
| `native/` | 基于定制版 `Sunshine` 的低延迟编码串流引擎构建配方与依赖锁，参见 [原生组件说明](native/README.md) |
| `client/` | Android（手机/平板）控制端工程（`artemis-src`）与预置组网模块（`network-core`），参见 [network-core 说明](client/network-core/README.md) |
| `tests/` | 覆盖主机策略、权限 ACL、桌面输入、会话清理、隐私屏与 UI 动效的隔离测试套件 |
| `docs/` | 界面规范、首帧测量基线、源码导出与安全审阅文档 |

---

## 从源码构建

### Windows

需要 **PowerShell 7** 与 **.NET 8 SDK**。以下命令可编译桌面端、系统服务与无载荷测试安装器（不会修改当前系统安装或启动后台服务）：

```powershell
dotnet build host/StreamHub.Host.csproj -c Release
dotnet build service/StreamHub.Service.csproj -c Release
dotnet build installer/StreamHub.Installer.csproj -c Release -p:PayloadMode=Uninstaller
```

若要打包包含定制版 `Sunshine`、组网工具与虚拟显示驱动的完整安装器，请参考 [电脑端构建脚本](scripts/构建电脑端.ps1)、[Sunshine 构建锁](native/Sunshine.build.json) 与 [UI 与构建维护规范](docs/ui-theme.md)。

### Android

需要 **JDK 21**、**Android SDK 36**、**NDK 27.0.12077973** 与仓库内自带 Gradle Wrapper：

```powershell
cd client/artemis-src
./gradlew.bat :app:assembleNonRoot_gameRelease
```

以上命令生成未签名的 Release 包；仓库不含维护者发布私钥，自签名 APK 无法直接覆盖作者签名安装。`16 KB` 内存页对齐要求与组网 AAR 来源见 [network-core 说明](client/network-core/README.md)。

---

## 后续优化与限制

当前源码基线为内部候选版本 **`0.8.48 / 190`**（Android 构建版本信息位于 `client/artemis-src/version.properties`），以下平台限制与待办事项持续推进中：

- **平台与网络覆盖**：现阶段仅维护 **Windows 10/11（被控端）** 与 **Android（控制端）**，暂无 iOS、macOS、Linux 或 Web 端版本；跨网直连及中继传输速率受限于自建通道及两端实际网络状况，局域网自动广播在开启 Wi-Fi AP 隔离时需手动填 IP 绑定。
- **后续评估**：国内异地连接内核替代方案、Headscale 自建部署和商业订阅方案不在本轮交付范围内。
- **Windows 代码签名与在线更新**：Windows 安装包目前尚未配备可信 Authenticode 代码签名（SignPath 接入材料已随仓库准备，详见 [CODE_SIGNING.md](CODE_SIGNING.md)），应用内自动更新与下载校验流程在签名就绪前保持关闭。
- **远程协助入口收口**：`远程协助` 相关底层源码仍在仓内保留，但正式用户界面入口与构建检验保持隐藏与隔离，暂不作为对外交付特性。
- **持续优化方向**：进一步压缩端到端冷连接首帧等待时间（验收口径见 [首帧验收规则](docs/首帧验收规则.md)），完善外接显示器热插拔及 Windows 多账户切换下的隐私屏接管体验，适配更多 Android 设备的外接键盘系统组合键行为。

---

## 安全与许可

- **持续检查**：仓库配置了 [Source checks](.github/workflows/source-checks.yml)（C# 编译与策略隔离验证）及 [Product CodeQL](.github/workflows/codeql.yml)（Windows C# 与 Android Java 静态分析）；完整扫描范围与未覆盖的原生二进制边界见 [源码托管与安全检查](docs/源码托管与安全检查.md)。
- **漏洞披露与反馈**：如发现潜在安全漏洞，请勿在公开 Issue 中披露可利用细节，请通过 [GitHub 私密漏洞举报](https://github.com/xDawn114/streamhub/security/advisories/new) 或 [SECURITY.md](SECURITY.md) 中列明的维护者邮箱联系；常规功能反馈与兼容问题欢迎提交 [Issue](https://github.com/xDawn114/streamhub/issues)（请附系统版本、连接方式、复现步骤并先去除个人隐私数据）。
- **来源与开源许可**：本项目在自有工程外整合了 `Sunshine`、`Artemis / Moonlight Android`、`Moonlight Qt`、`Tailscale` 与虚拟显示驱动。自有代码及修改部分由 Dawn（[@xDawn114](https://github.com/xDawn114)）以 **GPL-3.0-or-later** 许可协议开源，全文见 [LICENSE](LICENSE)；第三方组件著作权归原作者所有，详情见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 与 [PRIVACY.md](PRIVACY.md)。

> 公开源码通过独立导出工具过滤父仓库历史、设备运行时状态与测试报告后生成，导出机制见 [Export-ProductSource.ps1](scripts/Export-ProductSource.ps1) 与 [第三方依赖与构建追溯](docs/第三方依赖与构建追溯.md)。
