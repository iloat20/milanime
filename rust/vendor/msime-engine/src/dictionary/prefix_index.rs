//! 离线编译的只读紧凑前缀索引（IDXM v1）查询后端（mmap 零拷贝版）。
//!
//! 与 `tools/build_pinyin_index.py` 产出的 `msime-pinyin.idx` 二进制布局一一对应：
//! 整文件 mmap 只读复用，不再整份读入堆；二分直接比较 mmap 中的 UTF-8 字节，不分配临时 String；
//! 行元数据按偏移直接解析（不再建 RowMeta/exact/jp 三份堆数组）。
//! 加载失败、文件缺失或版本不符时返回 `None`，由调用方自动回退既有 SQLite 路径。
//!
//! 布局（小端，详见构建脚本头部注释）：
//! - Header 80B：magic `IDXM`、version、row_count、exact_count、jp_count，随后 6 个段表项 `(off u32, size u32)`，
//!   顺序固定：`key_blob, jp_blob, val_blob, exact_arr, jp_arr, rows_arr`。
//! - 行记录 22B：`key_off u32, key_len u16, value_off u32, value_len u16, jp_off u32, jp_len u16, weight i32`。
//! - 索引项 10B：`off u32, len u16, row u32`。

use std::collections::HashSet;
use std::fs::File;
use std::path::Path;
use std::sync::OnceLock;

use memmap2::Mmap;
use memmap2::MmapOptions;

use super::DictRow;

const MAGIC: &[u8; 4] = b"IDXM";
const VERSION: u32 = 1;
const HEADER_SIZE: usize = 80;
const ROW_SIZE: usize = 22;
const ENTRY_SIZE: usize = 10;

pub struct PrefixIndex {
    map: Mmap,
    key_base: usize,
    jp_base: usize,
    val_base: usize,
    exact_off: usize,
    exact_count: usize,
    jp_off: usize,
    jp_count: usize,
    rows_off: usize,
    row_count: usize,
    single_char_values: OnceLock<HashSet<String>>,
}

impl PrefixIndex {
    /// mmap 并校验索引文件；任何一步失败（缺文件、坏魔数、版本不符、越界）都返回 `None`，回退 SQLite。
    #[allow(unsafe_code)]
    pub fn load(path: &Path) -> Option<Self> {
        let file = File::open(path).ok()?;
        // SAFETY: 索引文件在应用私有目录只读打开、构建后不被改写；映射生命周期由本结构持有。
        let map = unsafe { MmapOptions::new().map(&file).ok()? };
        let len = map.len();
        if len < HEADER_SIZE {
            return None;
        }
        if &map[0..4] != MAGIC {
            return None;
        }
        let version = u32::from_le_bytes(map[4..8].try_into().ok()?);
        if version != VERSION {
            return None;
        }
        let row_count = u32::from_le_bytes(map[8..12].try_into().ok()?) as usize;
        let exact_count = u32::from_le_bytes(map[12..16].try_into().ok()?) as usize;
        let jp_count = u32::from_le_bytes(map[16..20].try_into().ok()?) as usize;

        let mut sections: [Option<(usize, usize)>; 6] = [None; 6];
        let mut p = 24;
        for slot in sections.iter_mut() {
            let off = u32::from_le_bytes(map[p..p + 4].try_into().ok()?) as usize;
            let size = u32::from_le_bytes(map[p + 4..p + 8].try_into().ok()?) as usize;
            if off.checked_add(size).is_none_or(|end| end > len) {
                return None;
            }
            *slot = Some((off, size));
            p += 8;
        }
        let (key_base, key_size) = sections[0]?;
        let (jp_base, jp_size) = sections[1]?;
        let (val_base, val_size) = sections[2]?;
        let (exact_off, exact_size) = sections[3]?;
        let (jp_off, jp_size_sec) = sections[4]?;
        let (rows_off, rows_size) = sections[5]?;

        if exact_size != exact_count * ENTRY_SIZE
            || jp_size_sec != jp_count * ENTRY_SIZE
            || rows_size != row_count * ROW_SIZE
        {
            return None;
        }
        let index = Self {
            map, key_base, jp_base, val_base,
            exact_off, exact_count, jp_off, jp_count, rows_off,
            row_count,
            single_char_values: OnceLock::new(),
        };
        // v0.9.92 P3-2：不再在加载时逐项扫完 exact_arr/jp_arr（581k×2 项 ≈ 11.6MB，冷启动触发大量
        // page fault 且 fault-around 把整份 73MB 索引拉进常驻）。段表/数组长度已在上面校验；
        // 单项 key/value 越界由 bytes_at/str_at 的 map.get 安全返回空切片，坏 row 下标由 row_dict 越界返回空行，
        // 因此裁剪校验循环后坏索引只会降级为空结果，不会 panic。
        let _ = (key_size, jp_size, val_size);
        Some(index)
    }

    #[inline]
    fn read_u32(&self, off: usize) -> u32 {
        u32::from_le_bytes(self.map[off..off + 4].try_into().unwrap())
    }

    #[inline]
    fn read_u16(&self, off: usize) -> u16 {
        u16::from_le_bytes(self.map[off..off + 2].try_into().unwrap())
    }

    #[inline]
    fn entry_span(&self, entry_off: usize) -> (usize, usize) {
        (self.read_u32(entry_off) as usize, self.read_u16(entry_off + 4) as usize)
    }

    #[inline]
    fn bytes_at(&self, base: usize, off: usize, len: usize) -> &[u8] {
        let start = base.checked_add(off);
        let end = start.and_then(|s| s.checked_add(len));
        match (start, end) {
            (Some(s), Some(e)) => self.map.get(s..e).unwrap_or(&[]),
            _ => &[],
        }
    }

    #[inline]
    fn sort_key_bytes(&self, table_off: usize, index: usize, blob_base: usize) -> &[u8] {
        let (off, len) = self.entry_span(table_off + index * ENTRY_SIZE);
        self.bytes_at(blob_base, off, len)
    }

    /// 二分：直接比较 blob 字节与 probe 字节，返回第一个不小于 probe 的位置；零 String 分配。
    fn lower_bound(&self, table_off: usize, count: usize, blob_base: usize, probe: &[u8]) -> usize {
        let mut lo = 0usize;
        let mut hi = count;
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            if self.sort_key_bytes(table_off, mid, blob_base) < probe {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        lo
    }

    fn str_at(&self, base: usize, off: usize, len: usize) -> String {
        let bytes = self.bytes_at(base, off, len);
        if bytes.is_empty() { String::new() } else { String::from_utf8_lossy(bytes).into_owned() }
    }

    fn row_dict(&self, row: u32) -> DictRow {
        let empty = DictRow { key: String::new(), value: String::new(), weight: 0 };
        let Some(q) = self.rows_off.checked_add(row as usize * ROW_SIZE) else { return empty; };
        if q + ROW_SIZE > self.map.len() { return empty; }
        DictRow {
            key: self.str_at(self.key_base, self.read_u32(q) as usize, self.read_u16(q + 4) as usize),
            value: self.str_at(self.val_base, self.read_u32(q + 6) as usize, self.read_u16(q + 10) as usize),
            weight: i32::from_le_bytes(self.map[q + 18..q + 22].try_into().unwrap()) as i64,
        }
    }

    #[inline]
    fn entry_row(&self, table_off: usize, index: usize) -> u32 {
        self.read_u32(table_off + index * ENTRY_SIZE + 6)
    }

    /// 全拼精确匹配：key 完全相等，构建期已按 weight 降序。
    pub fn exact(&self, key: &str) -> Vec<DictRow> {
        let probe = key.as_bytes();
        let lo = self.lower_bound(self.exact_off, self.exact_count, self.key_base, probe);
        let mut out = Vec::new();
        for i in lo..self.exact_count {
            if self.sort_key_bytes(self.exact_off, i, self.key_base) != probe {
                break;
            }
            out.push(self.row_dict(self.entry_row(self.exact_off, i)));
        }
        out
    }

    /// 简拼精确匹配：jp 完全相等，回填全拼 key。
    pub fn jp_exact(&self, jp: &str) -> Vec<DictRow> {
        let probe = jp.as_bytes();
        let lo = self.lower_bound(self.jp_off, self.jp_count, self.jp_base, probe);
        let mut out = Vec::new();
        for i in lo..self.jp_count {
            if self.sort_key_bytes(self.jp_off, i, self.jp_base) != probe {
                break;
            }
            out.push(self.row_dict(self.entry_row(self.jp_off, i)));
        }
        out
    }

    /// 全拼前缀范围原始行（exact_arr 的 key 升序，同 key 内 weight 降序、value 升序）。
    pub(crate) fn prefix_rows(&self, prefix: &str) -> Vec<DictRow> {
        let upper = prefix_upper_bound(prefix);
        let lo = self.lower_bound(self.exact_off, self.exact_count, self.key_base, prefix.as_bytes());
        let hi = self.lower_bound(self.exact_off, self.exact_count, self.key_base, upper.as_bytes());
        let mut out = Vec::with_capacity(hi - lo);
        for i in lo..hi {
            out.push(self.row_dict(self.entry_row(self.exact_off, i)));
        }
        out
    }

    /// 全拼前缀范围：key ∈ [prefix, upper)，按 weight 降序，截断到 `limit`。
    pub fn key_prefix(&self, prefix: &str, limit: usize) -> Vec<DictRow> {
        if limit == 0 {
            return Vec::new();
        }
        let mut out = self.prefix_rows(prefix);
        self.sort_canonical(&mut out);
        out.truncate(limit);
        out
    }

    fn sort_canonical(&self, rows: &mut [DictRow]) {
        rows.sort_by(|left, right| {
            right
                .weight
                .cmp(&left.weight)
                .then_with(|| left.key.cmp(&right.key))
                .then_with(|| left.value.cmp(&right.value))
        });
    }

    /// 与 SQLite `tbl_<音节数>_<首字母>` 分桶一致的前缀查询：
    /// 1..=MAXIMUM_NUMBERED_SYLLABLES 精确匹配音节数；更大音节数走溢出桶（>= syllable_count）。
    pub fn key_prefix_in_syllables(
        &self,
        prefix: &str,
        syllable_count: usize,
        limit: usize,
    ) -> Vec<DictRow> {
        if prefix.is_empty() || syllable_count == 0 || limit == 0 {
            return Vec::new();
        }
        let upper = prefix_upper_bound(prefix);
        let lo = self.lower_bound(self.exact_off, self.exact_count, self.key_base, prefix.as_bytes());
        let hi = self.lower_bound(self.exact_off, self.exact_count, self.key_base, upper.as_bytes());
        let overflow = syllable_count > crate::format::MAXIMUM_NUMBERED_SYLLABLES;
        let mut out = Vec::new();
        for index in lo..hi {
            let key = self.sort_key_bytes(self.exact_off, index, self.key_base);
            let syllables = key.iter().filter(|&&byte| byte == b'\'').count() + 1;
            let matches = if overflow {
                syllables >= syllable_count
            } else {
                syllables == syllable_count
            };
            if !matches {
                continue;
            }
            out.push(self.row_dict(self.entry_row(self.exact_off, index)));
        }
        out.sort_by(|left, right| {
            right
                .weight
                .cmp(&left.weight)
                .then_with(|| left.key.cmp(&right.key))
                .then_with(|| left.value.cmp(&right.value))
        });
        out.truncate(limit);
        out
    }

    /// 首字母/单音节前缀展开：相当于 SQL `tbl_1_<首字母>` 上按 key 范围、weight 降序。
    /// 索引里无分隔符的键就是单字表（构建脚本按音节数分表，单字表键不含 `'`）。
    pub fn initial_prefix(&self, prefix: &str, limit: usize) -> Vec<DictRow> {
        if prefix.is_empty() || limit == 0 {
            return Vec::new();
        }
        let mut out = self.prefix_rows(prefix);
        out.retain(|row| !row.key.contains('\''));
        self.sort_canonical(&mut out);
        out.truncate(limit);
        out
    }

    /// 词库中包含的单字集合（懒构建，仅 `han_char_exists` 路径使用）。
    fn single_char_values(&self) -> &HashSet<String> {
        self.single_char_values.get_or_init(|| {
            let mut values = HashSet::new();
            for i in 0..self.row_count {
                let q = self.rows_off + i * ROW_SIZE;
                let key_off = self.read_u32(q) as usize;
                let key_len = self.read_u16(q + 4) as usize;
                if self.bytes_at(self.key_base, key_off, key_len).contains(&b'\'') {
                    continue;
                }
                let val_off = self.read_u32(q + 6) as usize;
                let val_len = self.read_u16(q + 10) as usize;
                if let Ok(text) = std::str::from_utf8(self.bytes_at(self.val_base, val_off, val_len)) {
                    if text.chars().count() == 1 {
                        values.insert(text.to_owned());
                    }
                }
            }
            values
        })
    }

    pub fn contains_single_char(&self, han: &str) -> bool {
        if han.is_empty() {
            return false;
        }
        self.single_char_values().contains(han)
    }

    /// 精确查某条 (key, value) 的权重；索引内同键按权重降序，取首条匹配。
    pub fn find_weight(&self, key: &str, value: &str) -> Option<i64> {
        self.exact(key)
            .into_iter()
            .find(|row| row.value == value)
            .map(|row| row.weight)
    }
}

fn prefix_upper_bound(prefix: &str) -> String {
    let mut upper = String::with_capacity(prefix.len() + 1);
    upper.push_str(prefix);
    upper.push('\x7f');
    upper
}
