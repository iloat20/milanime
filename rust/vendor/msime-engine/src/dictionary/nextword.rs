//! 下一词搭配索引（NWX1）只读 mmap 查询后端。
//!
//! 与 `tools/build_nextword_index.py` 产物一一对应；缺失/损坏/版本不符返回 `None`，
//! 调用方回退既有词典续词路径并继续过滤残片。

use std::fs::File;
use std::path::Path;

use memmap2::{Mmap, MmapOptions};

use super::DictRow;

const MAGIC: &[u8; 4] = b"NWX1";
const VERSION: u32 = 1;
const HEADER_SIZE: usize = 64;
const ENTRY_SIZE: usize = 22;
const PREV_ENTRY_SIZE: usize = 10;
const BAD_START: &str = "的了着过地得之型式性化";
const BAD_END: &str = "的了着过地得之里们型式性化";

pub struct NextWordIndex {
    map: Mmap,
    prev_base: usize,
    next_base: usize,
    pinyin_base: usize,
    entries_base: usize,
    index_base: usize,
    entry_count: usize,
    prev_count: usize,
}

impl NextWordIndex {
    /// mmap 并校验 NWX1 索引；任何一步失败返回 `None`。
    #[allow(unsafe_code)]
    pub fn load(path: &Path) -> Option<Self> {
        let file = File::open(path).ok()?;
        // SAFETY: 资产/代次目录文件只读打开，构建后不被改写；映射生命周期由本结构持有。
        let map = unsafe { MmapOptions::new().map(&file).ok()? };
        let len = map.len();
        if len < HEADER_SIZE || &map[0..4] != MAGIC {
            return None;
        }
        let u32_at = |off: usize| -> Option<usize> {
            let bytes: [u8; 4] = map.get(off..off + 4)?.try_into().ok()?;
            Some(u32::from_le_bytes(bytes) as usize)
        };
        if u32_at(4)? != VERSION as usize {
            return None;
        }
        let entry_count = u32_at(8)?;
        let prev_count = u32_at(12)?;
        let mut sections = [(0usize, 0usize); 5];
        for (i, slot) in sections.iter_mut().enumerate() {
            let p = 24 + i * 8;
            let off = u32_at(p)?;
            let size = u32_at(p + 4)?;
            if off.checked_add(size).is_none_or(|end| end > len) {
                return None;
            }
            *slot = (off, size);
        }
        let [(prev_base, prev_size), (next_base, next_size), (pinyin_base, pinyin_size), (entries_base, entries_size), (index_base, index_size)] =
            sections;
        if entries_size != entry_count * ENTRY_SIZE
            || index_size != prev_count * PREV_ENTRY_SIZE
        {
            return None;
        }
        let _ = (prev_size, next_size, pinyin_size);
        Some(Self {
            map,
            prev_base,
            next_base,
            pinyin_base,
            entries_base,
            index_base,
            entry_count,
            prev_count,
        })
    }

    fn u16_at(&self, off: usize) -> Option<usize> {
        let bytes: [u8; 2] = self.map.get(off..off + 2)?.try_into().ok()?;
        Some(u16::from_le_bytes(bytes) as usize)
    }

    fn u32_at(&self, off: usize) -> Option<usize> {
        let bytes: [u8; 4] = self.map.get(off..off + 4)?.try_into().ok()?;
        Some(u32::from_le_bytes(bytes) as usize)
    }

    fn str_at(&self, base: usize, off: usize, len: usize) -> Option<&str> {
        let end = base.checked_add(off)?.checked_add(len)?;
        std::str::from_utf8(self.map.get(base + off..end)?).ok()
    }

    fn prev_at(&self, index: usize) -> Option<(&[u8], usize)> {
        let p = self.index_base + index * PREV_ENTRY_SIZE;
        let off = self.u32_at(p)?;
        let len = self.u16_at(p + 4)?;
        let start = self.u32_at(p + 6)?;
        let bytes = self.map.get(self.prev_base + off..self.prev_base + off + len)?;
        Some((bytes, start))
    }

    /// 定位某前词在索引中的条目区间（半开区间，按构造顺序即得分降序）。
    fn prev_range(&self, word: &str) -> Option<(usize, usize)> {
        if word.is_empty() || self.prev_count == 0 {
            return None;
        }
        let target = word.as_bytes();
        let (mut lo, mut hi) = (0usize, self.prev_count);
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            let (key, start) = self.prev_at(mid)?;
            match key.cmp(target) {
                std::cmp::Ordering::Equal => {
                    let end = if mid + 1 < self.prev_count {
                        self.prev_at(mid + 1).map_or(self.entry_count, |(_, next)| next)
                    } else {
                        self.entry_count
                    };
                    return Some((start.min(self.entry_count), end.min(self.entry_count)));
                }
                std::cmp::Ordering::Less => lo = mid + 1,
                std::cmp::Ordering::Greater => hi = mid,
            }
        }
        None
    }

    /// 读取第 `i` 条搭配（`pinyin`, `next`, `score`），全部借用 mmap 数据，零分配。
    fn entry_at(&self, i: usize) -> Option<(&str, &str, i64)> {
        let p = self.entries_base + i * ENTRY_SIZE;
        let (no, nl, yo, yl) = (
            self.u32_at(p + 6)?,
            self.u16_at(p + 10)?,
            self.u32_at(p + 12)?,
            self.u16_at(p + 16)?,
        );
        let score_bytes = self.map.get(p + 18..p + 22)?;
        let score = i32::from_le_bytes(score_bytes.try_into().ok()?) as i64;
        let next = self.str_at(self.next_base, no, nl)?;
        let pinyin = self.str_at(self.pinyin_base, yo, yl)?;
        Some((pinyin, next, score))
    }

    /// 按前词查询搭配，逐条把借用视图交给回调；回调返回 false 可提前停止。
    /// 供只需要词面/排序、无需构造 owned `DictRow` 的热路径使用（不分配字符串）。
    pub fn visit(&self, word: &str, limit: usize, mut f: impl FnMut(&str, &str, i64) -> bool) {
        if limit == 0 {
            return;
        }
        let Some((start, end)) = self.prev_range(word) else {
            return;
        };
        let mut emitted = 0usize;
        for i in start..end {
            if emitted >= limit {
                break;
            }
            let Some((pinyin, next, score)) = self.entry_at(i) else {
                break;
            };
            emitted += 1;
            if !f(pinyin, next, score) {
                break;
            }
        }
    }

    /// 按前词精确查完整下一词；保持输出顺序，最多 `limit` 条。
    pub fn lookup(&self, word: &str, limit: usize) -> Vec<DictRow> {
        if limit == 0 {
            return Vec::new();
        }
        let Some((start, end)) = self.prev_range(word) else {
            return Vec::new();
        };
        let mut out = Vec::with_capacity((end.saturating_sub(start)).min(limit));
        for i in start..end {
            if out.len() >= limit {
                break;
            }
            let Some((pinyin, next, score)) = self.entry_at(i) else {
                break;
            };
            out.push(DictRow {
                key: pinyin.to_owned(),
                value: next.to_owned(),
                weight: score,
            });
        }
        out
    }
}

/// 回退词典续词的残片过滤：单字前词保留词内补全；多字前词只接受完整多字下一词。
pub(crate) fn suffix_allowed(previous_chars: usize, suffix: &str) -> bool {
    if suffix.is_empty() {
        return false;
    }
    if previous_chars <= 1 {
        return true;
    }
    let mut chars = suffix.chars();
    let Some(first) = chars.next() else {
        return false;
    };
    if suffix.chars().count() < 2 {
        return false;
    }
    let last = suffix.chars().last().unwrap_or(first);
    !BAD_START.contains(first) && !BAD_END.contains(last)
}