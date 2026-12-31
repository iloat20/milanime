//! T9 digit composition over quanpin syllables plus English T9 (core-session.md §8). Active while it holds digits; `Session` routes to it then.
//!
//! The digits stay the composition: a chosen spelling only rewrites its span of digits and is remembered in `locked`, and every candidate's `pinyin` is the run of digits it consumes, so selection advances the same way whichever reading produced the row.

mod grid_direct;
mod grid_exact;
mod grid_helpcode;
mod lenient_reading;
mod precise;
mod typo_prefix;

use grid_exact::{fits, marks_agree};
use grid_helpcode::GridHelpcode;
pub use grid_helpcode::GridHelpcodeOp;

use std::borrow::Cow;
use std::cmp::{Ordering, Reverse};
use std::collections::{HashMap, HashSet};
use std::hash::{BuildHasherDefault, Hasher};
use std::path::PathBuf;
use std::sync::OnceLock;

use crate::assets;
use crate::diagnostics;
use crate::dictionary::english::{
    append_keypad_ranked, seat_nine_key_english, EnglishDictionary, KeypadRow,
};
use crate::error::EngineError;
use crate::ime::queries::{
    insert_expressive_rows, keep_expressive_rows_off_the_lead, MIXED_EXPRESSIVE_MINIMUM_INPUT,
};
use crate::language_dictionary::{self, LanguageDictionary};
use crate::lattice::decode::PHRASE_LENGTH_BONUS;
use crate::lattice::neural::{
    shared_sentence_model, NeuralReranker, CONTEXT_CHARACTERS, MAX_RERANK_PATHS,
};
use crate::lattice::offensive::OffensiveWords;
use crate::lattice::personal::PersonalTransition;
use crate::lattice::SentencePath;
use crate::local::date_time::{inline_date_time_keyword, insert_inline_date_time};
use crate::local::emoji::{query_emoji_readings, query_kaomoji_readings, ExpressiveRow};
use crate::local::symbol_candidates::{query_symbol_readings, SymbolRow, MIXED_SYMBOL_LIMIT};
use crate::nine_key_shuangpin::NineKeyShuangpin;
use crate::offensive_placement::{evict_after_positions, grid_demotion, keep_off_first_page};
use crate::paths::RuntimePaths;
use crate::pinyin::segment::{is_complete_pinyin_input, split_segments};
use crate::pinyin::syllables::intact_pinyin_list;
use crate::quanpin::QuanpinDictionary;
use crate::session::{LocalClock, SessionSnapshot};
use crate::stroke;
use crate::text::{count_utf8_chars, is_all_han, is_han_phrase, last_characters};
use crate::types::{
    CandidateSource, Command, EnglishInputOptions, FirstPageRows, FrequencyAdjustmentMode,
    FrequencyAdjustmentOptions, FuzzyPinyinOptions, KeyResult, LocalInputMode,
    MixedExpressiveOptions, PersonalDictionaryKind, SchemeType, SentenceAssociationOptions,
    SharedString, WordItem,
};
use crate::user_dictionary::positions;
use crate::user_dictionary::ranking::{self, RankingRequest};
use crate::user_dictionary::removal;

pub const PATH_LIMIT: usize = 48;
pub const DIGIT_LIMIT: usize = 48;
pub const CANDIDATE_LIMIT: usize = 128;
/// 每次刷新从排在前面、覆盖全部数字的行里取几条切分当种子，见 `seeded_paths`。
const SENTENCE_SEED_LIMIT: usize = 4;
/// 上一次的种子仍对得上数字时一起留着，合计最多这么多条。只留这一次的种子时，末尾几个数字的噪声会把前面已经拼对的切分挤掉。
const SEED_RETAIN_LIMIT: usize = 8;
/// 每条种子接几条余下数字的切分。
const SEED_TAIL_LIMIT: usize = 4;
/// 有种子时，数字至少这么长才把按音节频度留的切分截到 `SEEDED_PATH_LIMIT` 条：长串的好切分主要靠种子补，频度切分截短省下的查询抵掉种子的开销；短串（词级输入）照旧留满 `PATH_LIMIT` 条。
const SEEDED_TRUNCATE_DIGITS: usize = 12;
const SEEDED_PATH_LIMIT: usize = 24;
/// 每次刷新真正拿去查词库的切分条数。切分搜索本身每个位置仍留 `PATH_LIMIT` 条，这里只截最后物化的路径：每条路径都要查一遍候选、合并整句，一次刷新的耗时大致随条数增长。从 48 降到 24，`ninekey_latency` 整轮执行的指令数少约 31%；`convert_eval` 九键常用词首选 57.5% → 57.1%、前五 85.2% → 84.7%，九键长句首选不变、前五 65.4% → 64.2%，14 键常用词首选 66.0% → 65.8%、长句不变；先锁定首音节再打余下数字时，1500 个多音节词里正确词进前九的从 1448 个变为 1446 个。搜索宽度一起降到 24 时这几组数字完全相同，指令数也一样，所以只截查询这一步。有种子的长串原本截到的 `SEEDED_PATH_LIMIT` 与它相等，那一步现在不再多截。
const QUERY_PATH_LIMIT: usize = 24;
/// 音节频度表：每个音节在词库里出现的总权重，由 `msime-dict-build syllable-frequency` 从 msime-pinyin.db 生成，见 `SyllablePrior`。
const SYLLABLE_FREQUENCY: &str = include_str!("nine_key/syllable_frequency.tsv");
// 少量查询键直接扫描已有切分路径，避免刷新时为临时哈希表分配堆内存。
const SMALL_QUERY_KEY_BATCH: usize = 64;
// 少量九宫格候选直接扫描已保留词，避免排序后为一次去重分配哈希表。
const SMALL_CANDIDATE_DEDUP: usize = 64;
// 短列表保留直接排序，避免额外创建缓存键数组。
const SMALL_CANDIDATE_SORT: usize = 32;

/// The digit printed beside each of `a..=z` (NK:37).
const KEYPAD: &[u8; 26] = b"22233344455566677778889999";
/// The letters printed on each digit key (NK:74).
const DIGIT_LETTERS: [&str; 10] = [
    "", "", "abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz",
];
/// 全拼 14 键 `a..=z` 各自的组码：QWERTY 上相邻两个字母一个键，组码取这一组首字母的小写。
const FOURTEEN_KEYPAD: &[u8; 26] = b"abcdedggujjlmbooqeatucqztz";
/// 全拼 14 键的十四个键，按键面从左到右、从上到下。组码是每组的首字母，与左列的大写字母项和 `'` 都不冲突。
const FOURTEEN_KEY_GROUPS: [&str; 14] = [
    "qw", "er", "ty", "ui", "op", "as", "df", "gh", "jk", "l", "zx", "cv", "bn", "m",
];
/// 全拼十八键的字母归组，组码取键面首字母。
const EIGHTEEN_KEYPAD: &[u8; 26] = b"abxswffhijjlmbipqrsruvwxyz";
const EIGHTEEN_KEY_GROUPS: [&str; 18] = [
    "q", "we", "rt", "y", "u", "io", "p", "a", "sd", "fg", "h", "jk", "l", "z", "xc", "v", "bn",
    "m",
];

/// 十八键双拼沿用全拼字母分组，并把分号归入 L。
pub(crate) fn eighteen_key_code(letter: u8) -> Option<u8> {
    if letter == b';' {
        Some(b'l')
    } else {
        KeyGrid::EighteenKey.code_of(letter)
    }
}

/// T9 expansion multiplies by three or four per digit, so only the leading digits become letter prefixes and the dictionary's own prefix search carries the rest (NK:189).
const ENGLISH_PREFIX_BUDGET: usize = 64;
const ENGLISH_LIMIT: usize = 5;
const ENGLISH_CANDIDATE_CAPACITY: usize = ENGLISH_PREFIX_BUDGET * ENGLISH_LIMIT;
/// 一个字母前缀最多缓存这么多行；词库里最大的三字母前缀 `con` 有 1034 个词，超过上限的前缀组照旧逐次查询。
const ENGLISH_CACHED_PREFIX_ROWS: usize = 2048;
/// 九宫格简拼一次最多展开的码数：每个数字取它键上能作音节首字母的字母，五个数字最多 4^5 = 1024 个，五字以内的词都查得到；更长的输入展开太多，不查简拼。
const INITIALS_CODE_LIMIT: usize = 1024;
/// 简拼一次最多取的行数，按权重从高到低。
const INITIALS_ROW_LIMIT: usize = 64;
/// 九键双拼按声母那几位找词（见 `refresh`）从几个音节起查：两个音节的切分不超过 `PATH_LIMIT` 条，不用查。
const SHUANGPIN_WORD_MIN_SYLLABLES: usize = 3;
/// 九键双拼按声母那几位找词时每张首字母表取的行数，按权重；取出来还要按编码筛，所以比简拼行多取。
const SHUANGPIN_WORD_SCAN_LIMIT: usize = 1024;
/// 用户用过的简拼词可能排在按权重的前 `INITIALS_ROW_LIMIT` 行之外（出货词库里 9'7 的 隐私 前面有 284 行更重的；9'9'2'9 的 仔细查找 权重 100，前面有 246 行更重的、三百多行同样是 100）。个人上下文模型有记录时，每张首字母表各取权重最高的这么多行（`query_jianpin_codes_per_table`，九宫格的码最多分在四张表里），用过的词先留下，再截到 `INITIALS_ROW_LIMIT`（#6185）。
const INITIALS_SCAN_LIMIT: usize = 512;
/// 九键选中一个词时记进个人上下文模型的次数，与 26 键显式选词的 `session::learning::DICTIONARY_PICK_TIMES` 相同（`session/tests.rs` 核对两者一致）。简拼行按每 `PERSONAL_PICK_TIMES * trigger_count` 个计数算调频的一次触发，见 `boost_used_initials`。
pub(crate) const PERSONAL_PICK_TIMES: u32 = 2;
/// `NineKeySession::rerank_sentences` 缓存的重排结果条数。退格回到前一串数字、选词或筛选后刷新时，同一组整句和上下文会再出现；26 键按 series 槽缓存整张重排过的列表，九键只缓存模型给出的顺序，免得每次刷新都再跑一次模型。
const RERANK_CACHE_ENTRIES: usize = 16;
/// 没打切分时，同样覆盖的词典行里最前面留给音节行（最常用的单字）的位置数；其后的音节行和简拼行按权重归并，见 `interleave_initials`。
const SYLLABLE_ROWS_BEFORE_INITIALS: usize = 3;
/// 不打切分、首页里有拼满的多音节词时，完整读法的权重乘这个倍数再和补全比，见 `discount_completions_on_first_page`。
#[allow(dead_code)] // 仍被 vendor 单测引用；运行时已改用对数域常量。
const COMPLETION_WEIGHT_RATIO: i64 = 6;
/// 混入 emoji、颜文字时最多按几种读法查。一串数字能拼出几十种读法，每种读法要各查一次 emoji 和颜文字；按候选列表排好先后之后只查前面这几种，最可能的读法总在里面。
const EXPRESSIVE_READING_LIMIT: usize = 8;
/// 选中整句时最多存多少个音节，与全拼键盘的 `session::learning::MAX_LEARNED_SENTENCE_SYLLABLES` 相同（`session/tests.rs` 核对两者一致）：更长的整句只用于这一次上屏。
pub(crate) const MAX_LEARNED_SENTENCE_SYLLABLES: usize = 7;

/// 九宫格会话把字母归成组码用的键盘。一个组码键上有几个字母，解码只认组码：路径搜索、锁定、切分、整句、简拼和英文混入都与「字母怎么变成码」无关，只经由这里的表。
///
/// 九键双拼不按字母归组，而是一个音节两位数字（声母一位、韵母一位），表由用户选的方案给出，所以它带着那张表（进程里按内容只留一份，见 `nine_key_shuangpin`）；相等按表的引用比较。
#[derive(Clone, Copy, Debug)]
pub enum KeyGrid {
    /// 电话键盘：组码是 `2`–`9`。
    NineKey,
    /// 全拼 14 键：组码是每组首字母的小写 `q e t u o a d g j l z c b m`。
    FourteenKey,
    /// 全拼十八键：八组双字母键与十组单字母键。
    EighteenKey,
    /// 九键双拼：组码是方案用到的数字，可以有 `1` 和 `0`。
    NineKeyShuangpin(&'static NineKeyShuangpin),
    /// 14 键双拼：当前 26 键方案投到相邻字母组，每个音节仍占两键，分号与 L 共键。
    FourteenKeyShuangpin(&'static NineKeyShuangpin),
    /// 双拼 18 键：按 Q WE RT Y U IO P／A SD FG H JK L／Z XC V BN M 分组。
    EighteenKeyShuangpin(&'static NineKeyShuangpin),
}

impl PartialEq for KeyGrid {
    fn eq(&self, other: &Self) -> bool {
        match (self, other) {
            (Self::NineKey, Self::NineKey)
            | (Self::FourteenKey, Self::FourteenKey)
            | (Self::EighteenKey, Self::EighteenKey) => true,
            (Self::NineKeyShuangpin(left), Self::NineKeyShuangpin(right))
            | (Self::FourteenKeyShuangpin(left), Self::FourteenKeyShuangpin(right))
            | (Self::EighteenKeyShuangpin(left), Self::EighteenKeyShuangpin(right)) => {
                std::ptr::eq(*left, *right)
            }
            _ => false,
        }
    }
}

impl Eq for KeyGrid {}

impl std::hash::Hash for KeyGrid {
    fn hash<H: std::hash::Hasher>(&self, state: &mut H) {
        std::mem::discriminant(self).hash(state);
        if let Some(table) = self.shuangpin_table() {
            std::ptr::hash(table, state);
        }
    }
}

impl KeyGrid {
    fn shuangpin_table(self) -> Option<&'static NineKeyShuangpin> {
        match self {
            Self::NineKeyShuangpin(table)
            | Self::FourteenKeyShuangpin(table)
            | Self::EighteenKeyShuangpin(table) => Some(table),
            _ => None,
        }
    }

    /// `a..=z` 各自的组码；双拼网格使用音节编码表，不使用这张字母归组表。
    fn keypad(self) -> Option<&'static [u8; 26]> {
        match self {
            Self::NineKey => Some(KEYPAD),
            Self::FourteenKey => Some(FOURTEEN_KEYPAD),
            Self::EighteenKey => Some(EIGHTEEN_KEYPAD),
            Self::NineKeyShuangpin(_)
            | Self::FourteenKeyShuangpin(_)
            | Self::EighteenKeyShuangpin(_) => None,
        }
    }

    /// 字母所在键的组码；全拼九键、14／18 键的全拼和双拼另收大写字母，标记精确输入（见 `takes_exact_letters`）。字母双拼网格的分号归入 L，九键双拼不按字母归组。
    pub fn code_of(self, letter: u8) -> Option<u8> {
        if self.takes_exact_letters() && letter.is_ascii_uppercase() {
            return Some(letter);
        }
        if matches!(self, Self::EighteenKeyShuangpin(_)) {
            return eighteen_key_code(letter);
        }
        if matches!(self, Self::FourteenKeyShuangpin(_)) {
            return if letter == b';' {
                Some(b'l')
            } else {
                Self::FourteenKey.code_of(letter)
            };
        }
        let keypad = self.keypad()?;
        letter
            .is_ascii_lowercase()
            .then(|| keypad[usize::from(letter - b'a')])
    }

    /// `grid_key` 另收大写 ASCII 字母，表示同一组里的一个精确小写字母。大写只是组码串里的内部标记，兜底上屏前转回小写。全拼网格的匹配见 `grid_exact`。
    pub(crate) fn takes_exact_letters(self) -> bool {
        matches!(
            self,
            Self::NineKey
                | Self::FourteenKey
                | Self::EighteenKey
                | Self::FourteenKeyShuangpin(_)
                | Self::EighteenKeyShuangpin(_)
        )
    }

    /// 组码键上的字母；不是这种键盘的组码时为空。九键双拼是这个键上能起头一个音节的字母（声母的首字母和从这个键开始的零声母音节的首字母）。
    pub fn letters(self, code: u8) -> &'static str {
        if let Some(letter) = self.exact_letter(code) {
            return letter;
        }
        match self {
            Self::NineKey if (b'2'..=b'9').contains(&code) => {
                DIGIT_LETTERS[usize::from(code - b'0')]
            }
            Self::NineKey => "",
            Self::FourteenKey => FOURTEEN_KEY_GROUPS
                .iter()
                .find(|group| group.as_bytes().first() == Some(&code))
                .copied()
                .unwrap_or(""),
            Self::EighteenKey => EIGHTEEN_KEY_GROUPS
                .iter()
                .find(|group| group.as_bytes().first() == Some(&code))
                .copied()
                .unwrap_or(""),
            Self::NineKeyShuangpin(table)
            | Self::FourteenKeyShuangpin(table)
            | Self::EighteenKeyShuangpin(table) => table.letters(code),
        }
    }

    /// `byte` 是这种键盘的一个组码键。九键双拼是方案用到的数字。
    pub fn is_code(self, byte: u8) -> bool {
        match self {
            Self::NineKeyShuangpin(table)
            | Self::FourteenKeyShuangpin(table)
            | Self::EighteenKeyShuangpin(table) => table.uses_key(byte),
            _ => !self.letters(byte).is_empty(),
        }
    }

    /// 拼音（或任何字母串）的组码；`a..=z` 以外的字节（`'`）跳过。九键双拼按 `'` 分开的音节编码，完整音节两位、单独的声母一位，有一段两样都不是时为空。
    pub fn encode(self, pinyin: &str) -> String {
        let Some(keypad) = self.keypad() else {
            return match self {
                Self::NineKeyShuangpin(table)
                | Self::FourteenKeyShuangpin(table)
                | Self::EighteenKeyShuangpin(table) => table.encode(pinyin),
                _ => String::new(),
            };
        };
        pinyin
            .bytes()
            .filter(u8::is_ascii_lowercase)
            .map(|letter| char::from(keypad[usize::from(letter - b'a')]))
            .collect()
    }

    /// 返回相容组码覆盖的输入长度；按字母分组时只比较共同前缀，不拥有中间编码。
    fn matching_code_prefix_len(self, pinyin: &str, digits: &str) -> Option<usize> {
        let Some(keypad) = self.keypad() else {
            return self.shuangpin_table()?.matching_prefix_len(pinyin, digits);
        };
        let digits = digits.as_bytes();
        let mut covered = None;
        for (index, letter) in pinyin.bytes().filter(u8::is_ascii_lowercase).enumerate() {
            let Some(&digit) = digits.get(index) else {
                return Some(index);
            };
            if !fits(keypad, letter, digit) {
                return None;
            }
            covered = Some(index + 1);
        }
        covered
    }

    /// 一个完整音节（锁定的拼写、左列的音节、整句种子里的音节）占几个组码：全拼按字母计数，双拼总是两个。
    pub(crate) fn syllable_code_len(self, syllable: &str) -> usize {
        match self {
            Self::NineKeyShuangpin(_)
            | Self::FourteenKeyShuangpin(_)
            | Self::EighteenKeyShuangpin(_) => 2,
            _ => syllable.len(),
        }
    }

    /// 一行候选的全拼（`'` 连接的完整音节）一共占几个组码，不分配。
    fn reading_code_len(self, canonical_pinyin: &str) -> usize {
        match self {
            Self::NineKeyShuangpin(_)
            | Self::FourteenKeyShuangpin(_)
            | Self::EighteenKeyShuangpin(_) => 2 * reading_syllable_count(canonical_pinyin),
            _ => canonical_pinyin
                .bytes()
                .filter(u8::is_ascii_lowercase)
                .count(),
        }
    }

    /// 组码本身是不是可上屏的文字。九键的数字是：左列在没有锁定时给出「原样上屏这一键」，`CommitRaw` 上屏数字。十四键或十八键的组码只是这一组的首字母，原样上屏没有意义：左列没有这一项，`CommitRaw` 改为结束组字。九键双拼的数字和九键一样是数字本身。
    pub fn offers_raw_key(self) -> bool {
        match self {
            Self::NineKey | Self::NineKeyShuangpin(_) => true,
            Self::FourteenKey
            | Self::EighteenKey
            | Self::FourteenKeyShuangpin(_)
            | Self::EighteenKeyShuangpin(_) => false,
        }
    }

    /// 组码是数字，从 `character` 进来：九键和九键双拼。数字在这两种网格下是组字的键，不是选词键。
    pub fn uses_digits(self) -> bool {
        matches!(self, Self::NineKey | Self::NineKeyShuangpin(_))
    }

    /// 能拼英文词（英文九键、英文混入）。双拼网格按声母和韵母编码，不按字母分组拼英文。
    fn spells_english(self) -> bool {
        self.shuangpin_table().is_none()
    }

    /// 这种键盘的拼写表，每种键盘（九键双拼是每张表）在进程里建一次。
    fn spelling_table(self) -> &'static SpellingTable {
        match self {
            Self::NineKey => {
                static TABLE: OnceLock<SpellingTable> = OnceLock::new();
                TABLE.get_or_init(|| SpellingTable::build(self, intact_pinyin_list()))
            }
            Self::FourteenKey => {
                static TABLE: OnceLock<SpellingTable> = OnceLock::new();
                TABLE.get_or_init(|| SpellingTable::build(self, intact_pinyin_list()))
            }
            Self::EighteenKey => {
                static TABLE: OnceLock<SpellingTable> = OnceLock::new();
                TABLE.get_or_init(|| SpellingTable::build(self, intact_pinyin_list()))
            }
            Self::NineKeyShuangpin(table)
            | Self::FourteenKeyShuangpin(table)
            | Self::EighteenKeyShuangpin(table) => table
                .spelling
                .get_or_init(|| SpellingTable::build_shuangpin(self, table)),
        }
    }
}

type Path = Vec<String>;

pub struct NineKeySession {
    paths: RuntimePaths,
    /// 是否允许读取个人模型做排序；私有输入静音写入时仍保持 true。
    learning: bool,
    /// 是否允许把本次选择写回学习日志；私有输入时置 false。
    learning_writes_enabled: bool,
    frequency: FrequencyAdjustmentOptions,
    fuzzy: FuzzyPinyinOptions,
    english_options: EnglishInputOptions,
    /// 候选里混入 emoji、颜文字和符号（共享偏好 `mixed_input.emoji` / `mixed_input.kaomoji` / `mixed_input.symbols`）。引擎层默认都关，宿主按偏好打开。
    expressive: MixedExpressiveOptions,
    /// 候选混输总开关（`SessionOptions::mixed_candidates`）：关着时英文、emoji、颜文字、符号和行内日期时间都不混进候选。
    mixed_candidates_enabled: bool,
    /// 组字里的日期时间行（#5952）读的墙钟；`None` 时不出这些行。跟日期时间模式同一个开关。
    inline_date_time: Option<LocalClock>,
    /// 句子联想设置（`SessionOptions::sentence_association`），与 26 键相同：`word_lattice` 关掉时不出词网格整句行，`neural_keyboard` 打开时用键盘模型给整句重排（#6059）。
    sentence_association: SentenceAssociationOptions,
    /// `SessionOptions::sentence_alternatives`：每条切分交回全部整句读法，而不是只交回最好的一条。
    sentence_alternatives: bool,
    /// `SessionOptions::first_page_rows`：首页放得下几行，决定全长组的补全词是按权重并进来还是接在整组末尾。
    first_page_rows: FirstPageRows,
    /// 键盘模型读的上屏上下文，只留最后 `CONTEXT_CHARACTERS` 个字；`Session::set_rescoring_context` 随时更新。
    rescoring_context: String,
    /// 键盘模型，`neural_keyboard` 打开后第一次重排时加载；内层 `None` 是模型读不到。九键不让词库在每条切分里各重排一次，见 `rerank_sentences`。
    keyboard: Option<Option<NeuralReranker>>,
    /// 键盘模型最近几次给出的整句顺序，最新的在后，见 `rerank_sentences`。换掉模型（关掉 `neural_keyboard`）时清空。
    rerank_cache: Vec<RerankEntry>,
    /// 把选中的词记进 26 键共用的个人上下文模型（`SessionOptions::personal_context`，还要 `learning`），简拼行据此把用户用过的词排到前面（#6185）。
    personal_context: bool,
    /// `finish` 逐段代选时不把默认选择写成最近候选位置。
    remember_recent: bool,
    /// 最近一次刷新是否按 `discount_completions_on_first_page` 折算过首页里的补全；置顶要知道调频写进去的权重会不会被折算挡住。
    completions_discounted: bool,
    /// 十四／十八键组码后的网格辅助码（`grid_helpcode`）；`None` 是没有放下分隔符。
    helpcode: Option<GridHelpcode>,
    direct: Option<grid_direct::GridDirect>,
    digits: String,
    locked: Vec<String>,
    /// 用户用 `'` 切开音节的数字位置，升序，都在已锁定的部分之后。和锁定的拼写不同，切分只定下一个音节在哪里结束，两边数字的各种读法都还保留：`94'26` 可以是 xi'an，也可以是 yi'an，但不会是 xian。
    splits: Vec<usize>,
    spellings: Vec<String>,
    /// 拼写匹配的排序索引，刷新时复用，避免每次为借用的音节引用重新申请临时向量。
    spelling_match_indices: Vec<usize>,
    /// `SessionSnapshot::nine_key_reading`，随候选一起重建。
    reading: String,
    candidates: Vec<WordItem>,
    /// 与 `candidates` 同序的窄裁决标记（`ordering::CONTEST_*`），随候选一起重建；一行都没有标记时为空。
    contests: Vec<u8>,
    /// 前几次刷新排在前面、覆盖全部数字的几行的全拼（`'` 连接）。下一次刷新把它们去掉最后一个音节，接上余下数字的切分一起查，见 `seeded_paths`。
    sentence_seeds: Vec<String>,
    /// 算下一批种子用的空缓冲，和 `sentence_seeds` 轮换，刷新时不再分配。
    seed_buffer: Vec<String>,
    /// 九键切分路径的输出缓冲；相邻刷新复用路径及其音节字符串。
    path_buffer: Vec<Path>,
    /// 活动拼音组字复用搜索页；组字结束时释放页容器。
    path_scratch: PathScratch<'static>,
    english_only: bool,
    /// 部分选择正在拼的词：已经选掉的各段的全拼（`'` 连接）和文字。整串数字选完时把它们连同最后一段存成用户词，下次打简拼就能出来（#5640）；有一段读不出一字一音节的全拼（英文词、模糊音行）时 `phrase_storable` 为假，这个词不存。
    phrase_pinyin: String,
    phrase_word: String,
    phrase_storable: bool,
    /// 组字光标在 `digits` 里的位置；`None` 是在末尾。用户把光标移进数字中间后（触屏点读音行、硬件键盘的方向键），数字、切分和退格都作用在光标处，用来改掉中间打错的一个数字而不必删掉后面的（#5613）。
    caret: Option<usize>,
    /// 会话允许全拼时为真。为假时九宫格只拼英文，拼音词库永远不打开。
    pinyin: bool,
    /// 只出单字：拼音读法里只收单个汉字，见 `SessionOptions::single_character_only`。
    single_character_only: bool,
    /// Opened on first use.
    dictionary: Option<QuanpinDictionary>,
    /// 每个音节及其前缀的频度，`SyllablePrior::shipped` 在第一次查词前按内嵌的音节频度表建好，给切分路径排序用。
    prior: Option<SyllablePrior<'static>>,
    english: Option<EnglishDictionary>,
    /// 完整分组码的 SQLite GLOB 模式；热刷新复用容量。
    english_pattern: String,
    /// 上一次英文查询的数字和字母前缀下的全部匹配行，见 `EnglishKeypadCache`。
    english_rows: Option<EnglishKeypadCache>,
    /// 和 `locked` 一一对应：撤销那次锁定要用的东西。部分上屏之后锁定的数字位置变了，记录随之作废成 `None`。
    lock_undo: Vec<Option<LockUndo>>,
    /// 从左列末尾选的字母：第一个未锁定的音节必须以它开头。
    initial: Option<Initial>,
    /// 候选只留单字。
    single_character: bool,
    /// 候选首字的笔顺必须以这几笔开头（`hspnz`）；空表示不按笔画筛选。
    strokes: String,
    /// `msime-stroke.db` 的位置；宿主没有时为空，笔画筛选不可用。
    stroke_dictionary: PathBuf,
    /// 第一次按笔画筛选时打开。
    stroke: Option<LanguageDictionary>,
    /// `strokes` 对应的字，随 `set_filter` 重建。
    stroke_texts: HashSet<char>,
    /// 把字母归成组码的键盘，`digits` 里存的是它的组码。
    grid: KeyGrid,
    /// 全拼九键的可选精确拼写模式。
    precise_nine_key: bool,
}

/// 一次锁定之前的样子。
struct LockUndo {
    /// 这段数字锁定前的样子：锁定把它换成了拼写的编码，拼写比键入的长时还补齐了数字。
    replaced: String,
    /// 锁定时丢掉的切分，都在这段数字里。
    splits: [usize; DIGIT_LIMIT],
    split_count: usize,
    /// 锁定前选的首字母，锁定时并进了拼写。
    initial: Option<Initial>,
    /// 锁定时左列给出的选项。数字全部锁定后左列还给出这一组，选其中一项就换掉这次锁定。
    choices: Vec<String>,
}

#[derive(Clone, Copy)]
struct Initial {
    letter: u8,
    /// 选字母时的数字个数和切分个数。两者都没变时退格撤销这个字母；之后删到更少的数字就再也不撤销它。
    typed: usize,
    splits: usize,
}

/// 左列的一项：完整音节、按键上的字母（大写），或者按键本身的数字。
enum Choice {
    Syllable,
    Letter(u8),
    Digit(u8),
}

fn choice_kind(choice: &str) -> Choice {
    match choice.as_bytes() {
        [letter] if letter.is_ascii_uppercase() => Choice::Letter(letter.to_ascii_lowercase()),
        [digit] if digit.is_ascii_digit() => Choice::Digit(*digit),
        _ => Choice::Syllable,
    }
}

impl NineKeySession {
    /// 静音/恢复学习写入，不改变个人模型的读取与排序（私有输入语义）。
    pub(crate) fn set_learning_writes_enabled(&mut self, enabled: bool) {
        self.learning_writes_enabled = enabled;
    }

    /// English options are fixed here; the reference never updated them afterwards. `pinyin` 是会话的 `enabled_schemes` 是否含全拼：九宫格拼的是全拼音节，不含全拼时只给英文行，也不打开拼音词库。
    pub fn new(
        paths: &RuntimePaths,
        learning: bool,
        frequency: FrequencyAdjustmentOptions,
        fuzzy: FuzzyPinyinOptions,
        english: EnglishInputOptions,
        pinyin: bool,
        single_character_only: bool,
    ) -> Self {
        Self {
            paths: paths.clone(),
            learning,
            learning_writes_enabled: learning,
            frequency,
            fuzzy,
            english_options: english,
            expressive: MixedExpressiveOptions::default(),
            mixed_candidates_enabled: true,
            inline_date_time: None,
            sentence_association: SentenceAssociationOptions::default(),
            sentence_alternatives: false,
            first_page_rows: FirstPageRows::default(),
            rescoring_context: String::new(),
            keyboard: None,
            rerank_cache: Vec::new(),
            personal_context: true,
            remember_recent: true,
            completions_discounted: false,
            helpcode: None,
            direct: None,
            digits: String::new(),
            locked: Vec::new(),
            splits: Vec::new(),
            spellings: Vec::new(),
            spelling_match_indices: Vec::new(),
            reading: String::new(),
            candidates: Vec::new(),
            contests: Vec::new(),
            // 两个缓冲一开始就留够容量，按键时轮换着用，不再分配。
            sentence_seeds: Vec::with_capacity(SEED_RETAIN_LIMIT),
            seed_buffer: Vec::with_capacity(SEED_RETAIN_LIMIT),
            path_buffer: Vec::new(),
            path_scratch: PathScratch::default(),
            english_only: false,
            phrase_pinyin: String::new(),
            phrase_word: String::new(),
            phrase_storable: true,
            caret: None,
            pinyin,
            single_character_only,
            dictionary: None,
            prior: None,
            english: None,
            english_pattern: String::new(),
            english_rows: None,
            lock_undo: Vec::new(),
            initial: None,
            single_character: false,
            strokes: String::new(),
            stroke_dictionary: PathBuf::new(),
            stroke: None,
            stroke_texts: HashSet::new(),
            grid: KeyGrid::NineKey,
            precise_nine_key: false,
        }
    }

    pub(crate) fn set_precise_nine_key(&mut self, enabled: bool) {
        self.precise_nine_key = enabled;
    }

    /// 笔画筛选读的 `msime-stroke.db`；空路径表示没有，`set_filter` 带笔画时报 `LANGUAGE_DICTIONARY_UNAVAILABLE`。
    pub fn set_stroke_dictionary(&mut self, path: PathBuf) {
        if self.stroke_dictionary != path {
            self.stroke = None;
        }
        self.stroke_dictionary = path;
    }

    /// 和 26 键共用的 emoji、颜文字混排开关；与英文选项一样只在建会话时设置。
    pub fn set_mixed_expressive(&mut self, options: MixedExpressiveOptions) {
        self.expressive = options;
    }

    /// 调频方式，`Session::set_frequency_adjustment` 换掉 26 键的同时换这里；从下一次选择起生效。
    pub fn set_frequency(&mut self, frequency: FrequencyAdjustmentOptions) {
        self.frequency = frequency;
    }

    /// 候选混输总开关（`SessionOptions::mixed_candidates`）；与英文选项一样只在建会话时设置。
    pub fn set_mixed_candidates_enabled(&mut self, enabled: bool) {
        self.mixed_candidates_enabled = enabled;
    }

    /// 数字正好拼出 `riqi`、`sj` 这类关键词时，把当前日期、时间、星期或农历接在对应的词后面，见 `local::date_time::insert_inline_date_time`；`None` 关掉。与 emoji 选项一样只在建会话时设置，测试换时钟时再设一次。
    pub fn set_inline_date_time(&mut self, clock: Option<LocalClock>) {
        self.inline_date_time = clock;
    }

    /// 和 26 键共用的句子联想设置（#6059）。与英文选项一样只在建会话时设置；词库已经打开时同步给它，组字中则按新设置重排候选。
    pub fn set_sentence_options(
        &mut self,
        association: SentenceAssociationOptions,
        alternatives: bool,
    ) {
        if self.sentence_association == association && self.sentence_alternatives == alternatives {
            return;
        }
        self.sentence_association = association.clone();
        self.sentence_alternatives = alternatives;
        if !association.neural_keyboard {
            self.keyboard = None;
            self.rerank_cache.clear();
        }
        let dictionary_association = self.dictionary_association();
        if let Some(dictionary) = self.dictionary.as_mut() {
            dictionary.set_sentence_association(dictionary_association);
            dictionary.set_sentence_alternatives(alternatives);
        }
        if self.active() {
            self.refresh();
        }
    }

    /// 首页行数只影响词库要不要并入补全词；词库已经打开时同步给它。`rows` 用 `FirstPageRows`，0 在这里没有入口，全拼和九键的归一只有 [`FirstPageRows::new`] 一处。
    pub fn set_first_page_rows(&mut self, rows: FirstPageRows) {
        if self.first_page_rows == rows {
            return;
        }
        self.first_page_rows = rows;
        if let Some(dictionary) = self.dictionary.as_mut() {
            dictionary.set_first_page_rows(rows);
        }
        if self.active() {
            self.refresh();
        }
    }

    /// 与 26 键的 `InputSession::set_personal_context_enabled` 一起设置：关掉后九键选中的词不再记进个人上下文模型。
    pub fn set_personal_context_enabled(&mut self, enabled: bool) {
        self.personal_context = enabled;
    }

    /// 键盘模型读的上屏上下文，与 26 键的 `QuanpinDictionary::set_rescoring_context` 一样只记下最后 `CONTEXT_CHARACTERS` 个字，不重排已有的候选。
    pub fn set_rescoring_context(&mut self, context: &str) {
        let trimmed = last_characters(context, CONTEXT_CHARACTERS);
        if self.rescoring_context != trimmed {
            self.rescoring_context.clear();
            self.rescoring_context.push_str(trimmed);
        }
    }

    /// 交给词库的句子联想设置。键盘模型不在词库里跑（每条切分各跑一次太贵），而由 `rerank_sentences` 跨切分统一跑一次；它要重排的是词网格整句，所以模型打开时即使用户关了词网格，词库也照样解出整句，挑完再去掉。
    fn dictionary_association(&self) -> SentenceAssociationOptions {
        let association = self.sentence_association.clone();
        SentenceAssociationOptions {
            word_lattice: association.word_lattice || association.neural_keyboard,
            neural_keyboard: false,
            show_next_on_duplicate: association.show_next_on_duplicate,
            ..association
        }
    }

    /// 打开词库要用的选项。在这里先算出来，是因为 `dictionary_association` 要读整个 `self`，
    /// 不能在 `get_or_insert_with` 的闭包里调用；三个取用点共用这一处。
    fn dictionary_options(&self) -> DictionaryOptions {
        DictionaryOptions {
            association: self.dictionary_association(),
            alternatives: self.sentence_alternatives,
            first_page_rows: self.first_page_rows,
        }
    }

    /// Holds digits.
    pub fn active(&self) -> bool {
        !self.digits.is_empty()
    }

    /// 组字光标前的最后一个音节还差一位韵母，而 `0` 正是它的韵母键：这时按空格等于按 `0`，九键底行因此可以把 0 并进空格那一格
    /// （米旮旯 3 里 `3` 是 ch，空格补成 chu = `30`；`1` 上没有声母，`10` 拼不出音节，空格照旧交回宿主上屏）。
    ///
    /// 只看最后一段还没有锁定的数字：双拼一个音节恰好两位，段长是奇数才可能在等韵母；再核对 `0` 与这一位真能组成音节，
    /// 免得把打不满的码也接下去。只认九键双拼——14 键和 18 键没有 0 键，全拼九宫格的韵母也不止一位。
    pub fn space_takes_the_zero_key(&self) -> bool {
        let table = match self.grid {
            KeyGrid::NineKeyShuangpin(table) => table,
            _ => return false,
        };
        if self.helpcode.is_some() || self.caret_position() != self.digits.len() {
            return false;
        }
        let end = self.digits.len();
        let start = self
            .splits
            .iter()
            .copied()
            .filter(|&split| split <= end)
            .max()
            .unwrap_or(0)
            .max(self.locked_length());
        let segment = &self.digits[start..end];
        if segment.len().is_multiple_of(2) {
            return false;
        }
        segment
            .as_bytes()
            .last()
            .is_some_and(|last| table.has_code([*last, b'0']))
    }

    /// English-only T9 is a mode the host enters deliberately, so it is not gated on the mixed-candidate setting or on the minimum prefix a mixed list needs (nine_key_session.h:22-35).
    pub fn set_english_only(&mut self, english_only: bool) {
        if self.english_only == english_only {
            return;
        }
        self.english_only = english_only;
        self.refresh();
    }

    /// 换一种网格。已打的组码和整句种子都是按原来的网格编的，所以先结束组字，再丢掉种子。
    pub fn set_grid(&mut self, grid: KeyGrid) {
        self.command(Command::Cancel);
        self.sentence_seeds.clear();
        self.grid = grid;
    }

    /// `2`..=`9`；到 `DIGIT_LIMIT` 个数字时按 `NINE_KEY_DIGIT_LIMIT` 处理（运行时会先用 `limit_pick_ready` 判断能不能替用户选掉首选再接着打）。组字中按 `'` 在光标处切开音节；在同一处再切一次，或者紧跟在锁定的拼写之后切，都没有作用。光标在数字中间时数字插在光标处，光标落在锁定的拼写里时从那个音节起解除锁定。
    pub fn character(&mut self, digit: u8) -> KeyResult {
        if digit == b'\'' {
            // 分词键先清掉网格辅助码，再照旧切分。
            let constrained = self.drop_grid_helpcode();
            // 英文九键的数字拼的是字母不是音节，没有可切的地方，记下的切分上屏时也只会被丢掉。
            if !self.active() || self.english_only || !self.pinyin {
                return KeyResult::unhandled();
            }
            let caret = self.caret_position();
            // 开头和锁定拼写之间的边界本来就是音节的分界，切分没有作用，锁定的拼写也不解除；只有切在一个锁定拼写中间时，才从那个音节起解除锁定，再记下切分。
            if self.on_lock_boundary(caret) || self.splits.contains(&caret) {
                if constrained {
                    self.refresh();
                }
                return KeyResult::handled();
            }
            self.unlock_from(caret);
            let at = self.splits.partition_point(|&split| split < caret);
            self.splits.insert(at, caret);
            self.refresh();
            return KeyResult::handled();
        }
        if !self.grid.is_code(digit) {
            return KeyResult::unhandled();
        }
        // 放下网格辅助码的分隔符后组码不再变，辅助码只从 `grid_helpcode` 进。
        if self.helpcode.is_some() {
            return KeyResult::unhandled();
        }
        if self.digits.len() >= DIGIT_LIMIT {
            return KeyResult::handled()
                .with_diagnostic(Some(diagnostics::NINE_KEY_DIGIT_LIMIT.to_string()));
        }
        let caret = self.caret_position();
        self.unlock_from(caret);
        if caret == self.locked_length() {
            // 插在选了首字母的那一位前面：新数字成了下一个音节的开头，首字母是给原来那一位选的。
            self.initial = None;
        }
        self.digits.insert(caret, char::from(digit));
        // 光标前紧挨着的切分留在新数字前面（`94'|26` 打 5 是 `94'5|26`），光标后的切分随数字后移。
        for split in &mut self.splits {
            if *split > caret {
                *split += 1;
            }
        }
        self.set_caret(caret + 1);
        self.refresh();
        KeyResult::handled()
    }

    /// 组码已经到 `DIGIT_LIMIT`、光标在末尾，再按一个组码 `digit` 时，先选掉首选能不能腾出位置：首选要占用至少一位组码。光标在中间（用户在改前面的码）、首选不占组码或者没有候选时不行，那一键照旧按上限拦下。
    pub fn limit_pick_ready(&self, digit: u8) -> bool {
        self.active()
            && self.helpcode.is_none()
            && self.grid.is_code(digit)
            && self.digits.len() >= DIGIT_LIMIT
            && self.caret_position() == self.digits.len()
            && self
                .candidates
                .first()
                .is_some_and(|candidate| !candidate.pinyin.is_empty())
    }

    /// 组字光标的位置，末尾是 `digits.len()`。
    fn caret_position(&self) -> usize {
        let length = self.digits.len();
        self.caret.map_or(length, |caret| caret.min(length))
    }

    fn set_caret(&mut self, caret: usize) {
        self.caret = (caret < self.digits.len()).then_some(caret);
    }

    /// `position` 是开头，或者正好是某个锁定拼写的结尾。
    fn on_lock_boundary(&self, position: usize) -> bool {
        let mut end = 0;
        position == 0
            || self.locked.iter().any(|spelling| {
                end += self.grid.syllable_code_len(spelling);
                end == position
            })
    }

    /// 在 `position` 处改数字前，解除盖住它的锁定拼写和其后的全部锁定：改动之后那些拼写不一定还拼得出来。锁定少了，原来落在锁定范围里的切分（不会有，切分总在锁定之后）不受影响。解除的锁定连同撤销记录一起丢掉，数字保持锁定时的样子（拼写补齐的数字留着），不像退格撤销锁定那样换回键入的数字：光标位置是按现在的数字算的。首字母限定的是第一个未锁定的音节，锁定少了它的位置就变了，一并丢掉。
    fn unlock_from(&mut self, position: usize) {
        while self.locked_length() > position {
            self.locked.pop();
            self.lock_undo.pop();
            self.initial = None;
        }
    }

    /// 选左列的一项。音节锁进数字；精确模式下字母锁住一键，否则只限定下一个音节的首字母。数字直接上屏这一位。数字全部锁定时左列是最后一次锁定时的选项，选哪一项都先撤销那次锁定，相当于换选。放下网格辅助码的分隔符后左列是辅助码的整串解释。
    pub fn choose_spelling(&mut self, index: usize) -> KeyResult {
        if self.helpcode.is_some() {
            return self.choose_grid_helpcode(index);
        }
        let Some(choice) = self.spellings.get(index).cloned() else {
            return KeyResult::unhandled();
        };
        let reselecting = self.reselecting();
        let choices = if reselecting {
            match self.undo_last_lock() {
                Some(choices) => choices,
                None => return KeyResult::unhandled(),
            }
        } else {
            Vec::new()
        };
        match choice_kind(&choice) {
            Choice::Digit(digit) => {
                // 只在没有锁定时提供：前面锁定的音节还没上屏，先上屏这一位会颠倒文字的顺序。
                self.consume(1);
                // 这一位原样上屏，和读不出全拼的一段（英文词）一样记进正在拼的词，这个词就不存了；数字上屏完时组字结束，正在拼的词随之作废。
                if self.active() {
                    self.phrase_storable = false;
                    self.phrase_word.push(char::from(digit));
                } else {
                    self.reset_phrase();
                }
                self.refresh();
                return KeyResult::committed(char::from(digit).to_string());
            }
            Choice::Letter(letter) if !self.precise() => {
                self.initial = Some(Initial {
                    letter,
                    typed: self.digits.len(),
                    splits: self.splits.len(),
                });
            }
            choice_kind => {
                let choice = match choice_kind {
                    Choice::Letter(letter) => char::from(letter).to_string(),
                    _ => choice,
                };
                let choices = if reselecting {
                    choices
                } else {
                    std::mem::take(&mut self.spellings)
                };
                let offset = self.locked_length();
                // A spelling longer than what is typed extends the digits to its whole code; the spelling list only offers ones that stay within the digit limit.
                let end = offset
                    + self
                        .grid
                        .syllable_code_len(&choice)
                        .min(self.digits.len() - offset);
                let replaced = self.digits[offset..end].to_string();
                let before = self.digits.len();
                self.digits
                    .replace_range(offset..end, &self.grid.locked_code(&choice, &replaced));
                // 拼写比已打的数字长时数字串变长；光标原来在被替换的那段之后的，跟着后移。
                if let Some(caret) = self.caret {
                    if caret >= end {
                        self.set_caret(caret + self.digits.len() - before);
                    }
                }
                self.locked.push(choice);
                let locked_length = self.locked_length();
                let mut dropped = [0; DIGIT_LIMIT];
                let mut split_count = 0;
                self.splits.retain(|&split| {
                    if split <= locked_length {
                        dropped[split_count] = split;
                        split_count += 1;
                        false
                    } else {
                        true
                    }
                });
                self.lock_undo.push(Some(LockUndo {
                    replaced,
                    splits: dropped,
                    split_count,
                    initial: self.initial.take(),
                    choices,
                }));
            }
        }
        self.refresh();
        KeyResult::handled()
    }

    /// 数字全部锁定，而且最后一次锁定还能撤销。
    fn reselecting(&self) -> bool {
        self.active()
            && self.locked_length() >= self.digits.len()
            && self.lock_undo.last().is_some_and(Option::is_some)
    }

    /// 撤销最后一次锁定，不刷新；返回那次锁定时左列的选项。
    fn undo_last_lock(&mut self) -> Option<Vec<String>> {
        let undo = self.lock_undo.last_mut()?.take()?;
        self.lock_undo.pop();
        let spelling = self.locked.pop()?;
        let offset = self.locked_length();
        let end = (offset + self.grid.syllable_code_len(&spelling)).min(self.digits.len());
        self.digits.replace_range(offset..end, &undo.replaced);
        self.splits
            .extend(undo.splits[..undo.split_count].iter().copied());
        self.splits.sort_unstable();
        self.splits.dedup();
        self.initial = undo.initial.map(|initial| Initial {
            typed: self.digits.len(),
            splits: self.splits.len(),
            ..initial
        });
        // 拼写补齐的数字换回键入的数字后数字串可能变短。这一段就是数字的末尾，光标在它前面或里面键入的那几位上时位置不变（拼写的编码以键入的数字开头），落在补齐的部分里时回到末尾。
        if let Some(caret) = self.caret {
            self.set_caret(caret);
        }
        Some(undo.choices)
    }

    pub fn select(&mut self, index: usize) -> KeyResult {
        let Some(selected) = self.candidates.get(index) else {
            return KeyResult::unhandled();
        };
        let selected_source = selected.source;
        let selected_fixed_position = selected.fixed_position;
        let selected_pinyin_length = selected.pinyin.len();
        let selected_word = selected.word.clone();
        let selected_is_initials = is_initials_row(selected);
        let selected_canonical_pinyin = if self.learning_writes_enabled
            && (selected_source.is_dictionary() || selected_source.is_sentence_learning())
        {
            selected.canonical_pinyin.to_string()
        } else {
            String::new()
        };
        // 用过的简拼行在九键里的位置只由个人上下文模型里的计数决定（`boost_used_initials`）。这一行会记进模型时不再调全局词频：两边都挪的话一次选词挪两次，全局权重还会连带改掉 26 键里这个词的位置（#6185）。
        let recorded_initials =
            self.records_personal_use(selected_source, &selected_word) && selected_is_initials;
        // 选词清掉网格辅助码。筛过的列表里的下标和普通列表的不是一回事，不拿它调词频、记最近选择。
        let filtered = self.drop_grid_helpcode();
        let reorders = self.learning && !filtered && self.learning_writes_enabled;
        let mut diagnostic = if reorders
            && self.frequency.mode != FrequencyAdjustmentMode::Disabled
            && index != 0
            && selected_fixed_position == 0
            && !recorded_initials
            && self.editable(index)
        {
            self.adjust_frequency(index, false)
        } else {
            None
        };
        // 最近选中的候选要在下一次相同数字输入中直接显示在首位。选定读法后，首候选也是显式选择，另外记到未锁定的上下文；不把单字写进个人模型，也不改主词库权重。
        if reorders
            && selected_source.is_dictionary()
            && !selected_canonical_pinyin.is_empty()
            && !selected_is_initials
            && selected_pinyin_length == self.digits.len()
            && self.remember_recent
        {
            if index != 0 && selected_fixed_position == 0 {
                diagnostic = diagnostic.or(self.remember_recent_candidate(
                    &self.ranking_context(),
                    &selected_canonical_pinyin,
                    &selected_word,
                ));
            }
            if !self.locked.is_empty() {
                let unlocked_context = format!("nine-key:{}:", self.digits);
                // 两个上下文的固定位置互相独立，不能因为读法内未固定就覆盖未锁定上下文里同一候选的手动槽位。
                if !positions::is_fixed(
                    &self.paths.user(assets::USER_JOURNAL),
                    &unlocked_context,
                    &selected_canonical_pinyin,
                    &selected_word,
                ) {
                    diagnostic = diagnostic.or(self.remember_recent_candidate(
                        &unlocked_context,
                        &selected_canonical_pinyin,
                        &selected_word,
                    ));
                }
            }
        }
        self.consume(selected_pinyin_length);
        if self.learning_writes_enabled {
            let (learned, stored) =
                self.learn_selection(selected_source, &selected_canonical_pinyin, &selected_word);
            diagnostic = diagnostic.or(learned);
            let recorded = self.record_personal_use(selected_source, &selected_word, stored);
            diagnostic = diagnostic.or(recorded);
        } else {
            self.reset_phrase();
        }
        self.refresh();
        KeyResult::committed(selected_word).with_diagnostic(diagnostic)
    }

    /// 选中一行之后的造词，与全拼键盘的规则相同：选掉一部分数字时记下这一段；选完全部数字时，前面有选过的段就把各段连成一个词存起来（「我滴」+「个天呐」），没有就只在选中的是整句行（词库里没有的句子）时把整句存起来，最多 `MAX_LEARNED_SENTENCE_SYLLABLES` 个音节。词库里本来就有的词不再写。返回诊断，以及这次存进（或词库里本来就有）的词。
    fn learn_selection(
        &mut self,
        selected_source: CandidateSource,
        selected_canonical_pinyin: &str,
        selected_word: &str,
    ) -> (Option<String>, Option<String>) {
        let reading = if selected_source.is_dictionary() || selected_source.is_sentence_learning() {
            selected_canonical_pinyin
        } else {
            ""
        };
        if self.active() {
            if reading.is_empty() {
                self.phrase_storable = false;
            } else if self.phrase_storable {
                if !self.phrase_pinyin.is_empty() {
                    self.phrase_pinyin.push('\'');
                }
                self.phrase_pinyin.push_str(reading);
            }
            self.phrase_word.push_str(selected_word);
            return (None, None);
        }
        let phrase = !self.phrase_word.is_empty();
        let stored = if phrase {
            (self.phrase_storable && !reading.is_empty()).then(|| {
                (
                    format!("{}'{reading}", self.phrase_pinyin),
                    format!("{}{}", self.phrase_word, selected_word),
                )
            })
        } else {
            (selected_source.is_sentence_learning()
                && !reading.is_empty()
                && split_segments(reading).len() <= MAX_LEARNED_SENTENCE_SYLLABLES)
                .then(|| (reading.to_owned(), selected_word.to_owned()))
        };
        self.reset_phrase();
        let Some((pinyin, word)) = stored else {
            return (None, None);
        };
        // 写入前由 `create_word_from_canonical_pinyin` 核对一字一个完整音节（与全拼键盘存词前的检查相同）；读不出的词（夹着英文或符号）被它拒绝，这不是写入失败，不报诊断。
        let options = self.dictionary_options();
        match self
            .dictionary
            .get_or_insert_with(|| open_dictionary(&self.paths, options))
            .create_word_from_canonical_pinyin(&pinyin, &word)
        {
            Ok(()) => (None, Some(word)),
            Err(EngineError::InvalidArgument(_)) => (None, None),
            Err(_) if phrase => (Some(diagnostics::PHRASE_NOT_PERSISTED.to_string()), None),
            Err(_) => (Some(diagnostics::SENTENCE_NOT_PERSISTED.to_string()), None),
        }
    }

    /// 把这次选中的词记进个人上下文模型（#6185）：选中的多字汉字词库词，以及这次存进词库的词（分段连成的词组、选中的整句）。不论词库里原来有没有、选的是不是首位都记，简拼行据此把用户用过的词排到前面，26 键选的词也记在同一个模型里。九键没有 26 键那样的上屏词链，前一个词一律当作句首。
    fn record_personal_use(
        &self,
        selected_source: CandidateSource,
        selected_word: &str,
        stored: Option<String>,
    ) -> Option<String> {
        if !self.personal_context {
            return None;
        }
        let mut transitions: Vec<PersonalTransition> = Vec::with_capacity(2);
        let words = selected_source
            .is_dictionary()
            .then_some(selected_word)
            .into_iter()
            .chain(stored.as_deref());
        for word in words {
            if is_personal_word(word)
                && !transitions.iter().any(|transition| transition.word == word)
            {
                transitions.push(PersonalTransition {
                    earlier: String::new(),
                    previous: String::new(),
                    word: word.to_owned(),
                    times: PERSONAL_PICK_TIMES,
                });
            }
        }
        if transitions.is_empty() {
            return None;
        }
        // 候选都来自词库，选得到词时词库一定已经打开。
        let dictionary = self.dictionary.as_ref()?;
        dictionary
            .record_personal_use(&transitions)
            .err()
            .map(|_| diagnostics::PERSONAL_CONTEXT_NOT_PERSISTED.to_string())
    }

    /// 选中的词库词会不会被 `record_personal_use` 记进个人上下文模型：学习和个人上下文都开着，选的是两个字以上的纯汉字词。
    fn records_personal_use(&self, selected_source: CandidateSource, selected_word: &str) -> bool {
        self.learning_writes_enabled
            && self.personal_context
            && selected_source.is_dictionary()
            && is_personal_word(selected_word)
    }

    fn reset_phrase(&mut self) {
        self.phrase_pinyin.clear();
        self.phrase_word.clear();
        self.phrase_storable = true;
    }

    /// `first_index` 越界时与 `CommitRaw` 相同：九键上屏数字，14 键因此取首选。与全拼键盘的 `finish_composition` 相同，余下各段逐个按 `select` 选首选，造词也一样：用户先选掉的段和替他选的余下各段连成一个词存起来（选了「我滴」再打标点，存的是「我滴个天呐」），首选是整句行时存整句。
    pub fn finish(&mut self, first_index: usize) -> KeyResult {
        if !self.active() {
            return KeyResult::unhandled();
        }
        // 网格辅助码筛空时这里转给 `CommitRaw`，丢掉组字、什么也不上屏（`grid_helpcode_command`）。
        if first_index >= self.candidates.len() {
            return self.command(Command::CommitRaw);
        }
        let mut commit = String::new();
        let mut diagnostic = None;
        let mut index = first_index;
        while self.active() {
            if self.candidates.is_empty() {
                if self.has_direct_marker() {
                    break;
                }
                if self.grid.takes_exact_letters() {
                    self.digits.make_ascii_lowercase();
                }
                commit.push_str(&self.digits);
                break;
            }
            let previous_remember_recent = self.remember_recent;
            self.remember_recent = false;
            let result = self.select(index);
            self.remember_recent = previous_remember_recent;
            if diagnostic.is_none() {
                diagnostic = result.diagnostic;
            }
            if let Some(text) = result.commit {
                if commit.is_empty() {
                    commit = text;
                } else {
                    commit.push_str(&text);
                }
            }
            index = 0;
        }
        self.command(Command::Cancel);
        KeyResult::committed(commit).with_diagnostic(diagnostic)
    }

    pub fn command(&mut self, command: Command) -> KeyResult {
        if !self.active() {
            return KeyResult::unhandled();
        }
        if let Some(result) = self.grid_helpcode_command(command) {
            return result;
        }
        match command {
            Command::CommitCandidate => return self.select(0),
            Command::CommitRaw => {
                if self.candidates.is_empty() && self.has_direct_marker() {
                    self.clear_composition();
                    self.refresh();
                    return KeyResult::handled();
                }
                // 14 键的组码只是每组的首字母（按「你好」的键是 `bugao`），不是用户想写的字母：原样上屏改为结束组字、逐段取首选，与 `finish(0)` 相同。没有候选时只剩组码可上屏。
                if !self.grid.offers_raw_key() && !self.candidates.is_empty() {
                    return self.finish(0);
                }
                let mut raw = std::mem::take(&mut self.digits);
                // 精确字母的大写只是网格的内部标记，兜底上屏仍是小写字母。
                if self.grid.takes_exact_letters() {
                    raw.make_ascii_lowercase();
                }
                self.clear_composition();
                return KeyResult::committed(raw);
            }
            Command::Cancel => self.clear_composition(),
            // 光标在末尾时退格撤销最后一步：刚选的首字母、数字全部锁定时的最后一次锁定、末尾的切分，都没有时才删数字。锁定之后还有没锁定的数字时，删的是数字而不是锁定。
            // 光标移进数字中间时退格是在那里改字：先删光标前的切分，再删光标前的数字，光标在开头时什么也不删；不撤销首字母和锁定，那是「撤销最后一步」，而用户把光标移过去是要改那里的数字。
            Command::Backspace => {
                let caret = self.caret_position();
                let at_end = caret == self.digits.len();
                let initial_untouched = at_end
                    && self.initial.is_some_and(|initial| {
                        initial.typed == self.digits.len() && initial.splits == self.splits.len()
                    });
                if initial_untouched {
                    self.initial = None;
                } else if at_end && self.reselecting() {
                    self.undo_last_lock();
                } else if let Some(at) = self.splits.iter().position(|&split| split == caret) {
                    self.splits.remove(at);
                } else if caret > 0 {
                    self.remove_digit(caret - 1);
                    self.set_caret(caret - 1);
                }
            }
            Command::DeleteForward => {
                let caret = self.caret_position();
                if caret < self.digits.len() {
                    self.remove_digit(caret);
                    self.set_caret(caret);
                }
            }
            // 光标移动不改数字，候选不变，不必重查。
            Command::MoveLeft | Command::MoveRight | Command::MoveHome | Command::MoveEnd => {
                let caret = self.caret_position();
                let target = match command {
                    Command::MoveLeft => caret.saturating_sub(1),
                    Command::MoveRight => caret + 1,
                    Command::MoveHome => 0,
                    _ => self.digits.len(),
                };
                self.set_caret(target);
                return KeyResult::handled();
            }
            _ => return KeyResult::unhandled(),
        }
        if !self.active() {
            // 数字删光了，组字结束：锁定、切分、首字母、光标和正在拼的词都不再有意义。
            self.clear_composition();
        }
        self.refresh();
        KeyResult::handled()
    }

    /// 结束这次组字：数字连同锁定、撤销记录、切分、首字母、光标和正在拼的词一起清掉。
    fn clear_composition(&mut self) {
        self.helpcode = None;
        self.path_scratch.pages.clear();
        // 选词学习可能刚改了英文权重。
        self.english_rows = None;
        self.digits.clear();
        self.locked.clear();
        self.lock_undo.clear();
        self.splits.clear();
        self.initial = None;
        self.caret = None;
        self.reset_phrase();
    }

    /// 删掉 `index` 处的数字：盖住它的锁定拼写和其后的锁定一起解除，其后的切分前移一位；前移后重合的、落到锁定范围或开头的切分丢掉。删的是选了首字母的那一位、或者删完没有未锁定的数字时，首字母一起丢掉；删的是它后面的数字时首字母留着，删到比选字母时少的数字后退格不再撤销它（与在末尾退格相同）。
    fn remove_digit(&mut self, index: usize) {
        let anchor = self.locked_length();
        self.unlock_from(index);
        self.digits.remove(index);
        for split in &mut self.splits {
            if *split > index {
                *split -= 1;
            }
        }
        let locked_length = self.locked_length();
        self.splits.retain(|&split| split > locked_length);
        self.splits.dedup();
        let length = self.digits.len();
        if index <= anchor || length <= locked_length {
            self.initial = None;
        } else if let Some(initial) = self.initial.as_mut() {
            if initial.typed > length {
                initial.typed = usize::MAX;
            }
        }
    }

    pub fn pin(&mut self, index: usize) -> KeyResult {
        if !self.editable(index) {
            return KeyResult::unhandled();
        }
        let selected = self.candidates[index].clone();
        // 已经坐在第 1 槽的行（多半是自动记下的最近选择）是固定行，调频会拒绝它；先放开这一槽，同别的置顶一样把权重抬到最高，再固定回第 1 位。这样它以后被别的选择挤下第 1 槽时，也和别的置顶一样按权重排在前面，不会掉回词典原位。
        let holds_first = selected.fixed_position == 1;
        let released = holds_first
            .then(|| {
                positions::clear_fixed_position(
                    &self.paths.user(assets::USER_JOURNAL),
                    &self.ranking_context(),
                    &selected.canonical_pinyin,
                    &selected.word,
                )
                .err()
                .map(|_| diagnostics::NINE_KEY_POSITION_NOT_PERSISTED.to_string())
            })
            .flatten();
        let replaces_recent = holds_first
            || (selected.fixed_position == 0
                && self
                    .candidates
                    .iter()
                    .any(|candidate| candidate.fixed_position == 1));
        let diagnostic = released.or_else(|| self.adjust_frequency(index, true));
        let position_diagnostic = replaces_recent.then(|| {
            positions::set_fixed_position(
                &self.paths.user(assets::USER_JOURNAL),
                &self.ranking_context(),
                &selected.canonical_pinyin,
                &selected.word,
                1,
            )
            .err()
            .map(|_| diagnostics::NINE_KEY_POSITION_NOT_PERSISTED.to_string())
        });
        let mut diagnostic = diagnostic.or(position_diagnostic.flatten());
        if diagnostic.is_none() {
            diagnostic = self.remember_manual_pin(&selected.word);
        }
        self.refresh();
        // 首页里的补全按权重的几分之一和完整读法比，置顶写进去的权重（最重的权重再加一点）越不过完整读法；这时同 `replaces_recent` 一样固定到第 1 位。
        if diagnostic.is_none()
            && self.completions_discounted
            && self
                .candidates
                .first()
                .is_some_and(|first| first.word != selected.word)
            && self
                .candidates
                .iter()
                .any(|candidate| candidate.word == selected.word)
        {
            diagnostic = positions::set_fixed_position(
                &self.paths.user(assets::USER_JOURNAL),
                &self.ranking_context(),
                &selected.canonical_pinyin,
                &selected.word,
                1,
            )
            .err()
            .map(|_| diagnostics::NINE_KEY_POSITION_NOT_PERSISTED.to_string());
            self.refresh();
        }
        KeyResult::handled().with_diagnostic(diagnostic)
    }

    pub fn remove(&mut self, index: usize) -> KeyResult {
        if !self.editable(index) || count_utf8_chars(&self.candidates[index].word) <= 1 {
            return KeyResult::unhandled();
        }
        let item = &self.candidates[index];
        let deleted = removal::delete_dictionary_candidate(
            &self.paths.dictionary(assets::MAIN_DICTIONARY),
            &self.paths.user(assets::USER_JOURNAL),
            PersonalDictionaryKind::Pinyin,
            &item.canonical_pinyin,
            &item.word,
        );
        // The reference reports every failed removal with this one message and keeps the composition (NK:434-437).
        if deleted.is_err() {
            return KeyResult::handled().with_diagnostic(Some(
                diagnostics::NINE_KEY_REMOVAL_NOT_PERSISTED.to_string(),
            ));
        }
        if let Some(dictionary) = self.dictionary.as_mut() {
            dictionary.reset_cache();
        }
        self.refresh();
        KeyResult::handled()
    }

    /// 0 clears.
    pub fn set_position(&mut self, index: usize, position: i32) -> KeyResult {
        if !self.editable(index) || !(0..=5).contains(&position) {
            return KeyResult::unhandled();
        }
        let item = &self.candidates[index];
        let journal = self.paths.user(assets::USER_JOURNAL);
        let context = self.ranking_context();
        let saved = if position == 0 {
            positions::clear_fixed_position(&journal, &context, &item.canonical_pinyin, &item.word)
        } else {
            positions::set_fixed_position(
                &journal,
                &context,
                &item.canonical_pinyin,
                &item.word,
                position,
            )
        };
        // Same rule as removal: one message for every failure, composition kept (NK:453-454).
        if saved.is_err() {
            return KeyResult::handled().with_diagnostic(Some(
                diagnostics::NINE_KEY_POSITION_NOT_PERSISTED.to_string(),
            ));
        }
        // 手动固定到第 1 位和置顶一样是用户明说的首选，同样记下来，不交给「增强」裁决；取消固定或挪到别的槽位时，这个词在这个上下文里的手动置顶记录随之解除，以后它再被自动记成最近选择时照旧裁决。
        let word = self.candidates[index].word.clone();
        let diagnostic = if position == 1 {
            self.remember_manual_pin(&word)
        } else {
            positions::clear_pinned_candidate(&journal, &context, &word)
                .err()
                .map(|_| diagnostics::NINE_KEY_POSITION_NOT_PERSISTED.to_string())
        };
        self.refresh();
        KeyResult::handled().with_diagnostic(diagnostic)
    }

    pub fn snapshot(&self) -> SessionSnapshot {
        let locked_length = self.locked_length();
        let protect_exact = self.precise()
            && self.candidates.iter().any(|item| {
                reads_pinyin(item.source)
                    && item.pinyin.len() == self.digits.len()
                    && !self.precise_completion(item)
            });
        let locked_preedit_length = self
            .locked
            .iter()
            .map(String::len)
            .sum::<usize>()
            .saturating_add(self.locked.len().saturating_sub(1));
        let mut preedit = String::with_capacity(
            locked_preedit_length
                .saturating_add(self.digits.len().saturating_sub(locked_length))
                .saturating_add(self.splits.len())
                .saturating_add(usize::from(
                    self.active() && locked_length < self.digits.len() && !self.locked.is_empty(),
                )),
        );
        for (index, spelling) in self.locked.iter().enumerate() {
            if index != 0 {
                preedit.push('\'');
            }
            preedit.push_str(spelling);
        }
        if self.active() && locked_length < self.digits.len() {
            if !preedit.is_empty() {
                preedit.push('\'');
            }
            let mut start = locked_length;
            for &split in &self.splits {
                preedit.push_str(&self.digits[start..split]);
                preedit.push('\'');
                start = split;
            }
            preedit.push_str(&self.digits[start..]);
            if let Some(initial) = self.initial {
                // 选了首字母的那一位显示成字母。
                let at = locked_preedit_length + usize::from(!self.locked.is_empty());
                let mut initial_text = [0; 4];
                let initial_text = char::from(initial.letter).encode_utf8(&mut initial_text);
                preedit.replace_range(at..=at, initial_text);
            }
        }
        SessionSnapshot {
            prediction: false,
            scheme: if matches!(
                self.grid,
                KeyGrid::FourteenKeyShuangpin(_) | KeyGrid::EighteenKeyShuangpin(_)
            ) {
                SchemeType::Shuangpin
            } else {
                SchemeType::Quanpin
            },
            local_mode: LocalInputMode::None,
            // The grid's snapshot stands in for the whole session's while it is composing, so it carries the mode too: a host that draws its English keys from this flag would otherwise put Chinese ones back on the first digit.
            dedicated_english: self.english_only,
            preedit,
            candidates: self.candidates.clone(),
            editing_text: self.digits.clone(),
            caret_position: self.caret_position(),
            nine_key_spellings: self
                .grid_helpcode_choices()
                .unwrap_or_else(|| self.spellings.clone()),
            nine_key_reading: self.reading.clone(),
            nine_key_single_character: self.single_character,
            nine_key_strokes: self.strokes.clone(),
            grid_helpcode_display: self.grid_helpcode_display(),
            grid_helpcode_constrained: self.grid_helpcode_constrains(),
            candidate_sources: self.candidates.iter().map(|item| item.source).collect(),
            candidate_annotations: self
                .candidates
                .iter()
                .map(|item| item.corrected_from.to_string())
                .collect(),
            // 精确读法已覆盖整串时，重排模型只比较同样覆盖整串的精确读法。
            candidate_answers_key: self
                .candidates
                .iter()
                .map(|item| {
                    item.pinyin.len() >= self.digits.len()
                        && (!protect_exact || !self.precise_completion(item))
                })
                .collect(),
            candidate_contest: if self.contests.len() == self.candidates.len() {
                self.contests.clone()
            } else {
                Vec::new()
            },
            ..SessionSnapshot::default()
        }
    }

    fn refresh(&mut self) {
        self.candidates.clear();
        self.contests.clear();
        self.reading.clear();
        self.completions_discounted = false;
        if !self.active() {
            self.path_scratch.pages.clear();
            self.spellings.clear();
            // 筛选和撤销记录只属于这一次组字。
            self.sentence_seeds.clear();
            self.lock_undo.clear();
            self.initial = None;
            self.single_character = false;
            self.strokes.clear();
            return;
        }
        if self.english_only || !self.pinyin {
            self.path_scratch.pages.clear();
            self.spellings.clear();
            // No syllables to offer and no pinyin to look up: the digits stand for letters only.
            self.candidates = self.english_candidates(false);
            let vulgar = self.offensive_words();
            keep_off_first_page(&mut self.candidates, self.first_page_rows.get(), |item| {
                grid_demotion(item, &vulgar)
            });
            return;
        }
        // 每个锁定都有一条撤销记录，哪怕是作废的。
        self.lock_undo.resize_with(self.locked.len(), || None);
        let grid = self.grid;
        let precise = self.precise();
        let direct_marker = self.has_direct_marker();
        let table = grid.spelling_table();
        let locked_length = self.locked_length();
        let remaining = remaining_digits(&self.digits, locked_length);
        let unlocked_digit_count = remaining.len();
        let mut split_offsets = [0usize; DIGIT_LIMIT];
        for (index, split) in self.splits.iter().enumerate() {
            split_offsets[index] = split - locked_length;
        }
        let splits = &split_offsets[..self.splits.len()];
        let initial = self.initial.map(|initial| initial.letter);
        let starts_right =
            |piece: &str| initial.is_none_or(|letter| piece.as_bytes().first() == Some(&letter));
        let dictionary_options = self.dictionary_options();
        let mut alternatives = std::mem::take(&mut self.path_buffer);
        // 候选核对覆盖时看的那段数字到哪一位为止：整串切不开时只到最长可切前缀的末尾（`typo_prefix`），其余时候是全部数字。
        let mut window = self.digits.len();
        let alternatives = if remaining.is_empty() {
            self.spellings.clear();
            alternatives.clear();
            alternatives.push(Vec::new());
            alternatives
        } else {
            let prior = self
                .prior
                .get_or_insert_with(|| SyllablePrior::shipped(table));
            table.spellings_for_into(
                remaining,
                locked_length,
                splits.first().copied(),
                prior,
                &mut self.spellings,
                &mut self.spelling_match_indices,
            );
            self.spellings.retain(|syllable| {
                starts_right(syllable)
                    && (!precise || (2..=remaining.len()).contains(&syllable.len()))
            });
            table.split_paths_with_scratch(
                remaining,
                splits,
                prior,
                QUERY_PATH_LIMIT,
                &mut self.path_scratch,
                &mut alternatives,
            );
            // 整串切不开（多按或按错了一键）时退到错键之前能切成完整音节的最长前缀，见 `typo_prefix`；种子也只接这一段。
            let span = if alternatives.is_empty() {
                let prefix = typo_prefix::append_prefix_paths(
                    table,
                    remaining,
                    splits,
                    prior,
                    &mut alternatives,
                );
                if prefix == 0 {
                    remaining
                } else {
                    window = locked_length + prefix;
                    &remaining[..prefix]
                }
            } else {
                remaining
            };
            alternatives.retain(|path| path.first().is_none_or(|piece| starts_right(piece)));
            // 种子只在用户没锁定拼写、没打切分、没选首字母时用：那些情况下切分已经被用户限定，种子未必守得住这些限定。
            if self.locked.is_empty() && splits.is_empty() && initial.is_none() {
                if !self.sentence_seeds.is_empty() && span.len() >= SEEDED_TRUNCATE_DIGITS {
                    alternatives.truncate(SEEDED_PATH_LIMIT);
                }
                seeded_paths(&mut alternatives, &self.sentence_seeds, span, table, prior);
            }
            // Even an unfinished or invalid tail must still offer the leading syllable for partial selection.
            alternatives.extend(
                self.spellings
                    .iter()
                    .filter(|spelling| grid.syllable_code_len(spelling) <= remaining.len())
                    .map(|spelling| vec![spelling.clone()]),
            );
            alternatives
        };

        let window = &self.digits[..window];
        let coverage = |reading: &str| {
            if precise {
                precise::align(reading, window, &self.locked, &self.splits, |_| {})
                    .map(|aligned| aligned.covered)
            } else {
                grid.matching_code_prefix_len(reading, window)
            }
        };
        let mut locked_key = String::new();
        append_path_key(&mut locked_key, "", &self.locked);
        // 按切分查出的词库行的 `pinyin` 换成它覆盖的那段数字：同样长度的行共用一份，一次刷新上千行只按不同的覆盖长度各申请一次。简拼行和九键双拼的整词行另在下面就地改写自己独占的缓冲区，本来就不申请。
        let mut covered_digits = CoveredDigits::new(&self.digits);
        let mut dictionary = self
            .dictionary
            .get_or_insert_with(|| open_dictionary(&self.paths, dictionary_options.clone()))
            .row_cache_batch();
        let mut queried = (alternatives.len() > SMALL_QUERY_KEY_BATCH)
            .then(|| HashSet::with_capacity(alternatives.len()));
        // 接管已清空的会话候选向量，刷新时复用行容器容量。
        let mut candidates = std::mem::take(&mut self.candidates);
        candidates.clear();
        let mut key = String::with_capacity(locked_key.len() + self.digits.len() * 4 + 1);
        // 各条切分的前缀组彼此大量重复，一次刷新会推入上万行，见 `push_ranked`。
        let mut leading = LeadingMap::default();
        // Only a split the user typed says where a syllable ends; without one, `3` must keep 的 (a completion of d) ahead of the rarer 额 (e).
        let prefer_exact = !self.splits.is_empty();
        // 每个数字都能当一个音节的首字母时也按简拼查（`68` 是 m't：明天、每天）。用户在每个数字之间都打了切分（`6'8`），说的就是简拼，简拼行排在前面；没打切分时数字也可能是完整音节（`68` 是 mu），简拼行排在同样覆盖的音节行之后。
        // 在展开面板里选定了首字母时用户是在逐个拼音节，简拼行不经过 `starts_right` 的首字母过滤，这时不查简拼。
        let initials =
            self.locked.is_empty() && initial.is_none() && initials_apply(remaining.len(), splits);
        let initials_lead = initials && !splits.is_empty();
        // 模糊页已拥有结果；九键双拼的覆盖核对会另建编码，保留原单次核对路径。
        let filter_dominated = !precise
            && self.fuzzy.rules == 0
            && matches!(
                grid,
                KeyGrid::NineKey | KeyGrid::FourteenKey | KeyGrid::EighteenKey
            );
        for (index, path) in alternatives.iter().enumerate() {
            append_path_key(&mut key, &locked_key, path);
            if key.is_empty() || !query_key_is_new(&alternatives, index, &key, queried.as_ref()) {
                continue;
            }
            let full_len = self.locked.len() + path.len();
            let accepts_reading = |candidate: &WordItem, cached: bool| {
                let word = candidate.word.as_str();
                let pinyin = candidate.pinyin.as_str();
                let canonical = candidate.canonical_pinyin.as_str();
                let fuzzy = candidate.fuzzy;
                if self.single_character_only && is_han_phrase(word) {
                    return false;
                }
                let canonical = if canonical.is_empty() {
                    pinyin
                } else {
                    canonical
                };
                // 多出音节的行是越过本条路径的补全，不参与这条读法。
                if reading_syllable_count(canonical) > full_len {
                    return false;
                }
                let matched = if fuzzy { pinyin } else { canonical };
                if !precise && !agrees_with_locked(matched, &locked_key) {
                    return false;
                }
                if let Some(letter) = initial {
                    // 模糊音按实际匹配的拼写核对已选声母。
                    let next = matched
                        .split('\'')
                        .nth(self.locked.len())
                        .and_then(|syllable| syllable.as_bytes().first());
                    if next != Some(&letter) {
                        return false;
                    }
                }
                if cached && filter_dominated {
                    if let Some(best) = leading_rank(&leading, &candidates, word) {
                        let Some(covered) = grid.matching_code_prefix_len(matched, window) else {
                            return false;
                        };
                        // 只查已接纳的前页结果；本页内的同词仍由 `push_ranked` 处理。
                        if best
                            <= rank_key_for_reading(
                                candidate,
                                covered,
                                canonical,
                                prefer_exact,
                                initials_lead,
                                grid,
                            )
                        {
                            return false;
                        }
                    }
                }
                true
            };
            let mut rows = dictionary.query_filtered_rows(&key, &key, self.fuzzy, accepts_reading);
            if precise {
                precise::append_long_tail_completions(&dictionary, &key, &mut rows);
            }
            for mut candidate in rows {
                let canonical = take_candidate_canonical_pinyin(&mut candidate);
                let matched = if candidate.fuzzy {
                    candidate.pinyin.as_str()
                } else {
                    canonical.as_str()
                };
                // 组码覆盖只算一次；九键双拼的既有实现会申请临时编码。
                let Some(covered) = coverage(matched) else {
                    continue;
                };
                // 词库行与缓存共享，整段换新比在共享的那份上清空再写少一次复制。
                candidate.pinyin = covered_digits.prefix(covered);
                candidate.canonical_pinyin = canonical;
                if precise {
                    candidates.push(candidate);
                } else {
                    push_ranked(
                        &mut candidates,
                        &mut leading,
                        candidate,
                        prefer_exact,
                        initials_lead,
                        grid,
                    );
                }
            }
            if let Some(seen) = queried.as_mut() {
                seen.insert(key.clone());
            }
        }
        // 九键双拼一个两位编码对应五六个音节，三个音节以上时，按音节频度留下的切分（每个位置 `PATH_LIMIT` 条）常常没有词的那一条：`22942288` 有一千多种读法，百依百顺 的 bai'yi'bai'shun 排不进去。词可以不靠切分找：按每个音节的声母那一位（第 1、3、5… 位）查简拼，只留编码正好以这串数字开头、音节数也对得上的词。全拼九宫格一个音节的码长不定，没有这一步。
        if let Some(table) = grid.shuangpin_table() {
            let codes = (self.locked.is_empty()
                && initial.is_none()
                && splits.is_empty()
                && !self.single_character_only)
                .then(|| shuangpin_word_codes(grid, remaining))
                .flatten();
            if let Some(codes) = codes {
                for mut candidate in
                    dictionary.query_jianpin_codes_per_table(&codes, SHUANGPIN_WORD_SCAN_LIMIT)
                {
                    if !shuangpin_word_spells(table, &candidate.canonical_pinyin, remaining) {
                        continue;
                    }
                    candidate.pinyin.clear();
                    candidate.pinyin.push_str(&self.digits);
                    push_ranked(
                        &mut candidates,
                        &mut leading,
                        candidate,
                        prefer_exact,
                        initials_lead,
                        grid,
                    );
                }
            }
        }
        let mut boost = None;
        if let Some(codes) = initials
            .then(|| initials_codes(grid, remaining, INITIALS_CODE_LIMIT))
            .flatten()
        {
            // 用户用过的词（个人上下文模型里有计数，26 键选的也算）不能被按权重的截断截掉（#6185）：模型有记录时多扫一些行，用过的先留下。学习或个人上下文关掉时不读个人数据，与 26 键的 `personal_context_applies` 相同。
            let personal =
                self.learning && self.personal_context && !dictionary.personal_model().is_empty();
            // 九键双拼的简拼按首字母查出来的行还要逐个核对声母所在的键：`z` 同时查出 z 和 zh 开头的词，而它们常在不同的键上。核对会筛掉一部分，所以先多取一些行，核对之后再截。
            let shuangpin = match grid {
                KeyGrid::NineKeyShuangpin(table)
                | KeyGrid::FourteenKeyShuangpin(table)
                | KeyGrid::EighteenKeyShuangpin(table) => Some(table),
                _ => None,
            };
            let mut rows = if personal {
                dictionary.query_jianpin_codes_per_table(&codes, INITIALS_SCAN_LIMIT)
            } else if shuangpin.is_some() {
                dictionary.query_jianpin_codes(&codes, INITIALS_SCAN_LIMIT)
            } else {
                dictionary.query_jianpin_codes(&codes, INITIALS_ROW_LIMIT)
            };
            if let Some(table) = shuangpin {
                rows.retain(|row| table.spells_initials(&row.canonical_pinyin, remaining));
                if !personal {
                    rows.truncate(INITIALS_ROW_LIMIT);
                }
            }
            let mut used = HashMap::new();
            if personal {
                // 一次查询只取一次读锁，不按行各取一次。
                let model = dictionary.personal_model();
                for row in &rows {
                    let count = model.word_count(&row.word);
                    if count > 0 {
                        used.insert(row.word.clone(), count);
                    }
                }
                drop(model);
                if rows.len() > INITIALS_ROW_LIMIT {
                    // 稳定排序：用过的词在前，两边各自仍按权重。
                    rows.sort_by_key(|row| !used.contains_key(&row.word));
                    rows.truncate(INITIALS_ROW_LIMIT);
                }
            }
            // 排位沿用调频设置：调频关掉时用过的词只保证查得到，不往前挪。
            if self.frequency.mode != FrequencyAdjustmentMode::Disabled && !used.is_empty() {
                boost = Some(InitialsBoost {
                    used,
                    frequency: self.frequency,
                });
            }
            for mut candidate in rows {
                // 没有锁定的拼音时 `remaining` 就是全部数字，简拼行一个数字一个音节，吃掉全部数字。
                candidate.pinyin.clear();
                candidate.pinyin.push_str(&self.digits);
                if precise {
                    candidates.push(candidate);
                } else {
                    push_ranked(
                        &mut candidates,
                        &mut leading,
                        candidate,
                        prefer_exact,
                        initials_lead,
                        grid,
                    );
                }
            }
        }
        if let Some(direct) = &self.direct {
            if direct_marker {
                candidates.clear();
                leading.clear();
            }
            let input = grid_direct::GridDirectInput::new(
                table,
                &self.digits,
                &self.locked,
                &self.splits,
                initial,
            );
            for candidate in direct.candidates(&mut dictionary, grid, input) {
                if !self.single_character_only || !is_han_phrase(&candidate.word) {
                    push_ranked(
                        &mut candidates,
                        &mut leading,
                        candidate,
                        prefer_exact,
                        initials_lead,
                        grid,
                    );
                }
            }
        }
        drop(dictionary);
        let filtering = self.single_character || !self.strokes.is_empty();
        if filtering {
            let strokes = (!self.strokes.is_empty()).then_some(&self.stroke_texts);
            candidates.retain(|item| passes_filter(&item.word, self.single_character, strokes));
        }
        // 网格辅助码要在整张已查到的列表上筛，先不截断。
        let constrained = self.grid_helpcode_constrains();
        if precise {
            self.order_precise_candidates(&mut candidates, initials_lead);
            candidates.truncate(CANDIDATE_LIMIT);
        } else if constrained {
            order_candidates(
                &mut candidates,
                prefer_exact,
                initials_lead,
                boost.as_ref(),
                grid,
            );
        } else {
            rank_candidates(
                &mut candidates,
                prefer_exact,
                initials_lead,
                boost.as_ref(),
                grid,
            );
        }
        self.rerank_sentences(&mut candidates);
        if precise && self.sentence_association.neural_keyboard {
            self.restore_precise_groups(&mut candidates);
        }
        if constrained {
            self.settle_grid_helpcode(candidates, alternatives);
            return;
        }
        // 粗俗词和轻度粗口不进歧义码的首屏（`offensive_placement`）。在插入英文、表情和固定位置之前挪：英文行坐的是首选之后的位置，挪动不能把它推上首选；用户固定的位置照旧生效。
        let vulgar = self.offensive_words();
        keep_off_first_page(&mut candidates, self.first_page_rows.get(), |item| {
            grid_demotion(item, &vulgar)
        });
        let mut seeds = std::mem::take(&mut self.seed_buffer);
        next_seeds(
            grid,
            &candidates,
            &self.digits,
            &mut self.sentence_seeds,
            &mut seeds,
        );
        self.seed_buffer = std::mem::replace(&mut self.sentence_seeds, seeds);
        // emoji、颜文字和符号按拼音查，读法的先后要参照排好的拼音候选，所以在插入英文行之前查；插入在英文行之后，它们也可以接在英文词后面。单字、笔画筛选针对的是汉字，筛选时不混入。
        let (emoji, kaomoji, symbols) = if filtering {
            (Vec::new(), Vec::new(), Vec::new())
        } else {
            self.expressive_candidates(&alternatives, &candidates)
        };

        // 没有任何拼音读法时（77 拼不出音节），列表本来是空的，混输开关和最短前缀保护的「拼音列表的可读性」无从谈起；这时照样给英文九键词，否则 QQ 这类词只能切到全键盘去打。
        let unanswered = candidates.is_empty();
        // 首字母和筛选都只针对拼音读法，英文词一概不列。
        let english = if initial.is_some() || filtering {
            Vec::new()
        } else {
            self.english_candidates(unanswered)
        };
        if !english.is_empty() {
            let journal = self.paths.user(assets::USER_JOURNAL);
            seat_nine_key_english(
                &mut candidates,
                english,
                self.digits.len(),
                &journal,
                self.english_options.first_page_count,
                self.first_page_rows.get(),
            );
        }
        let mut candidates = insert_expressive_rows(candidates, emoji, kaomoji, symbols);
        // 选了首字母或在筛选时用户是在逐字拼，不加日期时间行。
        if let Some(clock) = self
            .inline_date_time
            .as_ref()
            .filter(|_| self.mixed_candidates_enabled && initial.is_none() && !filtering)
        {
            let digits = self.digits.as_str();
            if let Some((_keyword, anchor, kind)) =
                inline_date_time_keyword(|keyword| keyword_spells_digits(grid, keyword, digits))
            {
                // 九键不给「📅日期」入口：换页交互只在 26 键会话实现。
                insert_inline_date_time(&mut candidates, anchor, kind, digits, || clock(), None);
            }
        }
        let journal = self.paths.user(assets::USER_JOURNAL);
        let position_context = format!("nine-key:{}:{locked_key}", self.digits);
        positions::apply_fixed_positions(
            &journal,
            &position_context,
            &mut candidates,
            false,
            None,
            false,
        );
        keep_expressive_rows_off_the_lead(&mut candidates);
        evict_after_positions(&mut candidates, self.first_page_rows.get(), |item| {
            grid_demotion(item, &vulgar)
        });
        // 混入行、固定位置都排好之后才折算，只在首页的拼音词典行之间调序：英文、固定位置这些行坐着原来的位置，首页由哪些行组成与不折算时相同。句子种子和 emoji 查读法用的也是折算前的顺序。
        self.completions_discounted = !precise
            && !prefer_exact
            && discount_completions_on_first_page(
                &mut candidates,
                self.first_page_rows.get(),
                locked_syllables(&locked_key),
                grid,
            );
        // One digit is predictive; after that, keep a likely reading visible
        // only once its digits are complete. An unfinished longer syllable
        // must not hide readings already spelled in full.
        if let Some(front) = candidates.first() {
            let offset = if locked_key.is_empty() {
                0
            } else {
                locked_key.len() + 1
            };
            if let Some(rest) = front.canonical_pinyin.get(offset..) {
                let preferred = rest.split('\'').next().unwrap_or_default();
                if unlocked_digit_count < 2 || preferred.len() <= unlocked_digit_count {
                    if let Some(found) = self.spellings.iter().position(|s| s == preferred) {
                        self.spellings[..=found].rotate_right(1);
                    }
                }
            }
        }
        let mut reading = std::mem::take(&mut self.reading);
        self.write_reading(candidates.first(), &mut reading);
        self.reading = reading;
        if !precise {
            mark_contests(
                &candidates,
                self.digits.len(),
                self.first_page_rows.get(),
                grid,
                |word, kind| {
                    manually_pinned(&journal, &position_context, locked_key.len(), word, kind)
                },
                &mut self.contests,
            );
        }
        self.candidates = candidates;
        self.path_buffer = alternatives;
        let remaining = remaining_digits(&self.digits, locked_length);
        if remaining.is_empty() {
            // 数字全部锁定时，左列还是最后一次锁定时的选项，可以换选。
            if let Some(Some(undo)) = self.lock_undo.last() {
                self.spellings = undo.choices.clone();
            }
        } else {
            self.append_key_choices(locked_length);
        }
    }

    /// `neural_keyboard` 打开时用键盘模型给整句重排，与 26 键一样多出一行模型挑的整句（`NeuralKeyboard`），排在词网格最好的整句之后（`lattice::merge::reranked_block`）。26 键在词库里对一串音节的几个最好整句重排；九键每次按键有几十条切分，各重排一次太贵，所以这里取各条切分解出的整句里排在最前的 `MAX_RERANK_PATHS` 条（已经按 `comparable_weight` 跨切分比较过，它也是交给模型的词网格分），统一重排一次。
    fn rerank_sentences(&mut self, candidates: &mut Vec<WordItem>) {
        if !self.sentence_association.neural_keyboard {
            return;
        }
        let paths = &self.paths;
        let keyboard = self.keyboard.get_or_insert_with(|| {
            shared_sentence_model(&paths.resource(assets::NEURAL_MODEL_KEYBOARD))
                .map(|model| NeuralReranker::new(CandidateSource::NeuralKeyboard, model))
        });
        let ranked: &[String] = if let Some(keyboard) = keyboard.as_mut() {
            let (scored, scored_len) = collect_lattice_sentences(candidates);
            let scored = &scored[..scored_len];
            let context = &self.rescoring_context;
            let ranked = if let Some(index) = self
                .rerank_cache
                .iter()
                .position(|entry| rerank_cache_matches(entry, context, scored))
            {
                // 缓存命中直接借用已拥有的顺序；不再复制签名或排名字符串。
                self.rerank_cache[index].ranked.as_slice()
            } else {
                // 缓存未命中时才拥有签名；命中路径只借用当前候选行比较。
                let signature: Vec<(String, i64)> = scored
                    .iter()
                    .flatten()
                    .map(|item| (item.word.to_string(), comparable_weight(item)))
                    .collect();
                let mut sentences: Vec<SentencePath> = scored
                    .iter()
                    .flatten()
                    .map(|item| SentencePath {
                        sentence: item.word.to_string(),
                        // 重排器只读取词面和静态分；规范读法和词段不会参与模型评分，
                        // 也不会在重排后回到候选行，因此不必为临时路径复制它们。
                        key: String::new(),
                        log_prob: comparable_weight(item) as f64 / 1000.0,
                        words: Vec::new(),
                        typo_edges: 0,
                    })
                    .collect();
                let ranked = if keyboard.rerank(&mut sentences, context) {
                    sentences.into_iter().map(|path| path.sentence).collect()
                } else {
                    Vec::new()
                };
                if self.rerank_cache.len() >= RERANK_CACHE_ENTRIES {
                    self.rerank_cache.remove(0);
                }
                self.rerank_cache.push(RerankEntry {
                    context: context.clone(),
                    sentences: signature,
                    ranked,
                });
                self.rerank_cache.last().unwrap().ranked.as_slice()
            };
            ranked
        } else {
            &[]
        };
        place_keyboard_pick(
            candidates,
            ranked,
            self.sentence_association.show_next_on_duplicate,
            self.sentence_association.word_lattice,
        );
    }

    /// 按数字串可能的读法查要混入的 emoji、颜文字和符号，开关都关、数字不足 `MIXED_EXPRESSIVE_MINIMUM_INPUT` 个时不查。符号要读法与名称的全拼完全相等（`query_symbol_readings`），不认首字母。
    ///
    /// 读法是锁定的拼写加上一条拼满其余数字的切分路径（`alternatives` 已经按切分和左列选的首字母筛过），只保留各个字母；只拼了开头一个音节、供部分选择用的路径不算，它对应的不是整串数字。读法按支持它的拼音候选在列表里的位置排先后（候选的全拼以这个读法开头），没有候选支持的按路径原来的先后排在后面，只查前 `EXPRESSIVE_READING_LIMIT` 种。命中的编码还要能在已确定的音节边界（锁定拼写的结尾、用户打的切分）处切成完整音节，见 `splits_into_syllables_at`。
    fn expressive_candidates(
        &self,
        alternatives: &[Path],
        candidates: &[WordItem],
    ) -> (Vec<ExpressiveRow>, Vec<ExpressiveRow>, Vec<SymbolRow>) {
        let enabled = self.mixed_candidates_enabled
            && (self.expressive.emoji_candidates
                || self.expressive.kaomoji_candidates
                || self.expressive.symbol_candidates);
        if !enabled || self.digits.len() < MIXED_EXPRESSIVE_MINIMUM_INPUT {
            return (Vec::new(), Vec::new(), Vec::new());
        }
        let mut boundaries: Vec<usize> = self
            .locked
            .iter()
            .scan(0, |end, spelling| {
                *end += self.grid.syllable_code_len(spelling);
                Some(*end)
            })
            .chain(self.splits.iter().copied())
            .collect();
        boundaries.sort_unstable();
        boundaries.dedup();
        // 边界是数字位置，读法是字母：按字母归组的键盘一个数字一个字母，所有读法共用一组边界；九键双拼的边界落在每条读法的不同字母位置上，按读法换算，边界相同的读法一起查。
        let mut groups: Vec<(Vec<usize>, Vec<String>)> = Vec::new();
        for (reading, letters) in self.expressive_readings(alternatives, &boundaries, candidates) {
            match groups
                .iter_mut()
                .find(|(known, _)| known.as_slice() == letters.as_ref())
            {
                Some((_, readings)) => readings.push(reading),
                None => groups.push((letters.into_owned(), vec![reading])),
            }
        }
        let others = (self.expressive.emoji_candidates || self.expressive.kaomoji_candidates)
            .then(|| self.paths.resource(assets::OTHER_DICTIONARY));
        let mut emoji = Vec::new();
        let mut kaomoji = Vec::new();
        let mut symbols: Vec<SymbolRow> = Vec::new();
        for (letters, readings) in &groups {
            let accept = |key: &str| splits_into_syllables_at(key, letters);
            // 与 26 键相同，资源打不开或查询失败时只是没有这些行，不报诊断。
            if self.expressive.emoji_candidates {
                if let Some(others) = others.as_deref() {
                    append_unique_rows(&mut emoji, query_emoji_readings(readings, others, &accept));
                }
            }
            if self.expressive.kaomoji_candidates {
                if let Some(others) = others.as_deref() {
                    append_unique_rows(
                        &mut kaomoji,
                        query_kaomoji_readings(readings, others, &accept),
                    );
                }
            }
            if self.expressive.symbol_candidates {
                for row in query_symbol_readings(readings, &accept) {
                    if symbols.len() < MIXED_SYMBOL_LIMIT
                        && !symbols.iter().any(|known| known.item.word == row.item.word)
                    {
                        symbols.push(row);
                    }
                }
            }
        }
        // 选中后吃掉全部数字，与覆盖整串数字的拼音候选一样结束组字。
        for item in emoji
            .iter_mut()
            .chain(kaomoji.iter_mut())
            .map(|row| &mut row.item)
            .chain(symbols.iter_mut().map(|row| &mut row.item))
        {
            item.pinyin = SharedString::from(&self.digits);
        }
        (emoji, kaomoji, symbols)
    }

    /// 见 `expressive_candidates`。每种读法带着 `boundaries`（数字位置）在它里面的字母位置。
    fn expressive_readings<'a>(
        &self,
        alternatives: &[Path],
        boundaries: &'a [usize],
        candidates: &[WordItem],
    ) -> Vec<(String, Cow<'a, [usize]>)> {
        let mut readings: Vec<(String, usize)> = Vec::new();
        for (path_index, path) in alternatives.iter().enumerate() {
            if !self.reading_fits(path) {
                continue;
            }
            let mut reading = String::with_capacity(self.digits.len());
            for spelling in &self.locked {
                reading.push_str(spelling);
            }
            path.iter().for_each(|piece| reading.push_str(piece));
            if !readings.iter().any(|(known, _)| *known == reading) {
                readings.push((reading, path_index));
            }
        }
        let support = |reading: &String| {
            candidates
                .iter()
                .position(|item| {
                    !item.fuzzy
                        && item.pinyin.len() == self.digits.len()
                        && letters_start_with(&item.canonical_pinyin, reading)
                })
                .unwrap_or(usize::MAX)
        };
        // 稳定排序：同样的支持位置保留路径原来的先后。
        readings.sort_by_cached_key(|(reading, _)| support(reading));
        readings.truncate(EXPRESSIVE_READING_LIMIT);
        readings
            .into_iter()
            .filter_map(|(reading, path_index)| {
                self.reading_boundaries(&alternatives[path_index], boundaries)
                    .map(|letters| (reading, letters))
            })
            .collect()
    }

    /// 只验证切分路径是否拼满输入，延后双拼边界向量的物化，避免为排序后丢弃的读法分配存储。
    fn reading_fits(&self, path: &Path) -> bool {
        let remaining = remaining_digits(&self.digits, self.locked_length());
        let Some(table) = self.grid.shuangpin_table() else {
            return path.iter().map(String::len).sum::<usize>() == remaining.len();
        };
        let mut offset = 0;
        for piece in path {
            let Some(length) = table.piece_code_len(piece, &remaining[offset..]) else {
                return false;
            };
            offset += length;
        }
        offset == remaining.len()
    }

    /// 切分路径正好拼满未锁定的数字时，`boundaries`（数字位置，含锁定拼写的结尾）在「锁定拼写加这条路径」的字母里落在哪些位置；没拼满（只拼了开头一个音节、供部分选择用的路径）时为 `None`。按字母归组的键盘一个数字一个字母，位置不变。
    fn reading_boundaries<'a>(
        &self,
        path: &Path,
        boundaries: &'a [usize],
    ) -> Option<Cow<'a, [usize]>> {
        let remaining = remaining_digits(&self.digits, self.locked_length());
        let Some(table) = self.grid.shuangpin_table() else {
            return (path.iter().map(String::len).sum::<usize>() == remaining.len())
                .then_some(Cow::Borrowed(boundaries));
        };
        // 边界按数字位置升序；走到每个音节末尾时直接记录对应的字母位置。
        let mut letters_at_boundaries = Vec::with_capacity(boundaries.len());
        let mut next_boundary = 0;
        let (mut digit, mut letter) = (0, 0);
        for spelling in &self.locked {
            digit += self.grid.syllable_code_len(spelling);
            letter += spelling.len();
            while next_boundary < boundaries.len() && boundaries[next_boundary] <= digit {
                if boundaries[next_boundary] == digit {
                    letters_at_boundaries.push(letter);
                }
                next_boundary += 1;
            }
        }
        let mut offset = 0;
        for piece in path {
            let length = table.piece_code_len(piece, &remaining[offset..])?;
            offset += length;
            digit += length;
            letter += piece.len();
            while next_boundary < boundaries.len() && boundaries[next_boundary] <= digit {
                if boundaries[next_boundary] == digit {
                    letters_at_boundaries.push(letter);
                }
                next_boundary += 1;
            }
        }
        (offset == remaining.len()).then_some(Cow::Owned(letters_at_boundaries))
    }

    /// 左列末尾的按键选项：下一个数字键上能起头一个音节的字母（大写，和同形的音节 `o`、`a`、`e` 区分开），再是这个数字本身。数字只在没有锁定时给：前面锁定的音节还没上屏。
    fn append_key_choices(&mut self, locked_length: usize) {
        let remaining = remaining_digits(&self.digits, locked_length);
        let Some(&digit) = remaining.as_bytes().first() else {
            return;
        };
        let table = self.grid.spelling_table();
        let letters = self.grid.letters(digit);
        let raw_key = digit.is_ascii_digit()
            && !self.precise()
            && self.locked.is_empty()
            && self.grid.offers_raw_key();
        self.spellings.reserve(letters.len() + usize::from(raw_key));
        for letter in letters
            .bytes()
            .filter(|&letter| table.starts_syllable(letter))
        {
            self.spellings
                .push(char::from(letter.to_ascii_uppercase()).to_string());
        }
        if raw_key {
            self.spellings.push(char::from(digit).to_string());
        }
    }

    #[cfg(test)]
    fn key_choices(&self, remaining: &str) -> Vec<String> {
        let Some(&digit) = remaining.as_bytes().first() else {
            return Vec::new();
        };
        let table = self.grid.spelling_table();
        let mut choices: Vec<String> = self
            .grid
            .letters(digit)
            .bytes()
            .filter(|&letter| table.starts_syllable(letter))
            .map(|letter| char::from(letter.to_ascii_uppercase()).to_string())
            .collect();
        if digit.is_ascii_digit() && self.locked.is_empty() && self.grid.offers_raw_key() {
            choices.push(char::from(digit).to_string());
        }
        choices
    }

    /// 按单字和笔画筛选候选，作用到组字结束。笔画是 `hspnz` 组成的笔顺前缀，空表示不按笔画筛选；比较的是候选的第一个字。笔画字典打不开时报 `LANGUAGE_DICTIONARY_UNAVAILABLE`，筛选保持原样。英文九键和没有组字时不处理。
    pub fn set_filter(&mut self, single_character: bool, strokes: &str) -> KeyResult {
        if !self.active() || self.english_only || !self.pinyin {
            return KeyResult::unhandled();
        }
        if strokes.len() > stroke::MAX_STROKES || !strokes.bytes().all(stroke::is_stroke) {
            return KeyResult::unhandled();
        }
        if !strokes.is_empty() && strokes != self.strokes {
            let Some(texts) = self.stroke_texts_for(strokes) else {
                return KeyResult::handled().with_diagnostic(Some(
                    diagnostics::LANGUAGE_DICTIONARY_UNAVAILABLE.to_string(),
                ));
            };
            self.stroke_texts = texts;
        }
        if strokes.is_empty() {
            self.stroke_texts.clear();
        } else {
            // 笔画和网格辅助码不同时筛。
            self.helpcode = None;
        }
        self.single_character = single_character;
        self.strokes = strokes.to_string();
        self.refresh();
        KeyResult::handled()
    }

    fn stroke_texts_for(&mut self, strokes: &str) -> Option<HashSet<char>> {
        if self.stroke.is_none() {
            self.stroke = language_dictionary::open_read_only(&self.stroke_dictionary).ok();
        }
        let texts = self.stroke.as_ref()?.texts_with_key_prefix(strokes).ok()?;
        Some(
            texts
                .iter()
                .filter_map(|text| {
                    let mut characters = text.chars();
                    let first = characters.next()?;
                    characters.next().is_none().then_some(first)
                })
                .collect(),
        )
    }

    /// 读音行（`lenient_reading` 的 `write_reading`）：首行的拼音截到它覆盖的那几个键，后面接上没覆盖的那段按音节频度切出的拼音，例如 `94'26` 上的 西安 是 `xi'an`，`942` 上的 遗产 是 `yi'c`；尾段切不成音节时，全拼网格上切不开的那一键单独成段、显示这个键上的一个字母（`6442677` 是 `ni'hao's's`），双拼网格仍是原样的键码和切分。首行不是从拼音读出来的（英文词、emoji、日期时间行）、是模糊音行或者没有首行时，全拼九键上是已按的键切出的拼写（首行是英文词时是这个词覆盖已打键数的小写字母），其他网格为空；14 键的首行是英文词时是这个词覆盖已打键数的那段小写字母，一键一个字母，没有歧义。
    #[cfg(test)]
    fn reading_for(&self, front: Option<&WordItem>) -> String {
        let mut reading = String::new();
        self.write_reading(front, &mut reading);
        reading
    }

    /// 按首行写读音：首行给不出读音时 `reading` 为空，全拼九键上由 `write_reading` 接着兜底。
    fn write_front_reading(&self, front: Option<&WordItem>, reading: &mut String) {
        reading.clear();
        let Some(front) = front else {
            return;
        };
        // A fuzzy row was matched through another spelling (知 under `94` as zi), so its canonical letters do not line up one per typed digit.
        if front.fuzzy {
            return;
        }
        if front.source == CandidateSource::EnglishDictionary
            && matches!(self.grid, KeyGrid::FourteenKey | KeyGrid::EighteenKey)
        {
            // 英文行的 `pinyin` 是小写的查询键（完整组码查询保证全是字母）；九键的英文读音取词本身逐位核对，见 `lenient_reading`。
            let typed = front.pinyin.len().min(self.digits.len());
            for byte in front.pinyin[..typed].bytes() {
                reading.push(char::from(byte.to_ascii_lowercase()));
            }
            return;
        }
        // 只有从拼音读出来的行（词库行、整句）才有可显示的读音：按来源正向判定，不看 `pinyin` 的字节形状，因为 14 键的组码和英文词一样都是小写字母。
        if front.canonical_pinyin.is_empty() || !reads_pinyin(front.source) {
            return;
        }
        // 简拼行一个数字一个音节，读音行显示每个音节的首字母（`m't`），而不是全拼的前几个字母（`me`）。
        if is_initials_row(front) {
            let mut first = true;
            for syllable in front.canonical_pinyin.split('\'') {
                let Some(letter) = syllable.get(..1) else {
                    continue;
                };
                if !first {
                    reading.push('\'');
                }
                reading.push_str(letter);
                first = false;
            }
            return;
        }
        let covered = front.pinyin.len();
        if self.precise() {
            if !self.write_precise_reading(front, reading) {
                return;
            }
        } else if let Some(table) = self.grid.shuangpin_table() {
            // 一个音节两位；只覆盖了一位的那个音节显示它的声母（零声母音节显示首字母）：`8146` 上没打完的 中国 是 `zhong'g`。
            let mut digits = covered;
            for syllable in front.canonical_pinyin.split('\'') {
                if digits == 0 {
                    break;
                }
                if !reading.is_empty() {
                    reading.push('\'');
                }
                if digits >= 2 {
                    reading.push_str(syllable);
                    digits -= 2;
                } else {
                    reading.push_str(table.initial_part(syllable));
                    digits = 0;
                }
            }
        } else {
            let mut letters = 0;
            for character in front.canonical_pinyin.chars() {
                if letters == covered {
                    break;
                }
                if character.is_ascii_lowercase() {
                    letters += 1;
                }
                reading.push(character);
            }
        }
        let trimmed_len = reading.trim_end_matches('\'').len();
        reading.truncate(trimmed_len);
        if reading.is_empty() {
            return;
        }
        let mut start = covered.min(self.digits.len());
        if start < self.digits.len() {
            reading.push('\'');
            if self.write_tail_spelling(start, reading) {
                return;
            }
            if self.write_lenient_tail(start, reading) {
                return;
            }
            for &split in &self.splits {
                if split > start && split < self.digits.len() {
                    reading.push_str(&self.digits[start..split]);
                    reading.push('\'');
                    start = split;
                }
            }
            reading.push_str(&self.digits[start..]);
        }
    }

    /// 首行没覆盖的尾段写成最可能的那条音节切分（与左列、切分路径同一份音节频度，音节少的在前），而不是原样的键码：整句关掉时首行常常只是前面一段的词，`今天你` 后面的 `926` 显示成 `yao`，不再把数字写进读音行和输入框（#10603）。用户打的切分照样守住；尾段切不成音节（`77`、切分处不能断开）时返回 `false`，调用方在全拼网格上改用容错切分（`write_lenient_tail`，切不开的那一键单独成段），双拼网格按原样写键码。
    fn write_tail_spelling(&self, start: usize, reading: &mut String) -> bool {
        let Some(prior) = self.prior.as_ref() else {
            return false;
        };
        let tail = &self.digits[start..];
        let mut splits = [0usize; DIGIT_LIMIT];
        let mut split_count = 0;
        for &split in &self.splits {
            if split > start && split < self.digits.len() {
                splits[split_count] = split - start;
                split_count += 1;
            }
        }
        let paths =
            self.grid
                .spelling_table()
                .split_paths_limited(tail, &splits[..split_count], prior, 1);
        let Some(path) = paths.first() else {
            return false;
        };
        for (index, syllable) in path.iter().enumerate() {
            if index != 0 {
                reading.push('\'');
            }
            reading.push_str(syllable);
        }
        true
    }

    /// 全拼词库的粗俗词表（复制一个 `Arc`），候选排位用，和拼整句同一张；词典还没打开时是内嵌表。
    fn offensive_words(&self) -> OffensiveWords {
        self.dictionary
            .as_ref()
            .map(|dictionary| dictionary.offensive_words().clone())
            .unwrap_or_default()
    }

    /// `unanswered`：拼音一行候选都没有，英文词就是整个答案，和英文模式一样不受混输开关和最短前缀限制；锁定了拼音时仍不给。
    fn english_candidates(&mut self, unanswered: bool) -> Vec<WordItem> {
        // 九键双拼的数字不是字母的分组，拼不出英文词。
        if !self.grid.spells_english() {
            return Vec::new();
        }
        // In English-only mode the words are the whole answer, so neither the mixed-candidate setting nor the prefix length that keeps a mixed list readable applies: one digit already narrows the alphabet enough (NK:169-178).
        if self.english_only {
            if self.digits.is_empty() {
                return Vec::new();
            }
        } else if unanswered {
            if self.digits.is_empty() || !self.locked.is_empty() {
                return Vec::new();
            }
        } else if !self.mixed_candidates_enabled
            || !self.english_options.mixed_candidates
            || !self.locked.is_empty()
            || self.digits.len() < self.english_options.minimum_prefix
        {
            return Vec::new();
        }
        let grid = self.grid;
        if self.open_english().is_none() {
            return Vec::new();
        }
        let Some(english) = self.english.as_ref() else {
            return Vec::new();
        };
        let digits = self.digits.as_str();
        self.english_pattern.clear();
        for digit in digits.bytes() {
            let letters = grid.letters(digit);
            if letters.is_empty() {
                return Vec::new();
            }
            self.english_pattern.push('[');
            self.english_pattern.push_str(letters);
            for letter in letters.bytes() {
                self.english_pattern
                    .push(char::from(letter.to_ascii_uppercase()));
            }
            self.english_pattern.push(']');
        }
        self.english_pattern.push('*');
        let depth = letter_prefix_depth(grid, digits, ENGLISH_PREFIX_BUDGET);
        let reusable = self.english_rows.as_mut().filter(|cache| {
            cache.grid == grid && cache.depth == depth && digits.starts_with(&cache.digits)
        });
        match reusable {
            Some(cache) => {
                if let Some(rows) = &mut cache.rows {
                    let from = cache.digits.len();
                    for prefix_rows in rows.iter_mut() {
                        prefix_rows.retain(|row| word_spells_from(grid, &row.word, digits, from));
                    }
                } else {
                    // 前缀组第二次出现时才取全部行：九键前三位每打一位前缀组都变，取了也用不上。
                    cache.rows = letter_prefixes(grid, digits, ENGLISH_PREFIX_BUDGET)
                        .iter()
                        .map(|prefix| {
                            english.keypad_prefix_rows(
                                prefix,
                                &self.english_pattern,
                                ENGLISH_CACHED_PREFIX_ROWS,
                            )
                        })
                        .collect();
                }
                cache.digits.clear();
                cache.digits.push_str(digits);
            }
            None => {
                let cache = self.english_rows.get_or_insert_with(|| EnglishKeypadCache {
                    grid,
                    depth,
                    digits: String::new(),
                    rows: None,
                });
                cache.grid = grid;
                cache.depth = depth;
                cache.rows = None;
                cache.digits.clear();
                cache.digits.push_str(digits);
            }
        }
        let mut words = Vec::new();
        if let Some(rows) = self
            .english_rows
            .as_ref()
            .and_then(|cache| cache.rows.as_ref())
        {
            let capacity = rows.len().saturating_mul(ENGLISH_LIMIT);
            for prefix_rows in rows {
                append_keypad_ranked(
                    prefix_rows,
                    digits.len(),
                    ENGLISH_LIMIT,
                    &mut words,
                    capacity,
                );
            }
        } else {
            let prefixes = letter_prefixes(grid, digits, ENGLISH_PREFIX_BUDGET);
            let capacity = prefixes.len().saturating_mul(ENGLISH_LIMIT);
            for prefix in prefixes {
                english.append_keypad_prefix(
                    &prefix,
                    &self.english_pattern,
                    digits.len(),
                    ENGLISH_LIMIT,
                    &mut words,
                    capacity,
                );
            }
        }
        deduplicate_english_words(&mut words);
        rank_english(&mut words, digits.len());
        words
    }

    /// `msime-english.db` is optional; a missing file means no English rows and is looked for again on the next refresh (NK:179-186).
    fn open_english(&mut self) -> Option<&EnglishDictionary> {
        if self.english.is_none() {
            let path = self.paths.dictionary(assets::ENGLISH_DICTIONARY);
            if !path.exists() {
                return None;
            }
            self.english = Some(EnglishDictionary::open(&path, None, None));
        }
        self.english.as_ref()
    }

    fn locked_length(&self) -> usize {
        self.locked
            .iter()
            .map(|spelling| self.grid.syllable_code_len(spelling))
            .sum()
    }

    /// Drop the digits a selection consumed and every locked syllable they fully cover (NK:355-361). An English row's `pinyin` is the word, which can be longer than what was typed.
    fn consume(&mut self, count: usize) {
        let count = count.min(self.digits.len());
        self.digits.drain(..count);
        // 选词学习可能刚改了英文权重。
        self.english_rows = None;
        // 与全拼键盘相同（`session/commit.rs` 的 `commit`）：选中一行后光标回到末尾。改完中间的数字选掉前一个词，接着打的是下一个词，应接在剩下的数字后面，而不是插在它们中间。
        self.caret = None;
        self.splits.retain_mut(|split| {
            if *split > count {
                *split -= count;
                true
            } else {
                false
            }
        });
        let mut consumed = count;
        while let Some(front) = self.locked.first() {
            let length = self.grid.syllable_code_len(front);
            if consumed < length {
                break;
            }
            consumed -= length;
            self.locked.remove(0);
            if !self.lock_undo.is_empty() {
                self.lock_undo.remove(0);
            }
        }
        // 剩下的锁定记着的是上屏前的数字位置。
        self.lock_undo.iter_mut().for_each(|undo| *undo = None);
        self.initial = None;
    }

    fn ranking_context(&self) -> String {
        format!("nine-key:{}:{}", self.digits, self.locked.join("'"))
    }

    /// 网格辅助码筛选时不置顶、删除或固定位置：筛过的列表不是这个上下文的普通列表。
    fn editable(&self, index: usize) -> bool {
        !self.grid_helpcode_constrains()
            && self.candidates.get(index).is_some_and(|item| {
                !item.canonical_pinyin.is_empty() && item.source.is_dictionary()
            })
    }

    /// Learning and explicit management use canonical dictionary keys, never digit strings.
    fn adjust_frequency(&mut self, index: usize, force_top: bool) -> Option<String> {
        let item = &self.candidates[index];
        let main_db = self.paths.dictionary(assets::MAIN_DICTIONARY);
        let user_db = self.paths.user(assets::USER_JOURNAL);
        let context = self.ranking_context();
        let request = RankingRequest {
            main_db: &main_db,
            user_db: &user_db,
            context_key: &context,
            ordered: &self.candidates,
            entry_key: &item.canonical_pinyin,
            value: &item.word,
            mode: if force_top {
                FrequencyAdjustmentMode::Pin
            } else {
                self.frequency.mode
            },
            linear_step: self.frequency.linear_step,
            trigger_count: self.frequency.trigger_count,
            force_top,
            kind: PersonalDictionaryKind::Pinyin,
        };
        match ranking::adjust_candidate_ranking(&request) {
            Ok(changed) => {
                if changed {
                    if let Some(dictionary) = self.dictionary.as_mut() {
                        dictionary.reset_cache();
                    }
                }
                None
            }
            // A failed write keeps the commit and reports this one message (NK:409-414).
            Err(_) => Some(diagnostics::NINE_KEY_FREQUENCY_NOT_PERSISTED.to_string()),
        }
    }

    /// 把最近一次九键选择固定到指定上下文的首位；后一次选择会替换第 1 槽。
    fn remember_recent_candidate(
        &self,
        context: &str,
        canonical_pinyin: &str,
        word: &str,
    ) -> Option<String> {
        positions::set_fixed_position(
            &self.paths.user(assets::USER_JOURNAL),
            context,
            canonical_pinyin,
            word,
            1,
        )
        .err()
        .map(|_| diagnostics::NINE_KEY_POSITION_NOT_PERSISTED.to_string())
    }

    /// 把 `word` 记成当前九键上下文里用户手动置顶的词（`pinned_candidates`，每个上下文一条，后一次手动置顶替换它）。固定位置表分不清手动和自动写进第 1 槽的行，`mark_contests` 靠这一条把手动置顶的首行排除在裁决之外。自动记下的最近选择不写也不清它：同一个词以后又因为最近选择回到第 1 位时，仍按用户置顶过它对待。
    fn remember_manual_pin(&self, word: &str) -> Option<String> {
        positions::record_pinned_candidate(
            &self.paths.user(assets::USER_JOURNAL),
            &self.ranking_context(),
            word,
        )
        .err()
        .map(|_| diagnostics::NINE_KEY_POSITION_NOT_PERSISTED.to_string())
    }
}

/// 键盘模型的一次重排：上屏上下文、交给模型的整句和词网格分（`comparable_weight`），以及模型给出的顺序（没有重排时为空）。
struct RerankEntry {
    context: String,
    sentences: Vec<(String, i64)>,
    ranked: Vec<String>,
}

/// 缓存命中只比较当前候选行，不为签名复制词面；签名仍在未命中时拥有并存入缓存。
fn rerank_cache_matches(entry: &RerankEntry, context: &str, scored: &[Option<&WordItem>]) -> bool {
    entry.context == context
        && entry.sentences.len() == scored.len()
        && entry
            .sentences
            .iter()
            .zip(scored)
            .all(|((word, weight), item)| {
                item.is_some_and(|item| word == &item.word && *weight == comparable_weight(item))
            })
}

/// 打开词库时要交给它的选项。取用词库的地方有三处，选项只在这一处攒齐（`dictionary_options`），
/// 所以以后加选项不会再漏掉某一条路径，让它悄悄用上默认值。
#[derive(Clone)]
struct DictionaryOptions {
    /// `NineKeySession::dictionary_association` 给的句子联想设置。
    association: SentenceAssociationOptions,
    alternatives: bool,
    first_page_rows: FirstPageRows,
}

/// 打开九键用的词库，带上 `NineKeySession::dictionary_association` 给的句子联想设置。
fn open_dictionary(paths: &RuntimePaths, options: DictionaryOptions) -> QuanpinDictionary {
    let mut dictionary = QuanpinDictionary::new(paths);
    dictionary.set_sentence_association(options.association);
    dictionary.set_sentence_alternatives(options.alternatives);
    dictionary.set_first_page_rows(options.first_page_rows);
    dictionary
}

/// 词网格解出的整句行（`lattice::merge::sentence_row` 的 `Generated` 行）。
fn is_lattice_sentence(item: &WordItem) -> bool {
    matches!(
        item.source,
        CandidateSource::Generated | CandidateSource::Collocation
    ) && item.sentence_association
}

/// 取候选列表中最多 `MAX_RERANK_PATHS` 条词网格整句，借用行本身而不建立临时索引向量。
fn collect_lattice_sentences(
    candidates: &[WordItem],
) -> ([Option<&WordItem>; MAX_RERANK_PATHS], usize) {
    let mut slots = [None; MAX_RERANK_PATHS];
    let mut len = 0;
    for item in candidates {
        if !is_lattice_sentence(item) {
            continue;
        }
        slots[len] = Some(item);
        len += 1;
        if len == MAX_RERANK_PATHS {
            break;
        }
    }
    (slots, len)
}

/// 把键盘模型重排后的整句顺序 `ranked` 落到候选上，规则同 `lattice::merge::reranked_block`。词网格开关开着时（`include_lattice_best`），模型排第一的整句若不是词网格最好的那一行，就把它改成 `NeuralKeyboard` 行，挪到词网格最好的整句后面；它就是那一行时，`show_next_on_duplicate` 打开才接着看模型的下一句，否则不出模型行。词网格开关关着时词网格最好的整句不显示，模型排第一的整句总是改成 `NeuralKeyboard` 行、占它的位置（与它相同也一样），随后去掉其余的词网格整句行。`ranked` 为空（模型没有重排）时只做去掉整句这一步。
fn place_keyboard_pick(
    candidates: &mut Vec<WordItem>,
    ranked: &[String],
    show_next_on_duplicate: bool,
    word_lattice: bool,
) {
    let take_pick = |candidates: &mut Vec<WordItem>, sentence: &str, at_position: usize| {
        // 候选按词去过重，同一句只有一行。
        if let Some(at) = candidates
            .iter()
            .position(|item| is_lattice_sentence(item) && item.word == sentence)
        {
            let mut pick = candidates.remove(at);
            pick.source = CandidateSource::NeuralKeyboard;
            candidates.insert(at_position, pick);
        }
    };
    if let Some(best) = candidates.iter().position(is_lattice_sentence) {
        if !word_lattice {
            if let Some(sentence) = ranked.first() {
                take_pick(candidates, sentence, best);
            }
        } else {
            for sentence in ranked {
                if candidates[best].word != *sentence {
                    // 这句只可能是排在 `best` 之后的另一条词网格整句。
                    take_pick(candidates, sentence, best + 1);
                    break;
                }
                if !show_next_on_duplicate {
                    break;
                }
            }
        }
    }
    if !word_lattice {
        candidates.retain(|item| !is_lattice_sentence(item));
    }
}

/// 一次刷新里按切分查出的候选行的 `pinyin`：输入数字的前缀，按长度各建一份共享字符串，行里存的是同一份的引用。
struct CoveredDigits<'a> {
    digits: &'a str,
    prefixes: Vec<Option<SharedString>>,
}

impl<'a> CoveredDigits<'a> {
    fn new(digits: &'a str) -> Self {
        Self {
            digits,
            prefixes: Vec::new(),
        }
    }

    /// 前 `len` 个数字。
    fn prefix(&mut self, len: usize) -> SharedString {
        if self.prefixes.len() <= len {
            self.prefixes.resize(len + 1, None);
        }
        self.prefixes[len]
            .get_or_insert_with(|| SharedString::from(&self.digits[..len]))
            .clone()
    }
}

/// 种子真正用到的部分：去掉最后一个音节，它可能被后面的数字续长，或者本来只拼了一半。
fn seed_prefix(seed: &str) -> &str {
    seed.rfind('\'').map_or("", |end| &seed[..end])
}

/// `prefix` 开头有几个音节按键盘依次拼得出 `digits` 的开头：(音节数, 用掉的数字数, 是否全部拼得出)。不分配。
fn fitting_syllables(grid: KeyGrid, prefix: &str, digits: &str) -> (usize, usize, bool) {
    let mut syllables = 0;
    let mut covered = 0;
    if prefix.is_empty() {
        return (0, 0, true);
    }
    for syllable in prefix.split('\'') {
        let end = covered + grid.syllable_code_len(syllable);
        if !digits
            .get(covered..end)
            .is_some_and(|code| letters_spell_code(grid, syllable, code))
        {
            return (syllables, covered, false);
        }
        syllables += 1;
        covered = end;
    }
    (syllables, covered, true)
}

/// 小写字母串按键盘上印的字母正好拼出同样长的 `code`。九键双拼按完整音节的两位码比。
fn letters_spell_code(grid: KeyGrid, letters: &str, code: &str) -> bool {
    let Some(keypad) = grid.keypad() else {
        return match grid {
            KeyGrid::NineKeyShuangpin(table)
            | KeyGrid::FourteenKeyShuangpin(table)
            | KeyGrid::EighteenKeyShuangpin(table) => table
                .syllable_codes(letters)
                .any(|pair| pair.as_slice() == code.as_bytes()),
            _ => false,
        };
    };
    letters.len() == code.len()
        && letters
            .bytes()
            .zip(code.bytes())
            .all(|(letter, digit)| fits(keypad, letter, digit))
}

/// 把这次刷新之后的种子写进 `seeds`（先清空），`previous` 用完清空：先取排好的候选里覆盖全部数字、不是模糊音的前 `SENTENCE_SEED_LIMIT` 条全拼（`seed_prefix` 相同的只留一条，免得几条种子只差在最后一个音节上），再接上 `previous` 里 `seed_prefix` 仍拼得出数字开头的，合计最多 `SEED_RETAIN_LIMIT` 条。末尾只按了下一个音节的头一两个数字时没有覆盖全部数字的行，这时全靠留下来的种子，否则每隔一键就丢一次。`previous` 里已有的同一条直接挪过来，不再复制字符串。
fn next_seeds(
    grid: KeyGrid,
    candidates: &[WordItem],
    digits: &str,
    previous: &mut Vec<String>,
    seeds: &mut Vec<String>,
) {
    seeds.clear();
    let is_new = |seeds: &[String], seed: &str| {
        seeds
            .iter()
            .all(|existing| seed_prefix(existing) != seed_prefix(seed))
    };
    for item in candidates {
        if seeds.len() == SENTENCE_SEED_LIMIT {
            break;
        }
        if item.pinyin.len() != digits.len()
            || item.canonical_pinyin.is_empty()
            || item.fuzzy
            || !is_new(seeds, &item.canonical_pinyin)
        {
            continue;
        }
        let seed = match previous
            .iter()
            .position(|old| *old == item.canonical_pinyin)
        {
            Some(index) => previous.remove(index),
            None => item.canonical_pinyin.to_string(),
        };
        seeds.push(seed);
    }
    for seed in previous.drain(..) {
        if seeds.len() < SEED_RETAIN_LIMIT
            && fitting_syllables(grid, seed_prefix(&seed), digits).2
            && is_new(seeds, &seed)
        {
            seeds.push(seed);
        }
    }
}

/// 按数字切分路径只看音节频度，长串里正确的切分常常排不进每个位置的 `PATH_LIMIT` 条（#6059）；而词网格看得懂词，前几次刷新排在前面的整句的切分多半就是这一次的前半截。所以取每条种子的 `seed_prefix` 里仍拼得出 `remaining` 开头的那几个音节，接上余下数字的前 `SEED_TAIL_LIMIT` 条切分，补进 `alternatives`。等于在按键之间做一次宽度为 `SEED_RETAIN_LIMIT` 的束搜索，每次按键只把束里的切分往后接一两个音节。种子的末音节整个拼得出时，再多接一条保住这个末音节的尾段。
fn seeded_paths(
    alternatives: &mut Vec<Path>,
    seeds: &[String],
    remaining: &str,
    table: &SpellingTable,
    prior: &SyllablePrior,
) {
    for seed in seeds {
        let (kept, covered, _) = fitting_syllables(table.grid, seed_prefix(seed), remaining);
        if kept == 0 {
            continue;
        }
        // 实际会话最多 32 位；常见前缀只切分一次，超长纯函数调用仍走完整迭代。
        let mut pieces = [""; DIGIT_LIMIT];
        if kept <= pieces.len() {
            for (slot, piece) in pieces.iter_mut().zip(seed.split('\'').take(kept)) {
                *slot = piece;
            }
        }
        let mut append = |tail_path| {
            if kept <= pieces.len() {
                append_seeded_path(
                    alternatives,
                    pieces[..kept].iter().copied(),
                    kept,
                    tail_path,
                );
            } else {
                append_seeded_path(alternatives, seed.split('\'').take(kept), kept, tail_path);
            }
        };
        let tail = &remaining[covered..];
        if tail.is_empty() {
            append(Vec::new());
        } else {
            for tail_path in table
                .split_paths_limited(tail, &[], prior, SEED_TAIL_LIMIT)
                .into_iter()
                .take(SEED_TAIL_LIMIT)
            {
                append(tail_path);
            }
            // 种子的末音节整个拼得出、后面又按了数字时，再接一条以这个末音节开头、余下数字取频度最高那一条切分的尾段。末音节是词网格已经认过的，不该再交给音节频度重排：`32622` 的尾段按频度是 dao'ba、dan'ba、dao'ca，「吃饭」之后的 fan'ba 排第四被丢掉。
            let (_, full_covered, full_fits) = fitting_syllables(table.grid, seed, remaining);
            if full_fits {
                let last = &seed[seed_prefix(seed).len() + 1..];
                let rest = &remaining[full_covered..];
                let rest_path = if rest.is_empty() {
                    Some(Vec::new())
                } else {
                    table
                        .split_paths_limited(rest, &[], prior, 1)
                        .into_iter()
                        .next()
                };
                if let Some(rest_path) = rest_path {
                    let mut anchored = Vec::with_capacity(1 + rest_path.len());
                    anchored.push(last.to_owned());
                    anchored.extend(rest_path);
                    append(anchored);
                }
            }
        }
    }
}

/// 先用借用音节检查重复，只为新增组合建立路径和复制种子前缀。
fn append_seeded_path<'a>(
    alternatives: &mut Vec<Path>,
    prefix: impl Iterator<Item = &'a str> + Clone,
    kept: usize,
    tail_path: Path,
) {
    if alternatives.iter().any(|path| {
        path.len() == kept + tail_path.len()
            && path[..kept].iter().map(String::as_str).eq(prefix.clone())
            && path[kept..] == tail_path
    }) {
        return;
    }
    let mut path = Vec::with_capacity(kept + tail_path.len());
    path.extend(prefix.map(str::to_owned));
    path.extend(tail_path);
    alternatives.push(path);
}

fn remaining_digits(digits: &str, locked_length: usize) -> &str {
    &digits[locked_length..]
}

fn append_path_key(output: &mut String, prefix: &str, path: &[String]) {
    output.clear();
    output.push_str(prefix);
    for (index, part) in path.iter().enumerate() {
        if !prefix.is_empty() || index != 0 {
            output.push('\'');
        }
        output.push_str(part);
    }
}

/// A row read under the locked syllables must spell them, or be a whole-syllable prefix of them.
fn agrees_with_locked(matched: &str, locked_key: &str) -> bool {
    if locked_key.is_empty() || matched == locked_key {
        return true;
    }
    let under = matched
        .strip_prefix(locked_key)
        .is_some_and(|rest| rest.starts_with('\''));
    let over = locked_key
        .strip_prefix(matched)
        .is_some_and(|rest| rest.starts_with('\''));
    under || over
}

/// 把另一组读法查到的 emoji、颜文字接在后面，按文字去重。
fn append_unique_rows(rows: &mut Vec<ExpressiveRow>, more: Vec<ExpressiveRow>) {
    for row in more {
        if !rows.iter().any(|known| known.item.word == row.item.word) {
            rows.push(row);
        }
    }
}

/// 去掉 `'` 之后，`pinyin` 的字母以 `reading` 开头。
fn letters_start_with(pinyin: &str, reading: &str) -> bool {
    let mut letters = pinyin.bytes().filter(|&byte| byte != b'\'');
    reading.bytes().all(|byte| letters.next() == Some(byte))
}

/// emoji、颜文字的编码（全拼连写，没有 `'`）能不能让 `boundaries`（字母位置，升序）都落在音节之间：各边界之间、以及最后一个边界之后的部分都能切成完整音节。最后一个边界正好在编码末尾时，后面什么都没有也算。没有边界时都算，与 26 键按前缀匹配相同。
///
/// 编码本身不记音节在哪里分开，`xiangjiao` 也能切成 xi'ang'jiao，所以锁定 xi 之后它仍然算；这里排除的是怎么切都对不上的编码，比如锁定 xian 之后的 `xiangjiao`（剩下的 gjiao 切不成音节）。
fn splits_into_syllables_at(key: &str, boundaries: &[usize]) -> bool {
    let mut start = 0;
    for &end in boundaries.iter().chain(std::iter::once(&key.len())) {
        let Some(piece) = key.get(start..end) else {
            return false;
        };
        // 单片编码不接受撇号；完整性接口接受撇号分段，因此在这里保留旧限制。
        if !piece.is_empty() && (piece.contains('\'') || !is_complete_pinyin_input(piece)) {
            return false;
        }
        start = end;
    }
    true
}

/// 候选能否通过筛选：`single_character` 只留单字，`strokes` 是笔顺以所选几笔开头的字，比较候选的第一个字。
fn passes_filter(word: &str, single_character: bool, strokes: Option<&HashSet<char>>) -> bool {
    let mut characters = word.chars();
    let Some(first) = characters.next() else {
        return false;
    };
    if single_character && characters.next().is_some() {
        return false;
    }
    strokes.is_none_or(|texts| texts.contains(&first))
}

#[cfg(test)]
fn has_candidate_word(candidates: &[WordItem], word: &str) -> bool {
    candidates.iter().any(|candidate| candidate.word == word)
}

fn query_key_is_new(
    alternatives: &[Path],
    index: usize,
    key: &str,
    queried: Option<&HashSet<String>>,
) -> bool {
    match queried {
        Some(queried) => !queried.contains(key),
        None => !alternatives[..index]
            .iter()
            .any(|alternative| alternative == &alternatives[index]),
    }
}

/// `rank_candidates` 的排序键，小的在前。
type RankKey = (Reverse<usize>, bool, bool, bool, bool, Reverse<i64>);

const LEADING_FNV_OFFSET: u64 = 0xcbf2_9ce4_8422_2325;
const LEADING_FNV_PRIME: u64 = 0x0000_0100_0000_01b3;

#[derive(Default)]
struct LeadingHasher(u64);

impl Hasher for LeadingHasher {
    fn finish(&self) -> u64 {
        self.0
    }

    fn write(&mut self, bytes: &[u8]) {
        self.0 = bytes.iter().fold(LEADING_FNV_OFFSET, |state, &byte| {
            (state ^ u64::from(byte)).wrapping_mul(LEADING_FNV_PRIME)
        });
    }

    fn write_u64(&mut self, value: u64) {
        self.0 = value;
    }
}

#[derive(Clone, Copy)]
struct LeadingEntry {
    candidate: usize,
    key: RankKey,
}

enum LeadingSlot {
    One(LeadingEntry),
    Many(Vec<LeadingEntry>),
}

impl LeadingSlot {
    fn find(&self, candidates: &[WordItem], word: &str) -> Option<(usize, RankKey)> {
        let entries: &[LeadingEntry] = match self {
            Self::One(entry) => std::slice::from_ref(entry),
            Self::Many(entries) => entries,
        };
        entries.iter().enumerate().find_map(|(slot, entry)| {
            (candidates[entry.candidate].word == word).then_some((slot, entry.key))
        })
    }

    fn update(&mut self, slot: usize, candidate: usize, key: RankKey) {
        let entries: &mut [LeadingEntry] = match self {
            Self::One(entry) => std::slice::from_mut(entry),
            Self::Many(entries) => entries,
        };
        entries[slot] = LeadingEntry { candidate, key };
    }

    fn insert(&mut self, entry: LeadingEntry) {
        match self {
            Self::One(previous) => {
                *self = Self::Many(vec![*previous, entry]);
            }
            Self::Many(entries) => entries.push(entry),
        }
    }
}

type LeadingMap = HashMap<u64, LeadingSlot, BuildHasherDefault<LeadingHasher>>;

fn leading_hash(word: &str) -> u64 {
    word.bytes().fold(LEADING_FNV_OFFSET, |state, byte| {
        (state ^ u64::from(byte)).wrapping_mul(LEADING_FNV_PRIME)
    })
}

fn leading_rank(leading: &LeadingMap, candidates: &[WordItem], word: &str) -> Option<RankKey> {
    leading
        .get(&leading_hash(word))
        .and_then(|slot| slot.find(candidates, word).map(|(_, key)| key))
}

/// More digits covered first. Synthesised rows (whole-sentence Generated, Fallback) score on a different scale from dictionary weights, so within one coverage bucket dictionary rows lead; then exact before fuzzy, then weight.
/// With `prefer_exact` (the user typed a split), a row the typed digits spell to its end then leads one that has to be completed past them: over `94'26` 西安 (xi'an) comes before 自从 (zi'cong), however common the longer word. Without a split the digits do not say where a syllable ends, so `3` keeps 的 (de) ahead of the rarer 额 (e) by weight.
/// 简拼行（`is_initials_row`）在同样覆盖的词典行里的位置由 `initials_lead` 决定：用户在每个数字之间都打了切分时排在前面，否则先排在音节行之后、整句行之前，去重后再由 `interleave_initials` 按权重插进音节行里。
/// `grid` 只用来算全拼占几个组码：九键双拼一个音节两位，不是一个字母一位。
fn rank_key(item: &WordItem, prefer_exact: bool, initials_lead: bool, grid: KeyGrid) -> RankKey {
    rank_key_for_reading(
        item,
        item.pinyin.len(),
        &item.canonical_pinyin,
        prefer_exact,
        initials_lead,
        grid,
    )
}

/// 复制前用将来的数字覆盖长度和规范读法求同一个排序键。
fn rank_key_for_reading(
    item: &WordItem,
    covered: usize,
    canonical: &str,
    prefer_exact: bool,
    initials_lead: bool,
    grid: KeyGrid,
) -> RankKey {
    #[cfg(all(test, debug_assertions))]
    cached_rank_tests::KEY_EVALUATIONS.with(|count| count.set(count.get() + 1));
    let completion = prefer_exact && grid.reading_code_len(canonical) > covered;
    let initials = is_initials_reading(item, covered, canonical);
    (
        Reverse(covered),
        item.source.is_generated_or_fallback(),
        initials != initials_lead,
        completion,
        item.fuzzy,
        Reverse(comparable_weight_for_reading(item, canonical)),
    )
}

/// 不打切分时，数字拼满一个多音节词典词（`2443` 的 挨个 ai'ge），而同一段里还有要补全的词典行（吃饭 chi'fan，要把 f 补成 fan），`rank_key` 只按词库权重比，常用的补全总排在完整读法前面。打全读音的人要的是完整读法，停在声母上的人要的是补全，这里只在首页（`rows`，即 `first_page_rows`）之内调序：完整读法的权重乘 `COMPLETION_WEIGHT_RATIO` 倍再和补全比，比完整读法常用得多的补全仍在前面。首页由哪些行组成、候选表截到哪里都不变，所以停在声母上的用户要的词仍在首页；放到整张表里比时，三四个数字的输入有几百个单字，补全会被挤出 `CANDIDATE_LIMIT` 行，见 `.agents/notes/implemented/bug-fix/2026-10-27-nine-key-completion-discount-on-first-page.md`。返回是否折算过。
/// 首页里没有拼满的多音节词时不折算：`3` 的 的 de 照旧凭权重排在 额 e 前面，`536` 的 可能 ke'neng 照旧排在 肯 ken 前面。锁定的音节（`locked_syllables` 个）不算，锁定 wo 之后再打 `3` 与单独打 `3` 一样。所有补全按原权重彼此比较，单音节的 冷（len 补成 leng）不会越过多音节的 可能。
/// 在拼音列表排好、混入行和固定位置都放好之后调用，只动首页里覆盖全部数字的拼音词典行，其余行坐在原位：英文、快捷短语、日文、固定位置的行跳过；简拼行由 `interleave_initials` 和 `boost_used_initials` 排好，留在原位，音节行也不越过它；遇到覆盖不同的词典行、整句行、日期时间行和 emoji、颜文字、符号行就停下，emoji 这些行接在它们的词后面，不能把词换走。权重相同时完整读法在前，模糊行照旧排在精确行之后；负权重的补全再乘一次倍数，折算后不会反而变大。
fn discount_completions_on_first_page(
    candidates: &mut [WordItem],
    rows: usize,
    locked_syllables: usize,
    grid: KeyGrid,
) -> bool {
    let rows = rows.min(candidates.len());
    let completion =
        |item: &WordItem| grid.reading_code_len(&item.canonical_pinyin) > item.pinyin.len();
    let mut coverage = None;
    let mut end = rows;
    let mut spelled_phrase = false;
    for (seat, item) in candidates[..rows].iter().enumerate() {
        match discount_seat(item, &mut coverage) {
            DiscountSeat::Stop => {
                end = seat;
                break;
            }
            DiscountSeat::Row => {
                spelled_phrase |= !item.fuzzy
                    && !completion(item)
                    && item
                        .canonical_pinyin
                        .split('\'')
                        .nth(locked_syllables + 1)
                        .is_some();
            }
            DiscountSeat::Skip | DiscountSeat::Boundary => {}
        }
    }
    if !spelled_phrase {
        return false;
    }
    // 定点对数概率域：完整读法乘 6 等价于加 round(1000*ln(6)) = 1792。
    const COMPLETION_LOG_BOOST_Q: i64 = 1792;
    let key = |item: &WordItem| {
        let discounted = !item.fuzzy && completion(item);
        let scaled = if discounted {
            item.weight
        } else {
            item.weight.saturating_add(COMPLETION_LOG_BOOST_Q)
        };
        (item.fuzzy, Reverse(scaled), discounted)
    };
    // 插入排序，只在 `Row` 的位置之间交换：其余行不动，简拼行把各段隔开。首页只有几行，不为这几行申请内存。
    for seat in 0..end {
        if discount_seat(&candidates[seat], &mut coverage) != DiscountSeat::Row {
            continue;
        }
        let mut current = seat;
        loop {
            let mut previous = None;
            for earlier in (0..current).rev() {
                match discount_seat(&candidates[earlier], &mut coverage) {
                    DiscountSeat::Row => {
                        previous = Some(earlier);
                        break;
                    }
                    DiscountSeat::Skip => {}
                    DiscountSeat::Boundary | DiscountSeat::Stop => break,
                }
            }
            match previous {
                Some(earlier) if key(&candidates[earlier]) > key(&candidates[current]) => {
                    candidates.swap(earlier, current);
                    current = earlier;
                }
                _ => break,
            }
        }
    }
    true
}

/// `discount_completions_on_first_page` 怎么对待首页里的一行。
#[derive(Clone, Copy, PartialEq, Eq)]
enum DiscountSeat {
    /// 覆盖全部数字的拼音词典行，参与调序。
    Row,
    /// 简拼行：坐在原位，两边的行不越过它。
    Boundary,
    /// 英文、快捷短语、固定位置这些插进来的行：坐在原位，两边的行可以越过它。
    Skip,
    /// 覆盖不同的词典行、整句行、日期时间行，以及接在词后面的 emoji、颜文字、符号行：从这里起不再调序。
    Stop,
}

fn discount_seat(item: &WordItem, coverage: &mut Option<usize>) -> DiscountSeat {
    if item.fixed_position != 0 {
        return DiscountSeat::Skip;
    }
    if !item.source.is_dictionary() {
        return match item.source {
            CandidateSource::Generated
            | CandidateSource::Fallback
            | CandidateSource::Collocation
            | CandidateSource::NeuralKeyboard
            | CandidateSource::Emoji
            | CandidateSource::Kaomoji => DiscountSeat::Stop,
            _ => DiscountSeat::Skip,
        };
    }
    if *coverage.get_or_insert(item.pinyin.len()) != item.pinyin.len() {
        DiscountSeat::Stop
    } else if is_initials_row(item) {
        DiscountSeat::Boundary
    } else {
        DiscountSeat::Row
    }
}

/// 锁定的拼写有几个音节；`locked_key` 是 `append_path_key` 拼出来的、以 `'` 分隔的锁定拼写。
fn locked_syllables(locked_key: &str) -> usize {
    if locked_key.is_empty() {
        0
    } else {
        locked_key.split('\'').count()
    }
}

/// 整句行的分是 `log_prob * 1000`，词组边每覆盖一个音节就带一份 `PHRASE_LENGTH_BONUS`。同一串音节里比较时这无关紧要，九宫格却要比较不同音节串各自解出的整句：音节越多、越能拼成词组的读法分越高，`9436364782662` 的 xi'e'meng'suan'ma（洗噩梦算吗）就会压过 zhe'neng'suan'ma（这能算吗）。这里按路径的音节数每个扣一份奖励：同一条路径内的先后不变，多切出来的音节要靠词本身的分量才能赢。只扣词组实际拿到的那部分反而更差（整句集 top-1 降了一截），见 `.agents/notes/implemented/bug-fix/2026-10-08-nine-key-path-ranking.md`。
fn comparable_weight(item: &WordItem) -> i64 {
    comparable_weight_for_reading(item, &item.canonical_pinyin)
}

/// 保留 `split` 的空段语义；ASCII 撇号不会出现在 UTF-8 多字节编码内部。
fn reading_syllable_count(canonical: &str) -> usize {
    canonical.bytes().filter(|&byte| byte == b'\'').count() + 1
}

fn comparable_weight_for_reading(item: &WordItem, canonical: &str) -> i64 {
    if item.source != CandidateSource::Generated || canonical.is_empty() {
        return item.weight;
    }
    let syllables = reading_syllable_count(canonical);
    // 每词插入代价已在共享词网格解码中扣除；这里只消去跨切分比较的音节奖励。
    item.weight - (PHRASE_LENGTH_BONUS * 1000.0 * syllables as f64) as i64
}

/// 九键记进个人上下文模型的词：两个字以上的纯汉字词，单字和夹着英文、符号的不记（#6185）。
fn is_personal_word(word: &str) -> bool {
    count_utf8_chars(word) >= 2 && is_all_han(word)
}

/// 这一来源的行是查拼音词库得来的（词库行、词网格和键盘模型的整句、回退解码），`canonical_pinyin` 是它的全拼。
fn reads_pinyin(source: CandidateSource) -> bool {
    source.is_dictionary()
        || source.is_generated_or_fallback()
        || source == CandidateSource::NeuralKeyboard
}

/// 九宫格里让 runtime 键盘模型参与的窄裁决点，标在 `out` 里（与候选同序，没有标记时清空）。首行是可信的词典命中时 runtime 一向不重排；这里只在下面的位置上把首行和它的对手标出来，模型凭上文在它们之间挑，其余情况 `trusted_leader` 照旧。没有挂模型（「增强」关着）时标记不起作用。
///
/// - 最近选择（`CONTEST_RECENCY`）：首行是固定在第 1 位、拼满读法（不是补全）的词典行，对手是首页里其后第一条没有固定、同样覆盖全部数字的词典行，也就是没有置顶时会领先的那一行；它也得拼满读法、字数和首行相同，否则不裁决。置顶记录本身不动，模型只决定这一次谁坐首位。
/// - 拼满读法的前两名（`CONTEST_RUNNER_UP`）：首行是没有固定、拼满读法（不是补全）的词典行，对手是首页里其后第一条同样条件、字数相同的词典行，读音可以不同（监狱/教育）也可以相同（他/她），权重不低于首行的 `RUNNER_UP_WEIGHT_RATIO`。
///
/// 首行是用户手动置顶的词（`manually_pinned` 按词面和裁决种类查 `pinned_candidates`，`pin` 和固定到第 1 位时写，见 [`manually_pinned`]）时两种都不标：手动置顶是用户明说的首选，模型只裁决自动记下的最近选择和词频排出来的首选。这一查只在真要标的时候做，没有裁决点的按键不碰日志。
fn mark_contests(
    candidates: &[WordItem],
    digits: usize,
    first_page_rows: usize,
    grid: KeyGrid,
    manually_pinned: impl FnOnce(&str, u8) -> bool,
    out: &mut Vec<u8>,
) {
    out.clear();
    let Some(leader) = candidates.first() else {
        return;
    };
    let rows = first_page_rows.min(candidates.len());
    let plain = |item: &WordItem| {
        item.source.is_dictionary()
            && item.pinyin.len() == digits
            && !item.fuzzy
            && !is_initials_row(item)
    };
    if !plain(leader) {
        return;
    }
    let full_reading = |item: &WordItem| grid.reading_code_len(&item.canonical_pinyin) <= digits;
    let chars = count_utf8_chars(&leader.word);
    let contest = if leader.fixed_position == 1 {
        if !full_reading(leader) {
            return;
        }
        // 没有置顶时会领先的那一行是补全（让 对 然后）或字数不同（您 对 你们）时不裁决：逐字平均分偏向第二个字好猜的多字补全，两边不能放在一起比。
        (1..rows)
            .find(|&seat| {
                let item = &candidates[seat];
                item.fixed_position == 0 && plain(item) && item.word != leader.word
            })
            .filter(|&seat| {
                let item = &candidates[seat];
                full_reading(item) && count_utf8_chars(&item.word) == chars
            })
            .map(|rival| (rival, crate::ordering::CONTEST_RECENCY))
    } else {
        let spelled =
            |item: &WordItem| item.fixed_position == 0 && plain(item) && full_reading(item);
        if !spelled(leader) || leader.weight <= 0 {
            return;
        }
        (1..rows)
            .find(|&seat| {
                let item = &candidates[seat];
                spelled(item) && count_utf8_chars(&item.word) == chars
            })
            .filter(|&rival| {
                let weight = candidates[rival].weight;
                weight > 0 && weight as f64 >= leader.weight as f64 * RUNNER_UP_WEIGHT_RATIO
            })
            .map(|rival| (rival, crate::ordering::CONTEST_RUNNER_UP))
    };
    let Some((rival, kind)) = contest else {
        return;
    };
    if manually_pinned(&leader.word, kind) {
        return;
    }
    out.resize(candidates.len(), crate::ordering::CONTEST_NONE);
    out[0] = kind;
    out[rival] = kind;
}

/// `word` 是不是 `mark_contests` 这一种裁决里用户手动置顶的首行。`context` 是这次刷新的上下文 `nine-key:<数字>:<锁定>`，`locked_len` 是末尾锁定部分的长度。
///
/// - 最近选择：首行坐的是这个上下文的固定第 1 槽，只认同一个上下文里的记录。
/// - 前两名：首行没有固定，是靠置顶写进的全局权重领先的，而权重不分锁定读法；所以同一串数字下任何锁定读法（包括不锁定）里置顶过它都算，不锁定时置顶、锁定读法后再看（或者反过来）仍然不裁决。
fn manually_pinned(
    user_db: &std::path::Path,
    context: &str,
    locked_len: usize,
    word: &str,
    kind: u8,
) -> bool {
    if kind == crate::ordering::CONTEST_RECENCY {
        positions::is_pinned_candidate(user_db, context, word)
    } else {
        positions::is_pinned_candidate_under(user_db, &context[..context.len() - locked_len], word)
    }
}

/// 拼满读法的第二名至少要有首选权重的这一份，才交给模型裁决；差得更远时首选的词频已经说明了问题。dev 上按事先写下的规则在 0.1 和 0.3 里选了 0.1。
const RUNNER_UP_WEIGHT_RATIO: f64 = 0.1;

/// 一个数字一个音节、全拼比数字长的词典行：按简拼查出来的行（`68` 的 明天 mei'tian）。只有两个及以上数字时才算，一个数字本来就按首字母补全。
fn is_initials_row(item: &WordItem) -> bool {
    is_initials_reading(item, item.pinyin.len(), &item.canonical_pinyin)
}

fn is_initials_reading(item: &WordItem, digits: usize, canonical: &str) -> bool {
    digits >= 2
        && !item.source.is_generated_or_fallback()
        && reading_syllable_count(canonical) == digits
        && canonical.bytes().filter(u8::is_ascii_lowercase).count() > digits
}

/// 简拼只在每个数字都能是一个音节时才查：至少两个数字，用户打的切分（`splits`，相对未锁定的数字）把数字切成的每一段都只有一个数字。末尾的切分也是一个音节的结尾：`68'` 说 68 是一个音节，不是两个首字母。
fn initials_apply(digits: usize, splits: &[usize]) -> bool {
    if digits < 2 {
        return false;
    }
    let mut start = 0;
    for &split in splits {
        if split - start > 1 {
            return false;
        }
        start = split;
    }
    splits.is_empty() || digits - start <= 1
}

/// 九键双拼按声母那几位找词时查的简拼（见 `refresh`）：每两位数字一个音节，取第 1、3、5… 位当声母展开。不到 `SHUANGPIN_WORD_MIN_SYLLABLES` 个音节，或展开超过 `INITIALS_CODE_LIMIT` 个码时为 `None`。
fn shuangpin_word_codes(grid: KeyGrid, digits: &str) -> Option<Vec<String>> {
    if digits.len().div_ceil(2) < SHUANGPIN_WORD_MIN_SYLLABLES {
        return None;
    }
    let initials: String = digits.bytes().step_by(2).map(char::from).collect();
    initials_codes(grid, &initials, INITIALS_CODE_LIMIT)
}

/// 词的全拼在九键双拼上的编码以 `digits` 开头，而且音节数正好是 `digits` 拼得出的那么多（末尾单独一位是下一个音节的声母）。
fn shuangpin_word_spells(table: &NineKeyShuangpin, canonical_pinyin: &str, digits: &str) -> bool {
    reading_syllable_count(canonical_pinyin) == digits.len().div_ceil(2)
        && table.matching_prefix_len(canonical_pinyin, digits) == Some(digits.len())
}

/// 数字键上能作音节首字母的字母：i、u、v 不起头任何音节，词库也没有以它们命名的表，所以 4 只有 g、h，8 只有 t。
fn initials_for_digit(grid: KeyGrid, digit: u8) -> impl Iterator<Item = u8> {
    grid.letters(digit)
        .bytes()
        .filter(|letter| !matches!(letter, b'i' | b'u' | b'v'))
}

/// 每个数字当一个音节的首字母时能拼出的全部简拼（`68` → mt、nt、ot）；多于 `limit` 个，或有数字不是 2-9 时为 `None`。
fn initials_codes(grid: KeyGrid, digits: &str, limit: usize) -> Option<Vec<String>> {
    // 先检查完整展开的预算，拒绝时不创建任何中间前缀。
    let mut total = 1usize;
    for digit in digits.bytes() {
        let count = initials_for_digit(grid, digit).count();
        total = total.saturating_mul(count);
        if count == 0 || total > limit {
            return None;
        }
    }
    let mut codes = vec![String::with_capacity(digits.len())];
    for digit in digits.bytes() {
        codes = codes
            .iter()
            .flat_map(|code| {
                initials_for_digit(grid, digit).map(move |letter| {
                    let mut next = String::with_capacity(digits.len());
                    next.push_str(code);
                    next.push(char::from(letter));
                    next
                })
            })
            .collect();
    }
    Some(codes)
}

fn take_candidate_canonical_pinyin(candidate: &mut WordItem) -> SharedString {
    if candidate.canonical_pinyin.is_empty() {
        candidate.pinyin.clone()
    } else {
        std::mem::take(&mut candidate.canonical_pinyin)
    }
}

/// 英文九键前缀展开最多产生 320 行；用栈上借用表和索引表去重，释放借用后再原地压缩。
fn deduplicate_english_words(words: &mut Vec<WordItem>) {
    assert!(words.len() <= ENGLISH_CANDIDATE_CAPACITY);
    let mut duplicates = [0usize; ENGLISH_CANDIDATE_CAPACITY];
    let mut duplicate_len = 0;
    {
        let mut seen: [Option<&str>; ENGLISH_CANDIDATE_CAPACITY] =
            [None; ENGLISH_CANDIDATE_CAPACITY];
        let mut seen_len = 0;
        for (index, word) in words.iter().enumerate() {
            if seen[..seen_len]
                .iter()
                .flatten()
                .any(|existing| *existing == word.word.as_str())
            {
                duplicates[duplicate_len] = index;
                duplicate_len += 1;
            } else {
                seen[seen_len] = Some(word.word.as_str());
                seen_len += 1;
            }
        }
    }
    let mut next_duplicate = 0;
    let mut write = 0;
    for read in 0..words.len() {
        if next_duplicate < duplicate_len && duplicates[next_duplicate] == read {
            next_duplicate += 1;
            continue;
        }
        if write != read {
            words.swap(write, read);
        }
        write += 1;
    }
    words.truncate(write);
}

/// 推入一行，除非同一个词已有一行排得不比它靠后。`leading` 记着每个词目前排得最靠前的那一行的排序键。被跳过的行在稳定排序后必然落在那一行之后（键更大，或键相同而推入更晚），会被 `retain_unique_words` 删掉；它也不会让别的行多删或少删，因为它能挡住的行那一行同样挡得住。所以跳过与全部推入再 `rank_candidates`，结果完全相同。前提是两边用同一个 `prefer_exact`。
fn push_ranked(
    candidates: &mut Vec<WordItem>,
    leading: &mut LeadingMap,
    candidate: WordItem,
    prefer_exact: bool,
    initials_lead: bool,
    grid: KeyGrid,
) {
    let key = rank_key(&candidate, prefer_exact, initials_lead, grid);
    let hash = leading_hash(&candidate.word);
    let existing = leading
        .get(&hash)
        .and_then(|slot| slot.find(candidates, &candidate.word));
    if let Some((slot, best)) = existing {
        if best <= key {
            return;
        }
        let candidate_index = candidates.len();
        candidates.push(candidate);
        leading
            .get_mut(&hash)
            .expect("leading hash entry remains present")
            .update(slot, candidate_index, key);
        return;
    }
    if leading.is_empty() {
        leading.reserve(CANDIDATE_LIMIT);
    }
    let candidate_index = candidates.len();
    candidates.push(candidate);
    let entry = LeadingEntry {
        candidate: candidate_index,
        key,
    };
    if let Some(slot) = leading.get_mut(&hash) {
        slot.insert(entry);
    } else {
        leading.insert(hash, LeadingSlot::One(entry));
    }
}

/// 按 `rank_key` 稳定排序、按词去重，简拼交错和个人调频后再截断（NK:283-307）。
fn rank_candidates(
    candidates: &mut Vec<WordItem>,
    prefer_exact: bool,
    initials_lead: bool,
    boost: Option<&InitialsBoost>,
    grid: KeyGrid,
) {
    order_candidates(candidates, prefer_exact, initials_lead, boost, grid);
    candidates.truncate(CANDIDATE_LIMIT);
}

/// `rank_candidates` 不截断的部分，网格辅助码筛选前用。
fn order_candidates(
    candidates: &mut Vec<WordItem>,
    prefer_exact: bool,
    initials_lead: bool,
    boost: Option<&InitialsBoost>,
    grid: KeyGrid,
) {
    if candidates.len() <= SMALL_CANDIDATE_SORT {
        candidates.sort_by_key(|item| rank_key(item, prefer_exact, initials_lead, grid));
    } else {
        candidates.sort_by_cached_key(|item| rank_key(item, prefer_exact, initials_lead, grid));
    }
    retain_unique_words(candidates);
    if !initials_lead {
        interleave_initials(candidates);
    }
    if let Some(boost) = boost {
        boost_used_initials(candidates, initials_lead, boost);
    }
}

/// 简拼行按用户用过的次数挪位（#6185），沿用调频的模式、触发次数和步长。
struct InitialsBoost {
    /// 用过的简拼词和它在个人上下文模型里的计数。
    used: HashMap<SharedString, u32>,
    frequency: FrequencyAdjustmentOptions,
}

/// 把用户用过的简拼行往前挪（#6185）。简拼行都在覆盖全部数字的那一段词典行里（`rank_key` 先按覆盖、再按是否合成行排，所以这一段从列表开头算起），只在这一段里挪。每个用过的词从它现在的位置起，计数每够一次触发（`PERSONAL_PICK_TIMES * trigger_count`）就按调频模式算一次新位置（`ranking::ranking_target`：置顶到头、减半、按步长、提到第五位以内再逐位上移），与 26 键调频一次次挪位的结果相同。挪不过这一段开头留给音节行的位置：没打切分时前 `SYLLABLE_ROWS_BEFORE_INITIALS` 个音节行（最常用的单字）照旧在最前；打了切分时简拼行本来就领先，可以挪到最前。几个用过的词抢同一个位置时，原来靠前（权重高）的先占。只重排去重之后的列表，保留哪一行不受影响，`push_ranked` 的跳过规则照样成立。
fn boost_used_initials(candidates: &mut Vec<WordItem>, initials_lead: bool, boost: &InitialsBoost) {
    let Some(first) = candidates.first() else {
        return;
    };
    let coverage = first.pinyin.len();
    let end = candidates
        .iter()
        .take_while(|item| item.pinyin.len() == coverage && !item.source.is_generated_or_fallback())
        .count();
    let floor = if initials_lead {
        0
    } else {
        candidates[..end]
            .iter()
            .take(SYLLABLE_ROWS_BEFORE_INITIALS)
            .take_while(|item| !is_initials_row(item))
            .count()
    };
    let trigger_count = u32::try_from(boost.frequency.trigger_count.clamp(1, 10)).unwrap_or(1);
    let per_trigger = PERSONAL_PICK_TIMES * trigger_count;
    // (目标位置, 现在的位置)
    let mut moves = Vec::new();
    for (index, item) in candidates[..end].iter().enumerate() {
        if !is_initials_row(item) {
            continue;
        }
        let Some(&count) = boost.used.get(&item.word) else {
            continue;
        };
        let mut rank = index;
        // 每次触发至少挪一位（步长为 0 的线性模式除外，它一位也不挪），所以最多算 `index` 次。
        let triggers = usize::try_from(count / per_trigger).unwrap_or(usize::MAX);
        for _ in 0..triggers.min(index) {
            if rank == 0 {
                break;
            }
            rank = ranking::ranking_target(
                rank,
                boost.frequency.mode,
                boost.frequency.linear_step,
                false,
            );
        }
        let target = rank.max(floor);
        if target < index {
            moves.push((target, index));
        }
    }
    if moves.is_empty() {
        return;
    }
    // 先从后往前取出要挪的行（前面的下标不受影响），再按目标位置从前往后放回；同一个位置先放原来靠前的，后来的顺延一位。
    let mut rows: Vec<(usize, usize, WordItem)> = moves
        .iter()
        .rev()
        .map(|&(target, index)| (target, index, candidates.remove(index)))
        .collect();
    rows.sort_by_key(|&(target, index, _)| (target, index));
    let mut next = 0;
    for (target, _, row) in rows {
        let at = target.max(next);
        candidates.insert(at, row);
        next = at + 1;
    }
}

/// 没打切分时，`rank_key` 把简拼行排在同样覆盖的全部音节行之后。两位数字的音节行常有几百行（`68` 的 mu、nu、nv、ou 在出货词库里有两百多个单字），截到 `CANDIDATE_LIMIT` 时简拼行会整个被截掉，明天、今天就再也出不来（#5640）。所以在截断前，每段同样覆盖的词典行里先留下最前面 `SYLLABLE_ROWS_BEFORE_INITIALS` 个音节行，其后的音节行和简拼行按权重归并：常用词排在生僻单字前面，常用单字仍排在少见的词前面。两边各自的先后不变，权重相同时音节行在前。只重排去重之后的列表，保留哪一行不受影响，`push_ranked` 的跳过规则照样成立。
fn interleave_initials(candidates: &mut Vec<WordItem>) {
    let mut start = 0;
    while start < candidates.len() {
        let coverage = candidates[start].pinyin.len();
        let generated = candidates[start].source.is_generated_or_fallback();
        let end = start
            + candidates[start..]
                .iter()
                .take_while(|item| {
                    item.pinyin.len() == coverage
                        && item.source.is_generated_or_fallback() == generated
                })
                .count();
        if !generated {
            // 这一段里音节行在前、简拼行在后（`rank_key` 的顺序）。
            let middle = start
                + candidates[start..end]
                    .iter()
                    .take_while(|item| !is_initials_row(item))
                    .count();
            let kept = start + SYLLABLE_ROWS_BEFORE_INITIALS;
            if kept < middle && middle < end {
                let mut syllables: Vec<WordItem> = candidates.drain(kept..end).collect();
                let initials = syllables.split_off(middle - kept);
                let mut syllables = syllables.into_iter().peekable();
                let mut initials = initials.into_iter().peekable();
                let mut merged = Vec::with_capacity(end - kept);
                loop {
                    let take_initial = match (syllables.peek(), initials.peek()) {
                        (Some(syllable), Some(initial)) => initial.weight > syllable.weight,
                        (None, Some(_)) => true,
                        (_, None) => false,
                    };
                    let next = if take_initial {
                        initials.next()
                    } else {
                        syllables.next()
                    };
                    match next {
                        Some(item) => merged.push(item),
                        None => break,
                    }
                }
                candidates.splice(kept..kept, merged);
            }
        }
        start = end;
    }
}

fn retain_unique_words(candidates: &mut Vec<WordItem>) {
    if candidates.len() <= SMALL_CANDIDATE_DEDUP {
        let mut write = 0;
        for read in 0..candidates.len() {
            if candidates[..write]
                .iter()
                .any(|existing| existing.word == candidates[read].word)
            {
                continue;
            }
            if write != read {
                candidates.swap(write, read);
            }
            write += 1;
        }
        candidates.truncate(write);
        return;
    }
    let mut seen = HashSet::with_capacity(candidates.len());
    let duplicates = candidates
        .iter()
        .enumerate()
        .filter_map(|(index, item)| (!seen.insert(item.word.as_str())).then_some(index))
        .collect::<Vec<_>>();
    drop(seen);
    let mut duplicates = duplicates.into_iter().peekable();
    let mut write = 0;
    for read in 0..candidates.len() {
        if duplicates.peek() == Some(&read) {
            duplicates.next();
            continue;
        }
        if write != read {
            candidates.swap(write, read);
        }
        write += 1;
    }
    candidates.truncate(write);
}

/// A word spelling the typed code exactly leads, but only when people type it: 64426 is 你好 and `ogham` is the only five-letter word those keys spell, so a zero-weight exact word gets no privilege. Then weight, then shorter (NK:199-220).
fn rank_english(words: &mut Vec<WordItem>, typed: usize) {
    let exact = |item: &WordItem| item.word.len() == typed && item.weight > 0;
    words.sort_by(|a, b| {
        exact(b)
            .cmp(&exact(a))
            .then_with(|| b.weight.cmp(&a.weight))
            .then_with(|| a.word.len().cmp(&b.word.len()))
    });
    words.truncate(ENGLISH_LIMIT);
}

/// The digit code of an English word, ignoring case; a word with any non-letter has none.
#[cfg(test)]
fn digits_for_word(word: &str) -> String {
    let lowered = word.to_ascii_lowercase();
    if !lowered.bytes().all(|byte| byte.is_ascii_lowercase()) {
        return String::new();
    }
    KeyGrid::NineKey.encode(&lowered)
}

#[cfg(test)]
fn word_matches_digits(grid: KeyGrid, word: &str, digits: &str) -> bool {
    let Some(keypad) = grid.keypad() else {
        return false;
    };
    let mut matched = 0;
    for byte in word.bytes() {
        let letter = byte.to_ascii_lowercase();
        if !letter.is_ascii_lowercase() {
            return false;
        }
        if let Some(&digit) = digits.as_bytes().get(matched) {
            if keypad[usize::from(letter - b'a')] != digit {
                return false;
            }
            matched += 1;
        }
    }
    matched == digits.len()
}

/// `keyword`（小写字母）按键盘上的字母正好拼出 `digits`，不分配。
fn keyword_spells_digits(grid: KeyGrid, keyword: &str, digits: &str) -> bool {
    let Some(keypad) = grid.keypad() else {
        return match grid {
            KeyGrid::NineKeyShuangpin(table)
            | KeyGrid::FourteenKeyShuangpin(table)
            | KeyGrid::EighteenKeyShuangpin(table) => table.spells_keyword(keyword, digits),
            _ => false,
        };
    };
    keyword.len() == digits.len()
        && keyword
            .bytes()
            .zip(digits.bytes())
            .all(|(letter, digit)| fits(keypad, letter, digit))
}

/// `letter_prefixes` 展开到第几位数字、共多少个前缀。
fn letter_prefix_span(grid: KeyGrid, digits: &str, budget: usize) -> (usize, usize) {
    let mut count = 1;
    let mut depth = 0;
    for digit in digits.bytes() {
        let letters = grid.letters(digit);
        let width = letters.chars().count();
        if width == 0 || count > budget / width {
            break;
        }
        count *= width;
        depth += 1;
    }
    (depth, count)
}

fn letter_prefix_depth(grid: KeyGrid, digits: &str, budget: usize) -> usize {
    letter_prefix_span(grid, digits, budget).0
}

/// `word` 从第 `from` 位起逐位落在 `digits` 对应键的字母里，即 `english_pattern` 在已知前 `from` 位匹配时的剩余条件；大小写都算。
fn word_spells_from(grid: KeyGrid, word: &str, digits: &str, from: usize) -> bool {
    word.len() >= digits.len()
        && word.as_bytes()[from..digits.len()]
            .iter()
            .zip(&digits.as_bytes()[from..])
            .all(|(&letter, &digit)| {
                grid.letters(digit)
                    .as_bytes()
                    .contains(&letter.to_ascii_lowercase())
            })
}

/// Every letter prefix of the leading digits, expanded while the count stays within `budget`.
fn letter_prefixes(grid: KeyGrid, digits: &str, budget: usize) -> Vec<String> {
    let (depth, count) = letter_prefix_span(grid, digits, budget);
    if depth == 0 {
        Vec::new()
    } else {
        fn visit(grid: KeyGrid, digits: &[u8], prefix: &mut String, result: &mut Vec<String>) {
            let Some((&digit, rest)) = digits.split_first() else {
                result.push(prefix.clone());
                return;
            };
            for letter in grid.letters(digit).chars() {
                prefix.push(letter);
                visit(grid, rest, prefix, result);
                prefix.pop();
            }
        }

        let mut prefixes = Vec::with_capacity(count);
        let mut prefix = String::with_capacity(depth);
        visit(
            grid,
            &digits.as_bytes()[..depth],
            &mut prefix,
            &mut prefixes,
        );
        prefixes
    }
}

/// The syllables and spelling pieces digits can stand for, built once from the intact syllable list.
pub(crate) struct SpellingTable {
    /// 码按哪种键盘算。
    grid: KeyGrid,
    /// Every complete syllable with its code, in list order.
    syllables: Vec<(String, String)>,
    /// Every prefix of every syllable, grouped by its code, with whether that piece is a complete syllable under this code. Partial syllables are included, but never letter combinations pinyin does not have (NK:52-68). 按字母归组的键盘上一个片段完不完整只看它是不是完整音节；九键双拼的 `a` 既是两位的完整音节，又是只打了一位的零声母片段，所以按码记。
    by_code: HashMap<String, Vec<(String, bool)>>,
    longest_code: usize,
}

/// 九键英文的逐前缀查询在第四位数字以后占一次刷新的约两成（每位最多 64 条带排序的 SQL）。前缀组只由前几位数字决定，之后数字变长只是让匹配的词变少，所以把每个前缀下匹配的全部行留在内存里：数字只在末尾变长时按新增的位筛掉不再匹配的行，再按 `append_keypad_ranked` 取前五，不查 SQLite。行按数字内容复用，只有词库变了才会过时，而组字中改英文权重的只有选词学习，`consume` 和 `clear_composition` 因此清掉它。
struct EnglishKeypadCache {
    grid: KeyGrid,
    /// `letter_prefix_depth`：前缀组由前这么多位数字决定。
    depth: usize,
    /// `rows` 匹配的数字串。
    digits: String,
    /// 按 `letter_prefixes` 的顺序每个前缀一组；前缀组只出现过一次或某个前缀超过 `ENGLISH_CACHED_PREFIX_ROWS` 行时为 `None`。
    rows: Option<Vec<Vec<KeypadRow>>>,
}

/// 搜索页只借用拼写表音节；每次切分从后向前完整覆写旧节点。
#[derive(Default)]
struct PathScratch<'a> {
    pages: Vec<Vec<SpellingPath<'a>>>,
}

/// 中间路径只借用音节；后继索引指向已经定序、不会再改变的后页。
#[derive(Clone, Copy)]
struct SpellingPath<'a> {
    score: f64,
    complete: bool,
    piece: &'a str,
    next: (usize, usize),
    length: usize,
}

impl<'a> SpellingPath<'a> {
    fn pieces<'s>(self, suffix: &'s [Vec<Self>]) -> impl Iterator<Item = &'a str> + 's
    where
        'a: 's,
    {
        let mut first = (self.length != 0).then_some(self.piece);
        let mut next = (self.length > 1).then_some(self.next);
        std::iter::from_fn(move || {
            if let Some(piece) = first.take() {
                return Some(piece);
            }
            let (column, row) = next?;
            let node = &suffix[column][row];
            next = (node.length > 1).then_some(node.next);
            Some(node.piece)
        })
    }
}

impl SpellingTable {
    fn build(grid: KeyGrid, syllables: &[&str]) -> Self {
        let prefix_capacity = syllables.iter().map(|syllable| syllable.len()).sum();
        let intact: HashSet<&str> = syllables.iter().copied().collect();
        let mut seen = HashSet::with_capacity(prefix_capacity);
        let mut by_code: HashMap<String, Vec<(String, bool)>> =
            HashMap::with_capacity(prefix_capacity);
        let mut longest_code = 0;
        for syllable in syllables {
            for end in 1..=syllable.len() {
                let Some(prefix) = syllable.get(..end) else {
                    continue;
                };
                if seen.insert(prefix.to_string()) {
                    let code = grid.encode(prefix);
                    longest_code = longest_code.max(code.len());
                    by_code
                        .entry(code)
                        .or_default()
                        .push((prefix.to_string(), intact.contains(prefix)));
                }
            }
        }
        Self {
            grid,
            syllables: syllables
                .iter()
                .map(|syllable| (syllable.to_string(), grid.encode(syllable)))
                .collect(),
            by_code,
            longest_code,
        }
    }

    /// 九键双拼的拼写表：完整音节是方案给的两位码，只打了一位的片段是声母（`zh`、`b`）和零声母音节的首字母（`a`、`e`、`o`），见 `NineKeyShuangpin::one_key_pieces`。
    fn build_shuangpin(grid: KeyGrid, table: &NineKeyShuangpin) -> Self {
        let mut syllables = Vec::new();
        let mut by_code: HashMap<String, Vec<(String, bool)>> = HashMap::new();
        for (syllable, code) in table.coded_syllables() {
            let code: String = code.iter().map(|&digit| char::from(digit)).collect();
            by_code
                .entry(code.clone())
                .or_default()
                .push((syllable.to_owned(), true));
            syllables.push((syllable.to_owned(), code));
        }
        for (piece, key) in table.one_key_pieces() {
            by_code
                .entry(char::from(key).to_string())
                .or_default()
                .push((piece.to_owned(), false));
        }
        Self {
            grid,
            syllables,
            by_code,
            longest_code: 2,
        }
    }

    /// 有音节以这个字母开头。`i`、`u`、`v` 没有。
    fn starts_syllable(&self, letter: u8) -> bool {
        self.syllables
            .iter()
            .any(|(syllable, _)| syllable.as_bytes().first() == Some(&letter))
    }

    /// Complete syllables the unlocked digits can start with, or that complete them, longest covered first (NK:238-250). Coverage is counted in digits; after the first digit, a reading already spelled in full comes before a longer completion within one coverage bucket.
    /// 有切分时，只有在切分处或之前结束的音节才算。
    ///
    /// 覆盖数字一样多时，已打两位以上的数字先按编码长度排（正好拼完的音节在前，要补键少的在前），编码一样长的按 `prior` 给的单字频度排，频度相同才按字典序；只打了一位数字时不比编码长度，直接按频度排。原先同组只按字典序，`74` 的左列是 pi、qi、ri、si，最常用的 qi 排不到前面，要补键的 sha、shai 也排在 shi、shu 前面（#6654）。
    #[cfg(test)]
    fn spellings_for(
        &self,
        remaining: &str,
        locked_length: usize,
        split: Option<usize>,
        prior: &SyllablePrior,
    ) -> Vec<String> {
        let mut spellings = Vec::new();
        let mut matches = Vec::new();
        self.spellings_for_into(
            remaining,
            locked_length,
            split,
            prior,
            &mut spellings,
            &mut matches,
        );
        spellings
    }

    fn spellings_for_into(
        &self,
        remaining: &str,
        locked_length: usize,
        split: Option<usize>,
        prior: &SyllablePrior,
        destination: &mut Vec<String>,
        matches: &mut Vec<usize>,
    ) {
        matches.clear();
        if remaining.is_empty() {
            destination.clear();
            return;
        }
        let mut buffer = [0; DIGIT_LIMIT];
        let groups = self.grid.group_codes(remaining, &mut buffer);
        let codes = groups.as_deref().unwrap_or(remaining);
        matches.extend(self.syllables.iter().enumerate().filter_map(
            |(index, (syllable, code))| {
                let matches = match split {
                    Some(split) => code.len() <= split && codes.starts_with(code.as_str()),
                    None => {
                        locked_length + remaining.len().max(code.len()) <= DIGIT_LIMIT
                            && (codes.starts_with(code.as_str()) || code.starts_with(codes))
                    }
                };
                (matches && (groups.is_none() || marks_agree(syllable, remaining.as_bytes())))
                    .then_some(index)
            },
        ));
        let covered = |code: &str| code.len().min(remaining.len());
        matches.sort_by(|&a, &b| {
            let (a, a_code) = &self.syllables[a];
            let (b, b_code) = &self.syllables[b];
            covered(b_code)
                .cmp(&covered(a_code))
                .then_with(|| {
                    if remaining.len() > 1 {
                        a_code.len().cmp(&b_code.len())
                    } else {
                        Ordering::Equal
                    }
                })
                .then_with(|| prior.syllable_score(b).total_cmp(&prior.syllable_score(a)))
                .then_with(|| a.cmp(b))
        });
        // 双拼的同一读法可以有整组、精确与别名编码，左侧拼写只显示一次。
        matches.dedup_by(|a, b| self.syllables[*a].0 == self.syllables[*b].0);
        destination.truncate(matches.len());
        for (position, &index) in matches.iter().enumerate() {
            if let Some(spelling) = destination.get_mut(position) {
                spelling.clear();
                spelling.push_str(&self.syllables[index].0);
            } else {
                destination.push(self.syllables[index].0.clone());
            }
        }
    }

    /// Syllable paths spelling `digits`, built from the end. A piece may end a path early only if it is a complete syllable; each offset keeps the 48 best by fewer syllables, complete last syllable, then lexicographic (NK:122-156). 不带频度，测试用。
    #[cfg(test)]
    fn paths(&self, digits: &str) -> Vec<Path> {
        self.split_paths(digits, &[], &SyllablePrior::default())
    }

    /// 和 `paths` 一样，但每个 `splits` 位置（`digits` 里的下标）都必须有一个音节在那里结束，而且这个音节必须完整；同样音节数、同样收尾的路径按 `prior` 给的频度之和排，频度相同才按字典序。
    ///
    /// 每个位置只留 48 条，留哪些就决定了哪些读法还能查到。原先在字典序上截断，而 9 键是 wxyz、7 键是 pqrs，于是长串里 xi 开头的路径把 yi、zhe 开头的全部挤掉，`943426943426` 只剩「洗点一点」查不到「一点一点」，`7264685487` 只剩「盘后」查不到「然后」。
    #[cfg(test)]
    fn split_paths(&self, digits: &str, splits: &[usize], prior: &SyllablePrior) -> Vec<Path> {
        self.split_paths_limited(digits, splits, prior, PATH_LIMIT)
    }

    /// 所有中间页仍保留完整搜索宽度，只按消费者上限物化最终路径。
    fn split_paths_limited(
        &self,
        digits: &str,
        splits: &[usize],
        prior: &SyllablePrior,
        output_limit: usize,
    ) -> Vec<Path> {
        let mut paths = Vec::new();
        self.split_paths_into(digits, splits, prior, output_limit, &mut paths);
        paths
    }

    /// 将最终路径写入已有缓冲，保留路径和音节字符串的容量。
    fn split_paths_into(
        &self,
        digits: &str,
        splits: &[usize],
        prior: &SyllablePrior,
        output_limit: usize,
        destination: &mut Vec<Path>,
    ) {
        self.split_paths_with_scratch(
            digits,
            splits,
            prior,
            output_limit,
            &mut PathScratch::default(),
            destination,
        );
    }

    fn split_paths_with_scratch<'a>(
        &'a self,
        digits: &str,
        splits: &[usize],
        prior: &SyllablePrior,
        output_limit: usize,
        scratch: &mut PathScratch<'a>,
        destination: &mut Vec<Path>,
    ) {
        let length = digits.len();
        let mut buffer = [0; DIGIT_LIMIT];
        let groups = self.grid.group_codes(digits, &mut buffer);
        let codes = groups.as_deref().unwrap_or(digits);
        if scratch.pages.is_empty() {
            scratch.pages = vec![Vec::new(); length + 1];
        } else {
            scratch.pages.resize_with(length + 1, Vec::new);
        }
        let suffix = &mut scratch.pages;
        if destination.is_empty() {
            // 冷输出的根页从空容器建立，保持消费式 collect 的原分配与容量。
            suffix[0] = Vec::new();
        }
        suffix[length].clear();
        suffix[length].push(SpellingPath {
            score: 0.0,
            complete: false,
            piece: "",
            next: (length, 0),
            length: 0,
        });
        for offset in (0..length).rev() {
            let mut result = std::mem::take(&mut suffix[offset]);
            result.clear();
            for end in offset + 1..=length.min(offset + self.longest_code) {
                if splits.iter().any(|&split| offset < split && split < end) {
                    break;
                }
                let Some(pieces) = self.by_code.get(&codes[offset..end]) else {
                    continue;
                };
                let must_complete = end != length || splits.contains(&end);
                for (piece, complete) in pieces {
                    if must_complete && !complete {
                        continue;
                    }
                    if groups.is_some() && !marks_agree(piece, &digits.as_bytes()[offset..end]) {
                        continue;
                    }
                    let score = prior.score(piece);
                    for (row, tail) in suffix[end].iter().enumerate() {
                        if result.is_empty() {
                            result.reserve_exact(PATH_LIMIT);
                        }
                        result.push(SpellingPath {
                            score: score + tail.score,
                            complete: if tail.length == 0 {
                                *complete
                            } else {
                                tail.complete
                            },
                            piece,
                            next: (end, row),
                            length: tail.length + 1,
                        });
                    }
                }
            }
            // 按码分组访问音节；比较项与原拥有路径相同，只在需要字典序时回溯音节。
            let compare = |a: &SpellingPath<'_>, b: &SpellingPath<'_>| {
                a.length
                    .cmp(&b.length)
                    .then_with(|| b.complete.cmp(&a.complete))
                    .then_with(|| b.score.total_cmp(&a.score))
                    .then_with(|| a.pieces(suffix).cmp(b.pieces(suffix)))
            };
            let keep = if offset == 0 {
                output_limit.min(PATH_LIMIT)
            } else {
                PATH_LIMIT
            };
            // 根页没有前驱消费者；同分同读法的路径输出相同，只选择最终采用的前几条。
            if keep < PATH_LIMIT && result.len() > keep {
                result.select_nth_unstable_by(keep, compare);
                result.truncate(keep);
            }
            result.sort_by(compare);
            result.truncate(keep);
            suffix[offset] = result;
        }
        // 冷输出仍消费根页，让 collect 复用原分配；已有输出时才保留根页容量。
        if destination.is_empty() {
            let roots = std::mem::take(&mut suffix[0]);
            *destination = roots
                .into_iter()
                .take(output_limit)
                .map(|root| {
                    let mut path = Vec::with_capacity(root.length);
                    path.extend(root.pieces(suffix).map(str::to_owned));
                    path
                })
                .collect();
            return;
        }
        let roots = &suffix[0];
        let output_len = roots.len().min(output_limit);
        destination.reserve(output_len.saturating_sub(destination.len()));
        destination.truncate(output_len);
        for (index, root) in roots.iter().copied().take(output_limit).enumerate() {
            let path = if let Some(path) = destination.get_mut(index) {
                path
            } else {
                destination.push(Vec::with_capacity(root.length));
                destination.last_mut().expect("new path")
            };
            path.truncate(root.length);
            path.reserve(root.length.saturating_sub(path.len()));
            for (piece_index, piece) in root.pieces(suffix).enumerate() {
                if piece_index == path.len() {
                    path.push(String::new());
                }
                path[piece_index].clear();
                path[piece_index].push_str(piece);
            }
            path.truncate(root.length);
        }
    }
}

/// 音节和音节前缀的频度：音节取内嵌的音节频度表（`SYLLABLE_FREQUENCY`，单字行的权重加上音节在多字词里每出现一次计一次的词的权重）取对数，前缀取以它开头的音节里最高的那个。九宫格用它决定每个位置留哪 48 条切分路径、种子接哪几条尾段和左列音节的先后，候选本身的先后仍由词库和整句解码决定。
///
/// 原先只从词库的单字行估：先是最常用的那一个字，dict-v2.0.30 调单字权重后 na 和 ma 的先后翻了过来，改成前三个字之和。dict-v2.0.39 起单字行记的是这个字单用的次数，「饭、午、物」这类多半出现在词里的字权重掉到原来的一成上下（fan 前三个字合计 3234183 → 374521，wu 6572932 → 1131635），而 he、hao 涨了七倍；种子接尾段时 `94298` 的 xia'wu 排在 xia'yu、xia'zu、zha'yu 之后被丢掉，「我们几个人下午一起去吃饭」成了「下雨」。单字行到底记的是什么，随词库怎么分单字和词的权重而变；音节在全部词条里出现的总权重不随它变，两版词库按它排的音节先后几乎一致（421 个音节的秩相关 0.977，只看前三个单字时 0.780）。表是内嵌的，不从运行时的词库现算：现算要扫一遍全部多字词，第一次按键等不起。
#[derive(Default)]
struct SyllablePrior<'a> {
    scores: HashMap<&'a str, f64>,
    /// 完整音节自己的频度，不取以它开头的更长音节的：左列里 pin 不该沾 ping 的光。
    syllables: HashMap<&'a str, f64>,
}

impl<'a> SyllablePrior<'a> {
    /// 按内嵌的音节频度表给 `table` 的音节估频度。
    fn shipped(table: &'a SpellingTable) -> SyllablePrior<'a> {
        Self::from_weights(&table.syllables, shipped_syllable_frequency())
    }

    fn from_weights(syllables: &'a [(String, String)], weights: &HashMap<String, i64>) -> Self {
        let total: f64 = syllables
            .iter()
            .map(|(syllable, _)| weights.get(syllable).copied().unwrap_or(0).max(1) as f64)
            .sum();
        let prefix_capacity = syllables.iter().map(|(syllable, _)| syllable.len()).sum();
        let mut scores: HashMap<&str, f64> = HashMap::with_capacity(prefix_capacity);
        let mut own: HashMap<&str, f64> = HashMap::with_capacity(syllables.len());
        for (syllable, _) in syllables {
            // 没有单字行的音节和权重为 0 的一样按 1 算。
            let weight = weights.get(syllable).copied().unwrap_or(0).max(1) as f64;
            let score = (weight / total).ln();
            own.insert(syllable.as_str(), score);
            for end in 1..=syllable.len() {
                let Some(prefix) = syllable.get(..end) else {
                    continue;
                };
                let slot = scores.entry(prefix).or_insert(score);
                if *slot < score {
                    *slot = score;
                }
            }
        }
        Self {
            scores,
            syllables: own,
        }
    }

    fn score(&self, piece: &str) -> f64 {
        self.scores.get(piece).copied().unwrap_or(0.0)
    }

    fn syllable_score(&self, syllable: &str) -> f64 {
        self.syllables.get(syllable).copied().unwrap_or(0.0)
    }
}

/// 解析内嵌的音节频度表，进程里只解析一次。`#` 开头的是来源说明；其余每行都必须是 `音节<TAB>权重`，表是编进二进制的，生成坏了要在测试里就炸，不能悄悄退化成全部按 1 算的均匀频度。
fn shipped_syllable_frequency() -> &'static HashMap<String, i64> {
    static TABLE: OnceLock<HashMap<String, i64>> = OnceLock::new();
    TABLE.get_or_init(|| {
        SYLLABLE_FREQUENCY
            .lines()
            .filter(|line| !line.starts_with('#'))
            .map(|line| {
                let (syllable, weight) = line
                    .split_once('\t')
                    .expect("syllable_frequency.tsv: syllable<TAB>weight");
                let weight = weight
                    .parse()
                    .expect("syllable_frequency.tsv: integer weight");
                (syllable.to_owned(), weight)
            })
            .collect()
    })
}

#[cfg(test)]
mod dominated_projection_tests;
#[cfg(test)]
mod filter_projection_tests;
#[cfg(test)]
mod leading_entry_refresh_tests;
#[cfg(test)]
mod leading_entry_tests;

#[cfg(test)]
mod cached_rank_tests;
#[cfg(test)]
mod english_cache_tests;
#[cfg(test)]
mod syllable_count_tests;

#[cfg(test)]
mod initials_code_tests;

#[cfg(test)]
mod path_chain_tests;

#[cfg(test)]
mod path_buffer_tests;

#[cfg(test)]
mod path_scratch_tests;

#[cfg(test)]
mod seed_tail_tests;

#[cfg(test)]
mod seed_dedup_tests;

#[cfg(test)]
mod code_prefix_tests;

#[cfg(test)]
mod spelling_buffer_tests;

#[cfg(test)]
mod lenient_reading_tests;

#[cfg(test)]
mod typo_prefix_tests;



#[cfg(test)]
#[path = "nine_key/english_page_append_tests.rs"]
mod english_page_append_tests;
