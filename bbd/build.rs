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
//
// Based on aya-template: https://github.com/aya-rs/aya-template

use std::{
    env,
    ffi::{OsStr, OsString},
    fs,
    path::{Path, PathBuf},
    process::Command,
};

use anyhow::{Context as _, anyhow, ensure};

fn main() -> anyhow::Result<()> {
    let module_prop = "../module/module.prop";
    println!("cargo:rerun-if-changed={module_prop}");
    println!("cargo:rerun-if-changed=../Cargo.toml");
    println!("cargo:rerun-if-env-changed=BB_EBPF_TOOLCHAIN");
    println!("cargo:rerun-if-env-changed=CARGO_HOME");
    println!("cargo:rerun-if-env-changed=CARGO_NET_OFFLINE");

    let properties = fs::read_to_string(module_prop).context("reading module version")?;
    let version = properties
        .lines()
        .find_map(|line| line.strip_prefix("version="))
        .filter(|version| !version.is_empty())
        .context("missing version in module.prop")?;
    println!(
        "cargo:rustc-env=BB_VERSION={}",
        version.strip_prefix('v').unwrap_or(version)
    );
    build_probes()
}

struct EbpfBuildConfig {
    target: String,
    toolchain: String,
    target_dir: PathBuf,
    encoded_rustflags: OsString,
}

/// Build both syscall-state backends for the target architecture.
fn build_probes() -> anyhow::Result<()> {
    let metadata = cargo_metadata::MetadataCommand::new()
        .no_deps()
        .exec()
        .context("MetadataCommand::exec")?;
    let ebpf_package = metadata
        .packages
        .iter()
        .find(|pkg| pkg.name.as_str() == "bb-ebpf")
        .ok_or_else(|| anyhow!("bb-ebpf package not found"))?;
    let root_dir = ebpf_package
        .manifest_path
        .parent()
        .context("missing eBPF crate directory")?;
    println!("cargo:rerun-if-changed={root_dir}");

    let out = PathBuf::from(env::var_os("OUT_DIR").context("missing OUT_DIR")?);
    let config = ebpf_build_config(&metadata, &out)?;

    compile_ebpf(&config, &[], &out.join("bb-ebpf-legacy"))?;
    compile_ebpf(&config, &["task-storage"], &out.join("bb-ebpf"))?;

    let objcopy = find_objcopy()?;
    for name in ["bb-ebpf", "bb-ebpf-legacy"] {
        // Aya needs BTF, BTF.ext and the surviving sections' relocations.
        let status = Command::new(&objcopy)
            .arg("--strip-debug")
            .arg(out.join(name))
            .status()
            .with_context(|| format!("running {}", objcopy.display()))?;
        ensure!(
            status.success(),
            "stripping debug sections from {name}: {status}"
        );
    }
    Ok(())
}

fn ebpf_build_config(
    metadata: &cargo_metadata::Metadata,
    out: &Path,
) -> anyhow::Result<EbpfBuildConfig> {
    let endian = env::var("CARGO_CFG_TARGET_ENDIAN").context("missing CARGO_CFG_TARGET_ENDIAN")?;
    let target = match endian.as_str() {
        "little" => "bpfel-unknown-none",
        "big" => "bpfeb-unknown-none",
        other => return Err(anyhow!("unsupported endian={other}")),
    }
    .to_string();

    let raw_arch = env::var("CARGO_CFG_TARGET_ARCH").context("missing CARGO_CFG_TARGET_ARCH")?;
    let bpf_target_arch = if raw_arch.starts_with("riscv64") {
        "riscv64"
    } else {
        raw_arch.as_str()
    };

    let toolchain = match env::var("BB_EBPF_TOOLCHAIN") {
        Ok(value) if !value.is_empty() => value,
        _ => metadata.workspace_metadata["toolchain"]["ebpf-nightly"]
            .as_str()
            .context("missing workspace.metadata.toolchain.ebpf-nightly in Cargo.toml")?
            .to_string(),
    };

    let sysroot = toolchain_sysroot(&toolchain)?;
    let encoded_rustflags = ebpf_rustflags(
        bpf_target_arch,
        metadata.workspace_root.as_std_path(),
        &sysroot,
        out,
    );

    Ok(EbpfBuildConfig {
        target,
        toolchain,
        target_dir: out.join("aya-build").join("target").join("bb-ebpf"),
        encoded_rustflags,
    })
}

fn ebpf_rustflags(
    bpf_target_arch: &str,
    workspace_root: &Path,
    sysroot: &Path,
    out: &Path,
) -> OsString {
    const SEP: &str = "\x1f";
    let mut flags = OsString::new();
    let mut push = |flag: &OsStr| {
        if !flags.is_empty() {
            flags.push(SEP);
        }
        flags.push(flag);
    };
    push(OsStr::new(&format!(
        "--cfg=bpf_target_arch=\"{bpf_target_arch}\""
    )));
    push(OsStr::new("-Cdebuginfo=2"));
    push(OsStr::new("-Clink-arg=--btf"));

    // Remap every host path so .BTF and .BTF.ext stay byte-identical across
    // checkout locations, CARGO_HOME directories and rustup installs.
    let mut push_remap = |from: &Path, to: &str| {
        let mut arg = OsString::from("--remap-path-prefix=");
        arg.push(from.as_os_str());
        arg.push("=");
        arg.push(to);
        push(&arg);
    };
    push_remap(workspace_root, "/src");
    if let Ok(canonical) = fs::canonicalize(workspace_root)
        && canonical != workspace_root
    {
        push_remap(&canonical, "/src");
    }
    if let Some(cargo_home) = cargo_home_dir() {
        push_remap(&cargo_home, "/cargo");
    }
    push_remap(sysroot, "/rustc");
    push_remap(out, "/out");
    flags
}

fn compile_ebpf(config: &EbpfBuildConfig, features: &[&str], dst: &Path) -> anyhow::Result<()> {
    let mut cmd = toolchain_command(&config.toolchain, "cargo");
    cmd.args([
        "build",
        "--locked",
        "--package",
        "bb-ebpf",
        "--bins",
        "--release",
        "--target",
        &config.target,
        "-Z",
        "build-std=core",
    ]);
    if !features.is_empty() {
        cmd.args(["--features", &features.join(",")]);
    }
    cmd.arg("--target-dir").arg(&config.target_dir);
    cmd.env("CARGO_ENCODED_RUSTFLAGS", &config.encoded_rustflags);
    cmd.env("CARGO_INCREMENTAL", "0");
    // Let rustup pick the eBPF nightly toolchain instead of the outer stable one.
    for key in [
        "RUSTC",
        "RUSTC_WORKSPACE_WRAPPER",
        "RUSTFLAGS",
        "CARGO_BUILD_RUSTFLAGS",
    ] {
        cmd.env_remove(key);
    }

    let status = cmd.status().with_context(|| format!("running {cmd:?}"))?;
    ensure!(status.success(), "{cmd:?} failed: {status}");

    let built = config
        .target_dir
        .join(&config.target)
        .join("release")
        .join("bb-ebpf");
    fs::copy(&built, dst)
        .with_context(|| format!("copying {} to {}", built.display(), dst.display()))?;
    Ok(())
}

fn toolchain_command(toolchain: &str, program: &str) -> Command {
    if let Ok(rustup) = which::which("rustup") {
        let mut cmd = Command::new(rustup);
        cmd.args(["run", toolchain, program]);
        cmd
    } else {
        // Proceed with the active toolchain when rustup is absent.
        Command::new(program)
    }
}

fn toolchain_sysroot(toolchain: &str) -> anyhow::Result<PathBuf> {
    let mut cmd = toolchain_command(toolchain, "rustc");
    cmd.arg("--print").arg("sysroot");
    // Remove outer RUSTC so rustup queries the eBPF toolchain's own sysroot.
    cmd.env_remove("RUSTC");
    let output = cmd
        .output()
        .with_context(|| format!("querying sysroot for {toolchain}"))?;
    ensure!(
        output.status.success(),
        "querying sysroot for {toolchain}: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    Ok(PathBuf::from(String::from_utf8(output.stdout)?.trim()))
}

fn cargo_home_dir() -> Option<PathBuf> {
    if let Some(path) = env::var_os("CARGO_HOME").filter(|p| !p.is_empty()) {
        return Some(PathBuf::from(path));
    }
    env::var_os("HOME").map(|home| PathBuf::from(home).join(".cargo"))
}

fn find_objcopy() -> anyhow::Result<PathBuf> {
    if let Ok(path) = which::which("llvm-objcopy").or_else(|_| which::which("rust-objcopy")) {
        return Ok(path);
    }
    // The rustup llvm-tools component keeps its tools beside the host libs.
    let rustc = env::var_os("RUSTC").context("missing RUSTC")?;
    let output = Command::new(rustc)
        .args(["--print", "target-libdir", "--target", &env::var("HOST")?])
        .output()
        .context("locating the Rust host libraries")?;
    ensure!(
        output.status.success(),
        "locating the Rust host libraries: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let mut path = PathBuf::from(String::from_utf8(output.stdout)?.trim());
    path.pop();
    path.push("bin");
    path.push(format!("llvm-objcopy{}", env::consts::EXE_SUFFIX));
    ensure!(
        path.is_file(),
        "llvm-objcopy not found; install it or run rustup component add llvm-tools"
    );
    Ok(path)
}
