// Copyright (C) 2026 Mercury Li
//
// This program is free software; you can redistribute it and/or modify
// it under the terms of the GNU General Public License as published by
// the Free Software Foundation; either version 2 of the License, or
// (at your option) any later version.
//
// This program is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty of
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
// GNU General Public License for more details.
//
// You should have received a copy of the GNU General Public License
// along with this program. If not, see <https://www.gnu.org/licenses/>.

use aya_ebpf::{bindings::BPF_NOEXIST, macros::map, maps::LruHashMap};
use bb_common::{OP_EXEC, OP_OPEN};

use crate::common::count_missed_return;

const EEXIST: i32 = 17;

#[repr(C)]
#[derive(Clone, Copy)]
pub(super) struct Pending {
    /// The path in user memory. For an `OP_EXEC`, the registers the call was
    /// made with, in kernel memory.
    pub(super) path_ptr: u64,
    /// For an `OP_EXEC`, which argument the path is.
    pub(super) dfd: i32,
    pub(super) flags: u32,
    pub(super) op: u32,
    /// Opens by the kernel itself in progress inside this one.
    pub(super) nested: u32,
    /// First report of this call, shared by all subsequent reports.
    pub(super) call_ns: u64,
}

bb_common::assert_no_padding!(Pending {
    path_ptr,
    dfd,
    flags,
    op,
    nested,
    call_ns
});

/// Covers kernels without task storage and calls for which allocation failed.
/// LRU bounds the state orphaned by a thread dying mid-syscall.
#[map]
static PENDING: LruHashMap<u64, Pending> = LruHashMap::with_max_entries(8192, 0);

#[inline(always)]
pub(super) fn remember(id: u64, pending: Pending) -> Result<(), i32> {
    #[cfg(feature = "task-storage")]
    if let Some(slot) = local::reusable_slot(id) {
        let held = unsafe { (*slot).id };
        // A newly allocated slot takes over from any previous hash entry.
        if held == id || (held == 0 && PENDING.remove(&id).is_ok()) {
            count_missed_return();
        }
        unsafe { slot.write(local::Call { id, pending }) };
        return Ok(());
    }
    // A thread makes one call at a time, so `take_if` has emptied its place
    // unless the return of the call before was skipped.
    if PENDING.insert(&id, &pending, BPF_NOEXIST.into()) == Err(-EEXIST) {
        count_missed_return();
        return PENDING.insert(&id, &pending, 0);
    }
    Ok(())
}

#[inline(always)]
pub(super) fn mark_reported(id: u64, now: u64) -> u64 {
    active(id).map_or(0, |pending| unsafe { (*pending).report(now) })
}

/// The exec this thread is in, if it is not reported yet.
#[inline(always)]
pub(super) fn unreported_exec(id: u64) -> Option<*mut Pending> {
    active(id).filter(|pending| unsafe { (**pending).op } == OP_EXEC)
}

impl Pending {
    #[inline(always)]
    fn report(&mut self, now: u64) -> u64 {
        if self.call_ns == 0 {
            self.call_ns = now;
        }
        self.call_ns
    }
}

/// Take the pending call at its return. A pending open is left over from a
/// skipped return and does not belong to this call.
#[inline(always)]
pub(super) fn take_call(id: u64) -> Option<Pending> {
    take_if(id, |pending| pending.op != OP_OPEN)
}

/// Take the pending open at the return of `do_filp_open`. An exec opens its
/// program there too, and a driver can open a file while an app opens its
/// device: the returns of those are ignored.
#[inline(always)]
pub(super) fn take_open(id: u64) -> Option<Pending> {
    take_if(id, |pending| {
        if pending.op != OP_OPEN {
            return false;
        }
        if pending.nested > 0 {
            pending.nested -= 1;
            return false;
        }
        true
    })
}

/// Count an open by the kernel itself, so that `take_open` ignores its return.
#[inline(always)]
pub(super) fn nest_open(id: u64) {
    // The pending call of an exec is not an open and stays as it is.
    if let Some(pending) = active(id)
        && unsafe { (*pending).op } == OP_OPEN
    {
        unsafe { (*pending).nested += 1 };
    }
}

#[inline(always)]
fn active(id: u64) -> Option<*mut Pending> {
    #[cfg(feature = "task-storage")]
    if let Some(slot) = local::active(id) {
        return Some(unsafe { &raw mut (*slot).pending });
    }
    PENDING.get_ptr_mut(&id)
}

#[inline(always)]
fn take_if(id: u64, wanted: impl Fn(&mut Pending) -> bool) -> Option<Pending> {
    #[cfg(feature = "task-storage")]
    if let Some(slot) = local::active(id) {
        if !wanted(unsafe { &mut (*slot).pending }) {
            return None;
        }
        let pending = unsafe { (*slot).pending };
        // Zero identifies newly allocated storage. No app has this pid_tgid.
        unsafe { (*slot).id = u64::MAX };
        return Some(pending);
    }
    let slot = PENDING.get_ptr_mut(&id)?;
    if !wanted(unsafe { &mut *slot }) {
        return None;
    }
    let pending = unsafe { *slot };
    let _ = PENDING.remove(&id);
    Some(pending)
}

#[cfg(feature = "task-storage")]
mod local {
    use super::Pending;
    use aya_ebpf::{
        bindings::{
            BPF_F_NO_PREALLOC, BPF_LOCAL_STORAGE_GET_F_CREATE,
            bpf_map_type::BPF_MAP_TYPE_TASK_STORAGE,
        },
        helpers::{bpf_get_current_task_btf, bpf_task_storage_get},
        macros::{btf_map, map},
        maps::PerCpuArray,
    };
    use core::ptr;

    #[repr(C)]
    pub(super) struct Call {
        // A non-leader exec can change tid while returning from the syscall.
        pub(super) id: u64,
        pub(super) pending: Pending,
    }

    bb_common::assert_no_padding!(Call { id, pending });

    // Task storage requires a BTF map definition. The pointer types describe
    // its fields to the loader and are never dereferenced.
    #[repr(C)]
    struct TaskMap {
        r#type: *const [i32; BPF_MAP_TYPE_TASK_STORAGE as usize],
        key: *const i32,
        value: *const Call,
        map_flags: *const [i32; BPF_F_NO_PREALLOC as usize],
    }
    // SAFETY: the descriptor is immutable and each task owns its value.
    unsafe impl Sync for TaskMap {}

    #[btf_map]
    static TASK_CALLS: TaskMap = TaskMap {
        r#type: ptr::null(),
        key: ptr::null(),
        value: ptr::null(),
        map_flags: ptr::null(),
    };

    // Seeing a thread twice on one CPU makes allocating reusable state worthwhile.
    // Collisions and migrations only postpone allocation. The hash still pairs the call.
    #[map]
    static RECENT: PerCpuArray<u64> = PerCpuArray::with_max_entries(64, 0);

    #[inline(always)]
    pub(super) fn reusable_slot(id: u64) -> Option<*mut Call> {
        if let Some(slot) = slot(0) {
            return Some(slot);
        }
        let recent = RECENT.get_ptr_mut((id as u32) & 63)?;
        if unsafe { recent.replace(id) } != id {
            return None;
        }
        slot(BPF_LOCAL_STORAGE_GET_F_CREATE.into())
    }

    #[inline(always)]
    fn slot(flags: u64) -> Option<*mut Call> {
        let task = unsafe { bpf_get_current_task_btf() };
        let slot = unsafe {
            bpf_task_storage_get(
                (&raw const TASK_CALLS).cast_mut().cast(),
                task,
                ptr::null_mut(),
                flags,
            )
        };
        (!slot.is_null()).then_some(slot.cast())
    }

    #[inline(always)]
    pub(super) fn active(id: u64) -> Option<*mut Call> {
        let slot = slot(0)?;
        (unsafe { (*slot).id } == id).then_some(slot)
    }
}
