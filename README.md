# InPalm

**让电脑随身而行。** 把 Android 平板变成 Windows 的无线副屏。电脑上写文档，把参考资料拖到平板上看。出门后，也能用手机远程操作电脑、收发文件和照片。

| [下载 Windows 版（EXE）](https://github.com/xDawn114/streamhub/releases/download/v0.8.54-bin.196/InPalm-Windows-Setup.exe) | [下载 Android 版（APK）](https://github.com/xDawn114/streamhub/releases/download/v0.8.54-bin.196/InPalm-Android.apk) |
| :---: | :---: |
| Windows 10/11 电脑 · x64 · 252 MiB | 手机或平板 · ARM64 · 31.5 MiB |

**0.8.54 / 196 试用版** · [下载页与 SHA-256 校验](https://xdawn114.github.io/streamhub/) · [更新说明与源码](https://github.com/xDawn114/streamhub/releases/tag/v0.8.54-bin.196)

首次使用，在电脑和手机或平板上分别安装对应版本。本次不自动推送更新，已有旧版可直接覆盖安装，无需先卸载。**不用下载 ZIP 源码包。**

> Windows 安装包尚未签名。安装前请核对下载来源和 SHA-256。来源不明或校验不符就停止安装，不要关闭系统安全防护。

![InPalm 无线副屏示意：把 Windows 电脑上的 PDF 窗口拖到竖屏的 Android 平板上](docs/images/192/second-screen.jpg)

InPalm turns an Android tablet into a wireless second screen for Windows. You can also control your PC and transfer files and photos from an Android phone or tablet.

[快速上手](#快速上手) · [无线副屏](#无线副屏) · [远程桌面](#远程桌面怎么操作) · [文件与传图](#文件与传图) · [连接与限制](#连接与限制) · [外观](#外观) · [从源码构建](#从源码构建) · [隐私说明](PRIVACY.md) · [安全与许可](#安全与许可)

## 快速上手

Windows 安装包已包含副屏驱动。**要用副屏，保留默认勾选的「安装副屏驱动」。** 已有设备会先检查状态，修复前会询问。首次安装按 Windows 提示确认，若提示重启，请重启后再连接。

让电脑和手机或平板连到同一个能互访的局域网，也可以用 USB 网络共享。两种方式都不用注册账号或搭建服务器。

### 1. 在手机或平板上输入电脑的短码

电脑首页若提示「检查网络设置」，点开查看「网络访问」。公用网络受限时，优先让两端接入同一个可信的专用网络。

电脑点「+ 绑定设备」，保持窗口打开。手机或平板点「添加电脑」→「查找附近电脑」，选中自己的电脑，输入电脑显示的 **6 位短码**（3 分钟有效），点「核对校验码」。

*下方界面图来自 192 版离线渲染，设备、文件和数字均为示例。请使用自己电脑上的短码。*

| Windows · 显示短码 | Android · 选中电脑后输入短码 |
| --- | --- |
| ![电脑端绑定设备窗口显示短码和剩余时间](docs/images/192/windows-code.png) | ![平板在添加电脑页输入电脑显示的短码](docs/images/192/android-code.png) |

**找不到电脑？** 在电脑的绑定窗口展开「手动方式」，查看 IPv4 地址。在手机或平板上也点「手动方式」，输入这个地址和短码。若只有地址输入框，先[核对版本和网络](#连接与限制)。

### 2. 核对两端的校验码，在电脑上确认

校验码是**另一组数字**，只需比对，不用再输入。两端校验码一致、设备名称也对得上，才在电脑点「允许绑定」。不一致就点「拒绝」，重新生成短码。

| Windows · 核对后允许绑定 | Android · 等待电脑确认 |
| --- | --- |
| ![电脑端显示发起绑定的设备、校验码和允许或拒绝按钮](docs/images/192/windows-confirm.png) | ![平板弹出等待电脑确认窗口，显示与电脑一致的校验码](docs/images/192/android-confirm.png) |

短码绑定默认授予远程桌面、无线副屏、文件和会话剪贴板权限，文件访问另受共享设置限制。你可以在电脑的「设备权限」里逐项关闭，或点「撤销此设备」。

绑定后，从设备卡选择：[用作副屏](#无线副屏) · [远程桌面](#远程桌面怎么操作) · [文件与传图](#文件与传图)。

## 无线副屏

在平板的设备卡上点「用作副屏」→「无线网络」。连接后，把浏览器、PDF 或聊天窗口从电脑屏幕拖到平板，两块屏幕可以显示不同的内容。

| Android · 选择连接方式 | Windows · 查看副屏状态 |
| --- | --- |
| ![平板的副屏连接方式可选无线网络或 USB 网络共享](docs/images/192/android-display.png) | ![电脑端显示已连接的平板和断开副屏按钮](docs/images/192/windows-display.png) |

- **画面有黑边**：首次按当前屏幕比例选中档尺寸。在浮动菜单「协同与画面」→「当前分辨率」优先选「匹配」，没有时再选「接近」。列表取自电脑驱动支持的尺寸。
- **切换帧率**：在同一页选择 60 或 90 FPS，点「立即应用」并确认，重连出画后记住设置。局域网和异地无线副屏共用这个上限，默认 60 FPS。实际帧率看诊断，远程桌面的画质独立设置。
- **旧版升级**：勾选「安装副屏驱动」后，遇到「补充副屏分辨率」可选「是」，备份原配置并添加尺寸，重启电脑后生效。只对已识别的旧版默认配置询问；共用该驱动的软件也会看到新增尺寸。
- **用数据线连接**：先在 Android 系统中开启 USB 网络共享，再在上图中选「USB 网络共享」。只插线不够。
- **从电脑发起**：先在 Android「设置」→「副屏」开启「接收电脑副屏请求」，再在电脑点「连接副屏」，回到平板确认。
- **未检测到 MTT 虚拟副屏，或安装时跳过了驱动**：结束其他投屏或串流，重新运行 Windows 安装包，勾选「安装副屏驱动」，点「更新 / 修复」。如出现「修复副屏」，核对后选「是」。按提示重启电脑再试。仍失败时，请反馈副屏错误原文和设备管理器里 Virtual Display Driver 的设备状态，勿禁用实体显卡。

## 远程桌面怎么操作

想操作电脑当前的桌面，在设备卡上点「远程桌面」。打开悬浮菜单，可以切换操作方式、用快捷键，或直接收发文件。

| 操控 | 快捷 | 协同与画面 |
| --- | --- | --- |
| ![切换触控模式、打开中文输入或完整键盘](docs/images/192/remote-input.png) | ![切换窗口、复制、粘贴和撤销等常用组合键](docs/images/192/remote-keys.png) | ![发图片、上传文件、保存到本机和查看最近传输](docs/images/192/remote-share.png) |

- **屏幕触控**：单指上下滑动可滚动列表，按住再移动可拖拽，长按后松开是右击。
- **手势触控**：双指缩放，单指移动放大后的画面，双指上下滑动可滚动列表。
- **触控板**：单指移动指针，也可以打开悬浮鼠标。

输入文字用「操控」里的「中文输入」或「完整键盘」。在「快捷」页可分别编辑常用组合和单键，也可以到 Android「设置」→「快捷栏」→「编辑常用快捷键」。

横屏时，按住侧栏的「≡」拖动，轻点收起或展开。左右两侧分别记住上次的位置。要换侧栏上的按钮，长按「⋯」编辑快捷栏。

**不退出远程桌面也能传文件。** 在「协同与画面」点「发图片」或「上传文件」，在「最近传输」看进度。反过来，先在电脑前台的文件资源管理器中选中[已共享目录](#文件与传图)里的普通文件（一次最多 64 个），再点「保存到本机」。

想把文件放进电脑上的聊天草稿，先点好输入框再选文件。能否填入路径或附件取决于应用、焦点和授权；没填上时，从「最近传输」定位文件，再手动添加。**发送前请核对收件人和内容。** 有些网页在添加附件时就会上传文件，只想传到电脑时请用「文件与传图」。

## 文件与传图

只想传张照片，不用先连远程桌面。首次使用，在电脑「文件与传图」点[「选择接收目录并开启」](docs/images/rc192-windows.png)，再到「设备权限」核对设备和权限。手机或平板从设备卡点「文件与传图」。

| Windows · 发送文件、查看进度 | Android · 选择共享文件下载 |
| --- | --- |
| ![电脑端选择接收设备，查看照片和 PDF 的传输进度](docs/images/192/windows-files.png) | ![平板在电脑文件中勾选 PDF，右下角出现下载按钮](docs/images/192/android-files.png) |

- **电脑发给手机或平板**：选择接收设备，拖入一个本地文件或图片，确认后发送。移动端点「接收文件」，首次下载按提示选择保存文件夹。
- **手机或平板发给电脑**：在电脑为这台设备开启「允许上传文件」，再点移动端文件页右上角的「发送文件」图标。单个文件上限为 2 GiB。
- **浏览电脑文件**：在电脑开启「允许浏览与下载」，只添加需要共享的目录。获准访问文件的设备共用这份目录列表，「允许移到回收站」按设备单独设置。只想收照片时，不必开启浏览。

## 连接与限制

- **添加电脑时只有地址输入框**：先核对两端版本。191 及更早的 Android 版需要填电脑地址；192 起的「添加电脑」可查找附近电脑，在「手动方式」下可点「返回附近发现」。
- **退出与重开**：关闭电脑窗口会收起到托盘。「退出界面」保留后台服务；「完全退出」需要确认 Windows 权限，会中断当前连接和传输，并停止 InPalm 后台、串流和内置组网，不改变服务启动类型。再次打开时确认启动，或右键托盘选择「启动后台服务」。
- **找不到电脑**：手动填地址能跳过发现步骤，但两台设备仍要能互访。访客网络隔离时，可以换到同一可信网络，或打开 USB 网络共享；只插数据线不够。
- **已发现电脑，输入短码后连不上**：Android 弹窗会保留失败原因，点「返回检查」。电脑的绑定窗口会提示网络类型和规则状态。请在 InPalm「设置」→「网络」检查网络访问，优先使用可信的专用网络。取消短码后，重新生成再试。
- **断网后提示上次连接未结束**：恢复网络后，用原设备重新连接。若电脑正在结束上次连接，稍等再试。持续提示占用时，先核对有没有别的设备在用，确认可以中断后再在电脑端断开。
- **异地连接**：先在本地完成绑定。Windows「设置」→「网络」和 Android「设置」→「账号与连接」选同一通道，按提示完成登录和 VPN 授权。可以用 Tailscale，已有兼容的 Headscale 服务也可以填自己的服务地址。项目不提供托管组网或中继。出门前换个网络试连一次，确认能看到桌面。
- **本机屏幕**：开启「InPalm 隐私保护」后，远程桌面出画时才会尝试遮挡电脑画面，不遮挡 Windows 锁屏。可在电脑按 `Ctrl+Alt+F12` 恢复。离开电脑前，请实际确认屏幕状态。
- **更新**：Windows 暂未配置可信发布者，不能在应用内下载安装包。Android 会核对更新包的版本、哈希和应用签名，安装仍需系统确认。详见[签名说明](CODE_SIGNING.md)和[隐私说明](PRIVACY.md)。
- 本轮只面向 Windows 电脑和 Android 设备。仓库内保留的 Windows 间远程协助代码不属于本次交付功能。

## 外观

在「设置」→「外观」选择浅色、深色或跟随系统。背景质感可选「纯净」「柔和」或「动态」，极光参数在「高级外观（可选）」里。Android 横屏时可将[悬浮 Dock 放在左侧、右侧或底部](docs/images/rc192-android.png)，窄窗口会改用底部布局。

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
