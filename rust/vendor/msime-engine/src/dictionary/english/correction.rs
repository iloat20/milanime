//! 移动端英文整词纠错与连写分词；只读索引查询，缓存和搜索长度都有上限。

use std::collections::hash_map::RandomState;
use std::collections::{HashMap, HashSet, VecDeque};
use std::hash::BuildHasher;
use std::sync::Arc;

use super::EnglishDictionary;

#[derive(Clone)]
struct Lexeme {
    key: String,
    display: String,
    weight: i64,
}

const MAX_INPUT: usize = 32;
const MAX_EDITS: usize = 2;
const MAX_WORDS: usize = 6;
const PREFIX_ROWS: usize = 128;
const CACHE_PAGES: usize = 128;
/// 整词查询缓存的条目上限（命中与未命中合计），满了整体清空。
const CACHE_WORDS: usize = 4096;
/// 固定词形没有词频，按常用词计。
const CANONICAL_WEIGHT: i64 = 1_000_000_000;
/// 每多一个词的代价。约等于词库总频次的对数，使分词近似一元语言模型：多切一刀必须换来足够常见的词。
const WORD_COST: f64 = 30.0;
/// 邻键、元音替换与相邻对调的代价。
const SUBSTITUTE_COST: f64 = 8.0;
/// 少按一键的代价。
const MISSING_COST: f64 = 8.0;
/// 多按一键的代价更高：连写时多出的字母常属于相邻的词，`haveaniceday` 不能把 `a` 当成 `nice` 的多余键。
const EXTRA_COST: f64 = 12.0;
/// 分词中的每个词至少要有的词频；固定词形不受限。
const SPLIT_MIN_WEIGHT: i64 = 10_000_000;
/// 不超过三个字母的分词片段更容易是碎片（res、er、ate），门槛更高。
const SHORT_SPLIT_MIN_WEIGHT: i64 = 25_000_000;
/// 纠到三字母词时目标必须很常见（the、you、and），避免把缩写和生词改成罕见短词。
const SHORT_TARGET_MIN_WEIGHT: i64 = 100_000_000;
/// 元音互换只用于至少五个字母的目标词（seperate、pleese），短词的元音变化通常是另一个词。
const VOWEL_SWAP_MIN_LENGTH: usize = 5;
/// 至少七个字母的目标词允许两次编辑（tommorow）。
const TWO_EDIT_MIN_LENGTH: usize = 7;

#[derive(Default)]
pub(super) struct CorrectionCache {
    pages: HashMap<String, Arc<Vec<Lexeme>>>,
    order: VecDeque<String>,
    /// 命中的整词以词库键为键，只保存固定词库的条目。
    words: HashMap<String, Lexeme>,
    /// 未命中的片段只保存哈希，不留下用户按键的原文。
    misses: HashSet<u64>,
    hasher: RandomState,
}

#[derive(Clone, Default)]
struct Path {
    text: String,
    edits: usize,
    words: usize,
    cost: f64,
}

impl Path {
    fn better_than(&self, other: &Self) -> bool {
        self.cost < other.cost
            || (self.cost == other.cost
                && ((self.edits, self.words) < (other.edits, other.words)
                    || ((self.edits, self.words) == (other.edits, other.words)
                        && self.text < other.text)))
    }
}

/// 动态规划的一步：从当前位置消耗 `consumed` 字节得到 `display`。
struct Choice {
    consumed: usize,
    display: String,
    edits: usize,
    edit_cost: f64,
    weight: i64,
    canonical: bool,
}

impl EnglishDictionary {
    /// 返回与原文不同的唯一建议；未知词、标识符、超长输入和缺失词库都允许原样输入。
    pub(crate) fn correct_mobile_english(&self, raw: &str) -> Option<String> {
        if raw.is_empty()
            || raw.len() > MAX_INPUT
            || !raw
                .bytes()
                .all(|byte| byte.is_ascii_alphabetic() || byte == b'\'')
        {
            return None;
        }
        // 显式大小写也优先于固定词形恢复，避免把 IM、ENGLISH 等自动改写。
        if raw.bytes().skip(1).any(|byte| byte.is_ascii_uppercase()) {
            return None;
        }
        let input = raw.to_ascii_lowercase();
        if protected(&input) {
            return None;
        }
        let capitalize = |mut text: String| {
            if raw.as_bytes()[0].is_ascii_uppercase() {
                text[..1].make_ascii_uppercase();
            }
            (text != raw).then_some(text)
        };
        if let Some(display) = canonical(&input.replace('\'', "")) {
            if !input.contains('\'') || display.eq_ignore_ascii_case(&input) {
                return capitalize(display.to_owned());
            }
        }
        if !self.ready() || input.contains('\'') {
            return None;
        }
        if let Some(item) = self.exact_correction_word(&input) {
            return capitalize(item.display);
        }
        let mut paths =
            vec![vec![None::<Path>; (MAX_EDITS + 1) * (MAX_WORDS + 1)]; input.len() + 1];
        paths[0][0] = Some(Path::default());
        for start in 0..input.len() {
            if paths[start].iter().all(Option::is_none) {
                continue;
            }
            let remaining = &input[start..];
            // 整串只有一个词时不是分词，罕见词与专名照常可以作为整词纠错结果。
            let eligible = |choice: &Choice| {
                (start == 0 && choice.consumed == input.len()) || split_piece(choice)
            };
            let mut choices = Vec::new();
            for end in 1..=remaining.len() {
                let piece = &remaining[..end];
                if let Some(display) = canonical(piece) {
                    choices.push(Choice {
                        consumed: end,
                        display: display.to_owned(),
                        edits: 0,
                        edit_cost: 0.0,
                        weight: CANONICAL_WEIGHT,
                        canonical: true,
                    });
                } else if let Some(item) = self.exact_correction_word(piece) {
                    choices.push(Choice {
                        consumed: end,
                        display: item.display,
                        edits: 0,
                        edit_cost: 0.0,
                        weight: item.weight,
                        canonical: false,
                    });
                }
            }
            if remaining.len() >= 3
                && paths[start]
                    .iter()
                    .flatten()
                    .any(|path| path.edits < MAX_EDITS && path.words < MAX_WORDS)
            {
                let mut matches = self.correction_matches(remaining, &standard_prefixes(remaining));
                matches.retain(eligible);
                if matches.is_empty() {
                    matches = self
                        .correction_matches(remaining, &alternate_prefixes(remaining, start == 0));
                    matches.retain(eligible);
                }
                choices.extend(matches);
            }
            choices.retain(eligible);
            for path in paths[start]
                .clone()
                .into_iter()
                .flatten()
                .filter(|path| path.words < MAX_WORDS)
            {
                for choice in &choices {
                    let next = Path {
                        text: if path.text.is_empty() {
                            choice.display.clone()
                        } else {
                            format!("{} {}", path.text, choice.display)
                        },
                        edits: path.edits + choice.edits,
                        words: path.words + 1,
                        cost: path.cost + WORD_COST
                            - (choice.weight.max(0) as f64 + 1.0).ln().min(22.0)
                            + choice.edit_cost,
                    };
                    if next.edits > MAX_EDITS {
                        continue;
                    }
                    let slot = next.edits * (MAX_WORDS + 1) + next.words;
                    let destination = &mut paths[start + choice.consumed][slot];
                    if destination.as_ref().is_none_or(|old| next.better_than(old)) {
                        *destination = Some(next);
                    }
                }
            }
        }
        let best =
            paths.pop()?.into_iter().flatten().reduce(
                |a, b| {
                    if a.better_than(&b) {
                        a
                    } else {
                        b
                    }
                },
            )?;
        capitalize(best.text)
    }

    /// 手机候选栏的合并展示：有纠错时只给原文与纠错；原文本身是完整的词时只给原文；否则原文后接前缀补全。第二项是不是纠错由返回的布尔值说明。
    pub(crate) fn mobile_english_display(&self, raw: &str, limit: usize) -> (Vec<String>, bool) {
        let mut items = vec![raw.to_owned()];
        if limit <= 1 {
            return (items, false);
        }
        if let Some(correction) = self.correct_mobile_english(raw) {
            items.push(correction);
            return (items, true);
        }
        if self.mobile_english_is_word(raw) {
            return (items, false);
        }
        let key = raw.replace('\'', "").to_ascii_lowercase();
        let capitalize = raw.as_bytes()[0].is_ascii_uppercase();
        let mut seen = HashSet::from([raw.to_ascii_lowercase()]);
        // 去重会丢掉一部分行（Go 与 go），多取一些再截到上限。
        for item in self.query_prefix(&key, limit.saturating_mul(2)) {
            if items.len() == limit {
                break;
            }
            let mut word = item.word.into_string();
            // 输入里已有撇号时，补全必须延续用户写下的拼法。
            if raw.contains('\'')
                && !word
                    .to_ascii_lowercase()
                    .starts_with(&raw.to_ascii_lowercase())
            {
                continue;
            }
            if capitalize {
                if let Some(first) = word.get_mut(..1) {
                    first.make_ascii_uppercase();
                }
            }
            if seen.insert(word.to_ascii_lowercase()) {
                items.push(word);
            }
        }
        (items, false)
    }

    /// 原文是否已是完整的正确词：词库精确命中、固定词形（大小写不论）或受保护的网络缩写。
    fn mobile_english_is_word(&self, raw: &str) -> bool {
        let input = raw.to_ascii_lowercase();
        protected(&input)
            || canonical(&input.replace('\'', ""))
                .is_some_and(|display| display.eq_ignore_ascii_case(&input))
            || (!input.contains('\'') && self.exact_correction_word(&input).is_some())
    }

    fn exact_correction_word(&self, word: &str) -> Option<Lexeme> {
        if word.len() < 2 {
            return None;
        }
        let connection = self.connection.as_ref()?;
        let hash = {
            let cache = self.correction_cache.borrow();
            if let Some(item) = cache.words.get(word) {
                return Some(item.clone());
            }
            let hash = cache.hasher.hash_one(word);
            if cache.misses.contains(&hash) {
                return None;
            }
            hash
        };
        let found = connection
            .prepare_cached(
                "SELECT display,weight FROM english_words WHERE word=?1 ORDER BY weight DESC,display LIMIT 1",
            )
            .ok()
            .and_then(|mut statement| {
                statement
                    .query_row([word], |row| {
                        Ok(Lexeme {
                            key: word.to_owned(),
                            display: row.get(0)?,
                            weight: row.get(1)?,
                        })
                    })
                    .ok()
            })
            .filter(|item| valid_display(&item.display));
        let mut cache = self.correction_cache.borrow_mut();
        if cache.words.len() + cache.misses.len() >= CACHE_WORDS {
            cache.words.clear();
            cache.misses.clear();
        }
        match &found {
            Some(item) => {
                cache.words.insert(word.to_owned(), item.clone());
            }
            None => {
                cache.misses.insert(hash);
            }
        }
        found
    }

    fn correction_page(&self, prefix: &str) -> Arc<Vec<Lexeme>> {
        if let Some(page) = self.correction_cache.borrow().pages.get(prefix) {
            return Arc::clone(page);
        }
        let page = Arc::new(
            self.query_prefix(prefix, PREFIX_ROWS)
                .into_iter()
                .map(|item| Lexeme {
                    key: item.pinyin.into_string(),
                    display: item.word.into_string(),
                    weight: item.weight,
                })
                .collect::<Vec<_>>(),
        );
        let mut cache = self.correction_cache.borrow_mut();
        if cache.pages.len() == CACHE_PAGES {
            if let Some(key) = cache.order.pop_front() {
                cache.pages.remove(&key);
            }
        }
        cache.order.push_back(prefix.to_owned());
        cache.pages.insert(prefix.to_owned(), Arc::clone(&page));
        page
    }

    fn correction_matches(&self, remaining: &str, prefixes: &[String]) -> Vec<Choice> {
        let mut matches = Vec::new();
        for prefix in prefixes {
            for item in self.correction_page(prefix).iter() {
                if !correction_target(item) {
                    continue;
                }
                for (consumed, edits, edit_cost) in
                    edit_matches(remaining.as_bytes(), item.key.as_bytes())
                {
                    let display = canonical(&item.key).unwrap_or(&item.display).to_owned();
                    matches.push(Choice {
                        consumed,
                        display,
                        edits,
                        edit_cost,
                        weight: item.weight,
                        canonical: false,
                    });
                }
            }
        }
        matches
    }
}

fn valid_display(display: &str) -> bool {
    !display.is_empty()
        && display
            .bytes()
            .all(|byte| byte.is_ascii_alphabetic() || byte == b'\'')
}

/// 编辑纠错的目标：至少三个字母；三字母目标必须是很常见的小写词（排除 Sep、May 这类缩写和专名）；首字母之后有大写的缩写（TNT、ASAP、iPhone）从不作为编辑目标。
fn correction_target(item: &Lexeme) -> bool {
    item.key.len() >= 3
        && (item.key.len() > 3
            || (item.weight >= SHORT_TARGET_MIN_WEIGHT
                && !item.display.bytes().any(|byte| byte.is_ascii_uppercase())))
        && valid_display(&item.display)
        && !item
            .display
            .bytes()
            .skip(1)
            .any(|byte| byte.is_ascii_uppercase())
}

/// 多词分词中的片段：固定词形照常可用；其余必须是常见的小写词，或至少四个字母、只有首字母大写的专名（Monday、London），排除 Sep、ESE、TNT 这类缩写和 res、er 这类碎片。
fn split_piece(choice: &Choice) -> bool {
    if choice.canonical {
        return true;
    }
    let bytes = choice.display.as_bytes();
    let lowercase = bytes.iter().all(|byte| !byte.is_ascii_uppercase());
    let proper = bytes.len() >= 4 && !bytes[1..].iter().any(u8::is_ascii_uppercase);
    let minimum = if choice.display.len() <= 3 {
        SHORT_SPLIT_MIN_WEIGHT
    } else {
        SPLIT_MIN_WEIGHT
    };
    (lowercase || proper) && choice.weight >= minimum
}

fn protected(word: &str) -> bool {
    matches!(
        word,
        "omg"
            | "thx"
            | "lol"
            | "lmao"
            | "rofl"
            | "brb"
            | "btw"
            | "idk"
            | "imo"
            | "imho"
            | "tbh"
            | "wfh"
            | "fyi"
            | "afk"
            | "gg"
            | "ok"
            | "okay"
            | "pls"
            | "plz"
            | "cya"
            | "ty"
            | "np"
            | "u"
            | "ur"
            | "ttyl"
            | "ikr"
            | "smh"
            | "nvm"
            | "dm"
            | "rn"
            | "xd"
            | "asap"
            | "irl"
            | "tmr"
            | "tmrw"
            | "bc"
            | "cuz"
            | "ppl"
            | "msg"
            | "pic"
            | "pics"
            | "gf"
            | "bf"
            | "bff"
            | "jk"
            | "ya"
            | "yea"
            | "yeah"
            | "nope"
            | "yep"
            | "lmk"
            | "idc"
            | "ngl"
            | "omw"
            | "sry"
    )
}

/// 固定词形。只收去掉撇号后本身不是常用英文词的缩约形式：well、shell、hell、ill、id、its、lets、were 等都是词，不在这里。
fn canonical(word: &str) -> Option<&'static str> {
    Some(match word {
        "a" => "a",
        "i" => "I",
        "im" => "I'm",
        "ive" => "I've",
        "youre" => "you're",
        "youve" => "you've",
        "youll" => "you'll",
        "youd" => "you'd",
        "hes" => "he's",
        "shes" => "she's",
        "theyre" => "they're",
        "theyve" => "they've",
        "theyll" => "they'll",
        "theyd" => "they'd",
        "weve" => "we've",
        "itll" => "it'll",
        "thats" => "that's",
        "thatll" => "that'll",
        "whats" => "what's",
        "whatll" => "what'll",
        "theres" => "there's",
        "therell" => "there'll",
        "heres" => "here's",
        "wheres" => "where's",
        "whered" => "where'd",
        "whos" => "who's",
        "wholl" => "who'll",
        "hows" => "how's",
        "howd" => "how'd",
        "arent" => "aren't",
        "isnt" => "isn't",
        "wasnt" => "wasn't",
        "werent" => "weren't",
        "dont" => "don't",
        "doesnt" => "doesn't",
        "didnt" => "didn't",
        "havent" => "haven't",
        "hasnt" => "hasn't",
        "hadnt" => "hadn't",
        "wont" => "won't",
        "cant" => "can't",
        "couldnt" => "couldn't",
        "shouldnt" => "shouldn't",
        "wouldnt" => "wouldn't",
        "mustnt" => "mustn't",
        "neednt" => "needn't",
        "wouldve" => "would've",
        "couldve" => "could've",
        "shouldve" => "should've",
        "chinese" => "Chinese",
        "english" => "English",
        _ => return None,
    })
}

fn neighbors(a: u8, b: u8) -> bool {
    fn position(byte: u8) -> Option<(i32, i32)> {
        for (row, (letters, offset)) in [
            (b"qwertyuiop".as_slice(), 0),
            (b"asdfghjkl".as_slice(), 1),
            (b"zxcvbnm".as_slice(), 2),
        ]
        .into_iter()
        .enumerate()
        {
            if let Some(column) = letters.iter().position(|&key| key == byte) {
                return Some((column as i32 * 4 + offset, row as i32));
            }
        }
        None
    }
    match (position(a), position(b)) {
        (Some((ax, ay)), Some((bx, by))) => (ax - bx).abs() <= 4 && (ay - by).abs() <= 1,
        _ => false,
    }
}

fn vowel(byte: u8) -> bool {
    matches!(byte, b'a' | b'e' | b'i' | b'o' | b'u')
}

/// `input` 的各个前缀与 `word` 的受限编辑距离：邻键替换（目标够长时也允许元音互换）、多键、少键与相邻对调各算一次，短词最多一次、长词最多两次。返回 `(消耗字节, 编辑次数, 编辑代价)`，只含至少三字节且确有编辑的前缀。
fn edit_matches(input: &[u8], word: &[u8]) -> Vec<(usize, usize, f64)> {
    let limit = if word.len() >= TWO_EDIT_MIN_LENGTH {
        2
    } else {
        1
    };
    let rows = input.len().min(word.len() + limit);
    if rows + limit < word.len() {
        return Vec::new();
    }
    let substitutable = |a: u8, b: u8| {
        neighbors(a, b) || (word.len() >= VOWEL_SWAP_MIN_LENGTH && vowel(a) && vowel(b))
    };
    // 每格保存最小代价及其编辑次数；超过上限的格子为 None。
    let columns = word.len() + 1;
    let mut table = vec![None::<(f64, usize)>; (rows + 1) * columns];
    let index = |i: usize, j: usize| i * columns + j;
    table[0] = Some((0.0, 0));
    // 每次编辑最多让对角线偏移一格，只需计算宽度为 2×上限+1 的斜带。
    for i in 0..=rows {
        let mut reachable = i == 0;
        for j in i.saturating_sub(limit)..=(i + limit).min(word.len()) {
            if i == 0 && j == 0 {
                continue;
            }
            let mut best = None::<(f64, usize)>;
            let mut consider = |from: Option<(f64, usize)>, cost: f64, edits: usize| {
                if let Some((base, count)) = from {
                    let next = (base + cost, count + edits);
                    if next.1 <= limit && best.is_none_or(|old| next.0 < old.0) {
                        best = Some(next);
                    }
                }
            };
            if i > 0 && j > 0 {
                let (a, b) = (input[i - 1], word[j - 1]);
                if a == b {
                    consider(table[index(i - 1, j - 1)], 0.0, 0);
                } else if substitutable(a, b) {
                    consider(table[index(i - 1, j - 1)], SUBSTITUTE_COST, 1);
                }
                if i > 1 && j > 1 && a == word[j - 2] && input[i - 2] == b && a != b {
                    consider(table[index(i - 2, j - 2)], SUBSTITUTE_COST, 1);
                }
            }
            if i > 0 {
                consider(table[index(i - 1, j)], EXTRA_COST, 1);
            }
            if j > 0 {
                consider(table[index(i, j - 1)], MISSING_COST, 1);
            }
            table[index(i, j)] = best;
            reachable |= best.is_some();
        }
        if !reachable {
            break;
        }
    }
    (3..=rows)
        .filter_map(|consumed| {
            table[index(consumed, word.len())]
                .filter(|&(_, edits)| edits > 0)
                .map(|(cost, edits)| (consumed, edits, cost))
        })
        .collect()
}

/// 每个位置都查的前缀页：前两键原样、第二键漏按或与第三键对调、前两键对调、第二键按到邻键。
fn standard_prefixes(input: &str) -> Vec<String> {
    let bytes = input.as_bytes();
    let mut prefixes = vec![
        input[..2].to_owned(),
        String::from_utf8(vec![bytes[0], bytes[2]]).expect("ASCII"),
        String::from_utf8(vec![bytes[1], bytes[0]]).expect("ASCII"),
    ];
    for key in b'a'..=b'z' {
        if key != bytes[1] && neighbors(key, bytes[1]) {
            prefixes.push(String::from_utf8(vec![bytes[0], key]).expect("ASCII"));
        }
    }
    prefixes.sort_unstable();
    prefixes.dedup();
    prefixes
}

/// 标准前缀都没有匹配时再查：首键按到邻键、多按了首键；在整串开头还查首键或第二键漏按，这两种各要 26 页，放到连写中间的每个起点会让一次查询读上百页，而词中间的漏键在连写里也难与前一个词的末尾区分。
fn alternate_prefixes(input: &str, first_word: bool) -> Vec<String> {
    let bytes = input.as_bytes();
    let standard = standard_prefixes(input);
    let mut prefixes = Vec::new();
    for key in b'a'..=b'z' {
        if first_word {
            for prefix in [[key, bytes[0]], [bytes[0], key]] {
                prefixes.push(String::from_utf8(prefix.to_vec()).expect("ASCII"));
            }
        }
        if neighbors(key, bytes[0]) {
            prefixes.push(String::from_utf8(vec![key, bytes[1]]).expect("ASCII"));
        }
    }
    prefixes.push(input[1..3].to_owned());
    prefixes.sort_unstable();
    prefixes.dedup();
    prefixes.retain(|prefix| !standard.contains(prefix));
    prefixes
}


