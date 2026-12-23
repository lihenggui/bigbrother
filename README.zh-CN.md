# Big Brother

[![CI](https://github.com/lihenggui/bigbrother/actions/workflows/ci.yml/badge.svg)](https://github.com/lihenggui/bigbrother/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/lihenggui/bigbrother)](https://github.com/lihenggui/bigbrother/releases/latest)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)

[English](README.md) | 简体中文

> 本文译自英文版 README。如内容有出入，以英文版为准。

Big Brother 用于在已 root 的 Android 设备上记录应用何时读取你的文件、收集设备标识符、调用传感器或权限，以及向系统服务请求隐私数据。同时，内置的 **监狱** 功能可将选定应用隔离在独立存储、空个人数据、虚拟设备标识和可选网络限制中。项目由负责采集与隔离执行的 root 守护进程，以及用于查看记录和管理隔离的 Android 应用组成。应用本身没有网络权限，所有数据仅保存在本机。

root 模块不修改 `/system` 分区，不包含 `post-fs-data` 脚本或 SELinux 规则；若开机期间启动未正常完成，模块会在下次启动时自动停用。**监狱**在修改应用的权限、AppOps 或服务授权前，会先持久保存原始状态；移出监狱、禁用模块或卸载时会自动还原。

<p>
  <img src="fastlane/metadata/android/zh-CN/images/phoneScreenshots/1_overview.png" width="24%" alt="概览：读取过文件的应用，以及被访问的其他数据类别">
  <img src="fastlane/metadata/android/zh-CN/images/phoneScreenshots/2_app_detail.png" width="24%" alt="应用详情：读取文件的目录和访问的其他数据">
  <img src="fastlane/metadata/android/zh-CN/images/phoneScreenshots/3_timeline.png" width="24%" alt="时间线：按小时展示各应用的行为">
  <img src="android/feature/jail/impl/src/test/screenshots/JailAppRecentActivity_phone_zh.png" width="24%" alt="监狱：单应用的隔离设置与近期访问动态">
</p>
<p>
  <img src="fastlane/metadata/android/zh-CN/images/tenInchScreenshots/1_list_detail.png" width="98%" alt="平板上：应用列表与所选应用的详情并排显示">
</p>

截图中的应用和记录均为示例数据。

## 仅用 root 与配合 LSPosed 或 Vector 对比

隐私记录和绝大多数监狱隔离项只需 root 即可工作。启用 [LSPosed](https://github.com/LSPosed/LSPosed) 或 [Vector](https://github.com/JingMatrix/Vector) 后，可补充记录经 Android 内容提供程序的访问，并启用运行在系统框架中的隔离项。

| | 仅用 root | root + LSPosed / Vector |
| --- | --- | --- |
| 适用场景 | 快速上手、内核级访问审计、独立存储隔离、权限与 AppOps 隔离、网络控制 | 完整覆盖内容提供程序记录，并在监狱中隐藏设备标识和已安装应用列表 |
| 共享存储文件记录 | 直接打开文件、列出目录、存在性探测、inotify 监听及被拒绝的打开操作 | 额外归属经 MediaStore、SAF（存储访问框架）和下载管理器打开的文件 |
| 设备探测、系统服务、传感器与权限 | `/proc`、`/sys`、`/dev` 读取、系统服务 Binder 调用、传感器时段与采样率、录屏、虚拟屏幕与无障碍活动、AppOps 权限使用、探测命令执行、本地网络连接、netlink 与进程内存探测 | 相同 |
| 个人数据查询记录 | 通过 AppOps 记录相关权限的使用 | 额外记录具体查询的数据集合（通讯录、通话记录、短信、日历），不记录具体条目 |
| 监狱：存储、个人数据与网络 | 独立隔离存储（含 Android 14+ 选定照片和视频）、隐藏 `/proc/cpuinfo` 芯片型号、空通讯录/短信/日历/剪贴板/账户、位置/相机/麦克风仅前台或粗略模式、通知与无障碍隔离、完全断网、连接目的地记录及按目的地屏蔽 | 还可仅允许读取所选联系人信息，并将系统文件选择器的授权限于本次使用 |
| 监狱：设备标识与应用可见性 | 仅限制电话状态 AppOps | 额外提供按应用独立的虚拟 `ANDROID_ID`、清零广告 ID 与各厂商 OAID，并隐藏非系统已安装应用 |

## 环境要求

- Android 12 及以上，64 位 ARM（`arm64`）或 x86（`x86_64`）设备
- 启用 BTF 的 GKI 2.0 内核（5.10 及以上），可检查 `/sys/kernel/btf/vmlinux` 是否存在
- root 权限，推荐使用 [KernelSU](https://kernelsu.org)、[Magisk](https://github.com/topjohnwu/Magisk) 或 [APatch](https://apatch.dev)。若使用其他 root 方案，重启后需打开一次 Big Brother 才会开始记录，不会随开机自启
- 可选：[LSPosed](https://github.com/LSPosed/LSPosed) 或 [Vector](https://github.com/JingMatrix/Vector)（Xposed API 101 及以上），用于内容提供程序记录和系统框架层的监狱控制

在 `x86_64` 设备（包括 Android 模拟器）上仅记录 64 位应用。开发与真机测试环境为 Android 16、内核 6.6 和 KernelSU。

## 安装

1. 前往 [Releases](https://github.com/lihenggui/bigbrother/releases/latest) 下载并安装 `big_brother-<version>.apk`。
2. 打开 Big Brother，授予 root 权限，点击 **启用记录**。记录会立即启动，无需重启；运行后在 **设置** 中会显示 **正在记录**。

如果设备装有 LSPosed 或 Vector，请在其中启用 Big Brother，保留推荐作用域并重启设备：

- 媒体、外部存储、下载、通讯录、电话和日历提供程序：用于记录经内容提供程序的访问。
- **系统框架**：用于让监狱管理 `ANDROID_ID`、广告 ID、已安装应用可见性、特权权限以及系统文件选择器的持久文件授权。

如需从源码编译，请参阅 [CONTRIBUTING.md](CONTRIBUTING.md#building)（英文）。

### 作为 root 模块安装

`big_brother-<version>.apk.zip` 与 `.apk` 是完全相同的已签名文件，可直接作为 KernelSU、Magisk 和 APatch 的模块包刷入。如果你希望在 root 管理器里统一管理 Big Brother，直接刷入该文件即可，刷入过程会一并安装应用本体：

- **KernelSU** 刷入后立即生效。
- **Magisk** 和 **APatch** 需重启后生效。

以模块方式刷入会就地接管此前在应用内启用的记录环境，并保留已有记录与监狱配置。也可以在 root shell 中刷入：

```sh
ksud module install big_brother-<version>.apk.zip       # KernelSU
magisk --install-module big_brother-<version>.apk.zip   # Magisk
apd module install big_brother-<version>.apk.zip        # APatch
```

### 更新

- 从早于 v0.3.0 的版本更新：请先解除所有已隔离应用，在 root 管理器中移除旧模块并卸载应用，再安装最新版本。
- 从 v0.3.0 及以上版本更新：直接覆盖安装新版 APK（或在 root 管理器中刷入新版 `.apk.zip`），然后打开一次 Big Brother，**概览**页会自动完成模块就地更新。原有记录、监狱配置、已保存的原始权限、虚拟标识和隔离文件均会保留。

### 卸载

- **应用内启用**：请先进入 **设置 › 移除记录功能**，再卸载应用。记录会立即停止，所有记录被删除，监狱中的应用也会恢复原始权限和真实数据。
  - 在 KernelSU、Magisk 或 APatch 上若先卸载了应用，记录会在下次重启时自动停止并清理残留和记录；使用其他 root 方案时，务必先在 **设置 › 移除记录功能** 中清理再卸载应用。
- **root 管理器刷入的模块**：在 root 管理器中卸载模块并重启，再卸载应用。移除或停用模块时，监狱保存的原始权限、AppOps 和服务授权会自动恢复。
- **隔离存储中的文件**：解除隔离或移除模块时，应用在隔离存储中保存的文件默认保留在磁盘上，避免丢失下载内容或图片。如不再需要，可先在 **监狱** 中导出或清除。

## 使用说明

- **概览**：按所选时间范围（最近 1 小时、24 小时、7 天或全部）汇总被访问的数据类别及涉及的应用数量，顶部卡片优先展示读取过文件的应用。
- **应用**：列出所有产生过记录的应用，按其获取的数据的敏感程度排序，并分为四级，从高到低依次为：个人数据（文件、短信、位置）、追踪与画像（设备标识符、已安装的应用）、运行环境检测（root、模拟器）和其他设备信息。点开任一应用可查看其读取过的目录与文件、访问的其他数据类别以及每次访问的时间。
- **时间线**：按小时归类展示各应用的访问行为。
- **搜索**：通过顶部搜索栏在全部记录中按应用名、文件名或数据类别检索。
- **监狱**：添加要隔离的应用、切换全局默认策略（**日常均衡** 或 **严格隔离**）、逐应用微调隔离项、开启新安装应用自动隔离、查看或导出隔离文件，以及配置单应用网络规则。
- **设置**：查看记录状态及本机各项探针的覆盖情况、切换 **显示系统应用**（默认显示）、调整 **主题**（**跟随系统**、**浅色**、**深色**）与 **使用壁纸颜色**、**导出日志** 或 **移除记录功能**。

记录中各操作标签的含义：

| 应用内显示 | 含义 |
| --- | --- |
| 读取 | 应用打开了文件，且系统允许访问。 |
| 列出、探测、监听 | 应用列出目录、检查文件是否存在或监听文件变化，未读取文件内容。 |
| 被拒绝 | 系统拒绝了此次文件访问。 |
| 经内容提供程序读取、查询 | 由系统 ContentProvider（例如媒体库）代为打开文件或执行查询。 |
| 使用 | 来自 Android AppOps 记录的敏感权限使用。 |

## 功能详情

### 隐私记录

所有记录保存在本机 SQLite 数据库中，默认保留 30 天。

- **共享存储文件**：记录应用在共享存储中打开的每个文件、访问时间和次数。目录枚举、存在性探测、inotify 监听和被拒绝的打开操作与正常读取分开记录。启用 LSPosed 或 Vector 后，经 MediaStore、SAF 和下载管理器打开的文件也会归属到实际发起请求的应用。
- **设备标识与系统探测**：记录对 `/proc`、`/sys` 和 `/dev` 中设备识别或状态条目的读取，包括硬件地址、序列号、ARP 表、其他进程信息，以及 root 与模拟器检测行为。
- **系统服务调用**：记录对已安装应用列表、剪贴板（读取、写入、监听变化）、位置（包括监听基站变化）、Wi-Fi 列表、电话与 SIM 卡标识、账户、运行中的应用、使用情况统计、按应用统计的网络流量以及 `ANDROID_ID` 的请求。
- **传感器**：记录应用开启的传感器类型、起止时长以及请求的采样率，200 Hz 及以上会标为高采样率。
- **屏幕**：记录 MediaProjection 录屏及每次的时长、无障碍服务的截屏请求、`screencap` 与 `screenrecord`、应用创建的虚拟屏幕及其存在时长、无障碍服务接收屏幕信息或按键的时段，以及应用能否在系统不询问用户的情况下开始录屏。
- **权限使用**：基于 Android AppOps 记录相机、麦克风、定位等敏感权限的使用与拒绝情况。
- **个人数据查询（LSPosed 或 Vector）**：记录对通讯录、通话记录、短信和日历的查询，仅保存集合名称与返回行数，不保存具体联系人或短信内容。
- **其他探测行为**：记录应用执行的设备探测命令（如 `getprop`、`pm list packages`、尝试调用 `su`）、对本机端口和局域网的连接、经 netlink 发起的网络配置查询，以及尝试读取其他应用内存的行为。

### 监狱（应用隔离）

**监狱**让被隔离的应用在权限显示为“已授权”的前提下继续运行，但为其提供独立存储、空个人数据或虚拟设备标识。未被隔离的应用不受任何影响。

- **全局预设与逐应用覆写**：可在 **监狱 › 全局设置** 中一键选用 **日常均衡** 或 **严格隔离**，也可以逐项自定义 17 个隔离项并在单个应用中覆写。
  - **日常均衡**：将相机、麦克风和位置设为仅在使用期间允许（后台返回空数据），在 Android 14+ 上将 **文件和媒体** 设为 **仅选定照片和视频**，其余隐私项目全部隔离，网络设置保持不变。
  - **严格隔离**：将所有隐私项目设为最严格默认值，网络设置保持不变。
- **存储隔离与文件管理**：被隔离应用看到的是初始为空的独立共享存储，同时保留应用自身的 `Android/data`、`obb` 和 `media` 目录。在 Android 14+ 上，**仅选定照片和视频** 模式允许应用读取你在系统权限弹窗中手动勾选的照片和视频，同时继续隔离其余共享存储。在 **监狱** 中可直接浏览隔离应用保存的文件，将其导出或移动到 `Pictures`、`DCIM`、`Movies`、`Music` 或 `Download` 下的 `BigBrother/` 目录，或直接清除；解除隔离后仍有残留文件的应用可在 **监狱 › 全局设置 › 已解除隔离应用的存储** 中继续管理。
- **添加文件**。从隔离应用的独立存储页选择文档，确认后会把副本放在隔离存储根目录。应用可以保留或转发副本，原件不受影响。
- **剪贴板**默认拦截。系统框架中的剪贴板控制生效后，可为主用户下独占 UID 的应用选择**每次询问**。弹窗直接显示短纯文本。点“允许”后应用继续这次读取，点“拒绝”或 15 秒内未选择则返回空。默认仅本次，也可记住 1、5、10、30 或 60 分钟，或选“不再提醒”。记住的决定也适用于该应用之后读取的新文本。再次点按“每次询问”可撤销。等待期间应用可能无响应。模块失效时按系统规则处理。账户读取单独设置。
- **通讯录**默认返回空列表。选择[仅限所选联系人](docs/sandbox.md#selected-contacts)后，可以逐项勾选姓名、电话号码或邮箱地址。可设置全局名单，也可为单个应用单独设置。此功能需要在通讯录提供程序中启用模块，应用仍需获得 Android 的通讯录权限。
- **个人数据、传感器与特殊权限**：对短信和通话记录、日历、剪贴板和账户、身体传感器和附近设备返回空结果。位置额外支持 **大致位置**（粗略）和 **仅在使用期间**（前台），相机和麦克风支持 **仅在使用期间**。通知监听器和无障碍服务在隔离期间停用授权，解除隔离后自动恢复。
- **设备标识与应用可见性（LSPosed 或 Vector）**：为每个应用分配固定且独立的虚拟 `ANDROID_ID`（解除后再隔离仍沿用同一标识，避免被服务端视作频繁换机），将 Google Play 服务广告 ID、Android AdServices ID 及主流厂商 OAID 清零或屏蔽，并隐藏非系统已安装应用。对预装应用，还会拒绝其绕过监狱读取电话标识、设备 MAC 地址、所有应用网络流量和全部账户，转储系统服务（dumpsys）、读取系统日志，或录制屏幕、其他应用声音和通话的特权权限。
- **自动隔离新安装的应用**：在 **监狱 › 全局设置** 中开启 **自动隔离新安装的应用** 后，此后新安装的应用会在首次启动前自动按全局策略进入监狱。已有应用、系统应用和静态共享库不受影响；卸载后重新安装的应用会被视为新安装。过去 24 小时内自动隔离的应用会集中显示在 **监狱** 顶部的 **最近自动隔离** 分组中，方便快速微调。
- **网络控制**：支持彻底切断单个应用的联网能力（保留本机回环通信，DNS 解析直接失败且不外发数据包）、记录被隔离应用连接的目的地，或在保持联网的同时按域名（`domain:`）、主机名（`host:`）或 IP/端口（`ip:`）单独屏蔽。
- **状态回读与近期访问提示**：监狱会从系统回读每项限制的实际状态，遇到缺失组件或无法核验时如实显示未生效或未知。单个应用的监狱详情页也会在各隔离项下方提示该应用过去 1 小时内是否请求过对应数据。

完整的隔离项清单、挂载与 AppOps 机制及恢复逻辑请参阅 [docs/sandbox.md](docs/sandbox.md)（英文）。

## 安全与隐私

Big Brother 不具备网络访问能力：构建清单已移除 `INTERNET` 权限，APK 申请任何新增权限都会导致 CI 失败。所有隐私记录与监狱隔离均在设备本地运行。

记录保存在 `/data/adb/big_brother`（仅 root 可读），最长保留 30 天，或随移除记录功能一并删除。通过 **设置 › 导出日志** 导出的诊断包仅包含应用与守护进程的运行日志、模块文件的状态、设备上次重启的原因以及设备和版本信息，不包含记录到的文件路径、包名或搜索词，且仅在你主动分享时离开设备。

关于 Big Brother 对设备状态的改动范围、启动与恢复保护、已知边界及漏洞上报方式，请参阅 [SECURITY.md](SECURITY.md)（英文）。

## 已知限制

### 隐私记录

- 未启用 LSPosed 或 Vector 时，无法记录经内容提供程序的访问；启用后仅记录成功的调用，且查询只保存集合名称和返回行数，不保存具体条目。
- 存在性检查、inotify 监听以及在路径解析阶段失败的打开操作，按应用传入的路径字符串匹配，非常规路径写法可能绕过；成功打开的文件通过内核 dentry 链还原真实路径，无法以此绕过。
- 系统服务调用在发起时记录，无法得知服务返回结果或是否拒绝。开机后解析本机 Binder 方法编号之前的短暂窗口内，此类调用不会被记录。
- 经 `SensorDirectChannel`（常用于极高采样率）读取的传感器数据不会被记录。
- 应用在自身进程内把自己的界面绘制成图像（会话回放类库的做法）不经过系统调用，不会被记录。没有录屏授权时，虚拟屏幕只包含应用自己绘制的内容。
- Android 会为发给无障碍服务的事件、窗口读取、截屏和按键事件记录 `android:access_accessibility`。Big Brother 随其他权限使用一同采样最近一次访问，时段从首次观察到的访问开始计算。
- 权限使用来自 Android AppOps 历史，系统对每个应用的每项权限只保留最近一次使用和最近一次拒绝，两次读取之间的多次调用只计为一次。
- 网络连接在发起时记录，无法得知是否建连成功。使用移动数据时，运营商分配的私有 IP 地址段会被归类为局域网。
- 命令行最多记录 6 个参数，每个参数最长 63 字节。
- 应用委托给特权进程（如 root 或 Shizuku）执行的文件操作不会归属到该应用。
- 记录启动前已经打开的文件无法观测；一条记录只代表文件被打开过，不代表实际读取了多少内容。

### 监狱隔离

- `ANDROID_ID`、广告 ID、已安装应用可见性以及限制系统文件选择器持久授权，需要启用 LSPosed 或 Vector 的 **系统框架** 作用域；未启用时，文件和媒体会显示部分生效，其他几项显示未生效，其余隔离项照常工作。
- 被隔离应用的独立进程（如 WebView 渲染进程或声明了 `isolatedProcess` 的服务）以单独 UID 运行，不会获得存储挂载。Android 本身已禁止这类进程读取共享存储、`ANDROID_ID` 和个人数据，但其中的 `/proc/cpuinfo` 仍为真实设备信息。
- 按域名屏蔽目的地依赖系统解析器中继。应用如果自行解析域名（例如内置 DoH 或直连 IP），会绕过域名规则，但相关连接仍会以 IP 形式被记录，可直接按 `ip:` 屏蔽。由于多个域名可能共用同一 IP，屏蔽某个域名时也可能连带阻断同 IP 下的其他域名。
- 网络规则仅作用于应用自身的 socket，委托给其他应用或系统服务（例如下载管理器或外部浏览器）发起的请求不受该应用的网络规则限制。
- 在 Android 13 及以下版本，系统不存在“选定照片和视频”权限，该模式会保持完整存储隔离。在 Android 14+ 上，从完整存储隔离切换为 **仅选定照片和视频** 时，因系统此前在忽略状态下清空了旧授权，需要重新选择一次照片。
- 在无法于 `setresuid` 拦停应用启动的内核上，依赖挂载命名空间的隔离项（`storage`、`cpu_info` 和解析器挂载）不可用，界面会如实标为未生效。

## 常见问题

### 直接装 APK 和在 root 管理器里刷模块有什么区别？

两者的守护进程完全一致，共用 `/data/adb/big_brother` 目录下的数据。通过 KernelSU、Magisk 或 APatch 刷入 `big_brother-<version>.apk.zip`，可以在管理器中直接启停或卸载模块；直接安装 `big_brother-<version>.apk`，则可在应用内免重启立即启用记录，在 KernelSU、Magisk 和 APatch 上同样支持开机自启。

### 没有安装 LSPosed 或 Vector 能用吗？

可以。全部内核级记录（直接读取文件、设备探测、系统服务调用、传感器、权限使用、本地连接）以及监狱的大部分能力（独立存储、个人数据、相机/麦克风/位置模式、通知和无障碍隔离、新装应用自动隔离、网络控制）都不依赖 LSPosed 或 Vector。具体差异见上方 [仅用 root 与配合 LSPosed 或 Vector 对比](#仅用-root-与配合-lsposed-或-vector-对比)。

### 把应用关进监狱会不会导致闪退，或者聊天软件没法发照片？

监狱保持应用权限显示为“已授权”并返回空数据或虚拟数据，大多数应用不会因此触发权限拒绝崩溃。如果应用日常需要拍照、语音、定位或发图，建议先在 **监狱 › 全局设置** 中选用 **日常均衡**（相机、麦克风和位置在前台可用，Android 14+ 支持 **仅选定照片和视频**），再按需在单个应用里单独放开某一项。每项隔离条目下方的近期访问提示也能帮你快速判断应用刚刚请求了什么。

### 被隔离应用保存的文件去哪了，怎么导出来？

被隔离应用保存的文件留在其独立的隔离存储中，不会混入真实存储。在 **监狱** 中点开该应用并进入 **隔离存储** 即可浏览、导出、移动或删除这些文件；导出后的文件会存放在 `Pictures`、`DCIM`、`Movies`、`Music` 或 `Download` 下的 `BigBrother/` 目录中。如果解除隔离前没有导出，仍可在 **监狱 › 全局设置 › 已解除隔离应用的存储** 中查看和导出。

### 停用模块或卸载 Big Brother 后，被改过的权限会自动恢复吗？

会。监狱在修改应用的 AppOps、运行时权限、通知监听权限或无障碍服务之前，都会先把原始状态写入磁盘。解除隔离、在 root 管理器中停用模块或卸载 Big Brother 时，系统会自动将原始授权还原。

### 概览提示“记录已停止”或监狱某项显示“未生效”怎么办？

- 记录停止：先点击 **启动记录**。如果再次停止，请进入 **设置 › 导出日志**，将日志附在 [issue](https://github.com/lihenggui/bigbrother/issues) 中反馈。
- 某项显示未生效：打开对应应用详情或 **监狱 › 全局设置** 查看缺少的组件（例如尚未启用 LSPosed 或 Vector 的 **系统框架** 作用域，或是其他权限管理工具反复改写导致触发了重试上限）。

### 对续航影响大吗？

记录功能不持有 WakeLock，设备休眠期间不运行。设备唤醒且空闲时，仅在有新事件时才写入 SQLite；没有应用处于监狱隔离时，权限守护线程不设定时轮询，保持休眠。

### 记录保存在哪里？

`/data/adb/big_brother`，仅 root 可读。

<details>
<summary>命令行参考</summary>

可在 root shell 中通过 `bbd` 命令查询记录或管理监狱：

- 应用内启用：`/data/adb/big_brother_direct/bin/bbd`
- root 管理器模块：`/data/adb/modules/big_brother/bin/bbd`

下文均简写为 `bbd`。查询类命令默认输出 JSON；`bbd sandbox` 与 `bbd net` 支持 `--json` 输出结构化结果，且需要守护进程处于运行状态。运行 `bbd --help` 可查看全部选项。

| 命令 | 说明 |
| --- | --- |
| `bbd stats` | 查看数据库、守护进程和探针覆盖率统计。 |
| `bbd selftest` | 挂载全部探针并逐一验证触发（有未触发项时返回非零退出码）。 |
| `bbd apps [--hours <n>]` | 按应用汇总活动，最近活跃优先。 |
| `bbd files [--uid <uid>] [--cat <cat>] [--topic <topic>] [--prefix <p>] [--contains <t>] [--hours <n>]` | 查询访问过的路径，按时间倒序。 |
| `bbd history --uid <uid> --path <path> [--hours <n>]` | 查看单个应用对指定路径的每次访问记录。 |
| `bbd timeline [--hours <n>] [--before <unix>] [--limit <n>]` | 按小时分页输出各应用活动。 |
| `bbd sensors --uid <uid> [--hours <n>]` | 查询单个应用的传感器使用时段与请求采样率。 |
| `bbd screen --uid <uid> [--hours <n>]` | 查询单个应用的录屏、虚拟屏幕、无障碍活动时段，以及可不经确认录屏的时段。 |
| `bbd sandbox status` | 检查本机各项隔离组件是否可用。 |
| `bbd sandbox list` | 列出已隔离及已解除隔离的应用与实际生效状态。 |
| `bbd sandbox enable <package> [--user <n>]` | 隔离指定应用（及其共享 UID 的其他包）。 |
| `bbd sandbox disable <package>\|--all [--user <n>]` | 解除单个或全部应用隔离（保留隔离文件与虚拟标识）。 |
| `bbd sandbox global [<item>=<mode> ...]` | 查看或修改全局监狱隔离项模式。 |
| `bbd sandbox set <package> <item>=<mode>... [--user <n>]` | 为单个应用覆写隔离项模式（`off`、`on`、`selected_photos`、`coarse`、`foreground` 或 `global`）。 |
| `bbd sandbox auto [on\|off]` | 查看或开关新安装应用的自动隔离。 |
| `bbd sandbox recent <package> [--hours <n>] [--user <n>]` | 查看单个隔离应用在各隔离项上最近一次请求时间。 |
| `bbd sandbox storage summary [--user <n>]` | 汇总隔离存储中的文件数量与占用空间。 |
| `bbd sandbox storage list <package> [--user <n>]` | 列出单个应用隔离存储中保存的文件。 |
| `bbd sandbox storage export <package> --all\|--path <rel> [--move] [--user <n>]` | 将隔离文件导出（或移动）到共享存储的 `BigBrother/` 目录。 |
| `bbd sandbox storage clear <package> --all\|--path <rel> [--user <n>]` | 永久删除单个应用隔离存储中的文件。 |
| `bbd net activity <package> [--since <unix>] [--user <n>]` | 查看应用已记录的网络目的地及当前规则。 |
| `bbd net destination <package> <target> [--since <unix>] [--user <n>]` | 查看单个 `domain:<site>` 或 `ip:<address>` 的连接历史。 |
| `bbd net block <package> <target> [--user <n>]` | 为已隔离应用屏蔽 `domain:<name>`、`host:<name>`、`ip:<addr>` 或 `ip:<addr>:<port>`。 |
| `bbd net unblock <package> <target> [--user <n>]` | 移除一条目的地屏蔽规则。 |
| `bbd net clear <package> [--user <n>]` | 清空应用的网络访问记录（保留屏蔽规则）。 |

</details>

## 工作原理

内核中的 eBPF 程序观测文件打开、相关系统调用、命令执行、本地连接、netlink 请求和 Binder 事务，通过环形缓冲区交由 Rust 守护进程（`bbd`）分类并写入 SQLite。在监狱功能中，守护进程综合使用内核 `setresuid` 闸门挂载独立命名空间、常驻 Android `FrameworkHelper` 管理 AppOps 与权限状态、eBPF netfilter 链与 DNS 中继执行网络规则，以及可选的 LSPosed 或 Vector 模块拦截内容提供程序与系统框架调用。Android 应用以 root 身份读取守护进程输出的 JSON 数据。

记录管线详解见 [docs/how-it-works.md](docs/how-it-works.md)（英文），监狱机制详解见 [docs/sandbox.md](docs/sandbox.md)（英文）。

## 多语言支持

Big Brother 支持英语、简体中文、繁体中文、法语、德语、印尼语、日语、韩语、巴西葡萄牙语、俄语、西班牙语、土耳其语和越南语。应用默认跟随系统语言，Android 13 及以上可在系统设置的“应用语言”中单独切换。欢迎帮助完善各地译文，术语规范与校验检查见 [docs/translations.md](docs/translations.md)（英文）。

## 参与贡献

欢迎提交 Issue 和 Pull Request。编译、测试步骤及代码规范见 [CONTRIBUTING.md](CONTRIBUTING.md)（英文），参与社区交流请遵守 [行为准则](CODE_OF_CONDUCT.md)（英文）。

## 许可证

Copyright (C) 2026 Mercury Li

本程序是自由软件，可依据自由软件基金会发布的 GNU 通用公共许可证第 3 版重新发布和修改。详见 [LICENSE](LICENSE)。

eBPF 程序（`bb-ebpf/`）及其与守护进程共用的类型（`bb-common/`）会被加载到内核中，采用 GNU 通用公共许可证第 2 版或（由您选择）任何更新的版本，详见 [LICENSE-GPL-2.0](LICENSE-GPL-2.0)。

应用的模块划分参照 [Now in Android](https://github.com/android/nowinandroid)，与 [Blocker](https://github.com/lihenggui/blocker) 相同。Cargo 构建脚本基于 [aya-template](https://github.com/aya-rs/aya-template)。
