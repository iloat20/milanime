//! 打拼音出符号：全拼、双拼（26 键和九宫格）整段组字正好拼出某个符号的名称时，混排给出对应的符号，`zhengfu` 得 ±、`pingfangmi` 得 ㎡、`gamma` 得 γ Γ。
//!
//! 数据是本项目自写的 `symbol_candidates.tsv`，编进引擎，不读磁盘；格式和写法规则见文件头。它是 msime-dictionary `sources/symbols/symbol-names.tsv` 的逐字节副本，由 `scripts/sync_symbol_tables.py` 按 `resources/symbol-tables.lock.json` 同步，改名称要改词库仓，不在这里手改（`scripts/test-symbol-tables.py` 核对）。第一次查询时解析一次，建三个索引：全拼（去掉 `'`）、两个音节以上非数字名称的首字母、拉丁名称。
//!
//! 只认完全相等，不按前缀：表是封闭的小集合，前缀命中几乎都是噪音（`zheng` 能命中正负、正比……），打完整名称只多几个字母。行的位置由混排决定（`queries::place_symbol_rows`）：跟在名称那个词后面，永远不占首位。行的来源是 `CandidateSource::Emoji`，所以选中时整段上屏、结束组字，不学习、不调频、不进个人上下文，也不能置顶、固定或删除。

use std::collections::HashMap;
use std::sync::OnceLock;

use crate::shuangpin::query::normalize_input;
use crate::shuangpin::ShuangpinProfile;
use crate::types::{CandidateSource, SchemeType, WordItem};

const TABLE: &str = include_str!("symbol_candidates.tsv");

/// 一次最多给出几行符号，各名称合计。混排去重用一个 `u64` 记去留，不能超过 64。
pub const MIXED_SYMBOL_LIMIT: usize = 8;
/// 一个名称最多几个符号，由表检查保证。
#[cfg(test)]
pub const SYMBOLS_PER_NAME: usize = 6;
/// 拉丁名称至少几个字母；不到 `LATIN_SPELLING_FREE_LENGTH` 个字母的还不能整段拆成拼音：`phi`、`psi`、`rho`、`tau` 收，`pi`、`mu`、`xi`、`nu`、`chi`、`eta` 是常用拼音（`eta` 拆成 e'ta），这些希腊字母走中文名，符号模式里另有 LaTeX 命令名。
#[cfg(test)]
pub const LATIN_NAME_MINIMUM: usize = 3;
/// 至少这么多字母的拉丁名称不再检查能否拆成拼音，`beta`、`zeta` 这类表里原有的名称照收。
#[cfg(test)]
pub const LATIN_SPELLING_FREE_LENGTH: usize = 4;
/// 单音节名称只收有依据的派、度、点（间隔号 ·）、一至十、希腊字母的单字读音（缪 μ、纽 ν、柔 ρ、套 τ、斐 φ、凯 χ），以及 MSIME-Windows#928 列出的运算、方位与图形单字（加 +、乘 ×、角 ∠、分 ′、左 ←、圆 ○ 等）：常用音节必须有名称锚定词，且最早排第 4 位（`SymbolRow::ambiguous`），避免序号和字母挤动前三个普通词。
#[cfg(test)]
pub const SINGLE_SYLLABLE_NAMES: [&str; 33] = [
    "派", "度", "点", "一", "二", "三", "四", "五", "六", "七", "八", "九", "十", "缪", "纽", "柔",
    "套", "斐", "凯", "加", "正", "乘", "叉", "错", "角", "分", "秒", "左", "右", "上", "下", "圆",
    "圈",
];

/// 不收作名称的常用连词：它们是全拼主库里最常打的词（所以、因为 在 dict-v2.0.55 的多字词里按权重排第 6、第 8），符号会紧跟在它们后面排第 2，打首字母 `sy`、`yw` 时也挤进第一页。∵ ∴ 用 因为号、所以号 打。
#[cfg(test)]
const FUNCTION_WORD_NAMES: [&str; 10] = [
    "因为", "所以", "因此", "但是", "如果", "那么", "并且", "或者", "而且", "虽然",
];

/// 混排的一行符号，带着决定它位置的信息，规则见 `queries::place_symbol_rows`。
#[derive(Debug, Clone, PartialEq)]
pub struct SymbolRow {
    pub item: WordItem,
    /// 锚定词：中文名称就是那个词，拉丁名称是英文混输给出的同名英文行（`gamma`）。同一次查询里几个名称给出同一个符号时（`dg` 的对钩、打钩都给 √）每个名称都在，按表的先后；符号跟在其中排得最靠前的那个后面。
    pub anchors: Vec<&'static str>,
    /// 输入含糊：只有一个音节（派、度），或者是两个字母的首字母（`ax` 爱心、`jf` 积分）。这样的输入能指的词太多，符号跟在锚定词后面时最早排第 4 位，不挤动前三个词。
    pub ambiguous: bool,
    /// 锚定词不在候选里时也出现（排在第一页最后一位）。全拼两个音节以上和拉丁名称是，单音节和首字母匹配不是。
    pub unanchored: bool,
}

/// 表里的一行。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SymbolEntry {
    pub name: &'static str,
    /// 带 `'` 的全拼；拉丁名称为 `None`。
    pub pinyin: Option<&'static str>,
    /// 空格分隔的符号。
    pub symbols: &'static str,
}

impl SymbolEntry {
    pub fn symbols(&self) -> impl Iterator<Item = &'static str> {
        self.symbols.split(' ')
    }

    pub fn syllables(&self) -> usize {
        self.pinyin.map_or(0, |pinyin| pinyin.split('\'').count())
    }
}

struct SymbolTable {
    entries: Vec<SymbolEntry>,
    /// 全拼去掉 `'` → 行号，按表中先后。
    quanpin: HashMap<String, Vec<usize>>,
    /// 两个音节以上中文名称的首字母 → 行号。
    initials: HashMap<String, Vec<usize>>,
    /// 拉丁名称 → 行号。
    latin: HashMap<&'static str, Vec<usize>>,
}

fn table() -> &'static SymbolTable {
    static TABLE_CELL: OnceLock<SymbolTable> = OnceLock::new();
    TABLE_CELL.get_or_init(|| SymbolTable::parse(TABLE))
}

impl SymbolTable {
    fn parse(text: &'static str) -> Self {
        let entries: Vec<SymbolEntry> = parse_entries(text);
        let mut quanpin: HashMap<String, Vec<usize>> = HashMap::new();
        let mut initials: HashMap<String, Vec<usize>> = HashMap::new();
        let mut latin: HashMap<&'static str, Vec<usize>> = HashMap::new();
        for (index, entry) in entries.iter().enumerate() {
            let Some(pinyin) = entry.pinyin else {
                latin.entry(entry.name).or_default().push(index);
                continue;
            };
            quanpin
                .entry(pinyin.replace('\'', ""))
                .or_default()
                .push(index);
            // 数字名称的首字母高度重合（十三、十四、三十、四十都是 ss），只接受完整拼音，避免混入其他数字或耗尽符号上限。
            let number_name = entry
                .name
                .chars()
                .all(|character| "一二三四五六七八九十".contains(character));
            if entry.syllables() >= 2 && !number_name {
                let first_letters = pinyin
                    .split('\'')
                    .filter_map(|syllable| syllable.chars().next())
                    .collect();
                initials.entry(first_letters).or_default().push(index);
            }
        }
        Self {
            entries,
            quanpin,
            initials,
            latin,
        }
    }
}

/// 解析整张表，跳过空行和 `#` 注释；列数不对的行也跳过（表检查会把它们报出来）。
fn parse_entries(text: &'static str) -> Vec<SymbolEntry> {
    text.lines()
        .filter(|line| !line.is_empty() && !line.starts_with('#'))
        .filter_map(|line| {
            let mut fields = line.split('\t');
            let (Some(name), Some(pinyin), Some(symbols), None) =
                (fields.next(), fields.next(), fields.next(), fields.next())
            else {
                return None;
            };
            Some(SymbolEntry {
                name,
                pinyin: (pinyin != "-").then_some(pinyin),
                symbols,
            })
        })
        .collect()
}

/// 表里的全部行，供数据检查用；真词库探针直接读 TSV。
#[cfg(test)]
pub fn symbol_entries() -> &'static [SymbolEntry] {
    &table().entries
}

/// 名称怎么命中的，决定行的位置。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Match {
    Quanpin,
    Latin,
    Initials,
}

/// 26 键混排：整段组字（去掉 `'`、转成小写）正好是某个名称时给出它的符号。全拼认名称的全拼、两个音节以上非数字名称的首字母（`ssd` 摄氏度）和拉丁名称（`gamma`）；双拼把输入归一成全拼后比全拼，另按原样比拉丁名称，不认首字母。微软双拼的 `;` 是 `ing` 韵母键，作为双拼编码保留；其他方案、输入不到两键或含无效字符时没有行。同一个符号只出一次，合计最多 `MIXED_SYMBOL_LIMIT` 行；行的 `pinyin` 是整段输入，选中即吃掉全部组字。
pub fn query_mixed_symbols(
    code: &str,
    scheme: SchemeType,
    profile: &ShuangpinProfile,
) -> Vec<SymbolRow> {
    if !matches!(scheme, SchemeType::Quanpin | SchemeType::Shuangpin) {
        return Vec::new();
    }
    let mut keys = String::with_capacity(code.len());
    for byte in code.bytes() {
        match byte {
            b'\'' => {}
            byte if byte.is_ascii_alphabetic() => keys.push(byte.to_ascii_lowercase() as char),
            b';' if scheme == SchemeType::Shuangpin && profile.uses_semicolon_key() => {
                keys.push(';');
            }
            _ => return Vec::new(),
        }
    }
    if keys.len() < 2 {
        return Vec::new();
    }
    let table = table();
    let mut hits: Vec<(usize, Match)> = Vec::new();
    let mut add = |indices: Option<&Vec<usize>>, kind: Match| {
        hits.extend(indices.into_iter().flatten().map(|&index| (index, kind)));
    };
    if scheme == SchemeType::Shuangpin {
        add(
            table.quanpin.get(normalize_input(&keys, profile).as_str()),
            Match::Quanpin,
        );
    } else {
        add(table.quanpin.get(keys.as_str()), Match::Quanpin);
    }
    add(table.latin.get(keys.as_str()), Match::Latin);
    if scheme == SchemeType::Quanpin {
        add(table.initials.get(keys.as_str()), Match::Initials);
    }
    rows_for(table, &hits, code)
}

/// 整串（已转小写）正好是某个拉丁名称时它的符号，按表的先后：符号模式先给这些正文用的字母，再给 LaTeX 命令名的字形变体。
pub fn latin_name_symbols(code: &str) -> impl Iterator<Item = &'static str> {
    let table = table();
    table
        .latin
        .get(code)
        .into_iter()
        .flatten()
        .flat_map(move |&index| table.entries[index].symbols())
}

/// 九宫格混排：依次按 `readings`（小写全拼，没有 `'`，可能性高的在前）找全拼与读法完全相等、并且通过 `accept` 的名称。不认首字母（数字串的首字母读法太多），也不认拉丁名称。行的 `pinyin` 是命中的读法，调用方换成整串数字。
pub fn query_symbol_readings(readings: &[String], accept: &dyn Fn(&str) -> bool) -> Vec<SymbolRow> {
    let table = table();
    let mut rows = Vec::new();
    for reading in readings {
        if reading.len() < 2 || !accept(reading) {
            continue;
        }
        let hits: Vec<(usize, Match)> = table
            .quanpin
            .get(reading.as_str())
            .into_iter()
            .flatten()
            .map(|&index| (index, Match::Quanpin))
            .collect();
        for row in rows_for(table, &hits, reading) {
            if let Some(known) = rows
                .iter_mut()
                .find(|known: &&mut SymbolRow| known.item.word == row.item.word)
            {
                merge_anchors(known, &row.anchors, row.ambiguous, row.unanchored);
                continue;
            }
            if rows.len() == MIXED_SYMBOL_LIMIT {
                continue;
            }
            rows.push(row);
        }
    }
    rows
}

/// 同一个符号又由另一个名称给出：记下新的锚定词，位置规则取两者中宽的那个（任一个不含糊就不含糊，任一个能脱离锚定词出现就能）。
fn merge_anchors(row: &mut SymbolRow, anchors: &[&'static str], ambiguous: bool, unanchored: bool) {
    for &anchor in anchors {
        if !row.anchors.contains(&anchor) {
            row.anchors.push(anchor);
        }
    }
    row.ambiguous &= ambiguous;
    row.unanchored |= unanchored;
}

fn rows_for(table: &SymbolTable, hits: &[(usize, Match)], code: &str) -> Vec<SymbolRow> {
    let mut rows: Vec<SymbolRow> = Vec::new();
    for &(index, kind) in hits {
        let entry = &table.entries[index];
        let single_syllable = kind == Match::Quanpin && entry.syllables() == 1;
        let ambiguous = single_syllable || (kind == Match::Initials && entry.syllables() == 2);
        let unanchored = kind != Match::Initials && !single_syllable;
        for symbol in entry.symbols() {
            if let Some(known) = rows.iter_mut().find(|row| row.item.word == symbol) {
                merge_anchors(known, &[entry.name], ambiguous, unanchored);
                continue;
            }
            if rows.len() == MIXED_SYMBOL_LIMIT {
                continue;
            }
            rows.push(SymbolRow {
                item: WordItem::new(code, symbol, 0, CandidateSource::Emoji, ""),
                anchors: vec![entry.name],
                ambiguous,
                unanchored,
            });
        }
    }
    rows
}


