//! 不拿来拼整句的粗俗词，以及候选排位用的轻度粗口表和英文粗俗词表。词表、豁免写法和收词标准见各词表文件的文件头，排位规则见 `offensive_placement`。
//!
//! 词网格给多字词每个音节 `PHRASE_LENGTH_BONUS` 的奖励，一个只有几千权重的两字词也能压过同码的两个常用单字，所以一个罕见的粗俗词会被拼进用户本来想打的句子当首选（九键 我们走路去 解成「我们有巨乳」）。含粗俗词的长词条也一样（个鸡巴、吃屎了、是傻逼），所以按子串查：词里任何一段在表里就算命中，除非这一段被一条豁免写法整个盖住（水乳交融 里的 乳交、口交换机 里的 口交）。整句是猜出来的，用户没打这个词；命中的词因此不进词网格（整段输入恰好是这个词时除外，那时它就是这串输入对应的词库行），也不进纠错整句（纠错边的词来自另一串读音，盖住整段也不用）和上屏后的联想。词库行照样在候选里，只是排位另由 `offensive_placement` 管。
//!
//! 表有两个来源。词库仓库 msime-dictionary 维护 `curation/offensive-words.txt`，dict-builder 把它写进 `msime-pinyin.db` 的 `sentence_excluded` 表（`format::SENTENCE_EXCLUDED_TABLE`，见 `docs/data-formats.md` §4.5）；词库带着这张表时，引擎打开词库就用它（[`OffensiveWords::from_database`]），换表随词库发版，不用发引擎。旧词库没有这张表，或者表读不出来、一个词都没有时，退回编进引擎的 `offensive_words.txt`。两个来源的格式和查法完全相同，内嵌表在编译期解析成静态数组，读进来的表在打开词库时排好序放进 `Arc`，按键路径上两者都只做二分查找，不分配内存。

use std::cmp::Ordering;
use std::sync::Arc;

use rusqlite::Connection;

use crate::format::SENTENCE_EXCLUDED_TABLE;

const WORDS: &str = include_str!("offensive_words.txt");
const MILD_WORDS: &str = include_str!("mild_slang_words.txt");
const ENGLISH_WORDS: &str = include_str!("offensive_english_words.txt");

/// 编进引擎的词表文件原文：`msime-pinyin.db` 没有 `sentence_excluded` 表时用它。dict-builder 生成报告时也拿它当默认表，和引擎读同一份。
pub const EMBEDDED_OFFENSIVE_WORDS: &str = WORDS;

/// 豁免写法在词表文件里以这个字符开头。
const EXEMPT_MARK: u8 = b'!';

/// 编译期从一份词表文件解析出来的表：表里的词和豁免写法（去掉开头的 `!`）各按字节序排好，查表用二分查找。运行时不建表、不分配内存，第一次按键不付初始化的开销，数分配次数的测试也不受先后顺序影响。
struct WordTable<const LISTED: usize, const EXEMPT: usize> {
    listed: [&'static str; LISTED],
    exempt: [&'static str; EXEMPT],
    /// 表里最长的词有几个字，按子串查时每个起点最多看这么长。
    longest: usize,
}

impl<const LISTED: usize, const EXEMPT: usize> WordTable<LISTED, EXEMPT> {
    const fn parse(source: &'static str) -> Self {
        let listed = parse_entries::<LISTED>(source, false);
        Self {
            longest: longest(&listed),
            listed,
            exempt: parse_entries::<EXEMPT>(source, true),
        }
    }

    /// `word` 本身或其中任何一段在表里，见 [`matches_within`]。
    fn matches_within(&self, word: &str) -> bool {
        matches_within(&self.listed, &self.exempt, self.longest, word)
    }

    /// 整句里是否含表里的词，见 [`matches_in_sentence`]。
    fn matches_in_sentence(&self, words: &[String], sentence: &str) -> bool {
        matches_in_sentence(&self.listed, &self.exempt, self.longest, words, sentence)
    }

    /// 整个 `word` 不分大小写恰好是表里的词。英文表的词全是小写 ASCII。
    fn matches_whole_ignoring_ascii_case(&self, word: &str) -> bool {
        self.listed
            .binary_search_by(|probe| {
                probe
                    .bytes()
                    .cmp(word.bytes().map(|byte| byte.to_ascii_lowercase()))
            })
            .is_ok()
    }
}

/// `word` 本身或其中任何一段在 `listed` 里，而且这一段没有被 `exempt` 里的豁免写法盖住。`listed` 按字节序排好，`longest` 是其中最长的词有几个字。表里只有两字以上的词，单字（UTF-8 不超过 4 字节）不查表，词网格里大多数边是单字。编进引擎的表和从词库读进来的表都用它。
fn matches_within<S: AsRef<str>>(listed: &[S], exempt: &[S], longest: usize, word: &str) -> bool {
    matches_within_context(listed, exempt, longest, word, word, 0)
}

/// 只在当前词里查命中，按整句中的绝对位置判断豁免，允许豁免写法跨过当前词的边界。
fn matches_within_context<S: AsRef<str>>(
    listed: &[S],
    exempt: &[S],
    longest: usize,
    word: &str,
    sentence: &str,
    word_start: usize,
) -> bool {
    if word.len() <= 4 {
        return false;
    }
    for (start, _) in word.char_indices() {
        let rest = &word[start..];
        for (count, (offset, ch)) in rest.char_indices().enumerate() {
            if count >= longest {
                break;
            }
            let end = offset + ch.len_utf8();
            if count >= 1
                && listed
                    .binary_search_by(|probe| probe.as_ref().cmp(&rest[..end]))
                    .is_ok()
                && !exempted(
                    exempt,
                    sentence,
                    word_start + start,
                    word_start + start + end,
                )
            {
                return true;
            }
        }
    }
    false
}

/// 整句 `sentence` 由 `words` 依次拼成时，句子里是否含表里的词：某个词本身含（规则同 [`matches_within`]），或者连续几个词拼起来恰好是表里的词（别 + 鸡 + 巴）。只盖住某个词一部分的跨边界命中不算：微信群 + 交流 里的 群交、我 + 操作 里的 我操 是两个无关的词碰在一起，词网格按边查也不拦它们。`words` 拼不回 `sentence` 时退回按整串子串查。
fn matches_in_sentence<S: AsRef<str>>(
    listed: &[S],
    exempt: &[S],
    longest: usize,
    words: &[String],
    sentence: &str,
) -> bool {
    let mut rest = sentence;
    for word in words {
        match rest.strip_prefix(word.as_str()) {
            Some(tail) => rest = tail,
            None => return matches_within(listed, exempt, longest, sentence),
        }
    }
    if !rest.is_empty() {
        return matches_within(listed, exempt, longest, sentence);
    }
    let mut start = 0;
    for (index, first) in words.iter().enumerate() {
        if matches_within_context(listed, exempt, longest, first, sentence, start) {
            return true;
        }
        let mut end = start;
        let mut chars = 0;
        for (count, word) in words[index..].iter().enumerate() {
            end += word.len();
            chars += word.chars().count();
            if chars > longest {
                break;
            }
            if count >= 1
                && listed
                    .binary_search_by(|probe| probe.as_ref().cmp(&sentence[start..end]))
                    .is_ok()
                && !exempted(exempt, sentence, start, end)
            {
                return true;
            }
        }
        start += first.len();
    }
    false
}

/// `word[start..end]` 这一段命中了词表时，有没有一条豁免写法在 `word` 里出现并整个盖住这一段。
fn exempted<S: AsRef<str>>(exempt: &[S], word: &str, start: usize, end: usize) -> bool {
    exempt.iter().any(|pattern| {
        let pattern = pattern.as_ref();
        word.match_indices(pattern)
            .any(|(at, _)| at <= start && end <= at + pattern.len())
    })
}

/// 不拿来拼整句、也不进首屏的粗俗词（`offensive_words.txt`）。
static VULGAR: WordTable<{ count_entries(WORDS, false) }, { count_entries(WORDS, true) }> =
    WordTable::parse(WORDS);
/// 流行的轻度粗口（`mild_slang_words.txt`）：照样拼句、照样当 26 键的首选，只是不进九键、14 键歧义码的首屏。
static MILD: WordTable<{ count_entries(MILD_WORDS, false) }, { count_entries(MILD_WORDS, true) }> =
    WordTable::parse(MILD_WORDS);
/// 英文粗俗词和蔑称（`offensive_english_words.txt`），整词比较，不分大小写。
static ENGLISH: WordTable<
    { count_entries(ENGLISH_WORDS, false) },
    { count_entries(ENGLISH_WORDS, true) },
> = WordTable::parse(ENGLISH_WORDS);

/// 从 `rest` 开头取下一个条目：跳过空行和 `#` 开头的行，去掉首尾空白。返回这个条目和它之后剩下的部分。
const fn next_entry(mut rest: &'static [u8]) -> Option<(&'static [u8], &'static [u8])> {
    while !rest.is_empty() {
        let mut end = 0;
        while end < rest.len() && rest[end] != b'\n' {
            end += 1;
        }
        let (line, tail) = rest.split_at(end);
        rest = if tail.is_empty() {
            tail
        } else {
            tail.split_at(1).1
        };
        let line = line.trim_ascii();
        if !line.is_empty() && line[0] != b'#' {
            return Some((line, rest));
        }
    }
    None
}

/// 词表文件 `source` 里有几个词（`exempt` 为假）或几条豁免写法（`exempt` 为真）。
const fn count_entries(source: &'static str, exempt: bool) -> usize {
    let mut count = 0;
    let mut rest = source.as_bytes();
    while let Some((entry, tail)) = next_entry(rest) {
        rest = tail;
        if (entry[0] == EXEMPT_MARK) == exempt {
            count += 1;
        }
    }
    count
}

/// 按字节比较两个串，与运行时 `str` 的 `Ord` 一致，二分查找因此能用编译期排出的顺序。
const fn compare(a: &[u8], b: &[u8]) -> Ordering {
    let mut i = 0;
    while i < a.len() && i < b.len() {
        if a[i] != b[i] {
            return if a[i] < b[i] {
                Ordering::Less
            } else {
                Ordering::Greater
            };
        }
        i += 1;
    }
    if a.len() < b.len() {
        Ordering::Less
    } else if a.len() > b.len() {
        Ordering::Greater
    } else {
        Ordering::Equal
    }
}

/// 取出 `source` 里的全部词或全部豁免写法，按字节序插入排序。重复的条目和不是 UTF-8 的条目让编译失败。
const fn parse_entries<const N: usize>(source: &'static str, exempt: bool) -> [&'static str; N] {
    let mut out = [""; N];
    let mut len = 0;
    let mut rest = source.as_bytes();
    while let Some((entry, tail)) = next_entry(rest) {
        rest = tail;
        if (entry[0] == EXEMPT_MARK) != exempt {
            continue;
        }
        let text = if exempt { entry.split_at(1).1 } else { entry };
        let Ok(text) = std::str::from_utf8(text) else {
            panic!("粗俗词表里有不是 UTF-8 的条目");
        };
        let mut at = len;
        while at > 0 {
            match compare(out[at - 1].as_bytes(), text.as_bytes()) {
                Ordering::Less => break,
                Ordering::Equal => panic!("粗俗词表里有重复的条目"),
                Ordering::Greater => {
                    out[at] = out[at - 1];
                    at -= 1;
                }
            }
        }
        out[at] = text;
        len += 1;
    }
    out
}

/// 最长的条目有几个字（数 UTF-8 里不是续字节的字节）。
const fn longest(entries: &[&str]) -> usize {
    let mut longest = 0;
    let mut i = 0;
    while i < entries.len() {
        let bytes = entries[i].as_bytes();
        let mut chars = 0;
        let mut j = 0;
        while j < bytes.len() {
            if bytes[j] & 0xC0 != 0x80 {
                chars += 1;
            }
            j += 1;
        }
        if chars > longest {
            longest = chars;
        }
        i += 1;
    }
    longest
}

/// `word` 是否含粗俗词：它本身或其中任何一段在 `offensive_words.txt` 里，而且这一段没有被豁免写法盖住。
pub(crate) fn is_offensive(word: &str) -> bool {
    VULGAR.matches_within(word)
}

/// `word` 是否含 `mild_slang_words.txt` 里的轻度粗口，按子串查，规则与 [`is_offensive`] 相同。
pub(crate) fn is_mild_slang(word: &str) -> bool {
    MILD.matches_within(word)
}

/// 词网格整句 `sentence`（由 `words` 依次拼成）是否含粗俗词，跨词边界的命中只在恰好由整词拼成时算，见 `WordTable::matches_in_sentence`。
pub(crate) fn is_offensive_sentence(words: &[String], sentence: &str) -> bool {
    VULGAR.matches_in_sentence(words, sentence)
}

/// 词网格整句是否含轻度粗口，规则与 [`is_offensive_sentence`] 相同。
pub(crate) fn is_mild_slang_sentence(words: &[String], sentence: &str) -> bool {
    MILD.matches_in_sentence(words, sentence)
}

/// 英文词 `word`（显示形式或小写的词都行）是否是 `offensive_english_words.txt` 里的粗俗词或蔑称。整词比较：英文按子串查会误伤 cocktail、Scunthorpe 这类词。
pub(crate) fn is_offensive_english(word: &str) -> bool {
    ENGLISH.matches_whole_ignoring_ascii_case(word)
}

/// 词网格里 `start..end` 这条词库行的边可不可以用 `word`：含粗俗词的词只在独占整段输入（`0..len`）时成边，这时整句就是这个词本身，与它的词库行相同。纠错边不用它，见 `decode_typo_on_graph_with_policy`。
#[cfg(test)]
pub(crate) fn admits_edge(word: &str, start: usize, end: usize, len: usize) -> bool {
    OffensiveWords::default().admits_edge(word, start, end, len)
}

/// 词表文件里的一条：词（`exempt` 为假）或豁免写法（`exempt` 为真，已去掉开头的 `!`）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct OffensiveEntry {
    pub text: String,
    pub exempt: bool,
}

/// 按词表文件的格式（`offensive_words.txt` 的文件头）解析 `text`，并检查内嵌表的单元测试也检查的那几条规则：每条至少两个字、全是汉字、不重复；豁免写法不在表里、而且含一个表里的词；至少有一个词。dict-builder 用它读 msime-dictionary 的 `curation/offensive-words.txt`，所以两边对同一个文件的理解不会分岔。出错时返回带行号的说明。
pub fn parse_offensive_words(text: &str) -> std::result::Result<Vec<OffensiveEntry>, String> {
    let mut entries: Vec<OffensiveEntry> = Vec::new();
    let mut seen = std::collections::HashSet::new();
    for (index, line) in text.lines().enumerate() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let (text, exempt) = match line.strip_prefix(char::from(EXEMPT_MARK)) {
            Some(pattern) => (pattern, true),
            None => (line, false),
        };
        if text.chars().count() < 2 || !crate::text::is_all_han(text) {
            return Err(format!(
                "line {}: {line} is not two or more Han characters",
                index + 1
            ));
        }
        if !seen.insert(text.to_owned()) {
            return Err(format!("line {}: {text} is listed twice", index + 1));
        }
        entries.push(OffensiveEntry {
            text: text.to_owned(),
            exempt,
        });
    }
    let listed: Vec<&str> = entries
        .iter()
        .filter(|entry| !entry.exempt)
        .map(|entry| entry.text.as_str())
        .collect();
    if listed.is_empty() {
        return Err("no word is listed".to_owned());
    }
    for entry in entries.iter().filter(|entry| entry.exempt) {
        if !listed.iter().any(|word| entry.text.contains(word)) {
            return Err(format!(
                "the exempt pattern !{} contains no listed word, so it exempts nothing",
                entry.text
            ));
        }
    }
    Ok(entries)
}

/// 从词库读进来的表。
#[derive(Debug)]
struct LoadedWords {
    listed: Vec<String>,
    exempt: Vec<String>,
    longest: usize,
}

/// 这次用哪张粗俗词表：默认是内嵌表，词库带着 `sentence_excluded` 时是那张表。复制只是复制一个 `Arc`，词网格的每份选项各持一份也不分配内存。
#[derive(Debug, Clone, Default)]
pub struct OffensiveWords {
    loaded: Option<Arc<LoadedWords>>,
}

impl OffensiveWords {
    /// 用这些条目建表；一个词都没有时为 `None`，调用方应退回内嵌表，免得一张空表把过滤整个关掉。重复的条目只留一条。
    pub fn from_entries(entries: impl IntoIterator<Item = OffensiveEntry>) -> Option<Self> {
        let (mut listed, mut exempt) = (Vec::new(), Vec::new());
        for entry in entries {
            if entry.exempt {
                exempt.push(entry.text);
            } else {
                listed.push(entry.text);
            }
        }
        if listed.is_empty() {
            return None;
        }
        listed.sort_unstable();
        listed.dedup();
        exempt.sort_unstable();
        exempt.dedup();
        let longest = listed
            .iter()
            .map(|word| word.chars().count())
            .max()
            .unwrap_or(0);
        Some(Self {
            loaded: Some(Arc::new(LoadedWords {
                listed,
                exempt,
                longest,
            })),
        })
    }

    /// 读 `connection` 的 `sentence_excluded` 表（`value` 是词或豁免写法，`exempt` 非零表示豁免写法）。没有这张表（`dict-v2.0.x` 早期的词库）、表的列不对、读的时候出错，或者表里一个词都没有，都用内嵌表：这是词库数据的边界，读不懂的表不能让过滤失效。
    pub(crate) fn from_database(connection: &Connection) -> Self {
        let read = || -> rusqlite::Result<Vec<OffensiveEntry>> {
            let mut statement = connection.prepare(&format!(
                "SELECT value, exempt FROM \"{SENTENCE_EXCLUDED_TABLE}\""
            ))?;
            let rows = statement.query_map([], |row| {
                Ok(OffensiveEntry {
                    text: row.get::<_, String>(0)?,
                    exempt: row.get::<_, i64>(1)? != 0,
                })
            })?;
            rows.collect()
        };
        read().ok().and_then(Self::from_entries).unwrap_or_default()
    }

    /// 是不是内嵌表。
    pub fn is_embedded(&self) -> bool {
        self.loaded.is_none()
    }

    /// `word` 是否含这张表里的粗俗词，规则同编进引擎的表（`matches_within`）。
    pub fn is_offensive(&self, word: &str) -> bool {
        match &self.loaded {
            None => is_offensive(word),
            Some(table) => matches_within(&table.listed, &table.exempt, table.longest, word),
        }
    }

    /// 词网格整句 `sentence`（由 `words` 依次拼成）是否含这张表里的粗俗词，跨词边界的命中只在恰好由整词拼成时算，规则同编进引擎的表（`matches_in_sentence`）。候选排位（`offensive_placement`）用它，和拼整句读同一张表。
    pub(crate) fn is_offensive_sentence(&self, words: &[String], sentence: &str) -> bool {
        match &self.loaded {
            None => is_offensive_sentence(words, sentence),
            Some(table) => {
                matches_in_sentence(&table.listed, &table.exempt, table.longest, words, sentence)
            }
        }
    }

    /// 词网格里 `start..end` 这条词库行的边可不可以用 `word`：含粗俗词的词只在独占整段输入（`0..len`）时成边，这时整句就是这个词本身，与它的词库行相同。纠错边不用它，见 `decode_typo_on_graph_with_policy`。
    pub(crate) fn admits_edge(&self, word: &str, start: usize, end: usize, len: usize) -> bool {
        (start == 0 && end == len) || !self.is_offensive(word)
    }
}


