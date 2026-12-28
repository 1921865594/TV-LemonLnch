<a id="中文"></a>
# 柠檬桌面（TV-LemonLnch）

**面向 Android TV / Google TV / Fire TV 及 Android 电视盒子的遥控器友好型桌面启动器，同时集成多协议投屏接收、网页文件传输和可选 IPTV 直播预览。**

[中文](#中文) · [English](#english) · [项目仓库](https://github.com/1921865594/TV-LemonLnch) · [Releases / APK 下载](https://github.com/1921865594/TV-LemonLnch/releases) · [IPTV 预览组件](https://github.com/1921865594/Lemon-IPTV-v2)

>功能是否可用还取决于设备 Android 版本、芯片架构、厂商固件、网络环境及所授予的系统权限。本文按当前仓库源码和资源整理；标注为限制或实验性的能力不代表所有电视均可使用。

## 界面预览

| **直播预览卡片** | **常规桌面** |
|:---:|:---:|
| <img src="UI/柠檬桌面1.png" alt="柠檬桌面主页，显示直播预览卡片" width="480"> | <img src="UI/柠檬桌面2.png" alt="柠檬桌面主页" width="480"> |
| **应用列表** | **设置界面** |
| <img src="UI/柠檬桌面3.png" alt="柠檬桌面应用列表页面" width="480"> | <img src="UI/柠檬桌面4.png" alt="柠檬桌面设置页面" width="480"> |

## 项目功能

### 1. Android TV 桌面与遥控器操作

- **电视横屏布局**：针对电视屏幕和方向键遥控器设计，支持遥控器焦点移动、确认、返回及页面切换。
- **双页面结构**：主页显示常用应用 Dock 和快捷状态入口；应用列表页以网格展示设备中可启动的应用。
- **五个 Dock 位置**：可将常用应用添加到主页 Dock；长按位置可添加、替换或清空应用。
- **应用网格列数**：设置中可选择每行 5、6 或 7 个应用。
- **应用搜索**：按名称筛选已安装应用；可在支持的设备上跳转到 Play 商店搜索。
- **动态系统快捷入口**：主页提供时钟、内存清理、投屏状态、文件传输、网络设置、蓝牙及桌面设置入口；投屏图标会根据投屏开关状态显示。
- **系统 Home 集成**：可将柠檬桌面设为默认 Home，并提供测试 Home 选择器；支持设置按返回键时留在桌面。

### 2. 应用管理与文件夹

长按应用可打开管理菜单，当前实现的操作包括：

- 启动应用、添加到 Dock、在应用列表中移动或排序。
- 创建文件夹并将应用放入文件夹；支持文件夹内排序、移出应用、重命名和删除文件夹。
- 隐藏不希望显示在桌面中的应用，并通过设置中的隐藏应用管理入口恢复显示。
- 修改应用在本桌面中的显示名称（不修改系统安装包的真实应用名称）。
- 查看 Android 系统应用详情，或通过系统安装器 / Root 路径卸载应用。

> 卸载、强制停止等系统操作受 Android 版本、设备权限和 Root 状态限制；本桌面不会绕过系统安装器的用户确认流程。

### 3. 遥控器数字键快捷启动

- 支持将遥控器 **0–9 数字键**分别绑定到应用。
- 另有一个自定义按键映射入口，可将可捕获的遥控器按键指定为应用快捷键。
- 在桌面接收按键事件时触发快捷启动；确认键及方向键等导航按键不会作为自定义快捷键捕获。
- 实际可捕获按键受遥控器型号、系统输入映射和设备固件影响。

### 4. 桌面主题、壁纸与背景

- **Light**：内置浅色山景背景。
- **Dark**：内置深色渐变背景。
- **自定义渐变**：通过渐变选择器调整背景颜色。
- **网络图片**：输入图片 URL 下载并作为背景。
- **本地图片**：通过桌面文件传输页面上传自定义图片并应用。
- **视频壁纸**：可上传本地视频作为循环、静音背景；实际解码能力取决于设备媒体解码器。

支持的图片、视频格式及兼容情况以设备解码能力为准。大型文件上传和视频背景播放会占用存储、内存及硬件解码资源。

### 5. IPTV 直播预览（可选组件）

- 主页可显示一个嵌入式直播预览卡片；该功能默认关闭，可在 **设置 → 控制** 中开启。
- 长按预览卡片可配置播放地址；点击卡片可进入配套播放器。
- 桌面通过 Android Binder 接口连接外部预览服务，并在桌面暂停、恢复或检测到服务异常时尝试暂停、恢复及重新连接。
- **依赖配套应用**：预览功能需要安装并运行提供 `PreviewService` 的 [Lemon IPTV](https://github.com/1921865594/Lemon-IPTV-v2) 配套版本。仅安装柠檬桌面本身不会提供 IPTV 播放服务。

### 6. 多协议投屏接收

在 **设置 → 投屏** 中打开总开关后，应用会启动前台投屏接收服务。各协议共用接收端显示名称；可在设置中修改名称。支持的协议实现包括：

| 协议 / 技术 | 当前代码实现与说明 |
|---|---|
| **Miracast / Wi‑Fi Display** | 包含两套运行通道：Channel 1（传统 Root / supplicant / Wi‑Fi Direct 路径）和 Channel 2（较新的系统框架或 Root 路径）。Android API 32 及以下默认选择 Channel 1，API 33 及以上默认选择 Channel 2；设置中可手动选择，切换在下一次接收服务启动时生效。 |
| **AirPlay** | 提供 Java 接收实现，处理屏幕镜像、音频（RAOP）及照片等接收场景。也可通过 `-PuseUxPlay` 构建参数选择可选的 UXPlay 原生后端；默认仍使用 Java 后端。 |
| **DLNA / UPnP** | 提供 SSDP 设备发现及 UPnP MediaRenderer 接收实现，可与支持 DLNA 投放的发送端配合。 |
| **Google Cast 兼容接收** | 包含 Cast 接收端、会话和媒体处理相关实现。该项目实现 Cast 兼容接收流程，不代表获得 Google Chromecast 认证，也不保证所有 Cast 应用均兼容。 |
| **Huawei Cast+** | 集成 Huawei Cast+ 引擎及 JNI 适配代码，面向具备相应华为系统组件的兼容设备；属于依赖厂商环境的功能。 |

**投屏使用条件与注意事项**

- AirPlay、DLNA 和 Cast 类协议通常要求发送端与电视处于可互相发现的同一局域网；路由器的 AP 隔离、访客网络、防火墙可能阻止设备发现。
- Miracast 使用 Wi‑Fi Direct / Wi‑Fi Display，不等同于普通局域网投屏。电视必须具备可用的 Wi‑Fi Direct、WFD 驱动及系统支持。若系统没有可用的 WFD 接收能力，通常还需要 Root 权限及设备厂商驱动/接口配合；仅有以太网连接通常不足以提供 Miracast。
- Channel 1 与 Channel 2 是针对不同 Android 系统实现的运行路径，不代表所有 ROM 都能成功启动 Wi‑Fi Display。若设备没有相应系统服务或 Root 授权，发送端可能搜索不到接收端。
- **UIBC 反向输入**默认在构建配置中启用，兼容时可将发送端触控或鼠标输入回传到接收设备；实际支持情况取决于协议、发送端和设备驱动。可通过 `-Puibc=false` 在构建时关闭。
- Huawei Cast+ 依赖 Huawei Cast+ 相关系统组件，代码面向 Android 6.0+、ARM 设备；Android 13 及以上还需按系统要求授予附近设备等权限。普通非华为电视盒子不保证可用。
- 投屏总开关默认关闭。需要在设置中手动启用，并根据设备提示授予通知、位置 / 附近设备等权限；个别 ROM 还需要手动允许自启动或后台运行。

### 7. 投屏播放器与播放控制

接收端播放器会根据当前媒体流和协议提供适用的控制项，包括：

- 显示媒体信息：源分辨率、显示分辨率、视频编码、帧率、码率及网络速度等（以流中可获取的信息为准）。
- 画质 / 分辨率选择：自动、480p、720p、1080p 或原始画质等可选档位，具体选项取决于当前播放协议与媒体源。
- 播放速度、字幕轨道及画面旋转等控制项（不保证每种投屏协议或发送端都提供全部选项）。
- 使用遥控器操作播放器界面。

### 8. 网页文件传输与壁纸上传

- 在主页打开文件传输入口后，应用会在电视本机的 **TCP 6655** 端口启动临时 HTTP 文件服务，并显示局域网访问地址和二维码。
- 手机或电脑连接同一局域网后，可用浏览器访问页面，选择文件上传；网页支持多文件选择及拖放操作。
- 普通上传文件会保存到设备 Download 下载目录；具体保存位置受 Android 版本、存储权限和系统存储策略影响。
- 可从网页上传 APK、M3U / TXT、图片、视频及其他文件。点击已上传 APK 可调用 Android 系统安装器；安装外部 APK 时可能需要授予“允许安装未知应用”权限。
- 可单独上传图片或视频作为自定义桌面背景，也可以清除已应用的自定义壁纸。

**安全提醒：**文件传输服务使用未加密的 HTTP，当前实现没有登录认证，并绑定设备网络接口。请仅在可信任的家庭局域网中临时开启；完成传输后关闭文件传输窗口，让服务停止。不要将 6655 端口暴露到公网或不可信网络。

### 9. 开机启动、唤醒与桌面保活

- 可设置在设备启动或应用更新后自动启动桌面。
- 可设置设备从屏保 / 休眠唤醒时重新打开桌面。
- 可启用辅助功能服务作为部分受限电视系统的 Home 启动备用路径；该服务主要监听系统桌面窗口变化以尝试切回柠檬桌面，并非用于读取屏幕内容或模拟点击。
- 应用包含前台保活服务，并在系统允许的情况下尝试维持桌面服务运行。
- 厂商 ROM 可能仍需在系统设置中授予自启动、后台运行或忽略电池优化权限；Android 系统和厂商后台策略可能限制自动启动，无法保证所有设备都能持续保活。

### 10. 内存清理与白名单

- 主页提供手动内存清理入口。
- 可启用返回桌面时自动清理，并设置不应被清理的应用白名单。
- 非 Root 环境使用 Android 系统后台进程管理接口；Root 环境可使用更高权限的进程停止方式。
- 清理可能中断 IPTV、下载、投屏或其他后台任务。请将需要常驻运行的应用加入白名单；不要把内存清理理解为释放所有系统缓存或保证提升性能。

### 11. 权限中心、语言与更新

- **权限中心**：集中提供通知、存储、应用列表查询、修改系统设置、音量设置、悬浮窗、后台弹出窗口、电池优化、自启动等相关系统设置入口。部分入口会跳转至 Android 系统设置页，由用户自行确认授权。
- **语言**：支持跟随系统、简体中文和 English。
- **版本更新**：通过 GitHub Releases 检查新版本，并按设备 ABI 获取对应 APK；也可以直接访问 [Releases 页面](https://github.com/1921865594/TV-LemonLnch/releases) 下载。
- **运行日志**：帮助 / 诊断页面可开启运行日志记录。日志优先写入 `Download/TV-LemonLnch/TV-LemonLnch.log`；在公共下载目录不可用时回退到应用私有目录。日志可能包含设备运行状态、协议诊断和异常信息，分享前请检查是否包含个人信息或网络信息。

## 兼容性与已知限制

| 项目 | 要求 / 限制 |
|---|---|
| Android 版本 | `minSdk 21`（Android 5.0）；部分权限行为和投屏协议需要较新的 Android 版本。 |
| 设备类型 | 主要面向 Android TV、Google TV、Fire TV 和 Android 电视盒子；普通手机虽可能安装，但界面以电视横屏和遥控器为主要操作目标。 |
| CPU ABI | 当前 APK 分别构建为 `arm64-v8a` 与 `armeabi-v7a`；不生成 universal APK。请按设备 ABI 选择安装包。 |
| Root | 普通桌面和部分投屏协议不要求 Root；Miracast 的部分运行路径、系统级操作和更高权限清理能力可能需要 Root。 |
| Miracast | 依赖 Wi‑Fi Direct、WFD 系统支持、厂商驱动和权限；并非所有 Android TV 设备都具备 Miracast 接收能力。 |
| Huawei Cast+ | 依赖华为系统组件及兼容硬件，不应视为通用 Android 设备功能。 |
| IPTV 预览 | 需要独立安装提供 `PreviewService` 的 Lemon IPTV 配套应用；预览开关默认关闭。 |
| 自动旋转设置 | 当前设置项会保存 UI 状态，但代码尚未实现完整的接收画面自动旋转行为。 |
| 文件传输 | 临时 HTTP 服务无身份验证；仅应在可信任局域网使用。 |

## 开发环境要求

以下版本来自仓库当前 Gradle 配置：

| 组件 | 版本 / 配置 |
|---|---|
| JDK | **17** |
| Android Gradle Plugin | **9.5.0** |
| Gradle Wrapper | **9.6.0**（`gradle-9.6.0-bin.zip`） |
| Android SDK Compile | **36** |
| Android SDK Target | **34** |
| Android SDK Minimum | **21** |
| Android NDK | **29.0.14206865** |
| CMake | **3.22.1** |
| Java 源码级别 | **Java 17** |
| Native 构建 | C / C++，通过 CMake 与 Android NDK 构建 |
| 输出 ABI | `arm64-v8a`、`armeabi-v7a` 两个独立 APK |

建议安装 Android Studio，并在 SDK Manager 中安装 Android SDK Platform 36、对应 Build Tools、NDK 29.0.14206865 和 CMake 3.22.1。构建需要访问 Gradle / Maven 依赖仓库；首次构建时 Gradle 会下载 wrapper 和缺失的依赖。

项目包含 Java、Kotlin、C / C++、预编译 JNI 库以及 `HuaweiCastPlusEngine.jar`。如果只修改 Java / Kotlin 界面代码，通常不需要改动原生工具链；修改 `app/src/main/cpp` 下的 native 代码时则需要正确安装 NDK 和 CMake。

## 获取源码

```bash
git clone https://github.com/1921865594/TV-LemonLnch.git
cd TV-LemonLnch
```

使用 Android Studio 打开项目根目录，等待 Gradle Sync 完成，并确认 `local.properties` 中的 `sdk.dir` 指向本机 Android SDK。不要将本机的 `local.properties`、签名密钥或密钥密码提交到仓库。

## 构建命令

Linux / macOS / AndroidIDE-ACS：

```bash
# Debug：分别生成 arm64-v8a 和 armeabi-v7a APK
./gradlew assembleDebug

# Release：启用 R8 代码压缩和资源收缩
./gradlew assembleRelease

# 运行本地 JVM 单元测试
./gradlew testDebugUnitTest

# CMake/Ninja 状态异常时，清除 native 构建缓存后再构建
./gradlew :app:cleanNativeCmakeCache
```

Windows：

```bat
gradlew.bat assembleDebug
gradlew.bat assembleRelease
gradlew.bat testDebugUnitTest
```

**可选构建参数：**

```bash
# 选择 UXPlay 原生 AirPlay 后端；不指定时使用默认 Java AirPlay 实现
./gradlew assembleDebug -PuseUxPlay

# 关闭 UIBC 反向输入支持
./gradlew assembleDebug -Puibc=false
```

**APK 输出目录**（按 ABI 分别生成）：

```text
app/build/outputs/apk/debug/
app/build/outputs/apk/release/
```

文件名会包含构建变体和 ABI 信息。当前 `splits.abi` 配置只包含 `arm64-v8a`、`armeabi-v7a`，并设置 `universalApk false`，因此不会生成通用架构 APK。

### Release 签名

当前仓库的 `release` 构建类型启用了代码压缩和资源收缩，但没有在项目配置中提供可发布的 release signing 配置。正式分发前，请在本机或 CI 环境中配置自己的签名密钥和 Gradle `signingConfig`，不要把 keystore、密码或私钥提交到 Git。Debug 构建可用于本地调试和设备测试。

### AndroidIDE-ACS 说明

项目包含 `tools/repair_androidide_ndk.sh`，用于处理 AndroidIDE-ACS 环境中 NDK 目录名与 `Pkg.Revision` 不一致的情况。当构建环境被识别为 AndroidIDE-ACS 时，Gradle 会尝试执行该预检脚本。普通 Android Studio 用户通常无需手动运行此脚本。

## 项目结构

```text
TV-LemonLnch/
├── app/
│   ├── src/main/java/          # Java / Kotlin：桌面、设置、服务、投屏协议与播放器
│   ├── src/main/cpp/           # C / C++ 原生代码及 CMakeLists.txt
│   ├── src/main/jniLibs/       # 第三方及协议相关 JNI 预编译库
│   ├── src/main/res/           # Android 资源、布局、图标及中英文字符串
│   ├── src/main/assets/wap/    # 局域网网页文件传输页面
│   └── libs/                  # HuaweiCastPlusEngine.jar 等本地依赖
├── UI/                        # README 使用的四张界面截图
├── tools/                     # AndroidIDE-ACS NDK 预检脚本
├── gradle/wrapper/             # Gradle Wrapper 配置
├── LICENSE                    # 项目 Apache-2.0 许可证
└── LICENSE-MiracastReceiver-MIT # MiracastReceiver 相关 MIT 许可证
```

## 许可证与第三方依赖

仓库根目录的项目许可证为 **Apache License 2.0**；`LICENSE-MiracastReceiver-MIT` 单独列出 MiracastReceiver 相关代码的 MIT 许可信息。项目还包含第三方 Java / Kotlin 依赖、原生库及 Huawei Cast+ 引擎 JAR，它们可能适用各自的上游许可证、商标和再分发条件。重新分发前请逐项核对对应组件的许可，不应将仓库内所有二进制文件理解为均由 Apache-2.0 授权。

## 问题反馈

提交 Issue 时建议附上：设备型号、Android 版本、CPU ABI、是否 Root、网络连接方式、复现步骤，以及帮助 / 诊断中导出的相关日志。分享日志前请先检查并移除设备名称、IP 地址等不希望公开的信息。

- [GitHub Issues](https://github.com/1921865594/TV-LemonLnch/issues)
- [GitHub Releases](https://github.com/1921865594/TV-LemonLnch/releases)


### 赞赏
<img src="赞赏.png" alt="欢迎赞赏" width="480">


---

<a id="english"></a>
# TV-LemonLnch — Lemon Launcher

**A remote-control-friendly launcher for Android TV, Google TV, Fire TV and Android TV boxes, with multi-protocol casting reception, browser-based file transfer, and an optional IPTV live-preview card.**

[中文](#中文) · [English](#english) · [Source repository](https://github.com/1921865594/TV-LemonLnch) · [Releases / APKs](https://github.com/1921865594/TV-LemonLnch/releases) · [IPTV preview companion](https://github.com/1921865594/Lemon-IPTV-v2)

> Current project version: **1.2 (versionCode 102)**. Availability depends on the Android version, CPU ABI, vendor firmware, network environment and granted system permissions. This document describes the implementation in the current repository. Features marked as limited or experimental are not guaranteed to work on every TV device.

## Screenshots

| **Home: live-preview card enabled** | **Home: standard launcher view** |
|:---:|:---:|
| <img src="UI/柠檬桌面1.png" alt="Lemon Launcher home screen with live preview and app dock" width="480"> | <img src="UI/柠檬桌面2.png" alt="Lemon Launcher home screen with standard background and app dock" width="480"> |
| **App grid: applications and folders** | **Settings: launcher and casting options** |
| <img src="UI/柠檬桌面3.png" alt="Lemon Launcher application grid" width="480"> | <img src="UI/柠檬桌面4.png" alt="Lemon Launcher settings screen" width="480"> |

## Features

### 1. Android TV launcher and remote navigation

- **TV landscape layout** designed for television screens and directional remotes, with D-pad focus navigation, selection, back handling and page switching.
- **Two-page layout**: the home page contains the app dock and quick-status shortcuts; the app page displays launchable apps in a grid.
- **Five dock slots** for frequently used apps. Long-press a slot to add, replace or clear an app.
- **Grid density** can be set to 5, 6 or 7 apps per row.
- **App search** filters installed apps by name and can open a Play Store search on supported devices.
- **Home shortcuts** include the clock, memory cleanup, casting status, file transfer, network settings, Bluetooth and launcher settings. The casting indicator reflects the receiver master-switch state.
- **System Home integration**: select Lemon Launcher as the default Home app, test the Home chooser, and configure Back-key behavior.

### 2. App management and folders

Long-press an app to access the implemented actions:

- Launch the app, add it to the dock, move or reorder it in the app grid.
- Create folders, add apps, reorder apps inside a folder, move apps out, rename folders and delete folders.
- Hide apps and restore them through the hidden-app manager in Settings.
- Change an app's display name inside this launcher (the Android package's actual application label is not modified).
- Open Android App Info or uninstall through the system installer / Root-assisted path.

System operations such as uninstalling and force-stopping remain subject to Android permissions, device policy and Root availability. The launcher does not bypass the system installer's user-confirmation flow.

### 3. Remote number-key shortcuts

- Bind remote **0–9 keys** to individual applications.
- Configure one additional custom remote-key mapping for an application.
- Shortcuts are triggered when the launcher receives the key event. Confirm and directional navigation keys are excluded from custom-key capture.
- Actual key capture depends on the remote model, Android input mapping and vendor firmware.

### 4. Themes, wallpapers and backgrounds

- **Light**: built-in light mountain wallpaper.
- **Dark**: built-in dark gradient background.
- **Custom gradient**: create a gradient using the gradient picker.
- **Image URL**: download an image from a URL and use it as the background.
- **Local image**: upload and apply an image through the file-transfer page.
- **Video wallpaper**: upload a local video for muted looping playback. Supported playback depends on the device media decoders.

Image and video format compatibility depends on the Android device's decoders. Large uploads and video wallpapers consume storage, memory and hardware-decoding resources.

### 5. Optional IPTV live preview

- The home page can display an embedded live-preview card. It is disabled by default and can be enabled under **Settings → Controls**.
- Long-press the card to configure a stream URL; select the card to open the companion player.
- The launcher connects to an external preview service over Android Binder and attempts to pause, resume or reconnect when the launcher lifecycle or service state changes.
- **Companion app required**: this feature depends on a compatible [Lemon IPTV](https://github.com/1921865594/Lemon-IPTV-v2) build that exposes `PreviewService`. Installing Lemon Launcher alone does not provide an IPTV playback service.

### 6. Multi-protocol casting receiver

Enable the master switch under **Settings → Screen Cast** to start the foreground receiver service. All receiver protocols share the configurable receiver display name. The repository contains implementations for:

| Protocol / technology | Implementation and notes |
|---|---|
| **Miracast / Wi-Fi Display** | Two runtime channels are provided: Channel 1 (legacy Root / supplicant / Wi-Fi Direct path) and Channel 2 (newer system-framework or Root path). API 32 and below default to Channel 1; API 33 and above default to Channel 2. A manual selection is available and takes effect the next time the receiver service starts. |
| **AirPlay** | The default Java receiver handles mirroring, audio (RAOP) and photo-related sessions. An optional UXPlay native backend can be selected at build time with `-PuseUxPlay`; the Java receiver remains the default. |
| **DLNA / UPnP** | Includes SSDP discovery and a UPnP MediaRenderer receiver implementation for compatible DLNA senders. |
| **Google Cast-compatible receiver** | Includes Cast receiver, session and media-handling code. This is a Cast-compatible implementation, not Google Chromecast certification; compatibility with every Cast-enabled app is not guaranteed. |
| **Huawei Cast+** | Integrates the Huawei Cast+ engine and JNI adapter for compatible devices with the required Huawei system components. Availability is vendor-dependent. |

**Casting requirements and caveats**

- AirPlay, DLNA and Cast-style protocols generally require the sender and TV to be discoverable on the same local network. AP isolation, guest Wi-Fi, firewalls and router settings can block discovery.
- Miracast uses Wi-Fi Direct / Wi-Fi Display; it is not ordinary LAN casting. The TV needs working Wi-Fi Direct, WFD drivers and system support. If the system does not expose a usable WFD receiver, Root access and vendor-specific drivers or interfaces are often required. Ethernet connectivity alone normally does not provide Miracast.
- The two Miracast channels target different Android implementations; neither guarantees operation on every ROM. Without the required system service or Root authorization, senders may not discover the receiver.
- **UIBC reverse input** is enabled by default in the build configuration. When supported by the sender and receiver, touch or mouse input may be forwarded back to the TV. Support varies by protocol and vendor driver. Disable it at build time with `-Puibc=false`.
- Huawei Cast+ depends on Huawei system components and is implemented for Android 6.0+ ARM devices. Android 13+ may also require Nearby Devices permission. It is not a generic feature for all Android TV boxes.
- The casting master switch is disabled by default. Enable it in Settings and grant the requested notification, location / Nearby Devices and other permissions. Some vendor ROMs also require manual background or auto-start permissions.

### 7. Casting player and playback controls

Depending on the active stream and protocol, the receiver player can provide:

- Media information such as source resolution, display resolution, video codec, frame rate, bitrate and network speed, when that information is available.
- Quality / resolution options such as Auto, 480p, 720p, 1080p and Original. The available choices depend on the protocol and source.
- Playback speed, subtitle-track and screen-rotation controls. Not every protocol or sender exposes every control.
- Remote-control navigation of the player UI.

### 8. Browser file transfer and wallpaper upload

- Opening File Transfer starts a temporary HTTP server on the TV at **TCP port 6655** and displays the LAN URL and a QR code.
- A phone or computer on the same LAN can open the page in a browser and upload files, including multiple selections and drag-and-drop.
- Ordinary uploads are saved to the device's Download directory. The final location depends on Android version, storage permissions and platform storage policy.
- The page accepts APKs, M3U / TXT files, images, videos and other files. Selecting an uploaded APK invokes the Android package installer; installing an external APK may require the “Install unknown apps” permission.
- Images and videos can be uploaded separately and applied as custom launcher backgrounds; an applied custom wallpaper can also be cleared.

**Security notice:** the file-transfer server uses unencrypted HTTP, has no login authentication in the current implementation and binds to the device's network interfaces. Use it only on a trusted LAN, and close the file-transfer window when finished so the server stops. Do not expose TCP port 6655 to the public Internet or an untrusted network.

### 9. Boot startup, wake behavior and launcher keep-alive

- Optionally start the launcher after device boot or app replacement/update.
- Optionally reopen the launcher when the device wakes from a screensaver / sleep state.
- An optional Accessibility service can act as a Home-launch fallback on some restricted TV systems. It mainly observes system-launcher window changes to switch back to Lemon Launcher; it is not designed to read screen contents or simulate taps.
- The app includes a foreground keep-alive service and attempts to keep launcher services available when the operating system permits it.
- Vendor ROMs may require manual auto-start, background execution or battery-optimization permissions. Android and vendor background restrictions mean continuous operation cannot be guaranteed on every device.

### 10. Memory cleanup and allowlist

- A manual memory-cleanup shortcut is available on the home page.
- Optional cleanup can run when returning to the launcher; configure an allowlist for apps that must remain active.
- Without Root, the app uses Android's background-process management API. With Root, it can use higher-privilege process-stopping commands.
- Cleanup may interrupt IPTV playback, downloads, casting or other background work. Add required companion services to the allowlist. This feature does not clear every system cache or guarantee a performance improvement.

### 11. Permissions, languages and updates

- **Permission center**: provides shortcuts to Android settings related to notifications, storage, package visibility, system settings, audio volume, overlays, background pop-ups, battery optimization and auto-start. Some entries only open the relevant system settings page and require the user to grant access there.
- **Languages**: follow system, Simplified Chinese and English.
- **Updates**: check GitHub Releases and download the APK matching the device ABI, or visit the [Releases page](https://github.com/1921865594/TV-LemonLnch/releases) directly.
- **Runtime logs**: logging can be enabled from Help / Diagnostics. Logs are written to `Download/TV-LemonLnch/TV-LemonLnch.log` when possible, with an app-private directory fallback. Logs may contain device status, protocol diagnostics and exception details; review them for personal or network information before sharing.

## Compatibility and known limitations

| Area | Requirement / limitation |
|---|---|
| Android | `minSdk 21` (Android 5.0); some permissions and casting protocols require newer Android versions. |
| Device type | Primarily designed for Android TV, Google TV, Fire TV and Android TV boxes. Phones may install it, but the UI targets landscape TV screens and remote controls. |
| CPU ABI | Separate APKs are built for `arm64-v8a` and `armeabi-v7a`; no universal APK is generated. Choose the APK matching the device ABI. |
| Root | Basic launcher operation and some casting protocols do not require Root. Some Miracast paths, system-level operations and higher-privilege cleanup may require it. |
| Miracast | Requires Wi-Fi Direct, WFD system support, vendor drivers and permissions; not every Android TV device supports Miracast reception. |
| Huawei Cast+ | Requires Huawei system components and compatible hardware; it should not be considered a universal Android feature. |
| IPTV preview | Requires the separate Lemon IPTV companion exposing `PreviewService`; preview is disabled by default. |
| Weather sample | A static weather UI sample remains in the repository, but it is not connected to a real-time weather API and is not a live home-screen weather feature. |
| Auto-rotate setting | The current setting stores its UI preference, but full automatic rotation behavior for received video is not implemented yet. |
| File transfer | Temporary HTTP service has no authentication; use only on a trusted LAN. |

## Development environment

The following versions are taken from the repository's current Gradle configuration:

| Component | Version / configuration |
|---|---|
| JDK | **17** |
| Android Gradle Plugin | **9.5.0** |
| Gradle Wrapper | **9.6.0** (`gradle-9.6.0-bin.zip`) |
| Android SDK Compile | **36** |
| Android SDK Target | **34** |
| Android SDK Minimum | **21** |
| Android NDK | **29.0.14206865** |
| CMake | **3.22.1** |
| Java source / target | **Java 17** |
| Native build | C / C++ built with CMake and the Android NDK |
| Output ABIs | Separate APKs for `arm64-v8a` and `armeabi-v7a` |

Android Studio is recommended. Install Android SDK Platform 36, the matching Build Tools, NDK 29.0.14206865 and CMake 3.22.1 through SDK Manager. Gradle must be able to access the Gradle and Maven repositories to download the wrapper distribution and missing dependencies on the first build.

The project contains Java, Kotlin, C / C++, prebuilt JNI libraries and `HuaweiCastPlusEngine.jar`. UI-only Java / Kotlin changes generally do not require native toolchain changes; modifying sources under `app/src/main/cpp` requires a correctly installed NDK and CMake.

## Get the source

```bash
git clone https://github.com/1921865594/TV-LemonLnch.git
cd TV-LemonLnch
```

Open the project root in Android Studio, wait for Gradle Sync and make sure `local.properties` points to your local Android SDK through `sdk.dir`. Do not commit machine-specific `local.properties`, signing keystores or passwords.

## Build

Linux / macOS / AndroidIDE-ACS:

```bash
# Debug: builds separate arm64-v8a and armeabi-v7a APKs
./gradlew assembleDebug

# Release: enables R8 code shrinking and resource shrinking
./gradlew assembleRelease

# Run local JVM unit tests
./gradlew testDebugUnitTest

# Clear native CMake/Ninja state if it becomes stale, then build again
./gradlew :app:cleanNativeCmakeCache
```

Windows:

```bat
gradlew.bat assembleDebug
gradlew.bat assembleRelease
gradlew.bat testDebugUnitTest
```

**Optional build properties:**

```bash
# Select the UXPlay native AirPlay backend; Java AirPlay is the default
./gradlew assembleDebug -PuseUxPlay

# Disable UIBC reverse-input support
./gradlew assembleDebug -Puibc=false
```

**APK output directories** (one APK per ABI):

```text
app/build/outputs/apk/debug/
app/build/outputs/apk/release/
```

Output filenames include the build variant and ABI. The current `splits.abi` configuration includes only `arm64-v8a` and `armeabi-v7a` and sets `universalApk false`, so no universal APK is produced.

### Release signing

The current repository enables code and resource shrinking for the `release` build type, but does not define a release signing configuration. Before distributing a production APK, configure your own signing key and Gradle `signingConfig` locally or in CI. Never commit a keystore, password or private key to Git. Debug builds are suitable for local development and device testing.

### AndroidIDE-ACS notes

The repository includes `tools/repair_androidide_ndk.sh` to handle NDK directory names that do not match `Pkg.Revision` in AndroidIDE-ACS environments. Gradle attempts this preflight when it detects AndroidIDE-ACS. Android Studio users normally do not need to run the script manually.

## Project structure

```text
TV-LemonLnch/
├── app/
│   ├── src/main/java/          # Java / Kotlin: launcher, settings, services, casting and player
│   ├── src/main/cpp/           # C / C++ native sources and CMakeLists.txt
│   ├── src/main/jniLibs/       # Third-party and protocol JNI libraries
│   ├── src/main/res/           # Android resources, layouts, icons and localized strings
│   ├── src/main/assets/wap/    # Browser-based LAN file-transfer UI
│   └── libs/                  # Local dependencies such as HuaweiCastPlusEngine.jar
├── UI/                        # Four screenshots used by this README
├── tools/                     # AndroidIDE-ACS NDK preflight script
├── gradle/wrapper/             # Gradle Wrapper configuration
├── LICENSE                    # Project Apache-2.0 license
└── LICENSE-MiracastReceiver-MIT # MIT license for related MiracastReceiver code
```

## License and third-party dependencies

The project license in the repository root is **Apache License 2.0**. `LICENSE-MiracastReceiver-MIT` separately identifies MIT-licensed MiracastReceiver-related code. The repository also contains third-party Java / Kotlin dependencies, native libraries and the Huawei Cast+ engine JAR, which may be governed by their respective upstream licenses, trademarks and redistribution terms. Review each component's license before redistribution; do not assume that every bundled binary is covered by Apache-2.0.

## Support and bug reports

When opening an issue, include the device model, Android version, CPU ABI, Root status, network connection type, reproduction steps and relevant diagnostics logs. Review and redact device names, IP addresses or other private information before sharing logs.

- [GitHub Issues](https://github.com/1921865594/TV-LemonLnch/issues)
- [GitHub Releases](https://github.com/1921865594/TV-LemonLnch/releases)
