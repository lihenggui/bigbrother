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

//! Minimal BTF reader: finds byte offsets of struct fields in the running
//! kernel.
//!
//! The eBPF programs read kernel structs (`struct file`, `struct dentry`...)
//! whose layout differs between kernel versions and builds. Instead of
//! compiling offsets in, we look them up in the type information the kernel
//! publishes at `/sys/kernel/btf/vmlinux` and pass them to the programs at
//! load time. (This is what libbpf's CO-RE does automatically for C programs;
//! Rust eBPF can't emit CO-RE relocations yet.)
//!
//! Format reference: https://docs.kernel.org/bpf/btf.html

use anyhow::{Context as _, anyhow, bail};
use bb_common::{
    OFF_COUNT, OFF_DENTRY_INODE, OFF_DENTRY_NAME, OFF_DENTRY_PARENT, OFF_DENTRY_SB,
    OFF_FILE_DENTRY, OFF_FILE_FLAGS, OFF_INODE_INO, OFF_INODE_MODE, OFF_MISSING, OFF_SB_DEV,
    OFF_SB_MAGIC, OFF_SKB_DATA, OFF_SKB_LEN, OFF_SOCK_PROTOCOL,
};

pub const VMLINUX_BTF: &str = "/sys/kernel/btf/vmlinux";

const BTF_MAGIC: u16 = 0xeb9f;

/// Kernel stack size on arm64 and x86_64, which BTF does not record. With
/// another size, as under software KASAN, the user registers are elsewhere
/// and the self-check may find the probe silent.
const THREAD_SIZE: u32 = 16 * 1024;
/// Field of `struct pt_regs` that holds the system call number, and its size.
#[cfg(target_arch = "aarch64")]
const SYSCALL_NR: (&str, u32) = ("syscallno", 4);
#[cfg(target_arch = "x86_64")]
const SYSCALL_NR: (&str, u32) = ("orig_ax", 8);

const KIND_INT: u32 = 1;
const KIND_PTR: u32 = 2;
const KIND_ARRAY: u32 = 3;
const KIND_STRUCT: u32 = 4;
const KIND_UNION: u32 = 5;
const KIND_ENUM: u32 = 6;
const KIND_FWD: u32 = 7;
const KIND_TYPEDEF: u32 = 8;
const KIND_VOLATILE: u32 = 9;
const KIND_CONST: u32 = 10;
const KIND_RESTRICT: u32 = 11;
const KIND_FUNC: u32 = 12;
const KIND_FUNC_PROTO: u32 = 13;
const KIND_VAR: u32 = 14;
const KIND_DATASEC: u32 = 15;
const KIND_FLOAT: u32 = 16;
const KIND_DECL_TAG: u32 = 17;
const KIND_TYPE_TAG: u32 = 18;
const KIND_ENUM64: u32 = 19;

const MAX_MEMBER_DEPTH: usize = 32;

struct Type {
    kind: u32,
    name_off: u32,
    /// Referenced type id (pointers, typedefs, qualifiers).
    ref_type: u32,
    kind_flag: bool,
    /// Range into `Btf::members` (structs and unions only).
    members: std::ops::Range<usize>,
}

struct Member {
    name_off: u32,
    type_id: u32,
    bit_offset: u32,
}

pub struct Btf {
    /// Indexed by type id; id 0 is `void`.
    types: Vec<Type>,
    members: Vec<Member>,
    strings: Vec<u8>,
}

fn u32_at(data: &[u8], offset: usize) -> anyhow::Result<u32> {
    let bytes = data
        .get(offset..offset + 4)
        .ok_or_else(|| anyhow!("BTF truncated at byte {offset}"))?;
    Ok(u32::from_le_bytes(bytes.try_into().unwrap()))
}

impl Btf {
    pub fn from_kernel() -> anyhow::Result<Self> {
        let data = std::fs::read(VMLINUX_BTF).with_context(|| {
            format!("reading {VMLINUX_BTF} (kernel built without CONFIG_DEBUG_INFO_BTF?)")
        })?;
        Self::parse(&data)
    }

    pub fn parse(data: &[u8]) -> anyhow::Result<Self> {
        if data.len() < 24 || u16::from_le_bytes([data[0], data[1]]) != BTF_MAGIC {
            bail!("not little-endian BTF data");
        }
        let hdr_len = u32_at(data, 4)? as usize;
        let type_off = hdr_len
            .checked_add(u32_at(data, 8)? as usize)
            .ok_or_else(|| anyhow!("BTF type offset overflow"))?;
        let type_len = u32_at(data, 12)? as usize;
        let type_end = type_off
            .checked_add(type_len)
            .ok_or_else(|| anyhow!("BTF type section overflow"))?;
        let str_off = hdr_len
            .checked_add(u32_at(data, 16)? as usize)
            .ok_or_else(|| anyhow!("BTF string offset overflow"))?;
        let str_len = u32_at(data, 20)? as usize;
        let str_end = str_off
            .checked_add(str_len)
            .ok_or_else(|| anyhow!("BTF string section overflow"))?;
        let strings = data
            .get(str_off..str_end)
            .ok_or_else(|| anyhow!("BTF string section out of bounds"))?
            .to_vec();
        let section = data
            .get(type_off..type_end)
            .ok_or_else(|| anyhow!("BTF type section out of bounds"))?;

        let mut types = vec![Type {
            kind: 0,
            name_off: 0,
            ref_type: 0,
            kind_flag: false,
            members: 0..0,
        }];
        let mut members = Vec::new();
        let mut pos = 0;
        while pos < section.len() {
            let name_off = u32_at(section, pos)?;
            let info = u32_at(section, pos + 4)?;
            let size_or_type = u32_at(section, pos + 8)?;
            pos += 12;
            let vlen = (info & 0xffff) as usize;
            let kind = (info >> 24) & 0x1f;
            let kind_flag = info >> 31 != 0;
            let (extra, range) = parse_kind_extra(section, pos, kind, vlen, &mut members)?;
            pos = pos
                .checked_add(extra)
                .filter(|&end| end <= section.len())
                .ok_or_else(|| anyhow!("BTF truncated at byte {pos}"))?;
            types.push(Type {
                kind,
                name_off,
                ref_type: size_or_type,
                kind_flag,
                members: range,
            });
        }
        Ok(Self {
            types,
            members,
            strings,
        })
    }

    fn name(&self, offset: u32) -> &[u8] {
        let rest = self.strings.get(offset as usize..).unwrap_or(&[]);
        let end = rest.iter().position(|&b| b == 0).unwrap_or(rest.len());
        &rest[..end]
    }

    /// Follow typedefs and qualifiers to the underlying type.
    fn resolve(&self, mut id: u32) -> Option<&Type> {
        for _ in 0..32 {
            let ty = self.types.get(id as usize)?;
            match ty.kind {
                KIND_TYPEDEF | KIND_VOLATILE | KIND_CONST | KIND_RESTRICT | KIND_TYPE_TAG => {
                    id = ty.ref_type;
                }
                _ => return Some(ty),
            }
        }
        None
    }

    /// Byte size of the resolved type `id`, when it has a fixed size.
    fn type_size(&self, id: u32) -> Option<u32> {
        let ty = self.resolve(id)?;
        match ty.kind {
            KIND_PTR => Some(size_of::<usize>() as u32),
            KIND_INT | KIND_STRUCT | KIND_UNION | KIND_ENUM | KIND_FLOAT | KIND_ENUM64 => {
                Some(ty.ref_type)
            }
            _ => None,
        }
    }

    /// Bit offset of `field` within `ty`, searching anonymous struct/union
    /// members too (the kernel uses them heavily). Also returns the field's
    /// type id and whether it is declared as a bitfield.
    fn find_member(&self, ty: &Type, field: &str, depth: usize) -> Option<(u32, u32, bool)> {
        if depth >= MAX_MEMBER_DEPTH {
            return None;
        }
        for m in &self.members[ty.members.clone()] {
            // With kind_flag set, the top 8 bits hold a bitfield size.
            let (bit_offset, bitfield) = if ty.kind_flag {
                (m.bit_offset & 0x00ff_ffff, (m.bit_offset >> 24) != 0)
            } else {
                (m.bit_offset, false)
            };
            if m.name_off != 0 {
                if self.name(m.name_off) == field.as_bytes() {
                    if !bitfield {
                        if !bit_offset.is_multiple_of(8) {
                            return None;
                        }
                        let size = self.type_size(m.type_id).unwrap_or(0);
                        if (bit_offset / 8).checked_add(size)? > ty.ref_type {
                            return None;
                        }
                    }
                    return Some((bit_offset, m.type_id, bitfield));
                }
            } else if let Some(inner) = self.resolve(m.type_id)
                && matches!(inner.kind, KIND_STRUCT | KIND_UNION)
                && let Some((inner_off, type_id, inner_bitfield)) =
                    self.find_member(inner, field, depth + 1)
            {
                if bitfield || !bit_offset.is_multiple_of(8) {
                    return None;
                }
                if (bit_offset / 8).checked_add(inner.ref_type)? > ty.ref_type {
                    return None;
                }
                let total_offset = bit_offset.checked_add(inner_off)?;
                if !inner_bitfield {
                    if !total_offset.is_multiple_of(8) {
                        return None;
                    }
                    let size = self.type_size(type_id).unwrap_or(0);
                    if (total_offset / 8).checked_add(size)? > ty.ref_type {
                        return None;
                    }
                }
                return Some((total_offset, type_id, inner_bitfield));
            }
        }
        None
    }

    fn struct_named(&self, name: &str) -> Option<&Type> {
        // Forward declarations share the name but have no members.
        self.types.iter().find(|t| {
            t.kind == KIND_STRUCT
                && !t.members.is_empty()
                && self.name(t.name_off) == name.as_bytes()
        })
    }

    /// Byte offset of `path` (e.g. `["f_path", "dentry"]`) inside the named
    /// struct.
    #[cfg(test)]
    pub fn offset_of(&self, struct_name: &str, path: &[&str]) -> anyhow::Result<u32> {
        self.offset_of_checked(struct_name, path, None)
    }

    fn offset_of_sized(&self, struct_name: &str, path: &[&str], size: u32) -> anyhow::Result<u32> {
        self.offset_of_checked(struct_name, path, Some(size))
    }

    fn offset_of_checked(
        &self,
        struct_name: &str,
        path: &[&str],
        expected_size: Option<u32>,
    ) -> anyhow::Result<u32> {
        let describe = || format!("struct {struct_name} field {}", path.join("."));
        let mut ty = self
            .struct_named(struct_name)
            .ok_or_else(|| anyhow!("struct {struct_name} not found in kernel BTF"))?;
        let root_size = ty.ref_type;
        let mut bits: u32 = 0;
        let mut leaf_type = 0;
        let mut is_bitfield = false;
        for (i, field) in path.iter().enumerate() {
            let (bit_offset, type_id, bitfield) = self
                .find_member(ty, field, 0)
                .ok_or_else(|| anyhow!("{} not found in kernel BTF", describe()))?;
            bits = bits
                .checked_add(bit_offset)
                .ok_or_else(|| anyhow!("{} bit offset overflows", describe()))?;
            leaf_type = type_id;
            is_bitfield |= bitfield;
            if i + 1 < path.len() {
                if bitfield || !bit_offset.is_multiple_of(8) {
                    bail!("{} is not byte-aligned", describe());
                }
                let next = self
                    .resolve(type_id)
                    .filter(|t| matches!(t.kind, KIND_STRUCT | KIND_UNION))
                    .ok_or_else(|| anyhow!("{}: {field} is not a struct", describe()))?;
                let member_end = (bit_offset / 8)
                    .checked_add(next.ref_type)
                    .ok_or_else(|| anyhow!("{} byte offset overflows", describe()))?;
                if member_end > ty.ref_type {
                    bail!("{} extends past enclosing struct", describe());
                }
                ty = next;
            }
        }
        if is_bitfield || !bits.is_multiple_of(8) {
            bail!("{} is a bitfield", describe());
        }
        let byte_offset = bits / 8;
        let leaf_size = self.type_size(leaf_type);
        if let Some(expected) = expected_size
            && leaf_size != Some(expected)
        {
            bail!(
                "{} has unexpected size {leaf_size:?} (expected {expected})",
                describe()
            );
        }
        let end = byte_offset
            .checked_add(leaf_size.unwrap_or(0))
            .ok_or_else(|| anyhow!("{} byte offset overflows", describe()))?;
        if end > root_size {
            bail!(
                "{} extends past struct {struct_name} ({end} > {root_size})",
                describe()
            );
        }
        Ok(byte_offset)
    }

    /// The offsets the eBPF programs need, in `bb_common::OFF_*` order. Those
    /// of the file probes must exist; the others are `OFF_MISSING` if this
    /// kernel lays the struct out in a way the probe can't use.
    pub fn kernel_offsets(&self) -> anyhow::Result<[u32; OFF_COUNT]> {
        let ptr = size_of::<usize>() as u32;
        let mut offsets = [0; OFF_COUNT];
        for (slot, name, path, size) in [
            (OFF_FILE_DENTRY, "file", &["f_path", "dentry"][..], ptr),
            (OFF_FILE_FLAGS, "file", &["f_flags"], 4),
            (OFF_DENTRY_PARENT, "dentry", &["d_parent"], ptr),
            (OFF_DENTRY_NAME, "dentry", &["d_name", "name"], ptr),
            (OFF_DENTRY_SB, "dentry", &["d_sb"], ptr),
            (OFF_DENTRY_INODE, "dentry", &["d_inode"], ptr),
            (OFF_INODE_MODE, "inode", &["i_mode"], 2),
            (OFF_INODE_INO, "inode", &["i_ino"], ptr),
            (OFF_SB_MAGIC, "super_block", &["s_magic"], ptr),
            (OFF_SB_DEV, "super_block", &["s_dev"], 4),
        ] {
            offsets[slot] = self.offset_of_sized(name, path, size)?;
        }
        for (slot, name, path, size) in [
            (OFF_SOCK_PROTOCOL, "sock", &["sk_protocol"][..], 2),
            (OFF_SKB_DATA, "sk_buff", &["data"], ptr),
            (OFF_SKB_LEN, "sk_buff", &["len"], 4),
            (
                bb_common::OFF_TASK_START,
                "task_struct",
                &["start_boottime"],
                8,
            ),
            (
                bb_common::OFF_SK_FAMILY,
                "sock",
                &["__sk_common", "skc_family"],
                2,
            ),
            (
                bb_common::OFF_SK_DADDR,
                "sock",
                &["__sk_common", "skc_daddr"],
                4,
            ),
            (
                bb_common::OFF_SK_DPORT,
                "sock",
                &["__sk_common", "skc_dport"],
                2,
            ),
            (
                bb_common::OFF_SK_V6_DADDR,
                "sock",
                &["__sk_common", "skc_v6_daddr"],
                16,
            ),
            (bb_common::OFF_SK_UID, "sock", &["sk_uid"], 4),
            (bb_common::OFF_TCP_ACKED, "tcp_sock", &["bytes_acked"], 8),
            (bb_common::OFF_FILENAME_UPTR, "filename", &["uptr"], ptr),
            (bb_common::OFF_OPEN_FLAGS, "open_flags", &["open_flag"], 4),
            (bb_common::OFF_TASK_STACK, "task_struct", &["stack"], ptr),
            (
                bb_common::OFF_SYSCALL_NR,
                "pt_regs",
                &[SYSCALL_NR.0],
                SYSCALL_NR.1,
            ),
            (
                bb_common::OFF_TCP_RECEIVED,
                "tcp_sock",
                &["bytes_received"],
                8,
            ),
        ] {
            offsets[slot] = self
                .offset_of_sized(name, path, size)
                .unwrap_or(OFF_MISSING);
        }
        offsets[bb_common::OFF_USER_REGS] = self
            .struct_named("pt_regs")
            .and_then(|regs| THREAD_SIZE.checked_sub(regs.ref_type))
            .unwrap_or(OFF_MISSING);
        Ok(offsets)
    }
}

fn parse_kind_extra(
    section: &[u8],
    pos: usize,
    kind: u32,
    vlen: usize,
    members: &mut Vec<Member>,
) -> anyhow::Result<(usize, std::ops::Range<usize>)> {
    match kind {
        KIND_PTR | KIND_FWD | KIND_TYPEDEF | KIND_VOLATILE | KIND_CONST | KIND_RESTRICT
        | KIND_FUNC | KIND_FLOAT | KIND_TYPE_TAG => Ok((0, 0..0)),
        KIND_INT | KIND_VAR | KIND_DECL_TAG => Ok((4, 0..0)),
        KIND_ARRAY => Ok((12, 0..0)),
        KIND_STRUCT | KIND_UNION => {
            let start = members.len();
            for i in 0..vlen {
                let at = pos + i * 12;
                members.push(Member {
                    name_off: u32_at(section, at)?,
                    type_id: u32_at(section, at + 4)?,
                    bit_offset: u32_at(section, at + 8)?,
                });
            }
            Ok((vlen * 12, start..members.len()))
        }
        KIND_ENUM | KIND_FUNC_PROTO => Ok((vlen * 8, 0..0)),
        KIND_DATASEC | KIND_ENUM64 => Ok((vlen * 12, 0..0)),
        _ => bail!("unknown BTF kind {kind}"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Runs against the BTF of whatever kernel the tests execute on.
    #[test]
    fn resolves_offsets_from_the_running_kernel() {
        let bytes = match std::fs::read(VMLINUX_BTF) {
            Ok(bytes) => bytes,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                eprintln!("skipped: no {VMLINUX_BTF} on this machine");
                return;
            }
            Err(e) => panic!("reading {VMLINUX_BTF}: {e}"),
        };
        let btf = Btf::parse(&bytes).expect("parsing host vmlinux BTF");
        let off = btf.kernel_offsets().unwrap();

        // `struct qstr { u64 hash_len; const char *name; }` puts name 8 bytes
        // into d_name, so d_name.name must be exactly d_name + 8.
        assert_eq!(
            off[OFF_DENTRY_NAME],
            btf.offset_of("dentry", &["d_name"]).unwrap() + 8
        );
        // `struct path { struct vfsmount *mnt; struct dentry *dentry; }`.
        assert_eq!(
            off[OFF_FILE_DENTRY],
            btf.offset_of("file", &["f_path"]).unwrap() + 8
        );
        // Pointer fields are pointer-aligned.
        for slot in [
            OFF_FILE_DENTRY,
            OFF_DENTRY_PARENT,
            OFF_DENTRY_NAME,
            OFF_DENTRY_SB,
            OFF_DENTRY_INODE,
        ] {
            assert_eq!(off[slot] % 8, 0, "slot {slot}");
        }
        // All fields are distinct within each struct.
        assert_ne!(off[OFF_DENTRY_PARENT], off[OFF_DENTRY_SB]);
        assert_ne!(off[OFF_DENTRY_SB], off[OFF_DENTRY_INODE]);
        assert_ne!(off[OFF_SB_MAGIC], off[OFF_SB_DEV]);
        // i_mode is the first field of struct inode on every kernel so far.
        assert_eq!(off[OFF_INODE_MODE], 0);

        // The optional ones resolve on a current kernel.
        assert_ne!(off[OFF_SOCK_PROTOCOL], OFF_MISSING);
        // Those of a socket's peer and counts, some in unnamed unions.
        for slot in [
            bb_common::OFF_SK_FAMILY,
            bb_common::OFF_SK_DADDR,
            bb_common::OFF_SK_DPORT,
            bb_common::OFF_SK_V6_DADDR,
            bb_common::OFF_TCP_ACKED,
            bb_common::OFF_TCP_RECEIVED,
        ] {
            assert_ne!(off[slot], OFF_MISSING, "offset {slot}");
        }
        assert_eq!(off[bb_common::OFF_SK_DADDR], 0);
        assert!(off[bb_common::OFF_TCP_ACKED] > off[bb_common::OFF_SK_V6_DADDR]);
        assert_eq!(off[OFF_SKB_DATA] % 8, 0);
        assert_ne!(off[OFF_SKB_LEN], OFF_MISSING);

        assert!(btf.offset_of("file", &["no_such_field"]).is_err());
        assert!(btf.offset_of("no_such_struct", &["x"]).is_err());
    }

    #[test]
    fn rejects_garbage() {
        assert!(Btf::parse(b"not btf at all, definitely not").is_err());
        assert!(Btf::parse(&[]).is_err());
    }

    struct Builder {
        types: Vec<u8>,
        strings: Vec<u8>,
    }

    impl Builder {
        fn new() -> Self {
            Self {
                types: Vec::new(),
                strings: vec![0],
            }
        }

        fn string(&mut self, s: &str) -> u32 {
            let off = self.strings.len() as u32;
            self.strings.extend_from_slice(s.as_bytes());
            self.strings.push(0);
            off
        }

        fn push_type(&mut self, name_off: u32, kind: u32, vlen: u16, kind_flag: bool, size: u32) {
            let info = (u32::from(kind_flag) << 31) | ((kind & 0x1f) << 24) | u32::from(vlen);
            self.types.extend_from_slice(&name_off.to_le_bytes());
            self.types.extend_from_slice(&info.to_le_bytes());
            self.types.extend_from_slice(&size.to_le_bytes());
        }

        fn push_member(&mut self, name_off: u32, type_id: u32, bit_offset: u32) {
            self.types.extend_from_slice(&name_off.to_le_bytes());
            self.types.extend_from_slice(&type_id.to_le_bytes());
            self.types.extend_from_slice(&bit_offset.to_le_bytes());
        }

        fn finish(self) -> Vec<u8> {
            let mut out = Vec::new();
            out.extend_from_slice(&BTF_MAGIC.to_le_bytes());
            out.push(1); // version
            out.push(0); // flags
            out.extend_from_slice(&24u32.to_le_bytes()); // hdr_len
            out.extend_from_slice(&0u32.to_le_bytes()); // type_off
            out.extend_from_slice(&(self.types.len() as u32).to_le_bytes());
            out.extend_from_slice(&(self.types.len() as u32).to_le_bytes()); // str_off
            out.extend_from_slice(&(self.strings.len() as u32).to_le_bytes());
            out.extend_from_slice(&self.types);
            out.extend_from_slice(&self.strings);
            out
        }
    }

    #[test]
    fn synthetic_btf_resolves_anonymous_unions_typedefs_and_rejects_bitfields() {
        let mut b = Builder::new();
        // Type 1: int u16 (size 2)
        let u16_name = b.string("u16");
        b.push_type(u16_name, KIND_INT, 0, false, 2);
        b.types.extend_from_slice(&16u32.to_le_bytes());
        // Type 2: typedef -> 1
        let td_name = b.string("my_u16");
        b.push_type(td_name, KIND_TYPEDEF, 0, false, 1);
        // Type 3: enum64 (1 value = 12 bytes)
        let e_name = b.string("big_enum");
        b.push_type(e_name, KIND_ENUM64, 1, false, 8);
        b.types.extend_from_slice(&[0u8; 12]);
        // Type 4: anonymous union with field `inner` at offset 0 (type 2)
        let inner_name = b.string("inner");
        b.push_type(0, KIND_UNION, 1, false, 4);
        b.push_member(inner_name, 2, 0);
        // Type 5: struct `demo` with kind_flag=true:
        //   anonymous union at bit 32, and byte-aligned 4-bit bitfield `bf` at bit 64
        let demo_name = b.string("demo");
        let bf_name = b.string("bf");
        b.push_type(demo_name, KIND_STRUCT, 2, true, 12);
        b.push_member(0, 4, 32);
        b.push_member(bf_name, 1, (4 << 24) | 64);

        let btf = Btf::parse(&b.finish()).unwrap();
        assert_eq!(btf.offset_of_sized("demo", &["inner"], 2).unwrap(), 4);
        assert!(btf.offset_of_sized("demo", &["inner"], 4).is_err());
        assert!(btf.offset_of("demo", &["bf"]).is_err());
    }

    #[test]
    fn rejects_overflowing_or_out_of_bounds_member_offsets() {
        let mut b = Builder::new();
        let u32_name = b.string("u32");
        b.push_type(u32_name, KIND_INT, 0, false, 4);
        b.types.extend_from_slice(&32u32.to_le_bytes());
        // Type 2: anonymous struct with `leaf` near u32::MAX bits
        let leaf_name = b.string("leaf");
        b.push_type(0, KIND_STRUCT, 1, false, 8);
        b.push_member(leaf_name, 1, u32::MAX - 7);
        // Type 3: struct `overflow` placing anonymous struct at bit 64 -> bit_offset + inner_off overflows
        let overflow_name = b.string("overflow");
        b.push_type(overflow_name, KIND_STRUCT, 1, false, 16);
        b.push_member(0, 2, 64);
        // Type 4: struct `past_end` of size 8 with a 4-byte field starting at byte 6
        let past_name = b.string("past_end");
        let tail_name = b.string("tail");
        b.push_type(past_name, KIND_STRUCT, 1, false, 8);
        b.push_member(tail_name, 1, 6 * 8);
        // Type 5: 64-byte outer struct with named nested `past_end` at byte 0
        let outer_named = b.string("outer_named");
        let nested_name = b.string("nested");
        b.push_type(outer_named, KIND_STRUCT, 1, false, 64);
        b.push_member(nested_name, 4, 0);
        // Type 6: 8-byte anonymous struct with 4-byte `bad` at byte 6
        let bad_name = b.string("bad");
        b.push_type(0, KIND_STRUCT, 1, false, 8);
        b.push_member(bad_name, 1, 6 * 8);
        // Type 7: 64-byte outer struct containing that anonymous struct at byte 0
        let outer_anon = b.string("outer_anon");
        b.push_type(outer_anon, KIND_STRUCT, 1, false, 64);
        b.push_member(0, 6, 0);

        // Type 8: 8-byte nested struct with a 4-byte field at unaligned bit 47
        let unaligned_leaf = b.string("unaligned_leaf");
        b.push_type(0, KIND_STRUCT, 1, false, 8);
        b.push_member(unaligned_leaf, 1, 47);
        // Type 9: 64-byte outer struct placing type 8 at bit 1 (named) so 1 + 47 == 48 (byte-aligned sum)
        let unaligned_named = b.string("unaligned_named");
        let mid_name = b.string("mid");
        b.push_type(unaligned_named, KIND_STRUCT, 1, false, 64);
        b.push_member(mid_name, 8, 1);
        // Type 10: 64-byte outer struct placing type 8 anonymously at bit 1
        let unaligned_anon = b.string("unaligned_anon");
        b.push_type(unaligned_anon, KIND_STRUCT, 1, false, 64);
        b.push_member(0, 8, 1);

        let btf = Btf::parse(&b.finish()).unwrap();
        assert!(btf.offset_of_sized("overflow", &["leaf"], 4).is_err());
        assert!(btf.offset_of_sized("past_end", &["tail"], 4).is_err());
        assert!(
            btf.offset_of_sized("outer_named", &["nested", "tail"], 4)
                .is_err()
        );
        assert!(btf.offset_of_sized("outer_anon", &["bad"], 4).is_err());
        assert!(
            btf.offset_of_sized("unaligned_named", &["mid", "unaligned_leaf"], 4)
                .is_err()
        );
        assert!(
            btf.offset_of_sized("unaligned_anon", &["unaligned_leaf"], 4)
                .is_err()
        );
    }

    #[test]
    fn rejects_unknown_btf_kind_and_truncated_entries() {
        let mut unknown = Builder::new();
        unknown.push_type(0, 20, 0, false, 0);
        assert!(Btf::parse(&unknown.finish()).is_err());

        let mut truncated = Builder::new();
        truncated.push_type(0, KIND_ENUM, 2, false, 4);
        truncated.types.extend_from_slice(&[0u8; 8]); // missing second 8-byte enum item
        assert!(Btf::parse(&truncated.finish()).is_err());
    }
}
