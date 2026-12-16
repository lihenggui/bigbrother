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

//! Lossless packed per-second observation histories for one `(hour, uid, path_id, mode)` row.
//!
//! Format (version 1):
//!   `[version: u8 = 1]` followed by 1 or more entries encoded as unsigned LEB128 varints:
//!   - Entry 0: `offset_sec = ts - hour * 3600` (`0..3600`), `ok: u32`, `fail: u32`
//!   - Entry `k > 0`: `delta_sec = ts_k - ts_{k-1}` (`>= 1`), `ok: u32`, `fail: u32`
//!
//! Single-second `access` rows (`first_ts == last_ts`) set `access.implicit = 1`
//! and need no `detail` row at all.

use crate::clock::HOUR;

pub(crate) const CODEC_VERSION: u8 = 1;

/// One exact per-second observation inside an hour.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct DetailObs {
    pub ts: i64,
    pub ok: i64,
    pub fail: i64,
}

/// Aggregated counts and timestamp bounds over observations in a clipped range.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct SliceSummary {
    pub count: usize,
    pub ok: i64,
    pub fail: i64,
    pub first_ts: i64,
    pub last_ts: i64,
}

impl SliceSummary {
    /// Pack into a fixed 32-byte little-endian payload for SQLite scalar UDF transport.
    pub(crate) fn to_bytes(self) -> [u8; 32] {
        let mut out = [0u8; 32];
        out[0..8].copy_from_slice(&self.ok.to_le_bytes());
        out[8..16].copy_from_slice(&self.fail.to_le_bytes());
        out[16..24].copy_from_slice(&self.first_ts.to_le_bytes());
        out[24..32].copy_from_slice(&self.last_ts.to_le_bytes());
        out
    }

    pub(crate) fn from_bytes(bytes: &[u8]) -> Option<Self> {
        if bytes.len() != 32 {
            return None;
        }
        Some(Self {
            count: 1,
            ok: i64::from_le_bytes(bytes[0..8].try_into().ok()?),
            fail: i64::from_le_bytes(bytes[8..16].try_into().ok()?),
            first_ts: i64::from_le_bytes(bytes[16..24].try_into().ok()?),
            last_ts: i64::from_le_bytes(bytes[24..32].try_into().ok()?),
        })
    }
}

/// Encode strictly ascending observations belonging to `hour`.
pub(crate) fn encode(hour: i64, obs: &[DetailObs]) -> anyhow::Result<Vec<u8>> {
    anyhow::ensure!(
        !obs.is_empty(),
        "cannot encode empty detail observation list"
    );
    let hour_start = hour
        .checked_mul(HOUR)
        .ok_or_else(|| anyhow::anyhow!("hour timestamp overflow"))?;
    let mut buf = Vec::with_capacity(1 + obs.len() * 4);
    buf.push(CODEC_VERSION);
    let mut prev_offset: Option<u64> = None;
    for entry in obs {
        let offset = entry
            .ts
            .checked_sub(hour_start)
            .ok_or_else(|| anyhow::anyhow!("observation timestamp before hour start"))?;
        anyhow::ensure!(
            (0..HOUR).contains(&offset),
            "observation offset {offset} outside hour"
        );
        let offset = offset as u64;
        let delta = match prev_offset {
            None => offset,
            Some(prev) => {
                anyhow::ensure!(
                    offset > prev,
                    "detail observations must have strictly increasing timestamps"
                );
                offset - prev
            }
        };
        let ok =
            u64::try_from(entry.ok).map_err(|_| anyhow::anyhow!("negative ok count in detail"))?;
        let fail = u64::try_from(entry.fail)
            .map_err(|_| anyhow::anyhow!("negative fail count in detail"))?;
        anyhow::ensure!(ok > 0 || fail > 0, "empty observation count in detail");
        write_varint(&mut buf, delta);
        write_varint(&mut buf, ok);
        write_varint(&mut buf, fail);
        prev_offset = Some(offset);
    }
    Ok(buf)
}

/// Visit every observation in `blob` in ascending timestamp order without
/// allocating an intermediate vector.
pub(crate) fn visit(hour: i64, blob: &[u8], mut f: impl FnMut(DetailObs)) -> anyhow::Result<()> {
    let Some((&version, mut rest)) = blob.split_first() else {
        anyhow::bail!("empty detail blob");
    };
    anyhow::ensure!(
        version == CODEC_VERSION,
        "unsupported detail codec version {version}"
    );
    anyhow::ensure!(!rest.is_empty(), "detail blob contains no observations");
    let hour_start = hour
        .checked_mul(HOUR)
        .ok_or_else(|| anyhow::anyhow!("hour timestamp overflow"))?;
    let mut offset: u64 = 0;
    let mut first = true;
    while !rest.is_empty() {
        let delta = read_varint(&mut rest)?;
        let ok = read_varint(&mut rest)?;
        let fail = read_varint(&mut rest)?;
        if first {
            offset = delta;
            first = false;
        } else {
            anyhow::ensure!(delta > 0, "non-increasing delta in detail blob");
            offset = offset
                .checked_add(delta)
                .ok_or_else(|| anyhow::anyhow!("detail offset overflow"))?;
        }
        anyhow::ensure!(offset < HOUR as u64, "detail offset out of hour bounds");
        anyhow::ensure!(ok > 0 || fail > 0, "zero-count entry in detail blob");
        let ok = i64::try_from(ok).map_err(|_| anyhow::anyhow!("detail ok count overflow"))?;
        let fail =
            i64::try_from(fail).map_err(|_| anyhow::anyhow!("detail fail count overflow"))?;
        let ts = hour_start
            .checked_add(offset as i64)
            .ok_or_else(|| anyhow::anyhow!("detail timestamp overflow"))?;
        f(DetailObs { ts, ok, fail });
    }
    Ok(())
}

/// Decode all observations in `blob`.
pub(crate) fn decode(hour: i64, blob: &[u8]) -> anyhow::Result<Vec<DetailObs>> {
    let mut out = Vec::new();
    visit(hour, blob, |obs| out.push(obs))?;
    Ok(out)
}

/// Decode observations whose timestamp falls in `[lo, hi_inclusive]`.
pub(crate) fn decode_range(
    hour: i64,
    blob: &[u8],
    lo: i64,
    hi_inclusive: i64,
) -> anyhow::Result<Vec<DetailObs>> {
    let mut out = Vec::new();
    if lo > hi_inclusive {
        return Ok(out);
    }
    visit(hour, blob, |obs| {
        if obs.ts >= lo && obs.ts <= hi_inclusive {
            out.push(obs);
        }
    })?;
    Ok(out)
}

/// Decode observations in `[lo, hi_inclusive]` AND compute whole-hour totals in
/// a single pass so clipped timeline keys need no second query.
pub(crate) fn decode_range_with_totals(
    hour: i64,
    blob: &[u8],
    lo: i64,
    hi_inclusive: i64,
) -> anyhow::Result<(Vec<DetailObs>, SliceSummary)> {
    let mut in_range = Vec::new();
    let mut count = 0usize;
    let mut sum_ok = 0i64;
    let mut sum_fail = 0i64;
    let mut min_ts = i64::MAX;
    let mut max_ts = i64::MIN;
    visit(hour, blob, |obs| {
        count += 1;
        sum_ok = sum_ok.saturating_add(obs.ok);
        sum_fail = sum_fail.saturating_add(obs.fail);
        min_ts = min_ts.min(obs.ts);
        max_ts = max_ts.max(obs.ts);
        if obs.ts >= lo && obs.ts <= hi_inclusive {
            in_range.push(obs);
        }
    })?;
    Ok((
        in_range,
        SliceSummary {
            count,
            ok: sum_ok,
            fail: sum_fail,
            first_ts: min_ts,
            last_ts: max_ts,
        },
    ))
}

/// Aggregate observations in `[lo, hi_inclusive]` without allocating a `Vec`.
pub(crate) fn summarize_range(
    hour: i64,
    blob: &[u8],
    lo: i64,
    hi_inclusive: i64,
) -> anyhow::Result<Option<SliceSummary>> {
    if lo > hi_inclusive {
        return Ok(None);
    }
    let mut count = 0usize;
    let mut ok = 0i64;
    let mut fail = 0i64;
    let mut first_ts = i64::MAX;
    let mut last_ts = i64::MIN;
    visit(hour, blob, |obs| {
        if obs.ts >= lo && obs.ts <= hi_inclusive {
            count += 1;
            ok = ok.saturating_add(obs.ok);
            fail = fail.saturating_add(obs.fail);
            first_ts = first_ts.min(obs.ts);
            last_ts = last_ts.max(obs.ts);
        }
    })?;
    Ok((count > 0).then_some(SliceSummary {
        count,
        ok,
        fail,
        first_ts,
        last_ts,
    }))
}

/// Merge an existing packed blob (or a promoted singleton observation) with sorted
/// incoming observations, summing `(ok, fail)` for matching timestamps.
pub(crate) fn merge(
    hour: i64,
    existing: &[DetailObs],
    incoming: &[DetailObs],
) -> anyhow::Result<Vec<u8>> {
    let mut merged = Vec::with_capacity(existing.len() + incoming.len());
    let (mut i, mut j) = (0usize, 0usize);
    while i < existing.len() && j < incoming.len() {
        match existing[i].ts.cmp(&incoming[j].ts) {
            std::cmp::Ordering::Less => {
                merged.push(existing[i]);
                i += 1;
            }
            std::cmp::Ordering::Greater => {
                merged.push(incoming[j]);
                j += 1;
            }
            std::cmp::Ordering::Equal => {
                merged.push(DetailObs {
                    ts: existing[i].ts,
                    ok: existing[i].ok.saturating_add(incoming[j].ok),
                    fail: existing[i].fail.saturating_add(incoming[j].fail),
                });
                i += 1;
                j += 1;
            }
        }
    }
    merged.extend_from_slice(&existing[i..]);
    merged.extend_from_slice(&incoming[j..]);
    encode(hour, &merged)
}

fn write_varint(out: &mut Vec<u8>, mut value: u64) {
    loop {
        let mut byte = (value & 0x7f) as u8;
        value >>= 7;
        if value != 0 {
            byte |= 0x80;
        }
        out.push(byte);
        if value == 0 {
            break;
        }
    }
}

fn read_varint(input: &mut &[u8]) -> anyhow::Result<u64> {
    let mut value = 0u64;
    let mut shift = 0u32;
    loop {
        let Some((&byte, rest)) = input.split_first() else {
            anyhow::bail!("truncated varint in detail blob");
        };
        *input = rest;
        if shift == 63 && byte > 1 {
            anyhow::bail!("varint overflow in detail blob");
        }
        value |= u64::from(byte & 0x7f) << shift;
        if byte & 0x80 == 0 {
            return Ok(value);
        }
        shift += 7;
        anyhow::ensure!(shift <= 63, "varint too long in detail blob");
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn obs(ts: i64, ok: i64, fail: i64) -> DetailObs {
        DetailObs { ts, ok, fail }
    }

    #[test]
    fn round_trips_sorted_observations_losslessly() {
        let hour = 490_000;
        let base = hour * HOUR;
        let first = vec![
            obs(base, 1, 0),
            obs(base + 125, 0, 4),
            obs(base + 3599, 300, 12),
        ];
        let encoded = encode(hour, &first).unwrap();
        assert!(
            encoded.len() < 16,
            "packed size was {} bytes",
            encoded.len()
        );
        assert_eq!(decode(hour, &encoded).unwrap(), first);
    }

    #[test]
    fn merges_and_summarizes_ranges_losslessly() {
        let hour = 490_000;
        let base = hour * HOUR;
        let first = vec![
            obs(base, 1, 0),
            obs(base + 125, 0, 4),
            obs(base + 3599, 300, 12),
        ];
        let second = vec![obs(base + 10, 2, 1), obs(base + 125, 3, 2)];
        let merged_blob = merge(hour, &first, &second).unwrap();
        assert_eq!(
            decode(hour, &merged_blob).unwrap(),
            vec![
                obs(base, 1, 0),
                obs(base + 10, 2, 1),
                obs(base + 125, 3, 6),
                obs(base + 3599, 300, 12),
            ]
        );
        assert_eq!(
            decode_range(hour, &merged_blob, base + 10, base + 200)
                .unwrap()
                .len(),
            2
        );
        let summary = summarize_range(hour, &merged_blob, base + 10, base + 200)
            .unwrap()
            .unwrap();
        assert_eq!(
            summary,
            SliceSummary {
                count: 2,
                ok: 5,
                fail: 7,
                first_ts: base + 10,
                last_ts: base + 125,
            }
        );
        let rt = SliceSummary::from_bytes(&summary.to_bytes()).unwrap();
        assert_eq!(
            (rt.ok, rt.fail, rt.first_ts, rt.last_ts),
            (5, 7, base + 10, base + 125)
        );
    }

    #[test]
    fn rejects_corrupt_truncated_and_out_of_bounds_blobs() {
        assert!(decode(10, &[]).is_err());
        assert!(decode(10, &[2, 0, 1, 0]).is_err());
        assert!(decode(10, &[CODEC_VERSION]).is_err());
        // Truncated varint.
        assert!(decode(10, &[CODEC_VERSION, 0x80]).is_err());
        // Non-increasing delta (second delta == 0).
        assert!(decode(10, &[CODEC_VERSION, 5, 1, 0, 0, 1, 0]).is_err());
        // Offset >= 3600.
        let mut bad_offset = vec![CODEC_VERSION];
        write_varint(&mut bad_offset, 3600);
        write_varint(&mut bad_offset, 1);
        write_varint(&mut bad_offset, 0);
        assert!(decode(10, &bad_offset).is_err());
        // Zero ok and fail.
        assert!(decode(10, &[CODEC_VERSION, 5, 0, 0]).is_err());
    }
}
