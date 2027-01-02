# Command line

English | [简体中文](commands.zh-CN.md)

Run `bbd` in a root shell. Where it is depends on how you set up recording:

- `/data/adb/big_brother_direct/bin/bbd` if you set it up in the app
- `/data/adb/modules/big_brother/bin/bbd` if you flashed the module

The commands for records and `bbd net activity` and `destination` print JSON.
`bbd sandbox` does with `--json`. Jail and network commands take `--user <n>` for
an app of another Android user. `bbd <command> --help` lists every option.

## Records

| Command | What it does |
| --- | --- |
| `bbd apps [--hours <n>]` | Summary per app, most recently active first |
| `bbd files [--uid <uid>] [--cat <cat>] [--topic <topic>] [--prefix <p>] [--contains <t>] [--hours <n>]` | Accessed paths, most recent first |
| `bbd history --uid <uid> --path <path> [--hours <n>]` | Each time an app touched a path |
| `bbd timeline [--hours <n>] [--before <unix>] [--limit <n>]` | Activity of all apps by hour |
| `bbd app-timeline --uid <uid> [--hours <n>] [--limit <n>]` | Activity of one app in order of time |
| `bbd sensors --uid <uid> [--hours <n>]` | When an app had sensors on, and the rates it asked for |
| `bbd screen --uid <uid> [--hours <n>]` | Screen captures, virtual displays and accessibility activity of an app |
| `bbd clipboard-probes --uid <uid> [--hours <n>]` | Counts of clipboard metadata checks by an app |
| `bbd stats` | Counters of the database and the daemon, and which probes work |
| `bbd selftest` | Attach each probe and check that it fires; the exit code is not zero if one does not |

Most commands for records take the UID of an app. To see what an app read on
shared storage in the last 24 hours:

```sh
uid=$(stat -c %u /data/data/com.example.app)
bbd files --uid $uid --cat storage --hours 24
```

`--cat` is one of `storage`, `device`, `system`, `process`, `provider`,
`network`, `command`, `personal`, `service` and `permission`. In the output, `ok`
and `fail` count what Android allowed and refused, and `mode` adds up what the
app did with a path: 1 opened it for reading, 2 for writing, 4 listed it, 8
checked whether it exists, 16 watched it.

## Jail

| Command | What it does |
| --- | --- |
| `bbd sandbox status` | Which parts of Jail work on this device |
| `bbd sandbox list` | Isolated and released apps, and what is in effect |
| `bbd sandbox enable <package>` | Isolate an app and the packages that share its UID |
| `bbd sandbox disable <package>\|--all` | End isolation. Isolated files and the virtual Android ID are kept |
| `bbd sandbox global [<item>=<mode> ...]` | Show or change the global settings |
| `bbd sandbox set <package> <item>=<mode> ...` | Change items for one app |
| `bbd sandbox auto [on\|off]` | Show or switch the isolation of newly installed apps |
| `bbd sandbox recent [<package>] [--hours <n>]` | When an app, or each isolated app, last asked for the data of each item; the last hour by default |

### Items and modes

Every item takes `on`, `off` (the app gets the real data) and, for one app,
`global` (follow the global settings).

| Item | In the app | More modes |
| --- | --- | --- |
| `storage` | Files and media | `selected_photos`, `photos` |
| `contacts` | Contacts | `selected:<row>.<digest>+…` |
| `messages` | Messages and call log | |
| `calendar` | Calendar | |
| `clipboard` | Clipboard | `ask` |
| `accounts` | Accounts | |
| `location` | Location | `coarse`, `foreground` |
| `camera` | Camera | `foreground` |
| `microphone` | Microphone | `foreground` |
| `body_sensors` | Body sensors and activity | |
| `nearby_devices` | Nearby devices | |
| `notification_content` | Notification content | |
| `screen_content` | Screen content | |
| `device_ids` | Device identifiers | |
| `installed_apps` | Installed apps | `allow:<package>+…` |
| `cpu_info` | Processor information | `chip:<id>` |
| `debug_state` | Debugging status | |
| `root_state` | Root status | |
| `bootloader_state` | Bootloader status | |
| `accessibility_state` | Accessibility status | |
| `network` | Block network | |
| `network_record` | Record connections (per app) | |

```sh
bbd sandbox enable com.example.app
bbd sandbox set com.example.app camera=foreground location=coarse
bbd sandbox set com.example.app camera=global      # follow the global settings again
bbd sandbox set com.example.app installed_apps=allow:com.example.reader
bbd sandbox global storage=selected_photos
```

The app writes the references in `contacts=selected:` when you choose contacts.
They are described in [Selected contacts](sandbox.md#selected-contacts).

## Isolated storage

| Command | What it does |
| --- | --- |
| `bbd sandbox share <package> <folder>` | Let the app read, change and delete the files in a folder of the device's storage, such as `Documents/Notes` |
| `bbd sandbox unshare <package> <folder>` | Stop sharing the folder. Its files stay |
| `bbd sandbox storage summary` | Number and size of the files of every app |
| `bbd sandbox storage list <package>` | Files of one app |
| `bbd sandbox storage export <package> --all\|--path <rel> [--move]` | Copy or move files to `BigBrother/` in shared storage |
| `bbd sandbox storage clear <package> --all\|--path <rel>` | Delete files |

## Network

| Command | What it does |
| --- | --- |
| `bbd net activity <package> --since <unix>` | Where an app connected, and its rules |
| `bbd net destination <package> <target> --since <unix>` | Connections to one `domain:<name>` or `ip:<address>` |
| `bbd net block <package> <target>` | Block a destination for an isolated app: `domain:<name>` with its subdomains, `host:<name>` for one name, or `ip:<address>[:<port>]`. Recording connections is not needed for this |
| `bbd net unblock <package> <target>` | Remove the rule |
| `bbd net clear <package>` | Delete the network records of an app; rules stay |

```sh
bbd sandbox set com.example.app network_record=on
bbd net activity com.example.app --since $(($(date +%s) - 86400))   # the last 24 hours
bbd net block com.example.app domain:adnet.example       # a domain and its subdomains
bbd net block com.example.app host:t.example.com         # one name
bbd net block com.example.app ip:203.0.113.7:8080        # one port; without it, every port
```
