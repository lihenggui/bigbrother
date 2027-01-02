// Copyright (C) 2026 Mercury Li
//
// This program is free software: you can redistribute it and/or modify
// it under the terms of the GNU General Public License version 3 as
// published by the Free Software Foundation.
//
// This program is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty of
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
// GNU General Public License for more details.
//
// You should have received a copy of the GNU General Public License
// along with this program. If not, see <https://www.gnu.org/licenses/>.

//! big_brother daemon and query tool.
//!
//! `bbd run` records what apps read and probe and stores it; the other
//! subcommands read the database and print JSON for the app.

mod appops;
mod backoff;
mod binder;
mod btf;
mod chip;
mod clock;
mod commands;
mod control;
mod daemon;
mod dir;
mod helper;
mod layout;
mod lifecycle;
mod log;
mod mounts;
mod net;
mod netctl;
mod packages;
mod paths;
mod personal;
mod probes;
mod proc;
#[cfg(test)]
mod protocol_cases;
mod record;
mod report;
mod rules;
mod sandbox;
mod sandbox_item;
mod sandbox_recent;
mod screen;
mod selftest;
mod sensors;
mod spool;
mod store;
mod sync;
mod syscalls;
#[cfg(test)]
mod test_sync;
mod topic;
mod tracer;

use std::{
    fs, io,
    os::{fd::AsRawFd as _, unix::fs::MetadataExt as _},
    path::{Path, PathBuf},
};

use clap::{Parser, Subcommand};
use clock::now;
use sandbox_item::{Item, Mode};
use serde::Serialize;

#[derive(Parser)]
#[command(
    version = env!("BB_VERSION"),
    about = "Records which apps open user files and device/system information"
)]
struct Cli {
    /// Database file.
    #[arg(long, global = true, env = "BB_DB", default_value = store::DEFAULT_DB)]
    db: PathBuf,

    #[command(subcommand)]
    command: Command,
}

#[derive(clap::Args)]
struct HistoryArgs {
    #[arg(long)]
    uid: u32,
    /// The path exactly as recorded (repeat for several).
    #[arg(long, required = true)]
    path: Vec<String>,
    /// Restrict history to isolated processes (true) or the app itself (false).
    #[arg(long, action = clap::ArgAction::Set)]
    isolated: Option<bool>,
    /// Only the last N hours (default: everything).
    #[arg(long)]
    hours: Option<u32>,
}

#[derive(clap::Args)]
struct AppTimelineArgs {
    #[arg(long)]
    uid: u32,
    /// Only the last N hours (default: everything).
    #[arg(long, conflicts_with_all = ["cursor", "since", "until"])]
    hours: Option<u32>,
    /// Inclusive start unix timestamp (default: 0).
    #[arg(long, conflicts_with = "cursor")]
    since: Option<i64>,
    /// Exclusive end unix timestamp (default: now + 1).
    #[arg(long, conflicts_with = "cursor")]
    until: Option<i64>,
    /// Opaque continuation token from the previous page's `next_cursor`.
    #[arg(long)]
    cursor: Option<String>,
    /// Maximum entries returned on this page.
    #[arg(
        long,
        default_value_t = report::DEFAULT_LIMIT,
        value_parser = clap::value_parser!(u16).range(1..=i64::from(report::MAX_LIMIT))
    )]
    limit: u16,
    /// Include full-range sparse hourly observation counts on this page.
    #[arg(long)]
    activity: bool,
}

#[derive(Subcommand)]
enum Command {
    /// Trace and record until interrupted. Requires root.
    Run {
        /// Delete records older than this many days.
        #[arg(long, default_value_t = 30)]
        retention_days: u32,
        /// Also print every recorded event.
        #[arg(short, long)]
        verbose: bool,
        /// Measure the CPU time spent in the eBPF programs; printed on exit.
        #[arg(long)]
        profile: bool,
        /// Print events that reach userspace only to be discarded (diagnostic).
        #[arg(long, hide = true)]
        explain_discards: bool,
        /// Leave the LSPosed hook's records, and the sandbox, for another
        /// daemon (diagnostic).
        #[arg(long, hide = true)]
        no_provider_events: bool,
        #[arg(long, default_value = packages::PACKAGES_LIST, hide = true)]
        packages_list: String,
    },
    /// Per-app summary, most recently active first.
    Apps {
        /// Only the last N hours (default: everything).
        #[arg(long)]
        hours: Option<u32>,
    },
    /// Accessed paths, most recent first.
    Files {
        /// Only these uids (repeat for several).
        #[arg(long)]
        uid: Vec<u32>,
        /// Only these categories (repeat for several).
        #[arg(long, value_enum)]
        cat: Vec<record::Category>,
        /// Only records with this topic; a record without one matches by its path.
        #[arg(long)]
        topic: Option<String>,
        /// Only paths starting with this prefix.
        #[arg(long)]
        prefix: Option<String>,
        /// Only paths containing this text, ignoring ASCII case.
        #[arg(long)]
        contains: Option<String>,
        /// Only the last N hours (default: everything).
        #[arg(long)]
        hours: Option<u32>,
        #[arg(long, default_value_t = 200)]
        limit: u32,
        #[arg(long, default_value_t = 0)]
        offset: u32,
    },
    /// Each time one app touched one path, most recent first.
    History(HistoryArgs),
    /// Each app's activity per hour and kind, most recent first, a page at a time.
    Timeline {
        /// Only the last N hours (default: everything).
        #[arg(long)]
        hours: Option<u32>,
        /// Only hours that start before this unix time (default: now); the
        /// `next_before` of the previous page.
        #[arg(long)]
        before: Option<i64>,
        /// Entries after which the page ends, once its last hour is complete.
        #[arg(long, default_value_t = 300)]
        limit: usize,
    },
    /// One app's chronological activity, most recent first, a page at a time.
    AppTimeline(AppTimelineArgs),
    /// The periods one app had sensors on, most recent first.
    Sensors {
        #[arg(long)]
        uid: u32,
        /// Only periods that overlap the last N hours (default: everything).
        #[arg(long)]
        hours: Option<u32>,
    },
    /// Screen captures, virtual displays, accessibility activity, and
    /// permission to capture without asking for one app, open periods first.
    Screen {
        #[arg(long)]
        uid: u32,
        /// Only periods that overlap the last N hours (default: everything).
        #[arg(long)]
        hours: Option<u32>,
    },
    /// Clipboard metadata probe counts for one app.
    ClipboardProbes {
        #[arg(long)]
        uid: u32,
        /// Only the last N hours (default: everything).
        #[arg(long)]
        hours: Option<u32>,
    },
    /// Database and daemon counters.
    Stats {
        /// Skip access totals and time bounds when reading recorder status.
        #[arg(long)]
        status_only: bool,
    },
    /// Attach the probes and check that each fires; exits non-zero if one
    /// does not. Requires root.
    Selftest {
        /// Which eBPF object variant to test (auto tries task-storage, then legacy).
        #[arg(long, value_enum, default_value_t = probes::Backend::Auto)]
        backend: probes::Backend,
    },
    /// Put apps in the sandbox and take them out again. Needs the daemon.
    Sandbox {
        /// Print the daemon's answer as JSON.
        #[arg(long, global = true)]
        json: bool,
        #[command(subcommand)]
        command: SandboxCommand,
    },
    /// The network of apps in the sandbox: where the ones whose connections
    /// are recorded connected to, and the destinations apps are kept from.
    Net {
        /// Print the daemon's answer as JSON.
        #[arg(long, global = true)]
        json: bool,
        #[command(subcommand)]
        command: NetCommand,
    },
    /// The app ops helper's lines that give every sandboxed app its app ops
    /// back, read from the database; for uninstall.sh, which may run without
    /// the daemon.
    #[command(hide = true)]
    SandboxRestoreLines,
    /// Let optional starts go and remove optional recording resolver covers
    /// after the daemon has exited.
    #[command(hide = true)]
    SandboxDetachCovers,
    /// Remove sandbox networking from the running device after stopping the daemon.
    #[command(hide = true)]
    SandboxRemoveNetwork,
    /// Detach all pre-mounted storage=photos FUSE instances during module removal.
    #[command(hide = true)]
    SandboxTeardownMediafs,
    /// Serve a detached dual-source FUSE filesystem for one storage=photos sandbox.
    #[command(hide = true)]
    Mediafs(sandbox::mediafs::MediaFsArgs),
    /// Check the database before replacing the installed module.
    #[command(hide = true)]
    ModuleCheckDb,
    /// Check that files can be recorded on this kernel before the module is
    /// installed.
    #[command(hide = true)]
    ModuleCheckKernel,
    /// Stop the module processes before an update or removal.
    #[command(hide = true)]
    ModuleStop { module: PathBuf },
    /// Write files or directories through to the disk. Toybox's sync can
    /// only write every filesystem.
    #[command(hide = true)]
    ModuleSync {
        #[arg(required = true)]
        paths: Vec<PathBuf>,
    },
    /// Publish a fully prepared module directory with one filesystem operation.
    #[command(hide = true)]
    ModuleExchange { staged: PathBuf, installed: PathBuf },
}

#[derive(Subcommand)]
enum NetCommand {
    /// Where an app connected to since a time, as JSON: by site and by
    /// address, with what it is kept from.
    Activity {
        package: String,
        #[command(flatten)]
        chart: netctl::ChartOptions,
        /// Android user the app is installed for.
        #[arg(long, default_value_t = 0)]
        user: u32,
    },
    /// One destination of an app with the chart of its connections:
    /// `domain:<site>` or `ip:<address>`.
    Destination {
        package: String,
        target: String,
        #[command(flatten)]
        chart: netctl::ChartOptions,
        #[arg(long, default_value_t = 0)]
        user: u32,
    },
    /// Keep an app from a destination: `domain:example.com` (and the names
    /// under it), `host:t.example.com`, `ip:203.0.113.7` or
    /// `ip:203.0.113.7:8080`. Needs the daemon.
    Block {
        package: String,
        target: String,
        /// The destination was typed, not chosen among the records.
        #[arg(long)]
        manual: bool,
        #[arg(long, default_value_t = 0)]
        user: u32,
    },
    /// Stop keeping an app from a destination. Needs the daemon.
    Unblock {
        package: String,
        target: String,
        #[arg(long, default_value_t = 0)]
        user: u32,
    },
    /// Delete what is recorded of an app's network. Needs the daemon.
    Clear {
        package: String,
        #[arg(long, default_value_t = 0)]
        user: u32,
    },
}

#[derive(Subcommand)]
enum SandboxCommand {
    /// Sandbox an app, with every package that shares its uid.
    Enable {
        package: String,
        /// Android user the app is installed for.
        #[arg(long, default_value_t = 0)]
        user: u32,
    },
    /// Take an app out of the sandbox; it keeps its sandbox identity.
    Disable {
        #[arg(required_unless_present = "all")]
        package: Option<String>,
        /// Android user the app is installed for.
        #[arg(long, default_value_t = 0)]
        user: u32,
        /// Require the entry to match this exact Linux UID before disabling.
        #[arg(long, conflicts_with = "all")]
        uid: Option<u32>,
        /// Require the entry to match this exact sandbox installation ID before disabling.
        #[arg(long, conflicts_with = "all")]
        install_id: Option<String>,
        /// Take every app out.
        #[arg(long, conflicts_with = "package")]
        all: bool,
    },
    /// Apps in the sandbox, enabled or not.
    List,
    /// Whether each part of the sandbox works on this device.
    Status,
    /// Set what the sandbox does to an app, item by item, as ITEM=MODE:
    /// MODE is off, on, (for storage) selected_photos or photos, (for
    /// clipboard) ask, (for location) coarse, (for location, camera and
    /// microphone) foreground, (for installed_apps) allow:pkg.one+pkg.two,
    /// (for contacts) selected:ROW.DIGEST+ROW.DIGEST, or global to follow the
    /// global settings again.
    Set {
        package: String,
        #[arg(required = true, value_parser = parse_setting)]
        settings: Vec<(Item, Option<Mode>)>,
        /// Android user the app is installed for.
        #[arg(long, default_value_t = 0)]
        user: u32,
    },
    /// Share a folder of the device's storage, such as Documents/Notes, with
    /// an app whose storage is isolated: the app reads and writes the files
    /// in it.
    Share {
        package: String,
        folder: String,
        /// Android user the app is installed for.
        #[arg(long, default_value_t = 0)]
        user: u32,
    },
    /// Stop sharing a folder with an app; the files in it stay.
    Unshare {
        package: String,
        folder: String,
        /// Android user the app is installed for.
        #[arg(long, default_value_t = 0)]
        user: u32,
    },
    /// Read the global settings or set ITEM=MODE defaults, including
    /// contacts=selected:ROW.DIGEST+ROW.DIGEST for apps without an override.
    Global {
        #[arg(value_parser = parse_global_setting)]
        settings: Vec<(Item, Mode)>,
    },
    /// Whether apps installed from now on are sandboxed, with the global
    /// settings, before they first start; with on or off, change it.
    /// Turning it on leaves every app installed now as it is.
    Auto {
        #[arg(value_enum)]
        state: Option<Switch>,
    },
    /// Latest recorded access per sandbox item for one isolated app, or for
    /// each of them without a package.
    Recent {
        package: Option<String>,
        /// Android user the app is installed for.
        #[arg(long, default_value_t = 0, requires = "package")]
        user: u32,
        /// Only the last N hours.
        #[arg(long, default_value_t = 1)]
        hours: u32,
    },
    /// Inspect, export or clear files saved in an app's isolated storage.
    Storage {
        #[command(subcommand)]
        command: StorageCommand,
    },
}

#[derive(Subcommand)]
enum StorageCommand {
    /// Receive a framed document on stdin for a pinned, isolated app.
    Import,
    /// File counts and sizes in isolated storage for every sandboxed or released app.
    Summary {
        /// Restrict to one Android user (default: every user).
        #[arg(long)]
        user: Option<u32>,
    },
    /// Files saved in one app's isolated storage.
    List {
        package: String,
        /// Android user the app is installed for.
        #[arg(long, default_value_t = 0)]
        user: u32,
        /// Restrict lookup to one exact sandbox UID (avoids targeting a reinstalled UID).
        #[arg(long)]
        uid: Option<u32>,
        /// Restrict lookup to one exact sandbox installation cookie.
        #[arg(long)]
        install_id: Option<String>,
    },
    /// Export files from isolated storage to shared storage under BigBrother/.
    Export {
        package: String,
        /// Android user the app is installed for.
        #[arg(long, default_value_t = 0)]
        user: u32,
        /// Restrict lookup to one exact sandbox UID.
        #[arg(long)]
        uid: Option<u32>,
        /// Restrict lookup to one exact sandbox installation cookie.
        #[arg(long)]
        install_id: Option<String>,
        /// Export every user file in isolated storage.
        #[arg(long, conflicts_with_all = ["path", "paths_json"])]
        all: bool,
        /// Relative path inside isolated storage (repeatable).
        #[arg(long, conflicts_with = "paths_json")]
        path: Vec<String>,
        /// Read a JSON array of relative paths from stdin.
        #[arg(long)]
        paths_json: bool,
        /// Remove each source file from isolated storage after copying and syncing.
        #[arg(long = "move")]
        move_files: bool,
    },
    /// Delete files from an app's isolated storage.
    Clear {
        package: String,
        /// Android user the app is installed for.
        #[arg(long, default_value_t = 0)]
        user: u32,
        /// Restrict lookup to one exact sandbox UID.
        #[arg(long)]
        uid: Option<u32>,
        /// Restrict lookup to one exact sandbox installation cookie.
        #[arg(long)]
        install_id: Option<String>,
        /// Delete every user file in isolated storage.
        #[arg(long, conflicts_with_all = ["path", "paths_json"])]
        all: bool,
        /// Relative path inside isolated storage (repeatable).
        #[arg(long, conflicts_with = "paths_json")]
        path: Vec<String>,
        /// Read a JSON array of relative paths from stdin.
        #[arg(long)]
        paths_json: bool,
    },
}

#[derive(Clone, Copy, PartialEq, Eq, clap::ValueEnum)]
enum Switch {
    On,
    Off,
}

/// `ITEM=MODE`, where `global` stands for no mode of the app's own.
fn parse_setting(text: &str) -> Result<(Item, Option<Mode>), String> {
    let (item, mode) = text
        .split_once('=')
        .ok_or_else(|| format!("{text}: not ITEM=MODE"))?;
    let item = Item::from_name(item).ok_or_else(|| format!("{item}: no such item"))?;
    if mode == "global" {
        return Ok((item, None));
    }
    let mode = Mode::parse(mode).ok_or_else(|| {
        if mode.starts_with("selected:") {
            "invalid contact selection".to_owned()
        } else if mode.starts_with("allow:") {
            "invalid visible app list".to_owned()
        } else {
            format!("{mode}: no such mode")
        }
    })?;
    Ok((item, Some(mode)))
}

fn parse_global_setting(text: &str) -> Result<(Item, Mode), String> {
    match parse_setting(text)? {
        (item, Some(mode)) => Ok((item, mode)),
        (_, None) => Err(format!("{text}: the global settings need a mode")),
    }
}

fn sandbox_command(db: &Path, command: SandboxCommand, json: bool) -> anyhow::Result<()> {
    let request = match command {
        SandboxCommand::Recent {
            package,
            user,
            hours,
        } => {
            return sandbox_recent::command(db, package.as_deref(), user, since(Some(hours)), json);
        }
        SandboxCommand::Storage { command } => {
            return storage_command(db, command, json);
        }
        SandboxCommand::Enable { package, user } => {
            control::Request::SandboxEnable { package, user }
        }
        SandboxCommand::Disable {
            package: Some(package),
            user,
            uid,
            install_id,
            ..
        } => control::Request::SandboxDisable {
            package,
            user,
            uid,
            install_id,
        },
        // Without a package only with `--all`.
        SandboxCommand::Disable { package: None, .. } => control::Request::SandboxDisableAll,
        SandboxCommand::List => control::Request::SandboxList,
        SandboxCommand::Status => control::Request::SandboxStatus,
        SandboxCommand::Set {
            package,
            settings,
            user,
        } => control::Request::SandboxSet {
            package,
            user,
            settings: settings.into_iter().collect(),
        },
        SandboxCommand::Share {
            package,
            folder,
            user,
        } => control::Request::SandboxShare {
            package,
            user,
            folder,
        },
        SandboxCommand::Unshare {
            package,
            folder,
            user,
        } => control::Request::SandboxUnshare {
            package,
            user,
            folder,
        },
        SandboxCommand::Global { settings } if settings.is_empty() => {
            control::Request::SandboxGlobal
        }
        SandboxCommand::Global { settings } => control::Request::SandboxSetGlobal {
            settings: settings.into_iter().collect(),
        },
        SandboxCommand::Auto { state: None } => control::Request::SandboxAuto,
        SandboxCommand::Auto { state: Some(state) } => control::Request::SandboxSetAuto {
            on: state == Switch::On,
        },
    };
    sandbox::command(db, request, json)
}

fn storage_command(db: &Path, command: StorageCommand, json: bool) -> anyhow::Result<()> {
    match command {
        StorageCommand::Import => sandbox::storage::import_command(db),
        StorageCommand::Summary { user } => sandbox::storage::summary_command(db, user, json),
        StorageCommand::List {
            package,
            user,
            uid,
            install_id,
        } => sandbox::storage::list_command(db, &package, user, uid, install_id.as_deref(), json),
        StorageCommand::Export {
            package,
            user,
            uid,
            install_id,
            all,
            path,
            paths_json,
            move_files,
        } => {
            let selection = storage_selection(all, path, paths_json)?;
            sandbox::storage::export_command(
                db,
                &package,
                user,
                uid,
                install_id.as_deref(),
                selection,
                move_files,
                json,
            )
        }
        StorageCommand::Clear {
            package,
            user,
            uid,
            install_id,
            all,
            path,
            paths_json,
        } => {
            let selection = storage_selection(all, path, paths_json)?;
            sandbox::storage::clear_command(
                db,
                &package,
                user,
                uid,
                install_id.as_deref(),
                selection,
                json,
            )
        }
    }
}

fn storage_selection(
    all: bool,
    paths: Vec<String>,
    paths_json: bool,
) -> anyhow::Result<sandbox::storage::Selection> {
    if all {
        Ok(sandbox::storage::Selection::All)
    } else if paths_json {
        let parsed = sandbox::storage::read_paths_json_from_stdin()?;
        anyhow::ensure!(!parsed.is_empty(), "no paths provided in JSON array");
        Ok(sandbox::storage::Selection::Paths(parsed))
    } else if !paths.is_empty() {
        Ok(sandbox::storage::Selection::Paths(paths))
    } else {
        anyhow::bail!("specify --all, --path, or --paths-json");
    }
}

fn since(hours: Option<u32>) -> i64 {
    hours.map_or(0, |h| now() - i64::from(h) * 3600)
}

#[derive(Serialize)]
struct StatsOutput {
    #[serde(flatten)]
    stats: Option<store::Stats>,
    meta: std::collections::HashMap<String, i64>,
    /// Whether the daemon is running.
    daemon_running: bool,
    /// Why recording is paused, if it is (`low_storage` or `storage_busy`).
    #[serde(skip_serializing_if = "Option::is_none")]
    recording_pause: Option<&'static str>,
}

fn print_json(value: &impl Serialize) -> anyhow::Result<()> {
    println!("{}", serde_json::to_string(value)?);
    Ok(())
}

impl Command {
    fn needs_flush(&self) -> bool {
        // Queries need the records the daemon may still have buffered.
        match self {
            Command::Sandbox {
                command: SandboxCommand::Recent { .. },
                ..
            } => true,
            Command::Run { .. }
            | Command::Sandbox { .. }
            | Command::ModuleCheckDb
            | Command::ModuleCheckKernel
            | Command::ModuleStop { .. }
            | Command::ModuleSync { .. }
            | Command::ModuleExchange { .. }
            | Command::SandboxRestoreLines
            | Command::SandboxDetachCovers
            | Command::SandboxRemoveNetwork
            | Command::SandboxTeardownMediafs
            | Command::Mediafs(_)
            | Command::Selftest { .. } => false,
            _ => true,
        }
    }
    fn needs_system_mount_namespace(&self, db: &Path) -> bool {
        if !db.is_absolute() {
            return false;
        }
        match self {
            Command::Run { packages_list, .. } => Path::new(packages_list).is_absolute(),
            Command::SandboxDetachCovers | Command::SandboxRemoveNetwork => true,
            _ => false,
        }
    }
}

fn main() -> anyhow::Result<()> {
    let cli = Cli::parse();
    if cli.command.needs_system_mount_namespace(&cli.db) {
        enter_system_mount_namespace();
    }
    if cli.command.needs_flush() {
        control::request_flush(&cli.db);
    }
    match cli.command {
        Command::Run {
            retention_days,
            verbose,
            profile,
            explain_discards,
            no_provider_events,
            packages_list,
        } => run_daemon(daemon::Options {
            db: &cli.db,
            packages_list: &packages_list,
            retention_days,
            verbose,
            profile,
            explain_discards,
            ingest_provider_events: !no_provider_events,
            sandbox: !no_provider_events,
        }),
        Command::Apps { hours } => {
            print_json(&report::apps(&report_reader(&cli.db)?, since(hours))?)
        }
        Command::Files {
            uid,
            cat,
            topic,
            prefix,
            contains,
            hours,
            limit,
            offset,
        } => print_json(&report::files(
            &report_reader(&cli.db)?,
            &uid,
            &cat,
            topic.as_deref(),
            prefix.as_deref(),
            contains.as_deref(),
            since(hours),
            limit,
            offset,
        )?),
        Command::Timeline {
            hours,
            before,
            limit,
        } => print_json(&report::timeline(
            &report_reader(&cli.db)?,
            since(hours),
            // Through the current hour.
            before.unwrap_or_else(|| now() + 1),
            limit,
        )?),
        Command::AppTimeline(args) => print_app_timeline(&cli.db, args),
        Command::History(args) => print_history(&cli.db, args),
        Command::Sensors { uid, hours } => print_sensors(&cli.db, uid, hours),
        Command::Screen { uid, hours } => print_screen(&cli.db, uid, hours),
        Command::ClipboardProbes { uid, hours } => print_clipboard_probes(&cli.db, uid, hours),
        Command::Stats { status_only } => print_json(&read_stats(&cli.db, status_only)?),
        Command::Selftest { backend } => run_selftest(backend),
        Command::ModuleCheckDb => store::check_module_database(&cli.db),
        Command::ModuleCheckKernel => layout::offsets(drop).map(drop),
        Command::Sandbox { json, command } => sandbox_command(&cli.db, command, json),
        Command::Net { json, command } => net_command(&cli.db, command, json),
        Command::ModuleStop { module } => lifecycle::stop(&module),
        Command::ModuleSync { paths } => lifecycle::sync(&paths),
        Command::ModuleExchange { staged, installed } => exchange_module(&staged, &installed),
        Command::SandboxRestoreLines => print_restore_lines(&cli.db),
        Command::SandboxDetachCovers => sandbox::detach_covers(&cli.db),
        Command::SandboxRemoveNetwork => sandbox::remove_network(&cli.db),
        Command::SandboxTeardownMediafs => teardown_mediafs(&cli.db),
        Command::Mediafs(args) => sandbox::mediafs::run(args),
    }
}

/// The records, with when isolation was in force for the apps. Without it,
/// nothing is reported as withheld.
fn report_reader(db: &Path) -> anyhow::Result<store::Reader> {
    let reader = store::Reader::open(db)?;
    let held = match store::SandboxReader::open(db).and_then(|sandbox| sandbox.held_spans()) {
        Ok(held) => held,
        Err(e) => {
            eprintln!("bbd: warning: cannot read when apps were isolated: {e:#}");
            Vec::new()
        }
    };
    Ok(reader.with_held(held))
}

fn teardown_mediafs(db: &Path) -> anyhow::Result<()> {
    let root = sandbox::mediafs::mediafs_root(db);
    // Tear down mounts visible in the caller's namespace first (where uninstall.sh
    // will subsequently run `rm -rf`), then enter PID 1's mount namespace so no
    // system-namespace mounts survive either.
    sandbox::mediafs::teardown_all(&root)?;
    if db.is_absolute() && rustix::process::geteuid().as_raw() == 0 {
        enter_system_mount_namespace_paths(
            Path::new("/proc/self/ns/mnt"),
            Path::new("/proc/1/ns/mnt"),
        )
        .map_err(|e| {
            anyhow::anyhow!("entering the system mount namespace for mediafs teardown: {e}")
        })?;
        sandbox::mediafs::teardown_all(&root)?;
    }
    Ok(())
}

fn print_app_timeline(db: &Path, args: AppTimelineArgs) -> anyhow::Result<()> {
    let now_ts = now();
    let since_ts = match (args.hours, args.since) {
        (Some(h), _) => now_ts.saturating_sub(i64::from(h) * 3600).max(0),
        (None, Some(s)) => s,
        (None, None) => 0,
    };
    let until_ts = args.until.unwrap_or(now_ts + 1);
    print_json(&report::app_timeline(
        &report_reader(db)?,
        report::AppTimelineQuery {
            uid: args.uid,
            since: since_ts,
            until: until_ts,
            cursor: args.cursor.as_deref(),
            limit: args.limit,
            include_activity: args.activity,
        },
    )?)
}

fn print_history(db: &Path, args: HistoryArgs) -> anyhow::Result<()> {
    print_json(&report::history(
        &report_reader(db)?,
        args.uid,
        &args.path,
        since(args.hours),
        args.isolated,
    )?)
}

fn read_stats(db: &Path, status_only: bool) -> anyhow::Result<StatsOutput> {
    let reader = store::Reader::open(db)?;
    let stats = (!status_only).then(|| reader.stats()).transpose()?;
    let meta = reader.meta()?;
    let free_space = match store::has_free_space(db, store::FREE_RESERVE) {
        Ok(has_room) => Some(has_room),
        Err(e) => {
            eprintln!("bbd: could not check free space for stats: {e:#}");
            None
        }
    };
    let meta_pause = meta
        .get("storage_paused")
        .copied()
        .and_then(store::PauseReason::from_meta);
    let pause = match free_space {
        Some(false) => Some(store::PauseReason::LowStorage),
        // Do not report a stale `low_storage` meta flag when our live statvfs
        // probe confirms free space has already been freed.
        Some(true) => meta_pause.filter(|p| *p != store::PauseReason::LowStorage),
        None => meta_pause,
    };
    Ok(StatsOutput {
        stats,
        meta,
        daemon_running: control::daemon_running(db),
        recording_pause: pause.map(store::PauseReason::as_str),
    })
}

/// Join PID 1's mount namespace when started from an app's root shell, where
/// `/data/user_de` hides other packages. Must run while single-threaded.
fn enter_system_mount_namespace() {
    if rustix::process::geteuid().as_raw() != 0 {
        return;
    }
    if let Err(err) = enter_system_mount_namespace_paths(
        Path::new("/proc/self/ns/mnt"),
        Path::new("/proc/1/ns/mnt"),
    ) {
        eprintln!("bbd: warning: could not enter the system mount namespace: {err}");
    }
}

fn enter_system_mount_namespace_paths(own_path: &Path, init_path: &Path) -> io::Result<bool> {
    let own = fs::File::open(own_path)?;
    let init = fs::File::open(init_path)?;
    let own_meta = own.metadata()?;
    let init_meta = init.metadata()?;
    if (own_meta.dev(), own_meta.ino()) == (init_meta.dev(), init_meta.ino()) {
        return Ok(false);
    }
    if unsafe { libc::setns(init.as_raw_fd(), libc::CLONE_NEWNS) } != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(true)
}

fn run_daemon(options: daemon::Options<'_>) -> anyhow::Result<()> {
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()?
        .block_on(daemon::run(options))
}

fn run_selftest(backend: probes::Backend) -> anyhow::Result<()> {
    if !selftest::command(backend, layout::offsets(drop)?)? {
        std::process::exit(1);
    }
    Ok(())
}

fn print_sensors(db: &Path, uid: u32, hours: Option<u32>) -> anyhow::Result<()> {
    print_json(&store::Reader::open(db)?.sensor_sessions(uid, since(hours))?)
}

fn print_screen(db: &Path, uid: u32, hours: Option<u32>) -> anyhow::Result<()> {
    print_json(&store::Reader::open(db)?.screen_sessions(uid, since(hours))?)
}

fn print_clipboard_probes(db: &Path, uid: u32, hours: Option<u32>) -> anyhow::Result<()> {
    print_json(&store::Reader::open(db)?.clipboard_probes(uid, since(hours))?)
}

fn print_restore_lines(db: &Path) -> anyhow::Result<()> {
    for line in sandbox::restore_lines(db)? {
        println!("{line}");
    }
    Ok(())
}

fn net_command(db: &Path, command: NetCommand, json: bool) -> anyhow::Result<()> {
    match command {
        NetCommand::Activity {
            package,
            chart,
            user,
        } => netctl::activity(db, &package, user, chart),
        NetCommand::Destination {
            package,
            target,
            chart,
            user,
        } => netctl::destination(db, &package, user, &target, chart),
        NetCommand::Block {
            package,
            target,
            manual,
            user,
        } => sandbox::command(
            db,
            control::Request::NetBlock {
                package,
                user,
                target,
                manual,
            },
            json,
        ),
        NetCommand::Unblock {
            package,
            target,
            user,
        } => sandbox::command(
            db,
            control::Request::NetUnblock {
                package,
                user,
                target,
            },
            json,
        ),
        NetCommand::Clear { package, user } => {
            sandbox::command(db, control::Request::NetClear { package, user }, json)
        }
    }
}

fn exchange_module(staged: &Path, installed: &Path) -> anyhow::Result<()> {
    let staged = std::ffi::CString::new(staged.as_os_str().as_encoded_bytes())?;
    let installed = std::ffi::CString::new(installed.as_os_str().as_encoded_bytes())?;
    if unsafe {
        libc::syscall(
            libc::SYS_renameat2,
            libc::AT_FDCWD,
            staged.as_ptr(),
            libc::AT_FDCWD,
            installed.as_ptr(),
            2, /* RENAME_EXCHANGE */
        )
    } != 0
    {
        return Err(std::io::Error::last_os_error().into());
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn recorder_status_does_not_read_access_rows() {
        let dir = std::env::temp_dir().join(format!("bbd-status-{}", std::process::id()));
        let db = dir.join("bb.db");
        let writer = store::Writer::open(&db).unwrap();
        writer.set_meta("coverage_screen", 1).unwrap();
        let full = serde_json::to_value(read_stats(&db, false).unwrap()).unwrap();
        assert_eq!(full["rows"], 0);
        assert_eq!(full["apps"], 0);
        drop(writer);
        rusqlite::Connection::open(&db)
            .unwrap()
            .execute_batch("DROP TABLE access")
            .unwrap();
        let status = serde_json::to_value(read_stats(&db, true).unwrap()).unwrap();
        assert_eq!(status["meta"], full["meta"]);
        assert_eq!(status["meta"]["coverage_screen"], 1);
        assert_eq!(status["daemon_running"], false);
        assert!(status.get("rows").is_none());
        assert!(read_stats(&db, false).is_err());
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn recent_requests_of_every_app_take_no_user() {
        let parses = |args: &[&str]| {
            Cli::try_parse_from(
                ["bbd", "sandbox", "recent"]
                    .into_iter()
                    .chain(args.iter().copied()),
            )
            .is_ok()
        };
        assert!(parses(&[]));
        assert!(parses(&["com.example", "--user", "10"]));
        assert!(!parses(&["--user", "10"]));
    }

    #[test]
    fn only_commands_that_can_use_records_request_a_flush() {
        let needs_flush = |args: &[&str]| {
            Cli::try_parse_from(std::iter::once("bbd").chain(args.iter().copied()))
                .unwrap()
                .command
                .needs_flush()
        };
        for args in [
            &["run"][..],
            &["sandbox", "list"],
            &["module-check-db"],
            &["module-check-kernel"],
            &["module-stop", "module"],
            &["module-sync", "path"],
            &["module-exchange", "staged", "installed"],
            &["sandbox-restore-lines"],
            &["sandbox-detach-covers"],
            &["selftest"],
        ] {
            assert!(!needs_flush(args), "{args:?}");
        }
        for args in [
            &["apps"][..],
            &["files"],
            &["history", "--uid", "10100", "--path", "path"],
            &["timeline"],
            &["app-timeline", "--uid", "10100"],
            &["sensors", "--uid", "10100"],
            &["stats"],
            &["stats", "--status-only"],
            &["net", "activity", "--since", "0", "com.example"],
            &[
                "net",
                "destination",
                "--since",
                "0",
                "com.example",
                "domain:example.com",
            ],
            &["net", "block", "com.example", "domain:example.com"],
            &["net", "unblock", "com.example", "domain:example.com"],
            &["net", "clear", "com.example"],
        ] {
            assert!(needs_flush(args), "{args:?}");
        }
    }

    #[test]
    fn parses_an_explicit_global_mode() {
        assert_eq!(
            parse_global_setting("camera=off"),
            Ok((Item::Camera, Mode::Off))
        );
        assert_eq!(
            parse_global_setting("location=coarse"),
            Ok((Item::Location, Mode::Coarse))
        );
        assert_eq!(
            parse_global_setting("storage=selected_photos"),
            Ok((Item::Storage, Mode::SelectedPhotos))
        );
        assert_eq!(
            parse_global_setting("storage=photos"),
            Ok((Item::Storage, Mode::Photos))
        );
    }

    #[test]
    fn rejects_inherited_and_malformed_global_modes() {
        for (text, error) in [
            (
                "camera=global",
                "camera=global: the global settings need a mode",
            ),
            ("camera", "camera: not ITEM=MODE"),
            ("unknown=on", "unknown: no such item"),
            ("camera=unknown", "unknown: no such mode"),
        ] {
            assert_eq!(parse_global_setting(text).unwrap_err(), error);
        }
    }

    #[test]
    fn mount_namespace_entry_skips_matching_and_reports_failures() {
        let dir = std::env::temp_dir().join(format!("bbd-mntns-{}", std::process::id()));
        if dir.exists() {
            fs::remove_dir_all(&dir).unwrap();
        }
        fs::create_dir_all(&dir).unwrap();
        let own = dir.join("own");
        let other = dir.join("other");
        fs::write(&own, "").unwrap();
        fs::write(&other, "").unwrap();

        assert!(!enter_system_mount_namespace_paths(&own, &own).unwrap());
        assert_eq!(
            enter_system_mount_namespace_paths(&own, &dir.join("missing"))
                .unwrap_err()
                .kind(),
            io::ErrorKind::NotFound
        );
        // Two distinct non-namespace descriptors reach `setns`, which rejects them.
        assert!(enter_system_mount_namespace_paths(&own, &other).is_err());

        fs::remove_dir_all(dir).unwrap();
    }
}
