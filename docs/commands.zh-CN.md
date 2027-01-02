# 命令行

[English](commands.md) | 简体中文

在 root shell 中运行 `bbd`。路径取决于启用方式：

- `/data/adb/big_brother_direct/bin/bbd`：在应用内启用
- `/data/adb/modules/big_brother/bin/bbd`：在 root 管理器中刷入模块

记录类命令以及 `bbd net activity`、`destination` 输出 JSON，`bbd sandbox` 加上 `--json` 后输出 JSON。监狱和网络命令用 `--user <n>` 指定其他 Android 用户的应用。运行 `bbd <命令> --help` 查看全部选项。

## 记录

| 命令 | 说明 |
| --- | --- |
| `bbd apps [--hours <n>]` | 按应用汇总，最近活跃的在前 |
| `bbd files [--uid <uid>] [--cat <cat>] [--topic <topic>] [--prefix <p>] [--contains <t>] [--hours <n>]` | 访问过的路径，最近的在前 |
| `bbd history --uid <uid> --path <path> [--hours <n>]` | 某个应用每次访问某路径的记录 |
| `bbd timeline [--hours <n>] [--before <unix>] [--limit <n>]` | 全部应用按小时的活动 |
| `bbd app-timeline --uid <uid> [--hours <n>] [--limit <n>]` | 单个应用按时间排列的活动 |
| `bbd sensors --uid <uid> [--hours <n>]` | 应用使用传感器的时段和请求的采样率 |
| `bbd screen --uid <uid> [--hours <n>]` | 应用的录屏、虚拟屏幕和无障碍活动 |
| `bbd clipboard-probes --uid <uid> [--hours <n>]` | 应用查询剪贴板元数据的次数统计 |
| `bbd stats` | 数据库和守护进程的计数，以及各探针是否可用 |
| `bbd selftest` | 逐一验证探针能否触发，有未触发的则返回非零退出码 |

多数记录类命令需要应用的 UID。例如，查看应用最近 24 小时在共享存储中访问了什么：

```sh
uid=$(stat -c %u /data/data/com.example.app)
bbd files --uid $uid --cat storage --hours 24
```

`--cat` 可选 `storage`、`device`、`system`、`process`、`provider`、`network`、`command`、`personal`、`service` 和 `permission`。输出中的 `ok` 和 `fail` 是系统允许和拒绝的次数；`mode` 是各种操作相加的值：1 为以读取方式打开，2 为以写入方式打开，4 为列出，8 为检查是否存在，16 为监听。

## 监狱

| 命令 | 说明 |
| --- | --- |
| `bbd sandbox status` | 本机可用的监狱组件 |
| `bbd sandbox list` | 已隔离和已解除隔离的应用，以及实际生效情况 |
| `bbd sandbox enable <package>` | 隔离应用及与它共享 UID 的包 |
| `bbd sandbox disable <package>\|--all` | 解除隔离，保留隔离文件和虚拟 Android ID |
| `bbd sandbox global [<item>=<mode> ...]` | 查看或修改全局设置 |
| `bbd sandbox set <package> <item>=<mode> ...` | 修改单个应用的隔离项 |
| `bbd sandbox auto [on\|off]` | 查看或开关新装应用的自动隔离 |
| `bbd sandbox recent [<package>] [--hours <n>]` | 指定应用或每个已隔离应用最近一次请求各项数据的时间，默认查看最近 1 小时 |

### 隔离项与模式

每一项都可设为 `on`、`off`（应用拿到真实数据），单个应用还可设为 `global`（跟随全局设置）。

| 隔离项 | 界面名称 | 其他模式 |
| --- | --- | --- |
| `storage` | 文件和媒体 | `selected_photos`, `photos` |
| `contacts` | 通讯录 | `selected:<row>.<digest>+…` |
| `messages` | 短信和通话记录 | |
| `calendar` | 日历 | |
| `clipboard` | 剪贴板 | `ask` |
| `accounts` | 账户 | |
| `location` | 位置信息 | `coarse`, `foreground` |
| `camera` | 相机 | `foreground` |
| `microphone` | 麦克风 | `foreground` |
| `body_sensors` | 身体传感器和健身运动 | |
| `nearby_devices` | 附近设备 | |
| `notification_content` | 通知内容 | |
| `screen_content` | 屏幕内容 | |
| `device_ids` | 设备标识符 | |
| `installed_apps` | 已安装的应用 | `allow:<package>+…` |
| `cpu_info` | 处理器信息 | `chip:<id>` |
| `debug_state` | 调试状态 | |
| `root_state` | Root 状态 | |
| `bootloader_state` | Bootloader 状态 | |
| `accessibility_state` | 无障碍状态 | |
| `network` | 禁止联网 | |
| `network_record` | 记录网络连接（仅按应用设置） | |

```sh
bbd sandbox enable com.example.app
bbd sandbox set com.example.app camera=foreground location=coarse
bbd sandbox set com.example.app camera=global      # 恢复跟随全局设置
bbd sandbox set com.example.app installed_apps=allow:com.example.reader
bbd sandbox global storage=selected_photos
```

`contacts=selected:` 中的引用由应用在你选择联系人时生成，格式见 [Selected contacts](sandbox.md#selected-contacts)（英文）。

## 隔离存储

| 命令 | 说明 |
| --- | --- |
| `bbd sandbox share <package> <folder>` | 让应用读取、修改和删除设备存储中某个文件夹（如 `Documents/Notes`）里的文件 |
| `bbd sandbox unshare <package> <folder>` | 停止共享文件夹，其中的文件不受影响 |
| `bbd sandbox storage summary` | 各应用的文件数量和大小 |
| `bbd sandbox storage list <package>` | 单个应用的文件 |
| `bbd sandbox storage export <package> --all\|--path <rel> [--move]` | 把文件复制或移动到共享存储的 `BigBrother/` |
| `bbd sandbox storage clear <package> --all\|--path <rel>` | 删除文件 |

## 网络

| 命令 | 说明 |
| --- | --- |
| `bbd net activity <package> --since <unix>` | 应用连接过的目标和现有规则 |
| `bbd net destination <package> <target> --since <unix>` | 与某个 `domain:<名称>` 或 `ip:<地址>` 的连接 |
| `bbd net block <package> <target>` | 为已隔离应用阻止某个目标：`domain:<域名>`（含子域名）、`host:<主机名>`（单个名称）或 `ip:<地址>[:<端口>]`。无需开启连接记录 |
| `bbd net unblock <package> <target>` | 移除规则 |
| `bbd net clear <package>` | 删除应用的网络记录，规则保留 |

```sh
bbd sandbox set com.example.app network_record=on
bbd net activity com.example.app --since $(($(date +%s) - 86400))   # 最近 24 小时
bbd net block com.example.app domain:adnet.example       # 域名及其子域名
bbd net block com.example.app host:t.example.com         # 单个主机名
bbd net block com.example.app ip:203.0.113.7:8080        # 单个端口；不写端口则为所有端口
```
