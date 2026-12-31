# Big Brother

[![CI](https://github.com/lihenggui/bigbrother/actions/workflows/ci.yml/badge.svg)](https://github.com/lihenggui/bigbrother/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/lihenggui/bigbrother)](https://github.com/lihenggui/bigbrother/releases/latest)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)

[English](README.md) | 简体中文

Big Brother 记录已 root 的 Android 手机上各个应用对数据的访问：打开了哪些文件，什么时候使用相机、麦克风或位置，哪些应用在收集设备标识符或已安装应用列表。**监狱**功能可以让应用照常运行，同时用空数据或虚拟数据代替你的真实数据。

<p>
  <img src="fastlane/metadata/android/zh-CN/images/phoneScreenshots/1_overview.png" width="24%" alt="概览：获取了个人数据的应用数量，以及每类数据由哪些应用获取">
  <img src="fastlane/metadata/android/zh-CN/images/phoneScreenshots/2_app_detail.png" width="24%" alt="应用详情：已获取和未获取的个人数据">
  <img src="fastlane/metadata/android/zh-CN/images/phoneScreenshots/3_timeline.png" width="24%" alt="时间线：各应用获取个人数据的时间">
  <img src="android/feature/jail/impl/src/test/screenshots/JailAppRecentActivity_phone_zh.png" width="24%" alt="监狱：单应用的隔离设置与近期访问动态">
</p>
<p>
  <img src="fastlane/metadata/android/zh-CN/images/tenInchScreenshots/1_list_detail.png" width="98%" alt="平板上：应用列表与所选应用的详情并排显示">
</p>

截图中的应用和记录均为示例数据。

## 能做什么

**记录**涵盖共享存储中的文件、设备标识符、剪贴板、传感器、录屏、敏感权限，以及 root 与模拟器检测。可以按应用、时间或数据类别查看，也可以搜索。记录保存在本机，最长 30 天。

**监狱**里的应用看到的是独立的空存储、空的通讯录和日历，以及专用的虚拟 Android ID，权限在系统中仍显示为已授权。每个隔离项都可以统一设置，也可以按应用单独设置。还可以禁止应用联网、记录它连接了哪里，或只阻止某个域名。

各类记录和隔离项的说明见[使用指南](docs/guide.zh-CN.md)。

## 环境要求

- Android 12 及以上，64 位手机、平板或模拟器（`arm64` 或 `x86_64`）
- 内核 5.10 及以上；除 `arm64` 设备的 5.10 内核外，还需启用 BTF。出厂系统为 Android 12 及以上的设备大多符合；不确定时可以直接安装，点按**启用记录**后应用会检查并提示
- 通过 [KernelSU](https://kernelsu.org)、[Magisk](https://github.com/topjohnwu/Magisk) 或 [APatch](https://apatch.dev) 获取的 root 权限
- 可选：[LSPosed](https://github.com/LSPosed/LSPosed) 或 [Vector](https://github.com/JingMatrix/Vector)（Xposed API 101 及以上），用于启用[这些功能](docs/guide.zh-CN.md#lsposed-或-vector-增加的功能)

## 安装

1. 从 [Releases](https://github.com/lihenggui/bigbrother/releases/latest) 下载并安装 `big_brother-<version>.apk`。
2. 打开 Big Brother，授予 root 权限，点按**启用记录**。记录立即开始，**设置**中会显示**正在记录**。
3. 如果使用 LSPosed 或 Vector，请在其中启用 Big Brother，保留推荐的作用域并重启设备。在**设置 › LSPosed 或 Vector 模块**中可以查看当前的选择，并添加缺少的作用域。

也可以[作为 root 模块刷入](docs/guide.zh-CN.md#作为-root-模块安装)，在 root 管理器中统一管理。

## 隔离第一个应用

1. 打开**监狱**，点按**添加应用**，勾选应用后点按**隔离**。正在运行的应用会关闭并重新启动。
2. 打开这个应用，照常使用。
3. 回到它的监狱页面。标有**最近请求**的项目，就是应用在过去 1 小时内请求过的数据。
4. 如果某个功能需要其中一项，点开该项，选择应用能得到什么，例如相机选**仅在使用期间允许**，文件选**仅选定照片和视频**。关闭这一项，应用就会得到真实数据。

用来拍照、通话或导航的应用，建议先在**监狱 › 全局设置**中选择**日常均衡**，相机、麦克风和位置在使用期间可用。不想再隔离时，在应用的监狱页面点按**解除隔离**。

## 更新

直接覆盖安装新版 APK，或刷入新版 `.apk.zip`，然后打开一次 Big Brother 完成更新。记录、监狱设置和隔离文件都会保留。

从早于 v0.3.0 的版本更新时，请先解除所有隔离，移除旧模块和应用，再安装最新版本。

## 卸载

1. 如果隔离过应用，从[隔离存储](docs/guide.zh-CN.md#应用在隔离期间保存的文件)导出要保留的文件。
2. 点按**设置 › 移除记录功能**。所有应用会解除隔离，恢复原有权限和真实数据，记录也会删除。如果是在 root 管理器中刷入的模块，请改为在 root 管理器中移除并重启。
3. 卸载应用。

## 常见问题

### 没有 LSPosed 或 Vector 能用吗？

可以，记录和监狱的大部分项目只需 root。LSPosed 或 Vector 会增加[内容提供程序记录，以及隐藏设备标识符和已安装的应用](docs/guide.zh-CN.md#lsposed-或-vector-增加的功能)。

### 怎么用被隔离的应用发照片？

在应用的监狱页面打开**文件和媒体**，选择**仅选定照片和视频**（Android 14 及以上）。应用申请照片权限时，由你选择它能读取哪些照片。选择**允许照片和视频**（Android 13 及以上）则共享整个相册，应用只能读取。Android 12 请关闭**文件和媒体**，让应用读取真实文件。

### 怎么让被隔离的应用使用已有的文件？

在应用的监狱页面点按**添加文件夹**，选择要共享的文件夹。应用可以读取、修改和删除[其中的文件](docs/guide.zh-CN.md#共享文件夹)，其余内容仍然隐藏。

### 被隔离的应用保存的文件在哪？

在它的监狱页面打开**隔离存储**即可[查看和导出](docs/guide.zh-CN.md#应用在隔离期间保存的文件)，解除隔离后也能找到。

### 显示“未生效”的项目怎么启用？

应用的监狱页面会写明要启用哪个组件，启用前按 Android 的权限处理。设备标识符、已安装的应用、调试状态和无障碍状态需要在 LSPosed 或 Vector 中启用**系统框架**作用域，然后重启设备。

## 隐私

所有功能都在本机运行，应用没有 `INTERNET` 权限，记录仅 root 可读。导出的日志不含记录到的路径、包名和搜索词。

## 文档

- [使用指南](docs/guide.zh-CN.md)：看懂记录、各隔离项和网络规则
- [命令行](docs/commands.zh-CN.md)：在 root shell 中使用 `bbd`
- [工作原理](docs/how-it-works.md)和[监狱的实现](docs/sandbox.md)（英文）
- [安全说明](SECURITY.md)（英文）：对设备的改动，以及如何报告漏洞

## 参与贡献

欢迎提交 [Issue](https://github.com/lihenggui/bigbrother/issues) 和 Pull Request，反馈问题时请附上**设置 › 导出日志**导出的文件。编译和测试方法见 [CONTRIBUTING.md](CONTRIBUTING.md)（英文）。应用支持 13 种语言，改进译文请参阅 [docs/translations.md](docs/translations.md)（英文）。参与时请遵守[行为准则](CODE_OF_CONDUCT.md)（英文）。

## 许可证

Copyright (C) 2026 Mercury Li

本程序是自由软件，可依据自由软件基金会发布的 GNU 通用公共许可证第 3 版重新发布和修改。详见 [LICENSE](LICENSE)。

eBPF 程序（`bb-ebpf/`）及其与守护进程共用的类型（`bb-common/`）会被加载到内核中，采用 GNU 通用公共许可证第 2 版或（由您选择）任何更新的版本，详见 [LICENSE-GPL-2.0](LICENSE-GPL-2.0)。

应用的模块划分参照 [Now in Android](https://github.com/android/nowinandroid)，与 [Blocker](https://github.com/lihenggui/blocker) 相同。Cargo 构建脚本基于 [aya-template](https://github.com/aya-rs/aya-template)。
