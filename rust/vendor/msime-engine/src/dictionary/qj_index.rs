//! `.qj` 词库零拷贝 mmap 查询后端（青简格式，Dictionary kind）。
//!
//! 布局与 `qingjian-format` / `qingjian-dictionary` 兼容：
//! - 32B Header：magic `QINGJIAN`、version=1、kind=1(Dictionary)、section_count、16B reserved；
//! - 每条分节表项 24B：tag[4]、reserved u32、offset u64、length u64（8 字节对齐）；
//! - `META`（TOML）、`TEXT`（词文本 arena）、`KEYS`（空格分隔拼音键 arena，按字节升序）、
//!   `INDX`（KeyIndex 16B）、`SLOT`（Slot 12B，同键内词频降序）；
//! - `TSPL` / `TONE` / `STAT` 可选，本读取器不依赖。
//!
//! 查询核心：按音节位置二分收窄键区间（`lookup_pattern_alt`），一个位置可给多种写法
//! （如模糊音 `zi` / `zhi` 并行），代价与匹配到的音节组合数成正比；所有字符串与定长表
//! 直接借用 mmap，不反序列化。旧 IDXM v1 仍在 `prefix_index.rs` 作为回退后端保留。

use std::collections::HashSet;
use std::borrow::Cow;
use std::ops::Range;
use std::path::Path;
use std::sync::OnceLock;

use memmap2::Mmap;

use super::DictRow;

const MAGIC: &[u8; 8] = b"QINGJIAN";
const FORMAT_VERSION: u16 = 1;
const KIND_DICTIONARY: u16 = 1;
const HEADER_SIZE: usize = 32;
const SECTION_ENTRY_SIZE: usize = 24;
const KEY_INDEX_SIZE: usize = 16;
const SLOT_SIZE: usize = 12;
const TEXT_TAG: [u8; 4] = *b"TEXT";
const KEYS_TAG: [u8; 4] = *b"KEYS";
const INDEX_TAG: [u8; 4] = *b"INDX";
const SLOT_TAG: [u8; 4] = *b"SLOT";
const META_TAG: [u8; 4] = *b"META";
const JPIX_TAG: [u8; 4] = *b"JPIX";
const NSIX_TAG: [u8; 4] = *b"NSIX";
const HANS_TAG: [u8; 4] = *b"HANS";
const H2IX_TAG: [u8; 4] = *b"H2IX";

/// 一个音节位置上的查询写法：完整音节或前缀（声母/未打完音节）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct QjPattern<'a> {
    pub text: &'a str,
    pub complete: bool,
}

impl<'a> QjPattern<'a> {
    pub fn complete(text: &'a str) -> Self {
        Self { text, complete: true }
    }
    pub fn prefix(text: &'a str) -> Self {
        Self { text, complete: false }
    }
}

/// 一条命中：所有字段借用 mmap 内的 `TEXT` / `KEYS`，零拷贝。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct QjMatch<'a> {
    /// 词文本。
    pub text: &'a str,
    /// 空格分隔的规范拼音键（与 `.qj` 文件内一致）。
    pub pinyin: &'a str,
    /// 静态词频。
    pub frequency: u32,
    /// 音节数是否与查询模式长度完全一致。
    pub exact: bool,
}

/// 与 qingjian `pattern::canonical_syllable` 等价的键盘写法归一。
pub fn canonical_syllable(text: &str) -> &str {
    match text {
        "lue" => "lve",
        "nue" => "nve",
        "jv" => "ju",
        "qv" => "qu",
        "xv" => "xu",
        "yv" => "yu",
        "jve" => "jue",
        "qve" => "que",
        "xve" => "xue",
        "yve" => "yue",
        "jvan" => "juan",
        "qvan" => "quan",
        "xvan" => "xuan",
        "yvan" => "yuan",
        "jvn" => "jun",
        "qvn" => "qun",
        "xvn" => "xun",
        "yvn" => "yun",
        _ => text,
    }
}

fn pattern_accepts(pattern: &QjPattern<'_>, syllable: &str) -> bool {
    let text = canonical_syllable(pattern.text);
    let syllable = canonical_syllable(syllable);
    if pattern.complete {
        syllable == text
    } else {
        syllable.starts_with(text)
    }
}

#[derive(Debug, Clone, Copy)]
struct Section {
    offset: usize,
    len: usize,
}

pub struct QjIndex {
    map: Mmap,
    text: Section,
    keys: Section,
    index: Section,
    slots: Section,
    key_count: usize,
    slot_count: usize,
    single_char_values: OnceLock<HashSet<String>>,
    /// 离线预计算的简拼排序键下标（`JPIX` 段，按音节首字母码升序）；旧词库缺失时回退分桶惰性构建。
    jp_sorted: Option<Section>,
    /// 离线预计算的去空格规范拼音排序键下标（`NSIX` 段，供统一纠错解码二分）。
    norm_sorted: Option<Section>,
    /// 离线预计算的词库单字码点表（`HANS` 段，升序 u32）；旧词库缺失时回退懒扫描集合。
    single_chars: Option<Section>,
    /// v0.9.279：2 音节键开放寻址哈希段（`H2IX`）；旧词库缺失时回退二分查找。
    two_key_hash: Option<Section>,
    /// 按首个声母字母分桶的简拼索引（键已按拼音升序，同首字母词条天然连续）；
    /// 每个桶在该首字母首次被查询时单独构建，避免首次简拼直查为全库 40 万词条排序。
    jp_buckets: [OnceLock<Vec<(u64, u32)>>; 26],
}

/// 把连续字母的简拼查询码压成与 `pack_jp_code` 同口径的 u64（每个字母一个音节首字母）。
#[inline]
fn pack_jp_query_code(code: &[u8]) -> u64 {
    let mut packed = 0u64;
    for (pos, &byte) in code.iter().take(12).enumerate() {
        let value = if byte.is_ascii_lowercase() { (byte - b'a' + 1) as u64 } else { 0 };
        packed |= value << (55 - 5 * pos);
    }
    packed
}

/// 把词条键按音节首字母压成按字典序可比较的 u64（每字母 5 bit，最多取前 12 个音节，左对齐、尾部补 0）。
/// 简拼直查码长最多 10，前 12 个音节足以保证与查询码的比较语义等价，同时把排序比较开销降到整型比较。
#[inline]
fn pack_jp_code(key: &[u8]) -> u64 {
    let (mut idx, mut at_start) = (0usize, true);
    let mut packed = 0u64;
    let mut pos = 0usize;
    while pos < 12 {
        let Some(initial) = next_jp_initial(key, &mut idx, &mut at_start) else { break };
        let value = if initial.is_ascii_lowercase() { (initial - b'a' + 1) as u64 } else { 0 };
        packed |= value << (55 - 5 * pos);
        pos += 1;
    }
    packed
}

#[inline]
fn next_jp_initial(key: &[u8], idx: &mut usize, at_start: &mut bool) -> Option<u8> {
    while *idx < key.len() {
        let b = key[*idx];
        *idx += 1;
        if *at_start {
            *at_start = false;
            return Some(b);
        }
        if b == b' ' {
            *at_start = true;
        }
    }
    None
}

/// 统一音节模式：把精确同音、前缀同音节、末音节兄弟扩展、音节续接、首字母展开收口到同一查询入口。
/// `.qj` 是零拷贝 mmap + 音节区间索引；该模式直接映射为「键前缀 + 音节数约束 + 排除键 + 条数上限」。
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum SyllableCountFilter {
    /// 键的音节数恰好等于 n（超过编号上限时按 >= n 处理，与旧索引一致）。
    Exactly(usize),
    /// 键的音节数至少为 n（用于多音节续接）。
    AtLeast(usize),
    /// 键必须只有一个音节（单键/首字母展开）。
    SingleSyllable,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SyllablePattern {
    /// 以 `'` 或空格分隔的音节键前缀（可包含未完整音节的前缀，如 `da'yu` 或 `ping'guo'`）。
    pub prefix: String,
    pub filter: SyllableCountFilter,
    pub exclude_keys: Vec<String>,
    pub limit: usize,
}

impl SyllablePattern {
    pub fn exact_syllables(prefix: impl Into<String>, syllable_count: usize, limit: usize) -> Self {
        Self {
            prefix: prefix.into(),
            filter: SyllableCountFilter::Exactly(syllable_count),
            exclude_keys: Vec::new(),
            limit,
        }
    }

    /// 末音节兄弟扩展（如 da'yu → da'yue/da'yuan）：限制同音节数并排除精确键自身。
    pub fn sibling_extension(
        prefix: impl Into<String>,
        syllable_count: usize,
        exclude_key: impl Into<String>,
        limit: usize,
    ) -> Self {
        Self {
            prefix: prefix.into(),
            filter: SyllableCountFilter::Exactly(syllable_count),
            exclude_keys: vec![exclude_key.into()],
            limit,
        }
    }

    /// 完整音节续接（如 ping'guo' 追加 extra 个音节）。
    pub fn continued_syllables(
        prefix: impl Into<String>,
        syllable_count: usize,
        limit: usize,
    ) -> Self {
        Self {
            prefix: prefix.into(),
            filter: SyllableCountFilter::AtLeast(syllable_count),
            exclude_keys: Vec::new(),
            limit,
        }
    }

    /// 单音节首字母展开。
    pub fn initial(prefix: impl Into<String>, limit: usize) -> Self {
        Self {
            prefix: prefix.into(),
            filter: SyllableCountFilter::SingleSyllable,
            exclude_keys: Vec::new(),
            limit,
        }
    }
}

impl QjIndex {
    /// mmap 并校验 `.qj` 词库容器；任何一步失败返回 `None`，由调用方回退 IDXM / SQLite。
    #[allow(unsafe_code)]
    pub fn load(path: &Path) -> Option<Self> {
        // v0.9.265：APK 资产直接按切片 mmap；桌面/单测仍是私有目录整文件 mmap。
        let map = crate::paths::map_asset_or_file(path)?;
        Self::from_map(map)
    }

    fn from_map(map: Mmap) -> Option<Self> {
        let len = map.len();
        if len < HEADER_SIZE || &map[0..8] != MAGIC {
            return None;
        }
        let version = u16::from_le_bytes(map[8..10].try_into().ok()?);
        let kind = u16::from_le_bytes(map[10..12].try_into().ok()?);
        if version != FORMAT_VERSION || kind != KIND_DICTIONARY {
            return None;
        }
        // v0.9.207：只接受 `log1p_milli_v1` 编码的 `.qj`，防止旧 raw frequency 被误读为
        // 固定对数概率；同一标志由 tools/build_qj_index.py 写入 META，阈值随版本一起升级。
        if map[16] & crate::weight_codec::QJ_FLAG_LOG_WEIGHT == 0 {
            return None;
        }
        let section_count = u32::from_le_bytes(map[12..16].try_into().ok()?) as usize;
        let table_end = section_count
            .checked_mul(SECTION_ENTRY_SIZE)?
            .checked_add(HEADER_SIZE)?;
        if table_end > len {
            return None;
        }
        let mut meta: Option<Section> = None;
        let mut text: Option<Section> = None;
        let mut keys: Option<Section> = None;
        let mut index: Option<Section> = None;
        let mut slots: Option<Section> = None;
        let mut jp_sorted: Option<Section> = None;
        let mut norm_sorted: Option<Section> = None;
        let mut single_chars: Option<Section> = None;
        let mut two_key_hash: Option<Section> = None;
        for i in 0..section_count {
            let base = HEADER_SIZE + i * SECTION_ENTRY_SIZE;
            let tag: [u8; 4] = map[base..base + 4].try_into().ok()?;
            let offset = u64::from_le_bytes(map[base + 8..base + 16].try_into().ok()?);
            let length = u64::from_le_bytes(map[base + 16..base + 24].try_into().ok()?);
            let offset = usize::try_from(offset).ok()?;
            let length = usize::try_from(length).ok()?;
            if offset % 8 != 0 || offset.checked_add(length).is_none_or(|end| end > len) {
                return None;
            }
            let section = Section { offset, len: length };
            match tag {
                META_TAG => meta = Some(section),
                TEXT_TAG => text = Some(section),
                KEYS_TAG => keys = Some(section),
                INDEX_TAG => index = Some(section),
                SLOT_TAG => slots = Some(section),
                JPIX_TAG => jp_sorted = Some(section),
                NSIX_TAG => norm_sorted = Some(section),
                HANS_TAG => single_chars = Some(section),
                H2IX_TAG => two_key_hash = Some(section),
                _ => {}
            }
        }
        // 标准 .qj 词库必须带 META；其余四节是查询所需的最小集合。
        let _ = meta?;
        let text = text?;
        let keys = keys?;
        let index = index?;
        let slots = slots?;
        if index.len % KEY_INDEX_SIZE != 0 || slots.len % SLOT_SIZE != 0 {
            return None;
        }
        let key_count = index.len / KEY_INDEX_SIZE;
        let slot_count = slots.len / SLOT_SIZE;
        // 可选派生索引段长度必须与键数一致，否则视为缺失并回退旧惰性构建（兼容旧词库与单测夹具）。
        let jp_sorted = jp_sorted.filter(|s| s.len == key_count * 4);
        let norm_sorted = norm_sorted.filter(|s| s.len == key_count * 4);
        let single_chars = single_chars.filter(|s| s.len % 4 == 0);
        // H2IX：首 4B 为桶数（2 的幂），之后每桶 u32；长度不符视为缺失并回退二分查找。
        let two_key_hash = two_key_hash.filter(|s| {
            s.len >= 4 && {
                let buckets = u32::from_le_bytes([map[s.offset], map[s.offset + 1], map[s.offset + 2], map[s.offset + 3]]) as usize;
                buckets == 0 || (buckets.is_power_of_two() && s.len == 4 + buckets * 4)
            }
        });
        // 不逐键扫描校验升序：`.qj` 由离线构建脚本产出并校验，加载阶段只做段表边界/长度
        // 检查，避免冷启动触碰全部键页（与旧 IDXM 后端同一取舍）。
        Some(QjIndex {
            map,
            text,
            keys,
            index,
            slots,
            key_count,
            slot_count,
            single_char_values: OnceLock::new(),
            jp_sorted,
            norm_sorted,
            single_chars,
            two_key_hash,
            jp_buckets: std::array::from_fn(|_| OnceLock::new()),
        })
    }

    pub fn key_count(&self) -> usize {
        self.key_count
    }

    /// 第 `entry` 个键（空格分隔音节，按键升序）。
    pub fn key_at(&self, entry: usize) -> &str {
        if entry >= self.key_count { return ""; }
        self.entry_key(entry)
    }

    /// 第 `entry` 个键下权重最高的若干词（词面, 对数权重）。
    pub fn top_rows_at(&self, entry: usize, limit: usize) -> Vec<(String, i64)> {
        if entry >= self.key_count || limit == 0 { return Vec::new(); }
        let (_, first_slot, slot_count, _) = self.index_entry(entry);
        let mut out = Vec::with_capacity((slot_count as usize).min(limit));
        let take = slot_count.min(limit.min(u32::MAX as usize) as u32);
        for offset in 0..take {
            if let Some((text, frequency, _)) = self.slot_data(first_slot as usize + offset as usize) {
                out.push((text.to_owned(), i64::from(frequency)));
            }
        }
        out
    }

    pub fn slot_count(&self) -> usize {
        self.slot_count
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
    fn index_entry(&self, i: usize) -> (u32, u32, u32, u16) {
        let base = self.index.offset + i * KEY_INDEX_SIZE;
        (
            self.read_u32(base),
            self.read_u32(base + 4),
            self.read_u32(base + 8),
            self.read_u16(base + 12),
        )
    }

    #[inline]
    fn entry_key_bytes(&self, i: usize) -> &[u8] {
        let (key_start, _, _, key_len) = self.index_entry(i);
        let start = self.keys.offset + key_start as usize;
        let end = start + key_len as usize;
        self.map.get(start..end).unwrap_or(&[])
    }

    #[inline]
    fn entry_key(&self, i: usize) -> &str {
        std::str::from_utf8(self.entry_key_bytes(i)).unwrap_or("")
    }

    #[inline]
    fn slot_data(&self, slot: usize) -> Option<(&str, u32, u16)> {
        if slot >= self.slot_count {
            return None;
        }
        let base = self.slots.offset + slot * SLOT_SIZE;
        let text_start = self.read_u32(base) as usize;
        let frequency = self.read_u32(base + 4);
        let text_len = self.read_u16(base + 8) as usize;
        let start = self.text.offset + text_start;
        let end = start + text_len;
        let text = std::str::from_utf8(self.map.get(start..end)?).ok()?;
        Some((text, frequency, self.read_u16(base + 10)))
    }

    /// 首个 >= probe 的键下标。
    fn lower_bound(&self, range: Range<usize>, probe: &[u8]) -> usize {
        let mut lo = range.start;
        let mut hi = range.end;
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            if self.entry_key_bytes(mid) < probe {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        lo
    }

    /// 以 prefix 开头的键区间（键内是空格分隔）。
    fn prefix_range(&self, prefix: &str, range: Range<usize>) -> Range<usize> {
        let probe = prefix.as_bytes();
        let start = self.lower_bound(range.clone(), probe);
        let mut end = start;
        while end < range.end && self.entry_key_bytes(end).starts_with(probe) {
            end += 1;
        }
        start..end
    }

    /// 精确键区间：key 字节完全相等。
    fn exact_range(&self, key: &str, range: Range<usize>) -> Range<usize> {
        let probe = key.as_bytes();
        let start = self.lower_bound(range, probe);
        let mut end = start;
        while end < self.key_count && self.entry_key_bytes(end) == probe {
            end += 1;
        }
        start..end.max(start)
    }

    fn key_to_apostrophe(key: &str) -> String {
        if !key.contains(' ') {
            return key.to_owned();
        }
        key.replace(' ', "'")
    }

    fn row_for_slot(&self, key: &str, slot: usize) -> Option<DictRow> {
        let (text, frequency, _) = self.slot_data(slot)?;
        Some(DictRow {
            key: Self::key_to_apostrophe(key),
            value: text.to_owned(),
            weight: i64::from(frequency),
        })
    }

    fn emit_row(&self, entry: usize, out: &mut Vec<DictRow>) {
        let key = self.entry_key(entry);
        let (_, first_slot, slot_count, _) = self.index_entry(entry);
        for offset in 0..slot_count {
            if let Some(row) = self.row_for_slot(key, first_slot as usize + offset as usize) {
                out.push(row);
            }
        }
    }

    #[inline]
    fn space_probe<'a>(key: &'a str) -> Cow<'a, str> {
        if key.contains('\'') {
            Cow::Owned(key.replace('\'', " "))
        } else {
            Cow::Borrowed(key)
        }
    }

    /// FNV-1a 64 哈希，与 `tools/build_qj_index.py::two_key_hash` 完全一致。
    #[inline]
    fn two_key_hash(key: &[u8]) -> u64 {
        let mut h: u64 = 0xcbf29ce484222325;
        for &b in key {
            h ^= u64::from(b);
            h = h.wrapping_mul(0x100000001b3);
        }
        h
    }

    /// 在 `H2IX` 开放寻址段中查 2 音节键的 entry 下标；表缺失或未命中返回 None。
    fn two_key_entry(&self, space_key: &str) -> Option<usize> {
        let section = self.two_key_hash?;
        let buckets = u32::from_le_bytes(self.map[section.offset..section.offset + 4].try_into().ok()?) as usize;
        if buckets == 0 { return None; }
        let mask = buckets - 1;
        let mut slot = (Self::two_key_hash(space_key.as_bytes()) as usize) & mask;
        for _ in 0..buckets {
            let off = section.offset + 4 + slot * 4;
            let val = u32::from_le_bytes(self.map[off..off + 4].try_into().ok()?);
            if val == 0 { return None; }
            let entry = (val - 1) as usize;
            if entry < self.key_count && self.entry_key_bytes(entry) == space_key.as_bytes() {
                return Some(entry);
            }
            slot = (slot + 1) & mask;
        }
        None
    }

    /// 离线 `H2IX` 段的桶数；旧词库缺失该段时返回 None。
    pub fn precomputed_two_hash_buckets(&self) -> Option<usize> {
        let section = self.two_key_hash?;
        let buckets = u32::from_le_bytes(self.map[section.offset..section.offset + 4].try_into().ok()?) as usize;
        if buckets == 0 { None } else { Some(buckets) }
    }

    /// 全拼精确匹配（key 使用 `'` 分隔，与旧 IDXM 调用方一致）。
    /// v0.9.279：2 音节键优先走 `H2IX` 开放寻址 O(1) 直查，未命中即返回（该段覆盖全部 2 音节键）；
    /// 更长键与缺失 `H2IX` 的旧词库仍走原二分查找。
    pub fn exact(&self, key: &str) -> Vec<DictRow> {
        let probe = Self::space_probe(key);
        if self.two_key_hash.is_some() && probe.as_bytes().iter().filter(|&&b| b == b' ').count() == 1 {
            let mut out = Vec::new();
            if let Some(entry) = self.two_key_entry(probe.as_ref()) {
                self.emit_row(entry, &mut out);
            }
            return out;
        }
        let range = self.exact_range(probe.as_ref(), 0..self.key_count);
        let mut out = Vec::new();
        for entry in range {
            self.emit_row(entry, &mut out);
        }
        out
    }

    /// 简拼精确匹配：每个字母对应一个音节首字母，音节数必须恰好等于码长。
    /// v0.9.243：旧实现用通用多写法递归扫描全部同首字母音节组合，5 字母生僻码会耗 20ms；
    /// 改为按「每音节首字母拼成的 code」排序的下标数组二分，O(log N + 命中数)。
    pub fn jp_exact(&self, code: &str) -> Vec<DictRow> {
        if code.is_empty() || !code.bytes().all(|b| b.is_ascii_lowercase()) {
            return Vec::new();
        }
        // i/u/v 不能作汉语拼音声母（零声母音节首字母是 a/o/e），含这些字母的码不可能命中任何词条；
        // 直接返回空，避免为 niy 这类正常未完成输入做一次全量简拼索引初始化。
        if code.bytes().any(|b| matches!(b, b'i' | b'u' | b'v')) {
            return Vec::new();
        }
        let probe = pack_jp_query_code(code.as_bytes());
        let mut matched: Vec<u32> = Vec::new();
        if let Some(section) = self.jp_sorted {
            let count = section.len / 4;
            let mut lo = 0usize;
            let mut hi = count;
            while lo < hi {
                let mid = lo + (hi - lo) / 2;
                let entry = self.read_u32(section.offset + mid * 4);
                if (entry as usize) >= self.key_count {
                    break;
                }
                if pack_jp_code(self.entry_key_bytes(entry as usize)) < probe {
                    lo = mid + 1;
                } else {
                    hi = mid;
                }
            }
            let mut idx = lo;
            while idx < count {
                let entry = self.read_u32(section.offset + idx * 4);
                if (entry as usize) >= self.key_count
                    || pack_jp_code(self.entry_key_bytes(entry as usize)) != probe
                {
                    break;
                }
                matched.push(entry);
                idx += 1;
            }
        } else {
            let entries = self.jp_bucket(code.as_bytes()[0]);
            let lo = entries.partition_point(|&(packed, _)| packed < probe);
            for &(packed, entry) in &entries[lo..] {
                if packed != probe {
                    break;
                }
                matched.push(entry);
            }
        }
        // 同码词条按词条原始顺序（键序）输出，与原遍历顺序保持稳定一致。
        matched.sort_unstable();
        let mut out = Vec::new();
        for entry in matched {
            if (entry as usize) < self.key_count {
                self.emit_row(entry as usize, &mut out);
            }
        }
        out
    }

    /// 预计算 `JPIX` 段的条目数；无该段返回 None（调用方回退分桶惰性构建）。
    pub fn precomputed_jp_len(&self) -> Option<usize> {
        self.jp_sorted.map(|section| section.len / 4)
    }

    /// 预计算 `NSIX` 段的条目数；无该段返回 None（调用方回退首次懒排序）。
    pub fn precomputed_norm_len(&self) -> Option<usize> {
        self.norm_sorted.map(|section| section.len / 4)
    }

    /// 读取预计算 `NSIX` 段的第 `index` 个词条下标。
    pub fn precomputed_norm_entry(&self, index: usize) -> Option<u32> {
        let section = self.norm_sorted?;
        if index >= section.len / 4 {
            return None;
        }
        Some(self.read_u32(section.offset + index * 4))
    }

    /// 词条键按升序排列，首字节（首音节首字母）相同的词条在文件里连续。
    /// 首次查到某个首字母时只给该桶建索引（约全库的 1/20），把一次性构建耗时压到毫秒级。
    fn jp_bucket(&self, first: u8) -> &[(u64, u32)] {
        let slot = (first.saturating_sub(b'a')) as usize;
        let slot = slot.min(25);
        self.jp_buckets[slot].get_or_init(|| {
            if first.is_ascii_lowercase() && first <= b'z' {
                let lo = self.jp_key_lower_bound(first, 0);
                let end = self.jp_key_lower_bound(first + 1, lo);
                let mut entries: Vec<(u64, u32)> = Vec::with_capacity(end - lo);
                for entry in lo..end {
                    let packed = pack_jp_code(self.entry_key_bytes(entry));
                    entries.push((packed, entry as u32));
                }
                entries.sort_unstable_by_key(|&(packed, _)| packed);
                return entries;
            }
            Vec::new()
        })
    }

    fn jp_key_lower_bound(&self, first: u8, from: usize) -> usize {
        let (mut lo, mut hi) = (from, self.key_count);
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            if self.entry_key_bytes(mid).first().copied().unwrap_or(0) < first {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        lo
    }

    /// 前缀原始行（`prefix` 可带尾部 `'` 表示完整音节边界），按文件内键序/同键词频降序。
    pub(crate) fn prefix_rows(&self, prefix: &str) -> Vec<DictRow> {
        let probe = Self::space_probe(prefix);
        let range = self.prefix_range(probe.as_ref(), 0..self.key_count);
        let mut out = Vec::new();
        for entry in range {
            self.emit_row(entry, &mut out);
        }
        out
    }

    fn sort_canonical(rows: &mut [DictRow]) {
        rows.sort_by(|left, right| {
            right
                .weight
                .cmp(&left.weight)
                .then_with(|| left.key.cmp(&right.key))
                .then_with(|| left.value.cmp(&right.value))
        });
    }

    pub fn key_prefix(&self, prefix: &str, limit: usize) -> Vec<DictRow> {
        if limit == 0 {
            return Vec::new();
        }
        let mut out = self.prefix_rows(prefix);
        Self::sort_canonical(&mut out);
        out.truncate(limit);
        out
    }

    fn syllable_count(space_key: &[u8]) -> usize {
        space_key.iter().filter(|&&b| b == b' ').count() + 1
    }

    /// 统一模式查询：所有 `.qj` 音节形态查询的唯一入口（精确同音/前缀同音节/兄弟扩展/续接/首字母）。
    pub fn query_pattern(&self, pattern: &SyllablePattern) -> Vec<DictRow> {
        if pattern.prefix.is_empty()
            || pattern.limit == 0
            || matches!(pattern.filter, SyllableCountFilter::Exactly(0) | SyllableCountFilter::AtLeast(0))
            || matches!(pattern.filter, SyllableCountFilter::SingleSyllable)
                && pattern.prefix.is_empty()
        {
            return Vec::new();
        }
        let probe = Self::space_probe(&pattern.prefix);
        let range = self.prefix_range(probe.as_ref(), 0..self.key_count);
        let mut out = Vec::new();
        let mut scratch = Vec::new();
        for entry in range {
            let key_bytes = self.entry_key_bytes(entry);
            let count = Self::syllable_count(key_bytes);
            let matches = match pattern.filter {
                SyllableCountFilter::Exactly(n) => {
                    if n > crate::format::MAXIMUM_NUMBERED_SYLLABLES { count >= n } else { count == n }
                }
                SyllableCountFilter::AtLeast(n) => count >= n,
                SyllableCountFilter::SingleSyllable => !key_bytes.contains(&b' '),
            };
            if !matches {
                continue;
            }
            if !pattern.exclude_keys.is_empty() {
                let key = Self::key_to_apostrophe(self.entry_key(entry));
                if pattern.exclude_keys.iter().any(|excluded| excluded == key.as_str()) {
                    continue;
                }
            }
            scratch.clear();
            self.emit_row(entry, &mut scratch);
            out.append(&mut scratch);
        }
        Self::sort_canonical(&mut out);
        out.truncate(pattern.limit);
        out
    }

    /// 与旧 `key_prefix_in_syllables` 同语义：按音节数过滤前缀范围内的键，再按词频规范排序截断。
    pub fn key_prefix_in_syllables(&self, prefix: &str, syllable_count: usize, limit: usize) -> Vec<DictRow> {
        self.query_pattern(&SyllablePattern::exact_syllables(prefix, syllable_count, limit))
    }

    /// 单字/首字母展开：键不含空格（单音节）且在 prefix 范围内。
    pub fn initial_prefix(&self, prefix: &str, limit: usize) -> Vec<DictRow> {
        self.query_pattern(&SyllablePattern::initial(prefix, limit))
    }

    fn single_char_values(&self) -> &HashSet<String> {
        self.single_char_values.get_or_init(|| {
            let mut values = HashSet::new();
            for entry in 0..self.key_count {
                if self.entry_key_bytes(entry).contains(&b' ') {
                    continue;
                }
                let (_, first_slot, slot_count, _) = self.index_entry(entry);
                for offset in 0..slot_count {
                    if let Some((text, _, _)) = self.slot_data(first_slot as usize + offset as usize) {
                        if text.chars().count() == 1 {
                            values.insert(text.to_owned());
                        }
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
        if let Some(section) = self.single_chars {
            let mut chars = han.chars();
            let Some(ch) = chars.next() else { return false };
            if chars.next().is_some() {
                return false;
            }
            let target = ch as u32;
            let count = section.len / 4;
            let mut lo = 0usize;
            let mut hi = count;
            while lo < hi {
                let mid = lo + (hi - lo) / 2;
                if self.read_u32(section.offset + mid * 4) < target {
                    lo = mid + 1;
                } else {
                    hi = mid;
                }
            }
            return lo < count && self.read_u32(section.offset + lo * 4) == target;
        }
        self.single_char_values().contains(han)
    }

    pub fn find_weight(&self, key: &str, value: &str) -> Option<i64> {
        self.exact(key).into_iter().find(|row| row.value == value).map(|row| row.weight)
    }

    /// 多写法音节模式查询（模糊音并行）：每个位置给一组互不重叠的写法；命中音节数 ≥ 位置数。
    /// `exact_only` 为真时只收音节数正好等于位置数的词（简拼/Jianpin exact 等）。
    pub fn lookup_pattern_alt<'p>(
        &self,
        positions: &[Vec<QjPattern<'p>>],
        exact_only: bool,
    ) -> Vec<QjMatch<'_>> {
        let mut out = Vec::new();
        self.visit_patterns(positions, exact_only, &mut |m| out.push(m));
        out
    }

    /// 流式多写法查询，避免大前缀一次分配全部命中。
    pub fn visit_pattern_alt<'a, 'p>(
        &'a self,
        positions: &[Vec<QjPattern<'p>>],
        exact_only: bool,
        emit: impl FnMut(QjMatch<'a>),
    ) {
        let mut emit = emit;
        self.visit_patterns(positions, exact_only, &mut emit);
    }

    fn visit_patterns<'a, 'p>(
        &'a self,
        positions: &[Vec<QjPattern<'p>>],
        exact_only: bool,
        emit: &mut impl FnMut(QjMatch<'a>),
    ) {
        if positions.is_empty() || positions.iter().any(|p| p.is_empty()) {
            return;
        }
        let mut prefix = String::with_capacity(positions.len() * 6);
        self.narrow(positions, 0, &mut prefix, 0..self.key_count, exact_only, emit);
    }

    /// 在 `range`（键都以 `prefix` 开头，`prefix` 为空或以空格结尾）里按 `positions[depth..]` 收窄。
    fn narrow<'a, 'p>(
        &'a self,
        positions: &[Vec<QjPattern<'p>>],
        depth: usize,
        prefix: &mut String,
        range: Range<usize>,
        exact_only: bool,
        emit: &mut impl FnMut(QjMatch<'a>),
    ) {
        let last = depth + 1 == positions.len();
        let base_len = prefix.len();
        for current in &positions[depth] {
            prefix.truncate(base_len);
            let canonical = canonical_syllable(current.text);
            prefix.push_str(canonical);
            if range.is_empty() {
                continue;
            }
            if current.complete {
                if last {
                    // 精确键（prefix 本身）
                    let exact_range = self.exact_range(prefix, range.clone());
                    for entry in exact_range {
                        self.emit_entry_match(entry, true, emit);
                    }
                    if !exact_only {
                        let mut longer_prefix = prefix.clone();
                        longer_prefix.push(' ');
                        let longer = self.prefix_range(&longer_prefix, range.clone());
                        for entry in longer {
                            self.emit_entry_match(entry, false, emit);
                        }
                    }
                    continue;
                }
                // 完整音节且后面还有位置：收窄到 `音节 + 空格`
                let mut next_prefix = prefix.clone();
                next_prefix.push(' ');
                let deeper = self.prefix_range(&next_prefix, range.clone());
                if !deeper.is_empty() {
                    self.narrow(positions, depth + 1, &mut next_prefix, deeper, exact_only, emit);
                }
                continue;
            }
            // 前缀/声母写法：先取以当前前缀开头的键区间。
            let sub = self.prefix_range(prefix, range.clone());
            if sub.is_empty() {
                continue;
            }
            if last {
                for entry in sub {
                    let key = self.entry_key(entry);
                    let exact = !key[base_len..].contains(' ');
                    if exact || !exact_only {
                        self.emit_entry_match(entry, exact, emit);
                    }
                }
                continue;
            }
            // 按区间内实际出现的下一个音节逐块进入（不按每个键重复二分）。
            let mut pos = sub.start;
            while pos < sub.end {
                let key = self.entry_key(pos);
                let rest = &key[base_len..];
                let syllable = rest.split(' ').next().unwrap_or_default();
                if syllable.is_empty() {
                    pos += 1;
                    continue;
                }
                let mut block_prefix = prefix[..base_len].to_owned();
                block_prefix.push_str(syllable);
                let exact_end = if key.len() == block_prefix.len() { 1 } else { 0 };
                block_prefix.push(' ');
                let block = self.prefix_range(&block_prefix, pos..sub.end);
                // 仅当当前写法接受这个音节时才下探（区间内可能混有同前缀但更长的音节）。
                if pattern_accepts(current, syllable) && !block.is_empty() {
                    self.narrow(positions, depth + 1, &mut block_prefix, block.clone(), exact_only, emit);
                }
                let next = if block.end > pos { block.end } else { pos + exact_end };
                pos = next.max(pos + 1);
            }
        }
        prefix.truncate(base_len);
    }

    /// 模糊拼音精确路径的多写法并行查询：`paths` 是模糊规则展开后的完整键切分
    /// （例如 `[[zong, guo], [zhong, guo]]`）。只有各路径等长、各段写法未触发
    /// 键盘归一改写、且恰好构成逐位置写法的笛卡尔积时才走并行收窄；否则返回
    /// `None` 让调用方回退逐路径查询，保证语义与旧链路完全一致。
    pub fn lookup_exact_paths(&self, paths: &[Vec<String>], limit: usize) -> Option<Vec<DictRow>> {
        if paths.is_empty() || limit == 0 {
            return Some(Vec::new());
        }
        // v0.9.243：物理误触/漏元音/未完成前缀会同时给出 2/3/4 音节的混合路径；
        // 旧实现要求全组等长，一遇到混合宽度就整批回退 SQLite（单次数毫秒）。
        // 这里按宽度分组各自走 mmap 并行收窄，再合并去重，保持各宽度内部的原语义。
        let first_width = paths[0].len();
        if first_width == 0 {
            return None;
        }
        if paths.iter().all(|path| path.len() == first_width) {
            return self.lookup_exact_paths_same_width(paths, limit);
        }
        let mut by_width: std::collections::BTreeMap<usize, Vec<Vec<String>>> =
            std::collections::BTreeMap::new();
        for path in paths {
            if path.is_empty() {
                return None;
            }
            by_width.entry(path.len()).or_default().push(path.clone());
        }
        let mut merged: Vec<DictRow> = Vec::new();
        for (_, group) in by_width {
            let mut rows = self.lookup_exact_paths_same_width(&group, limit)?;
            merged.append(&mut rows);
        }
        Self::sort_canonical_rows(&mut merged);
        merged.dedup_by(|a, b| a.key == b.key && a.value == b.value);
        merged.truncate(limit);
        Some(merged)
    }

    fn lookup_exact_paths_same_width(
        &self,
        paths: &[Vec<String>],
        limit: usize,
    ) -> Option<Vec<DictRow>> {
        let width = paths[0].len();
        if width == 0 || paths.iter().any(|path| path.len() != width) {
            return None;
        }
        let mut columns: Vec<Vec<&str>> = vec![Vec::new(); width];
        for path in paths {
            for (i, segment) in path.iter().enumerate() {
                // 键盘写法（如 lue/jv）交给完整级联处理，避免这里的规范归一改变 exact 语义。
                if canonical_syllable(segment) != segment.as_str() {
                    return None;
                }
                if !columns[i].iter().any(|existing| *existing == segment.as_str()) {
                    columns[i].push(segment.as_str());
                }
            }
        }
        let expected_product = columns
            .iter()
            .try_fold(1usize, |acc, column| acc.checked_mul(column.len()))?;
        // 确认所有路径恰好是逐位置写法的笛卡尔积（非截断/非稀疏路径集合）。
        let path_set: std::collections::HashSet<Vec<&str>> = paths
            .iter()
            .map(|path| path.iter().map(String::as_str).collect())
            .collect();
        if expected_product != paths.len()
            || path_set.len() != paths.len()
            || path_set.len() != expected_product
        {
            // v0.9.243：物理误触/漏元音会给出稀疏路径集合，逐完整键二分仍走零拷贝 mmap，
            // 避免整批回退 SQLite 造成 20~30ms 长尾。
            return self.lookup_exact_paths_linear(paths, limit);
        }
        let positions: Vec<Vec<QjPattern<'_>>> = columns
            .iter()
            .map(|column| column.iter().map(|text| QjPattern::complete(text)).collect())
            .collect();
        let matches = self.lookup_pattern_alt(&positions, true);
        let mut rows: Vec<DictRow> = matches
            .into_iter()
            .map(|m| DictRow {
                key: Self::key_to_apostrophe(m.pinyin),
                value: m.text.to_owned(),
                weight: i64::from(m.frequency),
            })
            .collect();
        Self::sort_canonical_rows(&mut rows);
        rows.truncate(limit);
        Some(rows)
    }

    fn lookup_exact_paths_linear(&self, paths: &[Vec<String>], limit: usize) -> Option<Vec<DictRow>> {
        let mut rows: Vec<DictRow> = Vec::new();
        for path in paths {
            rows.extend(self.exact(&path.join("'")));
        }
        Self::sort_canonical_rows(&mut rows);
        rows.dedup_by(|a, b| a.key == b.key && a.value == b.value);
        rows.truncate(limit);
        Some(rows)
    }

    fn sort_canonical_rows(rows: &mut [DictRow]) {
        rows.sort_by(|left, right| {
            right
                .weight
                .cmp(&left.weight)
                .then_with(|| left.key.cmp(&right.key))
                .then_with(|| left.value.cmp(&right.value))
        });
    }

    fn emit_entry_match<'a>(
        &'a self,
        entry: usize,
        exact: bool,
        emit: &mut impl FnMut(QjMatch<'a>),
    ) {
        let key = self.entry_key(entry);
        let (_, first_slot, slot_count, _) = self.index_entry(entry);
        for offset in 0..slot_count {
            let slot = first_slot as usize + offset as usize;
            if let Some((text, frequency, _)) = self.slot_data(slot) {
                emit(QjMatch { text, pinyin: key, frequency, exact });
            }
        }
    }
}
