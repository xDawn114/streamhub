# InPalm

**让电脑随身而行。**

我做 InPalm，是想让手边的 Android 手机和平板都能派上用场：出门用手机接着操作 Windows 桌面，在书桌前把平板当第二块屏幕，偶尔只想传张照片，也不用先打开远程桌面。

InPalm connects Android phones and tablets to a Windows PC for remote desktop, a wireless second screen, and two-way file and photo transfer.

> **0.8.50 / 192 试用版**（`internal`） · [下载 Windows 和 Android 安装包、核对 SHA-256](https://github.com/xDawn114/streamhub/releases/tag/v0.8.50-bin.192)
>
> 两端都请手动覆盖安装，无需先卸载。Windows 安装包未签名，请核对来源和 SHA-256；来源不明或哈希不符就停止安装。不要为此关闭系统安全防护。

[快速上手](#快速上手) · [远程桌面怎么操作](#远程桌面怎么操作) · [连接与限制](#连接与限制) · [外观](#外观) · [从源码构建](#从源码构建) · [隐私说明](PRIVACY.md) · [安全与许可](#安全与许可)

## 快速上手

在 Windows 10/11 电脑上安装电脑端，在 Android 手机或平板上安装 APK。第一次先让两台设备接入同一个能互访的局域网，也可以用 USB 网络共享。两种方式都不用注册账号。

1. 电脑点「+ 绑定设备」，保持窗口打开。
2. 手机或平板点「添加电脑」→「查找附近电脑」，选中自己的电脑，输入电脑显示的 **6 位短码**（3 分钟有效）。找不到时，点「手动方式」填写电脑的 IPv4 地址。
3. 点「核对校验码」。两边显示的校验码一致、设备也对得上，才在电脑点「允许绑定」。不一致就拒绝，重新生成短码。

绑定后，从手机或平板的设备卡上选一项：

| 想做什么 | 从哪里开始 |
| --- | --- |
| 操作电脑当前的桌面 | 点「远程桌面」。要输入文字，打开悬浮菜单 →「操控」→「中文输入」或「完整键盘」。 |
| 把平板当无线副屏 | 点「用作副屏」→「无线网络」。Windows 会尝试扩展桌面，连上后把窗口拖到副屏。也可以选「USB 网络共享」。 |
| 传文件或照片 | 点「文件与传图」。首次使用，在电脑「文件与传图」→「设备权限」点「选择接收目录并开启」，核对设备名称和权限。 |

**电脑发给手机**：在电脑「文件与传图」选择接收设备，一次拖入一个本地文件或图片，确认后发送。手机点「接收文件」，首次下载按提示选择保存文件夹。

**手机发给电脑**：在电脑为这台设备开启「允许上传文件」，再在手机的文件页点「发送文件」，选择照片或文件。单个文件上限为 2 GiB。

**手机浏览电脑文件**：在电脑开启「允许浏览与下载」，只添加需要共享的目录。获准访问文件的设备共用这份目录列表，「允许移到回收站」按设备单独设置。只想收照片时，不必开启浏览。

## 远程桌面怎么操作

- **操控**：用「屏幕触控」时，单指上下滑动滚动列表，按住再移动才是拖拽，长按后松开是右击。「手势触控」用双指缩放，单指移动放大后的画面，双指上下滑动滚动列表。「触控板」用单指移动指针，也可以打开悬浮鼠标。
- **快捷**：常用组合键在这里。想改常用按键，到 Android「设置」→「快捷栏」→「编辑快捷栏」。
- **协同与画面**：点「发图片」或「上传文件」加入后台传输队列。要反过来取文件，先在电脑前台的文件资源管理器中选中已共享目录里的普通文件（一次最多 64 个），再点「保存到本机」。在「最近传输」看进度。

想把文件放进电脑上的聊天草稿，先点好输入框再选文件。能否填入路径或附件取决于应用、焦点和授权；没填上时，从「最近传输」定位文件，再手动添加。**发送前请核对收件人和内容。** 有些网页在添加附件时就会上传文件，只想传到电脑时请用「文件与传图」。

## 连接与限制

- **添加电脑时只有地址输入框**：先核对两端版本。191 及更早的 Android 版需要填电脑地址；192 的「添加电脑」可查找附近电脑，在「手动方式」下可点「返回附近发现」。
- **退出与重开**：关闭电脑窗口会收起到托盘。「退出界面」保留后台服务；「完全退出」会中断当前连接和传输，并停止 InPalm 后台、串流和内置组网，不改变服务启动类型。再次打开时确认启动，或右键托盘选择「启动后台服务」。
- **找不到电脑**：手动填地址能跳过发现步骤，但两台设备仍要能互访。访客网络隔离时，可以换到同一可信网络，或打开 USB 网络共享；只插数据线不够。
- **异地连接**：先在本地完成绑定。Windows「设置」→「网络」和 Android「设置」→「账号与连接」选同一通道，按提示完成登录和 VPN 授权。可以用 Tailscale，已有兼容的 Headscale 服务也可以填自己的服务地址。项目不提供托管组网或中继。出门前换个网络试连一次，确认能看到桌面。
- **无线副屏**：依赖电脑端虚拟显示驱动。想从电脑发起，在 Android「设置」→「副屏」开启「接收电脑副屏请求」，再在电脑点「连接副屏」。可选分辨率和刷新率受驱动和设备能力限制。
- **本机屏幕**：开启「InPalm 隐私保护」后，远程桌面出画时才会尝试遮挡电脑画面，不遮挡 Windows 锁屏。可在电脑按 `Ctrl+Alt+F12` 恢复。离开电脑前，请实际确认屏幕状态。
- **更新**：Windows 暂未配置可信发布者，不能在应用内下载安装包。Android 会核对更新包的版本、哈希和应用签名，安装仍需系统确认。详见[签名说明](CODE_SIGNING.md)和[隐私说明](PRIVACY.md)。
- 本轮只面向 Windows 电脑和 Android 设备。仓库内保留的 Windows 间远程协助代码不属于本次交付功能。

## 外观

浅色用白色卡片、蓝色主按钮和淡蓝选中态，深色用炭灰底。主题可跟随系统；「设置」→「外观」里可以选「纯净」「柔和」或「动态」，极光参数收在「高级外观（可选）」里。Android 横屏时可把悬浮磨砂 Dock 放在左侧、右侧或底部，窄窗口会改用底部布局。

**192 离线渲染** · 两张图均由界面测试使用合成数据生成。

| Windows · 文件与传图（深色） | Android · 平板外观设置（浅色） |
| --- | --- |
| ![192 离线渲染：Windows 首次开启文件传输](docs/images/rc192-windows.png) | ![192 离线渲染：Android 横屏 Dock 位置和背景质感设置](docs/images/rc192-android.png) |

---

## 工程结构

Windows 和 Android 共用 [version.properties](client/artemis-src/version.properties)。下面的路径均相对于产品源码根目录。

| 目录 | 职责说明 |
| --- | --- |
| `host/` | Windows WPF 桌面界面、设备授权、文件与传图、托盘，参见 [host 说明](host/README.md) |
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

需要 **JDK 21**、**Android SDK 36**、**NDK 27.0.12077973** 与仓库自带的 Gradle Wrapper：

```powershell
cd client/artemis-src
./gradlew.bat :app:assembleNonRoot_gameRelease
```

以上命令生成未签名的 Release 包；仓库不含维护者发布私钥，自签名 APK 无法直接覆盖作者签名安装。`16 KB` 内存页对齐要求与组网 AAR 来源见 [network-core 说明](client/network-core/README.md)。

---

## 安全与许可

- **持续检查**：仓库配置了 [Source checks](.github/workflows/source-checks.yml)（C# 编译与策略隔离验证）及 [Product CodeQL](.github/workflows/codeql.yml)（Windows C# 与 Android Java 静态分析）；完整扫描范围与未覆盖的原生二进制边界见 [源码托管与安全检查](docs/源码托管与安全检查.md)。
- **漏洞披露与反馈**：如发现潜在安全漏洞，请勿在公开 Issue 中披露可利用细节，请通过 [GitHub 私密漏洞举报](https://github.com/xDawn114/streamhub/security/advisories/new) 或 [SECURITY.md](SECURITY.md) 中列明的维护者邮箱联系；常规功能反馈与兼容问题欢迎提交 [Issue](https://github.com/xDawn114/streamhub/issues)（请附系统版本、连接方式、复现步骤并先去除个人隐私数据）。
- **来源与开源许可**：本项目在自有工程外整合了 `Sunshine`、`Artemis / Moonlight Android`、`Moonlight Qt`、`Tailscale` 与虚拟显示驱动。自有代码及修改部分由 Dawn（[@xDawn114](https://github.com/xDawn114)）以 **GPL-3.0-or-later** 许可协议开源，全文见 [LICENSE](LICENSE)；第三方组件著作权归原作者所有，详情见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 与 [PRIVACY.md](PRIVACY.md)。

公开源码从产品目录单独导出。[导出脚本](scripts/Export-ProductSource.ps1)会包含 `docs` 下的图片，即使本文没有引用。发布前请逐张检查导出目录，排除含设备名、个人路径或会话标识的截图。构建来源见[第三方依赖与构建追溯](docs/第三方依赖与构建追溯.md)。
