//! 罗马字与假名转换（schemes-lang.md §5.1-§5.3，`romaji_converter.cpp`）。
//!
//! 罗马字表、`n`、促音与待定尾部规则供 provider 的词库查询共用，保留输入法专用实现。
//! 平假名转片假名直接按 Unicode 位移写入；测试用固定版本 `wana_kana` 对照原行为。

use std::borrow::Cow;
use std::collections::{HashMap, HashSet};
use std::sync::LazyLock;

/// 以 `romaji_converter.cpp:11-44` 为底，补上微软和 Google 日文输入法都认、C++ 表里缺的拼法：促音 `xtu`/`ltu`，拗音 `zya`/`zyu`/`zyo`（じゃ行）和 `dya`/`dyu`/`dyo`（ぢゃ行）。缺 `xtu` 时它整段停在待定字母里，用户打不出っ。外来音另补 Google 日文输入法（Mozc 的 `romanji-hiragana.tsv`）和 macOS 日文输入法的罗马字表都有的 `tha`/`thu`/`the`/`tho`（てゃ行）、`dha`/`dhu`/`dhe`/`dho`（でゃ行）、`fya`/`fyu`/`fyo`（ふゃ行）和 `ye`（いぇ），不然プロデューサー（`purodhu-sa-`）、フュージョン（`fyu-jon`）也会停在待定字母里；它们拼出的假名表里原本没有，不给已有假名添别名。反查（[`hiragana_to_romaji`]）先取最长拼法、再按字母序，っ 仍是 `xtsu`，じゃ 仍是 `jya`。
const ROMAJI_TABLE: &[(&str, &str)] = &[
    ("a", "あ"),
    ("i", "い"),
    ("u", "う"),
    ("e", "え"),
    ("o", "お"),
    ("ka", "か"),
    ("ki", "き"),
    ("ku", "く"),
    ("ke", "け"),
    ("ko", "こ"),
    ("ga", "が"),
    ("gi", "ぎ"),
    ("gu", "ぐ"),
    ("ge", "げ"),
    ("go", "ご"),
    ("sa", "さ"),
    ("shi", "し"),
    ("si", "し"),
    ("su", "す"),
    ("se", "せ"),
    ("so", "そ"),
    ("za", "ざ"),
    ("ji", "じ"),
    ("zi", "じ"),
    ("zu", "ず"),
    ("ze", "ぜ"),
    ("zo", "ぞ"),
    ("ta", "た"),
    ("chi", "ち"),
    ("ti", "ち"),
    ("tsu", "つ"),
    ("tu", "つ"),
    ("te", "て"),
    ("to", "と"),
    ("da", "だ"),
    ("di", "ぢ"),
    ("du", "づ"),
    ("de", "で"),
    ("do", "ど"),
    ("na", "な"),
    ("ni", "に"),
    ("nu", "ぬ"),
    ("ne", "ね"),
    ("no", "の"),
    ("ha", "は"),
    ("hi", "ひ"),
    ("fu", "ふ"),
    ("hu", "ふ"),
    ("he", "へ"),
    ("ho", "ほ"),
    ("ba", "ば"),
    ("bi", "び"),
    ("bu", "ぶ"),
    ("be", "べ"),
    ("bo", "ぼ"),
    ("pa", "ぱ"),
    ("pi", "ぴ"),
    ("pu", "ぷ"),
    ("pe", "ぺ"),
    ("po", "ぽ"),
    ("ma", "ま"),
    ("mi", "み"),
    ("mu", "む"),
    ("me", "め"),
    ("mo", "も"),
    ("ya", "や"),
    ("yu", "ゆ"),
    ("yo", "よ"),
    ("ra", "ら"),
    ("ri", "り"),
    ("ru", "る"),
    ("re", "れ"),
    ("ro", "ろ"),
    ("wa", "わ"),
    ("wo", "を"),
    ("nn", "ん"),
    ("kya", "きゃ"),
    ("kyu", "きゅ"),
    ("kyo", "きょ"),
    ("gya", "ぎゃ"),
    ("gyu", "ぎゅ"),
    ("gyo", "ぎょ"),
    ("sha", "しゃ"),
    ("shu", "しゅ"),
    ("sho", "しょ"),
    ("sya", "しゃ"),
    ("syu", "しゅ"),
    ("syo", "しょ"),
    ("ja", "じゃ"),
    ("ju", "じゅ"),
    ("jo", "じょ"),
    ("jya", "じゃ"),
    ("jyu", "じゅ"),
    ("jyo", "じょ"),
    ("zya", "じゃ"),
    ("zyu", "じゅ"),
    ("zyo", "じょ"),
    ("cha", "ちゃ"),
    ("chu", "ちゅ"),
    ("cho", "ちょ"),
    ("cya", "ちゃ"),
    ("cyu", "ちゅ"),
    ("cyo", "ちょ"),
    ("tya", "ちゃ"),
    ("tyu", "ちゅ"),
    ("tyo", "ちょ"),
    ("dya", "ぢゃ"),
    ("dyu", "ぢゅ"),
    ("dyo", "ぢょ"),
    ("nya", "にゃ"),
    ("nyu", "にゅ"),
    ("nyo", "にょ"),
    ("hya", "ひゃ"),
    ("hyu", "ひゅ"),
    ("hyo", "ひょ"),
    ("bya", "びゃ"),
    ("byu", "びゅ"),
    ("byo", "びょ"),
    ("pya", "ぴゃ"),
    ("pyu", "ぴゅ"),
    ("pyo", "ぴょ"),
    ("mya", "みゃ"),
    ("myu", "みゅ"),
    ("myo", "みょ"),
    ("rya", "りゃ"),
    ("ryu", "りゅ"),
    ("ryo", "りょ"),
    ("fa", "ふぁ"),
    ("fi", "ふぃ"),
    ("fe", "ふぇ"),
    ("fo", "ふぉ"),
    ("fya", "ふゃ"),
    ("fyu", "ふゅ"),
    ("fyo", "ふょ"),
    ("va", "ゔぁ"),
    ("vi", "ゔぃ"),
    ("vu", "ゔ"),
    ("ve", "ゔぇ"),
    ("vo", "ゔぉ"),
    ("wi", "うぃ"),
    ("we", "うぇ"),
    ("ye", "いぇ"),
    ("she", "しぇ"),
    ("je", "じぇ"),
    ("che", "ちぇ"),
    ("tsa", "つぁ"),
    ("tsi", "つぃ"),
    ("tse", "つぇ"),
    ("tso", "つぉ"),
    ("tha", "てゃ"),
    ("thi", "てぃ"),
    ("thu", "てゅ"),
    ("the", "てぇ"),
    ("tho", "てょ"),
    ("dha", "でゃ"),
    ("dhi", "でぃ"),
    ("dhu", "でゅ"),
    ("dhe", "でぇ"),
    ("dho", "でょ"),
    ("twu", "とぅ"),
    ("dwu", "どぅ"),
    ("kwa", "くぁ"),
    ("gwa", "ぐぁ"),
    ("xa", "ぁ"),
    ("xi", "ぃ"),
    ("xu", "ぅ"),
    ("xe", "ぇ"),
    ("xo", "ぉ"),
    ("la", "ぁ"),
    ("li", "ぃ"),
    ("lu", "ぅ"),
    ("le", "ぇ"),
    ("lo", "ぉ"),
    ("xya", "ゃ"),
    ("xyu", "ゅ"),
    ("xyo", "ょ"),
    ("lya", "ゃ"),
    ("lyu", "ゅ"),
    ("lyo", "ょ"),
    ("xtsu", "っ"),
    ("ltsu", "っ"),
    ("xtu", "っ"),
    ("ltu", "っ"),
    ("xwa", "ゎ"),
    ("-", "ー"),
];

/// Every key is ASCII, so byte-slice lookups never split a character of the input.
static ROMAJI_LOOKUP: LazyLock<HashMap<&'static [u8], &'static str>> = LazyLock::new(|| {
    ROMAJI_TABLE
        .iter()
        .map(|&(romaji, kana)| (romaji.as_bytes(), kana))
        .collect()
});

const MAX_ROMAJI_BYTES: usize = {
    let mut maximum = 0;
    let mut index = 0;
    while index < ROMAJI_TABLE.len() {
        let length = ROMAJI_TABLE[index].0.len();
        if length > maximum {
            maximum = length;
        }
        index += 1;
    }
    maximum
};

/// 只收录固定拼法表的非空前缀，假名列表排序去重后供所有查询借用。
static ROMAJI_PREFIX_KANA: LazyLock<HashMap<&'static [u8], Vec<&'static str>>> =
    LazyLock::new(build_romaji_prefix_kana);

fn build_romaji_prefix_kana() -> HashMap<&'static [u8], Vec<&'static str>> {
    let mut index: HashMap<&'static [u8], Vec<&'static str>> = HashMap::new();
    for &(romaji, kana) in ROMAJI_TABLE {
        for length in 1..=romaji.len() {
            index
                .entry(&romaji.as_bytes()[..length])
                .or_default()
                .push(kana);
        }
    }
    for kana in index.values_mut() {
        kana.sort_unstable();
        kana.dedup();
    }
    index
}

/// The inverted table `(kana, romaji)`: longest kana first so きゃ beats き, then the longest spelling, then the spelling itself, one entry per kana (:154-180). The spelling tiebreak is what made the C++ choice independent of `unordered_map` bucket order: じ is `ji`, じゃ is `jya`, し is `shi`.
static KANA_TO_ROMAJI: LazyLock<Vec<(&'static str, &'static str)>> = LazyLock::new(|| {
    let mut entries: Vec<(&'static str, &'static str)> = ROMAJI_TABLE
        .iter()
        .map(|&(romaji, kana)| (kana, romaji))
        .collect();
    entries.sort_by(|a, b| {
        b.0.len()
            .cmp(&a.0.len())
            .then(b.1.len().cmp(&a.1.len()))
            .then(a.1.cmp(b.1))
    });
    let mut unique: Vec<(&'static str, &'static str)> = Vec::with_capacity(entries.len());
    let mut seen = HashSet::with_capacity(entries.len());
    for entry in entries {
        if seen.insert(entry.0) {
            unique.push(entry);
        }
    }
    unique
});

/// Each kana advances through its ring in the order a Japanese keyboard prints 小゛゜: the small form where one exists, then the voiced and semi-voiced ones, then back to the plain kana (:269-276).
const KANA_VARIANT_CYCLES: &[&[&str]] = &[
    &["あ", "ぁ"],
    &["い", "ぃ"],
    &["う", "ぅ", "ゔ"],
    &["え", "ぇ"],
    &["お", "ぉ"],
    &["か", "が"],
    &["き", "ぎ"],
    &["く", "ぐ"],
    &["け", "げ"],
    &["こ", "ご"],
    &["さ", "ざ"],
    &["し", "じ"],
    &["す", "ず"],
    &["せ", "ぜ"],
    &["そ", "ぞ"],
    &["た", "だ"],
    &["ち", "ぢ"],
    &["つ", "っ", "づ"],
    &["て", "で"],
    &["と", "ど"],
    &["は", "ば", "ぱ"],
    &["ひ", "び", "ぴ"],
    &["ふ", "ぶ", "ぷ"],
    &["へ", "べ", "ぺ"],
    &["ほ", "ぼ", "ぽ"],
    &["や", "ゃ"],
    &["ゆ", "ゅ"],
    &["よ", "ょ"],
    &["わ", "ゎ"],
];

const HIRAGANA_FIRST: char = '\u{3041}';
const HIRAGANA_LAST: char = '\u{3096}';
const KATAKANA_TO_HIRAGANA_FIRST: u32 = 0x30A1;
const KATAKANA_TO_HIRAGANA_LAST: u32 = 0x30F6;
const KATAKANA_OFFSET: u32 = 0x60;
const SOKUON: &str = "っ";
const MORAIC_N: &str = "ん";

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct RomajiConversion {
    pub hiragana: String,
    /// Letters that do not form kana yet.
    pub pending: String,
    /// Non-empty hiragana and nothing pending.
    pub complete: bool,
}

/// `a..=z` other than the five vowels; `y` counts as a consonant here and the `n` rules exclude it themselves.
fn is_consonant(byte: u8) -> bool {
    byte.is_ascii_lowercase() && !matches!(byte, b'a' | b'i' | b'u' | b'e' | b'o')
}

fn normalized_romaji(input: &str) -> Cow<'_, str> {
    if input.bytes().any(|byte| byte.is_ascii_uppercase()) {
        Cow::Owned(input.to_ascii_lowercase())
    } else {
        Cow::Borrowed(input)
    }
}

/// 按原 `n`、促音与最长表匹配规则转换，剩余输入作为待定尾部。
pub fn convert_romaji(input: &str) -> RomajiConversion {
    let normalized = normalized_romaji(input);
    let mut result = RomajiConversion::default();
    let pending = scan_romaji(&normalized, |kana| result.hiragana.push_str(kana));
    result.pending = pending.to_owned();
    result.complete = !result.hiragana.is_empty() && result.pending.is_empty();
    result
}

/// 按原扫描规则写回转换结果，复用平假名和待定尾部的容量。
pub(crate) fn convert_romaji_into(input: &str, destination: &mut RomajiConversion) {
    destination.hiragana.clear();
    destination.pending.clear();
    let normalized = normalized_romaji(input);
    let pending = scan_romaji(&normalized, |kana| destination.hiragana.push_str(kana));
    destination.pending.push_str(pending);
    destination.complete = !destination.hiragana.is_empty() && destination.pending.is_empty();
}

/// 直接写入假名及待定尾部，复用目标容量；规范化的大写副本仅在本次调用中存活。
pub(crate) fn romaji_reading_into(input: &str, destination: &mut String) {
    destination.clear();
    let normalized = normalized_romaji(input);
    let pending = scan_romaji(&normalized, |kana| destination.push_str(kana));
    destination.push_str(pending);
}

/// 宿主画在行内的读音：和 [`romaji_reading_into`] 只差末尾单个 `n`，它在这里还是待定的字母（`kan` 是 `かn`），后面再来一个 `n`、辅音、`'` 或 `-` 才定成ん。查词、确定和学习仍用 `romaji_reading_into` 的结果，末尾的 `n` 在那里照旧算ん。
pub(crate) fn romaji_display_reading_into(input: &str, destination: &mut String) {
    destination.clear();
    let normalized = normalized_romaji(input);
    let pending = scan_romaji_with(&normalized, true, |kana| destination.push_str(kana));
    destination.push_str(pending);
}

/// 只判断是否有假名且没有待定尾部，不物化转换字符串。
pub(crate) fn is_romaji_complete(input: &str) -> bool {
    let normalized = normalized_romaji(input);
    let mut has_kana = false;
    let pending = scan_romaji(&normalized, |_| has_kana = true);
    has_kana && pending.is_empty()
}

/// 平假名读音的拍数：拗音和外来音里的小写ぁぃぅぇぉゃゅょゎ跟前一个假名合成一拍，不单算（しょう、ふぁん各两拍）；促音っ、拨音ん、长音ー各算一拍。
pub(crate) fn count_morae(hiragana: &str) -> usize {
    hiragana
        .chars()
        .filter(|kana| {
            !matches!(
                kana,
                'ぁ' | 'ぃ' | 'ぅ' | 'ぇ' | 'ぉ' | 'ゃ' | 'ゅ' | 'ょ' | 'ゎ'
            )
        })
        .count()
}

/// 逐个发出假名，返回尚未消费的尾部；调用方持有规范化输入的存储。
fn scan_romaji(normalized: &str, emit: impl FnMut(&'static str)) -> &str {
    scan_romaji_with(normalized, false, emit)
}

/// `keep_trailing_n` 为真时末尾单个 `n` 不发出ん，留在返回的尾部里（只给画读音用）。
fn scan_romaji_with(
    normalized: &str,
    keep_trailing_n: bool,
    mut emit: impl FnMut(&'static str),
) -> &str {
    let bytes = normalized.as_bytes();
    let mut index = 0;
    while index < bytes.len() {
        if bytes[index] == b'n' {
            match bytes.get(index + 1).copied() {
                None if keep_trailing_n => return &normalized[index..],
                None => {
                    emit(MORAIC_N);
                    index += 1;
                    continue;
                }
                Some(b'\'') => {
                    emit(MORAIC_N);
                    index += 2;
                    continue;
                }
                Some(b'n') => {
                    // `nn` 一律是一个ん，和微软、Google 日文输入法及 Rime 一致：习惯这些输入法的人每个ん都打 `nn`，`sinnyou` 要得到しんよう而不是しんにょう。代价是んな要打 `nnna`、こんにちは要打 `konnnichiha`，这也是那些输入法的写法。
                    emit(MORAIC_N);
                    index += 2;
                    continue;
                }
                Some(next) if next == b'-' || (is_consonant(next) && next != b'y') => {
                    emit(MORAIC_N);
                    index += 1;
                    continue;
                }
                Some(_) => {}
            }
        }

        let current = bytes[index];
        let doubled_consonant =
            bytes.get(index + 1) == Some(&current) && is_consonant(current) && current != b'n';
        // Hepburn 把っち写成 `tchi`，所以 `ch` 前面的 `t` 也是促音。
        let hepburn_tch = current == b't' && bytes[index + 1..].starts_with(b"ch");
        if doubled_consonant || hepburn_tch {
            emit(SOKUON);
            index += 1;
            continue;
        }

        let remaining = bytes.len() - index;
        let matched = (1..=remaining.min(4)).rev().find_map(|length| {
            ROMAJI_LOOKUP
                .get(&bytes[index..index + length])
                .map(|&kana| (kana, length))
        });
        let Some((kana, length)) = matched else {
            // 已消费的字节只可能是 ASCII 表键、`n` 或促音字母，`index` 始终落在字符边界。
            return &normalized[index..];
        };
        emit(kana);
        index += length;
    }
    &normalized[index..]
}

/// 将 `U+3041..=U+3096` 加 `0x60`；其余字符（包括ー）原样保留。
pub fn hiragana_to_katakana(hiragana: &str) -> String {
    let mut katakana = String::with_capacity(hiragana.len());
    hiragana_to_katakana_into(hiragana, &mut katakana);
    katakana
}

/// 直接写入片假名，输入输出字节数相同，已有容量不足时只按实际长度扩容。
pub(crate) fn hiragana_to_katakana_into(hiragana: &str, destination: &mut String) {
    destination.clear();
    destination.reserve(hiragana.len());
    for character in hiragana.chars() {
        let katakana = if (HIRAGANA_FIRST..=HIRAGANA_LAST).contains(&character) {
            char::from_u32(u32::from(character) + KATAKANA_OFFSET).unwrap_or(character)
        } else {
            character
        };
        destination.push(katakana);
    }
}

/// Complete, one code point, in U+3041..=U+3096.
pub fn is_single_kana_conversion(conversion: &RomajiConversion) -> bool {
    if !conversion.complete {
        return false;
    }
    let mut chars = conversion.hiragana.chars();
    matches!(
        (chars.next(), chars.next()),
        (Some(kana), None) if (HIRAGANA_FIRST..=HIRAGANA_LAST).contains(&kana)
    )
}

/// 借用与待定罗马字前缀匹配的排序去重假名；短键在栈上按 ASCII 小写规范化。
pub fn kana_for_romaji_prefix_view(pending: &str) -> &'static [&'static str] {
    if pending.is_empty() || pending.len() > MAX_ROMAJI_BYTES {
        return &[];
    }
    let mut prefix = [0; MAX_ROMAJI_BYTES];
    for (destination, byte) in prefix.iter_mut().zip(pending.bytes()) {
        *destination = byte.to_ascii_lowercase();
    }
    ROMAJI_PREFIX_KANA
        .get(&prefix[..pending.len()])
        .map_or(&[], Vec::as_slice)
}

/// 固定旧扫描正文，用于独立行为和分配对照（:242-261）。
#[cfg(test)]
pub fn kana_for_romaji_prefix(pending: &str) -> Vec<&'static str> {
    if pending.is_empty() {
        return Vec::new();
    }
    let prefix = pending.to_ascii_lowercase();
    let mut kana: Vec<&'static str> = ROMAJI_TABLE
        .iter()
        .filter(|(romaji, _)| romaji.starts_with(prefix.as_str()))
        .map(|&(_, kana)| kana)
        .collect();
    kana.sort_unstable();
    kana.dedup();
    kana
}

/// The first inverted-table entry whose kana starts `text`.
fn romaji_at(text: &str) -> Option<(&'static str, &'static str)> {
    KANA_TO_ROMAJI
        .iter()
        .find(|(kana, _)| text.starts_with(kana))
        .copied()
}

/// 连续促音显式隔开；其余情况只在正向扫描能识别时重复后一个假名的首辅音。
fn sokuon_spelling(after: &str) -> &'static str {
    match romaji_at(after) {
        Some((kana, spelling))
            if kana != SOKUON
                && is_consonant(spelling.as_bytes()[0])
                && spelling.as_bytes()[0] != b'n' =>
        {
            &spelling[..1]
        }
        _ => "xtsu",
    }
}

fn hiragana_input(kana: &str) -> Cow<'_, str> {
    let has_katakana = kana.chars().any(|character| {
        let code_point = u32::from(character);
        (KATAKANA_TO_HIRAGANA_FIRST..=KATAKANA_TO_HIRAGANA_LAST).contains(&code_point)
    });
    if !has_katakana {
        return Cow::Borrowed(kana);
    }
    kana.chars()
        .map(|character| {
            let code_point = u32::from(character);
            if (KATAKANA_TO_HIRAGANA_FIRST..=KATAKANA_TO_HIRAGANA_LAST).contains(&code_point) {
                char::from_u32(code_point - KATAKANA_OFFSET).unwrap_or(character)
            } else {
                character
            }
        })
        .collect::<String>()
        .into()
}

/// :182-240, using the inverted table's preferred spellings. Katakana is folded to hiragana first by the plain code-point shift; `wana_kana`'s own katakana conversion rewrites an inner ー as a vowel, which would lose the long-vowel mark this has to keep.
pub fn hiragana_to_romaji(kana: &str) -> String {
    let hiragana = hiragana_input(kana);
    let mut romaji = String::with_capacity(kana.len());
    let mut rest = hiragana.as_ref();
    while let Some(character) = rest.chars().next() {
        if let Some(after) = rest.strip_prefix(SOKUON) {
            romaji.push_str(sokuon_spelling(after));
            rest = after;
            continue;
        }
        if let Some(after) = rest.strip_prefix(MORAIC_N) {
            // 按实际输出的首字母判断是否需要 `nn`；`っや` 输出 `yya`，不能按表中っ的别名判断。
            let next = after
                .strip_prefix(SOKUON)
                .map(sokuon_spelling)
                .or_else(|| romaji_at(after).map(|(_, spelling)| spelling));
            let joins_next = next
                .and_then(|next| next.bytes().next())
                .is_some_and(|first| !is_consonant(first) || first == b'y' || first == b'n');
            romaji.push_str(if joins_next { "nn" } else { "n" });
            rest = after;
            continue;
        }
        match romaji_at(rest) {
            Some((matched, spelling)) => {
                romaji.push_str(spelling);
                rest = &rest[matched.len()..];
            }
            None => rest = &rest[character.len_utf8()..],
        }
    }
    romaji
}

/// The next kana in its variant ring (か→が→か, つ→っ→づ), unchanged without a ring (:269-293).
pub fn next_kana_variant(kana: &str) -> &str {
    for cycle in KANA_VARIANT_CYCLES {
        if let Some(position) = cycle.iter().position(|&entry| entry == kana) {
            return cycle[(position + 1) % cycle.len()];
        }
    }
    kana
}



#[cfg(test)]
#[path = "romaji/prefix_tests.rs"]
mod prefix_tests;
