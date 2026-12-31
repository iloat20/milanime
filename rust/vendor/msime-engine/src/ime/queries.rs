//! `CandidateQueries` (core-session.md §7.2, §10; schemes-lang.md §4.5): local mode dispatch and the mixed English / emoji / kaomoji insertion into pinyin lists.

use std::borrow::Cow;
use std::path::PathBuf;

use crate::assets;
use crate::dictionary::english::{
    takes_priority_slot, takes_priority_slot_or_own, EnglishDictionary,
};
use crate::lattice::offensive::is_offensive_english;
use crate::local::chaizi::query_chaizi;
use crate::local::command::{
    builtin_command_title, clipboard_command_source, command_title, plugin_command_source,
    query_command, translation_source, usable_command_table, usable_plugin_commands,
};
use crate::local::date_time::{query_date_time, LocalDateTime};
use crate::local::emoji::{
    query_emoji, query_kaomoji, query_mixed_emoji, query_mixed_kaomoji, ExpressiveRow,
    MIXED_FETCH_LIMIT, MIXED_RESULT_LIMIT, MODE_RESULT_LIMIT,
};
use crate::local::expression::query_expression;
use crate::local::jianpin::{query_jianpin, result_limit};
use crate::local::mention::{mention_annotation, query_mentions, usable_mentions};
use crate::local::quick_phrase::{
    merge_quick_phrases, query_exact_quick_phrases, query_quick_phrases, usable_quick_phrase_table,
};
use crate::local::symbol_candidates::{query_mixed_symbols, SymbolRow, MIXED_SYMBOL_LIMIT};
use crate::local::unicode::query_unicode;
use crate::local::LocalQueryResult;
use crate::paths::RuntimePaths;
use crate::shuangpin::ShuangpinProfile;
use crate::types::{
    CandidateSource, CommandTableEntry, EnglishInputOptions, LocalInputMode, MentionEntry,
    MixedExpressiveOptions, PersonalDictionaryKind, PluginCommand, QuickPhraseEntry, SchemeType,
    WordItem,
};
use crate::user_dictionary::journal::{has_english_upsert, has_matching_user_weight};

pub const MIXED_ENGLISH_LIMIT: usize = 5;
pub const MODE_ENGLISH_LIMIT: usize = 1_000;
const MIXED_DEDUP_CAPACITY: usize =
    MIXED_ENGLISH_LIMIT + MIXED_SYMBOL_LIMIT + MIXED_FETCH_LIMIT * 2;
/// 输入含糊（单音节名称派、度，两个字母的首字母 `ax`、`jf`）时符号最早排在第几位（下标）：这样的输入能指的词太多，排到第 4 位，前三个词不被挤动。
const SYMBOL_AMBIGUOUS_SLOT: usize = 3;
/// 名称那个词不在候选里时，符号排在第几位（下标）：默认每页 6 个，下标 5 是第一页最后一位，看得见又不挤掉前面的词。
const SYMBOL_UNANCHORED_SLOT: usize = 5;
/// 混入 emoji 和颜文字所需的最短输入：它们按拼音查，一个字母能匹配的太多。九宫格按数字个数算，同样是 2。
pub(crate) const MIXED_EXPRESSIVE_MINIMUM_INPUT: usize = 2;
/// 26 键首屏最多放一行 emoji 或颜文字，余下的表达候选留到后面，避免占掉同音字的位置。
const MIXED_FIRST_PAGE_EXPRESSIVE_LIMIT: usize = 1;
/// 短候选列表直接线性找锚点，避免为索引表分配堆内存。
const EXPRESSIVE_ANCHOR_LINEAR_LIMIT: usize = 64;
/// 同一个候选词后每组最多保留一行表情，其他行移到列表末尾，避免表情连续占满首页。
const MIXED_ANCHORED_RESULT_LIMIT: usize = 1;

pub(crate) fn lowercase_prefix(raw: &str) -> Cow<'_, str> {
    if raw.bytes().all(|byte| byte.is_ascii_lowercase()) {
        Cow::Borrowed(raw)
    } else {
        Cow::Owned(raw.to_ascii_lowercase())
    }
}

pub struct CandidateQueries {
    paths: RuntimePaths,
    /// 主词典工作副本路径：构造时解析一次，避免每次快捷短语查询都做文件系统探测。
    main_dictionary: PathBuf,
    profile: &'static ShuangpinProfile,
    english: Option<EnglishDictionary>,
    /// The host's command table, usable rows only.
    command_table: Vec<CommandTableEntry>,
    /// 宿主交来的插件指令，原样保留：指令表一换就要按新表重新过滤。
    requested_plugin_commands: Vec<PluginCommand>,
    /// 生效的插件指令，经过 `usable_plugin_commands`。
    plugin_commands: Vec<PluginCommand>,
    /// 宿主的短语表（插件），只保留能用的行，按编码排序。
    quick_phrase_table: Vec<QuickPhraseEntry>,
    /// The host's mention list, usable entries only.
    mentions: Vec<MentionEntry>,
    /// Whether `@` mode offers the embedded places after the list.
    mention_places: bool,
    /// 宿主开着繁体输出：拆字行按转换后的字形去重。
    chaizi_traditional_output: bool,
}

impl CandidateQueries {
    pub fn new(paths: &RuntimePaths, profile: &'static ShuangpinProfile) -> Self {
        Self {
            paths: paths.clone(),
            main_dictionary: paths.dictionary(assets::MAIN_DICTIONARY),
            profile,
            english: None,
            command_table: Vec::new(),
            requested_plugin_commands: Vec::new(),
            plugin_commands: Vec::new(),
            quick_phrase_table: Vec::new(),
            mentions: Vec::new(),
            mention_places: false,
            chaizi_traditional_output: false,
        }
    }

    /// Keeps the rows `/` mode can use and drops the rest.
    pub fn set_command_table(&mut self, table: &[CommandTableEntry]) {
        self.command_table = usable_command_table(table);
        // 用户的指令表永远赢：表变了，插件指令按新表重新过滤。
        self.plugin_commands =
            usable_plugin_commands(&self.command_table, &self.requested_plugin_commands);
    }

    /// 换上宿主算好的插件指令，只留下引擎能用的（见 `usable_plugin_commands`）。
    pub fn set_plugin_commands(&mut self, commands: &[PluginCommand]) {
        self.requested_plugin_commands = commands.to_vec();
        self.plugin_commands = usable_plugin_commands(&self.command_table, commands);
    }

    /// 生效的插件指令里 `trigger` 的标题；`trigger` 不属于任何生效的插件指令时为 `None`。宿主交来的表里触发词重复、或者标题不合规时，标题以过滤之后留下的那一条为准。
    pub fn plugin_command_title(&self, trigger: &str) -> Option<&str> {
        self.plugin_commands
            .iter()
            .find(|command| command.trigger == trigger)
            .map(|command| command.title.as_str())
    }

    /// `/` 之后的输入属于哪条生效的插件指令：（触发词，参数）。
    pub fn plugin_command_source<'a>(&self, code: &'a str) -> Option<(&str, &'a str)> {
        plugin_command_source(code, &self.plugin_commands)
    }

    /// `/` 之后的输入属于内置剪贴板指令时返回 `(触发词, 关键字)`；用户自定义指令表优先。
    pub fn clipboard_command_source<'a>(&self, code: &'a str) -> Option<(&'static str, &'a str)> {
        clipboard_command_source(code, &self.command_table)
    }

    /// 内置 `/` 指令的标题，只在内置清单中查找。
    pub fn builtin_command_title(&self, trigger: &str) -> Option<&'static str> {
        builtin_command_title(trigger)
    }

    /// `code`（`/` 之后的输入）已经完整打出了一条生效的 `extended` 插件指令的触发词。
    pub fn extended_plugin_trigger_typed(&self, code: &str) -> bool {
        crate::local::command::extended_trigger_typed(code, &self.plugin_commands)
    }

    /// 保留 K 模式能用的宿主短语行，丢弃其余。
    pub fn set_quick_phrase_table(&mut self, table: &[QuickPhraseEntry]) {
        self.quick_phrase_table = usable_quick_phrase_table(table);
    }

    pub(crate) fn quick_phrase_position(&self, code: &str, text: &str) -> Option<usize> {
        let start = self
            .quick_phrase_table
            .partition_point(|entry| entry.key.as_str() < code);
        self.quick_phrase_table[start..]
            .iter()
            .take_while(|entry| entry.key == code)
            .find(|entry| entry.text == text)
            .and_then(|entry| entry.position.map(usize::from))
    }

    /// 按码表位置摆放快捷短语；同一名次保留候选次序，空出来的名次就近收拢。
    pub(crate) fn apply_quick_phrase_positions(
        &self,
        code: &str,
        candidates: &mut Vec<WordItem>,
        is_url_completion: impl Fn(&WordItem) -> bool,
    ) {
        if self.quick_phrase_table.is_empty() {
            return;
        }
        let positioned = |row: &WordItem| {
            if row.source == CandidateSource::QuickPhrase && row.fixed_position == 0 {
                self.quick_phrase_position(code, &row.word)
            } else {
                None
            }
        };
        if !candidates.iter().any(|row| positioned(row).is_some()) {
            return;
        }
        let reserved = |row: &WordItem| {
            row.fixed_position > 0
                || row.source.takes_online_seat()
                || row.source == CandidateSource::Contact
                || is_url_completion(row)
        };
        let mut ordinary = Vec::new();
        let mut positions = Vec::new();
        let mut moved = Vec::new();
        let mut visible_index = 0;
        let mut slots: Vec<_> = candidates
            .drain(..)
            .enumerate()
            .map(|(index, row)| {
                // 云或 AI 的占位保留原座位，不占用用户看到的名次。
                let visible_position = visible_index;
                visible_index += usize::from(!row.source.is_placeholder_seat());
                if reserved(&row) {
                    return Some(row);
                }
                positions.push((index, visible_position));
                if let Some(position) = positioned(&row) {
                    moved.push((position - 1, row));
                } else {
                    ordinary.push(row);
                }
                None
            })
            .collect();
        moved.sort_by_key(|(position, _)| *position);
        let mut next = 0;
        for (position, row) in moved {
            let index = positions
                .partition_point(|&(_, visible)| visible < position)
                .max(next)
                .min(ordinary.len());
            ordinary.insert(index, row);
            next = index + 1;
        }
        for ((index, _), row) in positions.into_iter().zip(ordinary) {
            slots[index] = Some(row);
        }
        candidates.extend(slots.into_iter().flatten());
    }

    /// 普通组字的编码恰好是某条快捷短语的编码时，把短语并进候选：`slot` 为 `Some(n)` 时插在第 n 个计位候选之后（`quick_phrase_slots` 学下来的位置）；为 `None`（`quick_phrase_frequency` 关着或还没有学习记录）时按 `first_page_rows`（宿主每页候选数）落在首页尾部，规则见 [`default_quick_phrase_slot`]。只认整个编码，不按前缀匹配（见 [`query_exact_quick_phrases`]）。
    pub fn insert_quick_phrase_candidates(
        &self,
        code: &str,
        candidates: &mut Vec<WordItem>,
        slot: Option<usize>,
        slot_fallback: impl FnOnce() -> Option<usize>,
        first_page_rows: usize,
    ) {
        if code.is_empty() || !code.bytes().all(|byte| byte.is_ascii_lowercase()) {
            return;
        }
        let merged = query_exact_quick_phrases(
            code,
            &self.main_dictionary,
            &self.quick_phrase_table,
        );
        let phrases: Vec<WordItem> = merged
            .candidates
            .into_iter()
            .filter(|candidate| {
                !candidates
                    .iter()
                    .any(|existing| existing.word == candidate.word)
            })
            .collect();
        // v0.9.96 P0：没有快捷短语命中时绝不访问用户日志 SQLite（此前每键 open_journal 约 1.8ms）。
        let unpositioned = phrases
            .iter()
            .filter(|row| self.quick_phrase_position(code, &row.word).is_none())
            .count();
        let slot = slot
            .or_else(|| if phrases.is_empty() { None } else { slot_fallback() })
            .or_else(|| default_quick_phrase_slot(candidates, unpositioned, first_page_rows));
        let Some(slot) = slot else {
            candidates.extend(phrases);
            return;
        };
        // slot 是「组前面有几个计位候选」：0 放最前，n 放第 n 个之后，超出放回末尾。
        let index = if slot == 0 {
            0
        } else {
            candidates
                .iter()
                .enumerate()
                .filter(|(_, item)| counts_toward_quick_phrase_slot(item))
                .nth(slot - 1)
                .map(|(index, _)| index + 1)
                .unwrap_or(candidates.len())
        };
        candidates.splice(index..index, phrases);
    }

    /// Keeps the entries `@` mode can use and drops the rest.
    pub fn set_mentions(&mut self, entries: &[MentionEntry]) {
        self.mentions = usable_mentions(entries);
    }

    /// 联系人按姓名、姓名加手机号成对置顶；完整匹配先于前缀，同名词典行替换为联系人来源。
    pub fn append_contact_candidates(&self, prefix: &str, candidates: &mut Vec<WordItem>) {
        if self.mentions.is_empty()
            || prefix.is_empty()
            || !prefix
                .bytes()
                .all(|byte| byte.is_ascii_lowercase() || byte == b'\'')
        {
            return;
        }
        let prefix = prefix.replace('\'', "");
        if prefix.is_empty() {
            return;
        }
        let mut contacts = Vec::new();
        // 每个联系人占两行，完整匹配优先，不让较早导入的长姓名抢占精确姓名。
        for exact in [true, false] {
            for entry in &self.mentions {
                if entry.phone.is_empty() || entry.key.is_empty() {
                    continue;
                }
                let compact = entry.key.replace('\'', "");
                let initials: String = entry
                    .key
                    .split('\'')
                    .filter_map(|syllable| syllable.chars().next())
                    .collect();
                let matches = compact.starts_with(&prefix) || initials.starts_with(&prefix);
                let is_exact = compact == prefix || initials == prefix;
                if !matches || is_exact != exact {
                    continue;
                }
                for text in [
                    entry.text.clone(),
                    format!("{} {}", entry.text, entry.phone),
                ] {
                    if contacts.iter().any(|item: &WordItem| item.word == text) {
                        continue;
                    }
                    contacts.push(WordItem::new(
                        entry.key.clone(),
                        text,
                        0,
                        CandidateSource::Contact,
                        entry.key.clone(),
                    ));
                }
                if contacts.len() >= 18 {
                    break;
                }
            }
            if contacts.len() >= 18 {
                break;
            }
        }
        candidates.retain(|item| !contacts.iter().any(|contact| contact.word == item.word));
        candidates.splice(0..0, contacts);
    }

    /// Turns the embedded places of `@` mode on or off.
    pub fn set_mention_places(&mut self, enabled: bool) {
        self.mention_places = enabled;
    }

    /// 宿主是否把候选转成繁体输出；开着时拆字行按繁体字形去重，否则简繁两种字形都列出。
    pub fn set_chaizi_traditional_output(&mut self, enabled: bool) {
        self.chaizi_traditional_output = enabled;
    }

    /// The annotation of an `@` row: a place's parent division, empty for the user's own entries.
    pub fn mention_annotation(&self, text: &str, key: &str) -> &'static str {
        if !self.mention_places {
            return "";
        }
        mention_annotation(text, key, &self.mentions)
    }

    /// The translate command's trigger and English for the letters after `/`, against the live command table.
    pub fn translation_source(&self, code: &str) -> Option<(&'static str, String)> {
        translation_source(code, &self.command_table)
    }

    /// The title of a `/` mode row, by the trigger its `pinyin` holds. 插件指令的标题不在这里查：它由 runtime 画在插件注释格里，不进引擎的注释。
    pub fn command_title(&self, trigger: &str) -> Option<&str> {
        command_title(trigger, &self.command_table)
    }

    /// The English dictionary, opened on first use from the generation copy with the resource translations sidecar and the learned-gloss store (candidate_queries.cpp:197-207). The store is a user file because the generation copy is replaced on every new generation and would lose what is written into it; it is `translation-glosses.db` rather than the contract's `gloss_cache.db` because that is the file the host writes and users have (data-formats.md §1.4, §11).
    pub fn english_dictionary(&mut self) -> &EnglishDictionary {
        let paths = &self.paths;
        self.english.get_or_insert_with(|| {
            EnglishDictionary::open(
                &paths.dictionary(assets::ENGLISH_DICTIONARY),
                Some(&paths.resource(assets::TRANSLATIONS)),
                Some(&paths.user(assets::LEARNED_GLOSSES)),
            )
        })
    }

    /// The rows of a local mode for its preedit (prefix letter included); `engine_candidates` are the Japanese provider rows for temporary Japanese.
    pub fn local(
        &mut self,
        mode: LocalInputMode,
        preedit: &str,
        scheme: SchemeType,
        now: &LocalDateTime,
        engine_candidates: &[WordItem],
    ) -> LocalQueryResult {
        // Every local preedit starts with its ASCII prefix letter (candidate_queries.cpp:15-99 strips it with `substr(1)`).
        let code = preedit.get(1..).unwrap_or_default();
        let shuangpin = self.profile;
        let rows = |candidates| LocalQueryResult {
            candidates,
            diagnostic: None,
        };
        match mode {
            LocalInputMode::None => LocalQueryResult::default(),
            LocalInputMode::Unicode => rows(query_unicode(code)),
            LocalInputMode::DateTime => rows(query_date_time(code, now)),
            LocalInputMode::QuickPhrase => merge_quick_phrases(
                code,
                query_quick_phrases(code, &self.paths.dictionary(assets::MAIN_DICTIONARY)),
                &self.quick_phrase_table,
            ),
            LocalInputMode::Emoji => query_emoji(
                code,
                scheme,
                &self.paths.resource(assets::OTHER_DICTIONARY),
                MODE_RESULT_LIMIT,
                shuangpin,
            ),
            LocalInputMode::Kaomoji => query_kaomoji(
                code,
                scheme,
                &self.paths.resource(assets::OTHER_DICTIONARY),
                MODE_RESULT_LIMIT,
                shuangpin,
            ),
            LocalInputMode::SuperJianpin => query_jianpin(
                code,
                scheme,
                &self.paths.dictionary(assets::MAIN_DICTIONARY),
                result_limit(code),
                shuangpin,
            ),
            LocalInputMode::TemporaryEnglish => rows(self.temporary_english(code)),
            LocalInputMode::TemporaryJapanese => rows(engine_candidates.to_vec()),
            LocalInputMode::Expression => rows(query_expression(code)),
            // 输入属于插件指令或内置剪贴板指令时，引擎不列内置表行：行由宿主查过之后写进会话缓存，在那之前由兜底行顶着。
            LocalInputMode::Command
                if self.plugin_command_source(code).is_some()
                    || self.clipboard_command_source(code).is_some() =>
            {
                LocalQueryResult::default()
            }
            LocalInputMode::Command => rows(query_command(code, now, &self.command_table)),
            LocalInputMode::Mention => {
                rows(query_mentions(code, &self.mentions, self.mention_places))
            }
            // 网址模式不查任何候选，只留显示整段预编辑的兜底行。
            LocalInputMode::Url => LocalQueryResult::default(),
            LocalInputMode::Chaizi => rows(query_chaizi(
                code,
                scheme,
                shuangpin,
                self.chaizi_traditional_output,
            )),
            // 符号模式查两张编进引擎的表（分组码与符号名），不发诊断：表总在，输入只是没命中。
            LocalInputMode::Symbol => rows(crate::local::symbol_groups::query_symbol_mode(
                code,
                crate::local::symbol_groups::SYMBOL_MODE_LIMIT,
            )),
        }
    }

    /// The typed text as a Generated row, then the completions of its lowercase form other than the typed word itself (candidate_queries.cpp:62-90).
    fn temporary_english(&mut self, raw: &str) -> Vec<WordItem> {
        if raw.is_empty() {
            return Vec::new();
        }
        let completions = self
            .english_dictionary()
            .query_prefix(&lowercase_prefix(raw), MODE_ENGLISH_LIMIT);
        let mut candidates = Vec::with_capacity(completions.len().saturating_add(1));
        candidates.push(WordItem::new("", raw, 0, CandidateSource::Generated, ""));
        candidates.extend(
            completions
                .into_iter()
                .filter(|candidate| !candidate.word.eq_ignore_ascii_case(raw)),
        );
        candidates
    }

    /// 英文、emoji、颜文字、符号和日文混输行混入拼音列表，规则见 `insert_mixed_rows_with_japanese`。英文第一行默认进 candidate_queries.cpp:101-195 的优先位置（首选之后）。`english_may_lead` 为真、输入拆不成完整音节，且去重后首个英文完全匹配整串时，达到 `minimum_prefix` 或已有个人权重的两到四字母词可以领先。英文和拼音的权重各用自己的尺度（#1040、#1063）。
    /// `japanese` 是调用方判定要混入的一行日文。符号行另要 `symbols_allowed`，光标前缀解码和辅助码激活时传假。`first_page_rows` 是宿主每页的候选数，英文组最多占其中 `EnglishInputOptions::first_page_count` 行。关掉 `mixed_enabled`、离开全拼与双拼、或进入本地模式与专用英文时，原样返回候选。
    #[allow(clippy::too_many_arguments)]
    pub fn mixed(
        &mut self,
        candidates: Vec<WordItem>,
        prefix: &str,
        scheme: SchemeType,
        english: EnglishInputOptions,
        expressive: MixedExpressiveOptions,
        dedicated_english: bool,
        local_mode: LocalInputMode,
        english_may_lead: bool,
        symbols_allowed: bool,
        japanese: Option<MixedJapaneseRow>,
        first_page_rows: usize,
        mixed_enabled: bool,
    ) -> Vec<WordItem> {
        let anything_enabled = mixed_enabled
            && (english.mixed_candidates
                || expressive.emoji_candidates
                || expressive.kaomoji_candidates
                || (expressive.symbol_candidates && symbols_allowed)
                || japanese.is_some());
        if !anything_enabled
            || dedicated_english
            || local_mode != LocalInputMode::None
            || !scheme.allows_english_emoji_mixing()
            || prefix.is_empty()
        {
            return candidates;
        }

        let mut english_rows =
            if english.mixed_candidates && prefix.bytes().all(|byte| byte.is_ascii_lowercase()) {
                if prefix.len() >= english.minimum_prefix.max(4) {
                    self.english_dictionary()
                        .query_prefix(prefix, MIXED_ENGLISH_LIMIT)
                } else if prefix.len() >= 2 {
                    self.english_dictionary()
                        .query_exact(prefix)
                        .into_iter()
                        .collect()
                } else {
                    Vec::new()
                }
            } else {
                Vec::new()
            };
        // 英文粗俗词和蔑称不领先（`offensive_placement`），只在把拼写打全时坐优先位置，与中文粗俗词打全拼写时只让出首选一致。2 到 4 个字母、又能整段切成完整音节的输入（na、ai、bole），英文词和中文争的是同一串字母，查出来的第一行英文不论权重都会坐到首选之后，所以这时还要常见（`english::takes_priority_slot`），用户自己加过或选过、拼写打全了的词除外（`takes_priority_slot_or_own`，只有这一行要查日志）。坐不上的照原来的先后接在列表末尾。
        // 只有查到了英文才算音节完整性：双拼的判定每段要分配一次。下面的优先位置和领先都用这一个结果。
        let whole_syllables =
            !english_rows.is_empty() && spells_whole_syllables(prefix, scheme, self.profile);
        let short_pinyin = (2..=4).contains(&prefix.len()) && whole_syllables;
        let seats_without_journal = |row: &WordItem| {
            if short_pinyin {
                takes_priority_slot(row)
            } else {
                row.pinyin == prefix || !is_offensive_english(&row.word)
            }
        };
        // 都坐得上（最常见的情况）时不分配、不查日志。
        let english_tail = if english_rows.iter().all(seats_without_journal) {
            Vec::new()
        } else {
            let journal = self.paths.user(assets::USER_JOURNAL);
            let (seated, tail) = std::mem::take(&mut english_rows)
                .into_iter()
                .partition(|row| {
                    seats_without_journal(row)
                        || (short_pinyin
                            && takes_priority_slot_or_own(row, |row| {
                                row.pinyin == prefix && has_english_upsert(&journal, &row.pinyin)
                            }))
                });
            english_rows = seated;
            tail
        };
        let shuangpin = self.profile;
        let long_enough = prefix.len() >= MIXED_EXPRESSIVE_MINIMUM_INPUT;
        let (emoji_rows, kaomoji_rows) =
            if long_enough && (expressive.emoji_candidates || expressive.kaomoji_candidates) {
                let others_db = self.paths.resource(assets::OTHER_DICTIONARY);
                let emoji_rows = if expressive.emoji_candidates {
                    query_mixed_emoji(prefix, scheme, &others_db, shuangpin)
                } else {
                    Vec::new()
                };
                let kaomoji_rows = if expressive.kaomoji_candidates {
                    query_mixed_kaomoji(prefix, scheme, &others_db, shuangpin)
                } else {
                    Vec::new()
                };
                (emoji_rows, kaomoji_rows)
            } else {
                (Vec::new(), Vec::new())
            };
        let symbol_rows = if expressive.symbol_candidates && symbols_allowed && long_enough {
            query_mixed_symbols(prefix, scheme, shuangpin)
        } else {
            Vec::new()
        };
        // 短完整词已有个人权重时也允许领先。每次查询只核对取出的同一条显示形式。
        let english_lead = (english_may_lead
            && !whole_syllables
            && english_rows.first().is_some_and(|row| {
                !is_offensive_english(&row.word)
                    && (prefix.len() >= english.minimum_prefix
                        || (!candidates.is_empty()
                            && (2..=4).contains(&prefix.len())
                            && has_matching_user_weight(
                                &self.paths.user(assets::USER_JOURNAL),
                                PersonalDictionaryKind::English,
                                &row.pinyin,
                                &row.word,
                                row.weight,
                            )))
            }))
        .then_some(prefix);
        let mut candidates = insert_mixed_rows_with_japanese(
            candidates,
            english_rows,
            emoji_rows,
            kaomoji_rows,
            symbol_rows,
            english_lead,
            japanese,
            english.first_page_count,
            first_page_rows,
        );
        for row in english_tail {
            if !candidates.iter().any(|item| item.word == row.word) {
                candidates.push(row);
            }
        }
        candidates
    }
}

/// 没有学习记录时整组快捷短语的默认槽位（组前面有几个计位候选），#9702：追加在全部普通候选之后，高频码的短语会落到十几页之外。记每页 `P = max(first_page_rows, 1)` 个、计位的普通候选 `N` 个、短语 `phrases` 条：`N < P` 时返回 `None`，整组照旧接在普通候选之后；否则首页让出 `k = max(min(phrases, ⌊P/2⌋), 1)` 格，槽位是 `max(P - k, 1)`。首页至少留下前一半普通候选，首选永远是普通候选；整组连在一起，放不下的接在下一页开头。
pub(crate) fn default_quick_phrase_slot(
    candidates: &[WordItem],
    phrases: usize,
    first_page_rows: usize,
) -> Option<usize> {
    let page = first_page_rows.max(1);
    let ordinary = candidates
        .iter()
        .filter(|item| counts_toward_quick_phrase_slot(item))
        .count();
    if phrases == 0 || ordinary < page {
        return None;
    }
    let seats = phrases.min(page / 2).max(1);
    Some(page.saturating_sub(seats).max(1))
}

/// 槽位计数的普通候选（`counts_toward_quick_phrase_slot`，quick_phrase_query.cpp:123-143）：固定位置的行、快捷短语自己和混输/在线/插件/联系人行都不算。
pub(crate) fn counts_toward_quick_phrase_slot(item: &WordItem) -> bool {
    if item.fixed_position > 0 {
        return false;
    }
    !matches!(
        item.source,
        CandidateSource::QuickPhrase
            | CandidateSource::CloudSuggestion
            | CandidateSource::CloudPending
            | CandidateSource::AiSuggestion
            | CandidateSource::AiPending
            | CandidateSource::EnglishDictionary
            | CandidateSource::Emoji
            | CandidateSource::Kaomoji
            | CandidateSource::MixedJapanese
            | CandidateSource::Multilingual
            | CandidateSource::Plugin
            | CandidateSource::Contact
    )
}

/// 输入能不能整段切成完整音节。全拼看严格的完整音节（不认纠错和别名），双拼看是不是每两键一个音节；其余方案不让英文、日文领先，按完整算。
pub(crate) fn spells_whole_syllables(
    input: &str,
    scheme: SchemeType,
    profile: &ShuangpinProfile,
) -> bool {
    match scheme {
        SchemeType::Quanpin => crate::pinyin::segment::is_complete_pinyin_input(input),
        SchemeType::Shuangpin => crate::shuangpin::query::is_complete_input(input, profile),
        _ => true,
    }
}

/// 日文混输要混进列表的那一行（来源 `MixedJapanese`），以及它是否领先。
#[derive(Debug, Clone, PartialEq)]
pub struct MixedJapaneseRow {
    pub item: WordItem,
    /// 占首位，否则进优先位置；规则见 `InputSession::mixed_japanese_row`。
    pub lead: bool,
}

/// 每组先按文字与列表、与前面各组去重。英文的第一行放进优先位置（首选之后，有云候选、AI 候选时再往后），其余接在末尾；`english_lead` 是调用方判定英文可以领先的那段输入（拼音拆不开的整段），去重后剩下的第一行英文正好拼出它时占首位，有云候选、AI 候选时也一样，其余英文照旧接在末尾。完全匹配的那行因为和候选重复被去掉时不领先，不拿补全词顶上。emoji、颜文字接在它描绘的那个候选词后面，接不上的排在末尾，见 `anchor_expressive_rows`。
#[cfg(test)]
fn insert_mixed_rows(
    candidates: Vec<WordItem>,
    english: Vec<WordItem>,
    emoji: Vec<ExpressiveRow>,
    kaomoji: Vec<ExpressiveRow>,
    english_lead: Option<&str>,
) -> Vec<WordItem> {
    insert_mixed_rows_with_japanese(
        candidates,
        english,
        emoji,
        kaomoji,
        Vec::new(),
        english_lead,
        None,
        1,
        0,
    )
}

/// `insert_mixed_rows` 再加上日文混输的那一行和符号行。日文行在英文之后、emoji 和颜文字之前放进列表，文字和已有候选（含刚放进去的英文）重复时不加；领先时占首位，英文已经按 `english_lead` 占了首位时排在它后面（下标 1）；不领先时进和英文相同的优先位置（`priority_slot`），排在英文那一行前面。`first_page_count` 是首页最多展示的英文候选数（`EnglishInputOptions::first_page_count`，1–3）：第一行英文进位之后，其余英文紧跟它继续占首页的空位，`first_page_rows`（宿主每页候选数）放不下的照旧接在列表末尾，0 表示不展开。符号行在英文之后、emoji 之前去重，所以和它文字相同的 emoji 行被去掉；比较时 emoji 去掉 U+FE0F，留下不带变体选择符的符号。符号行最后放，见 `place_symbol_rows`。
#[allow(clippy::too_many_arguments)]
fn insert_mixed_rows_with_japanese(
    mut candidates: Vec<WordItem>,
    mut english: Vec<WordItem>,
    mut emoji: Vec<ExpressiveRow>,
    mut kaomoji: Vec<ExpressiveRow>,
    mut symbols: Vec<SymbolRow>,
    english_lead: Option<&str>,
    japanese: Option<MixedJapaneseRow>,
    first_page_count: usize,
    first_page_rows: usize,
) -> Vec<WordItem> {
    if english.is_empty()
        && emoji.is_empty()
        && kaomoji.is_empty()
        && symbols.is_empty()
        && japanese.is_none()
    {
        return candidates;
    }
    // 借用现有候选词并原地筛掉重复项；释放这些借用后再把候选行移入结果。
    let (english_unique, symbol_unique, emoji_unique, kaomoji_unique) = {
        let mut seen = [None; MIXED_DEDUP_CAPACITY];
        let mut seen_length = 0;
        let english_unique = unique_mask(
            english.iter().map(|item| item.word.as_str()),
            &candidates,
            &mut seen,
            &mut seen_length,
        );
        let symbol_unique = unique_mask(
            symbols.iter().map(|row| row.item.word.as_str()),
            &candidates,
            &mut seen,
            &mut seen_length,
        );
        let emoji_unique = unique_mask(
            emoji.iter().map(|row| row.item.word.as_str()),
            &candidates,
            &mut seen,
            &mut seen_length,
        );
        let kaomoji_unique = unique_mask(
            kaomoji.iter().map(|row| row.item.word.as_str()),
            &candidates,
            &mut seen,
            &mut seen_length,
        );
        (english_unique, symbol_unique, emoji_unique, kaomoji_unique)
    };
    retain_masked_rows(&mut english, english_unique);
    retain_masked_rows(&mut symbols, symbol_unique);
    retain_masked_rows(&mut emoji, emoji_unique);
    retain_masked_rows(&mut kaomoji, kaomoji_unique);
    if !symbols.is_empty() {
        // ✔️ 和符号 ✔ 是同一个字形的两种样式，只留符号行。
        emoji.retain(|row| {
            !symbols
                .iter()
                .any(|symbol| same_without_variation_selector(&row.item.word, &symbol.item.word))
        });
    }
    candidates.reserve(
        english.len()
            + emoji.len()
            + kaomoji.len()
            + symbols.len()
            + usize::from(japanese.is_some()),
    );

    let mut english = english.into_iter();
    let mut english_led = false;
    let mut english_seat = None;
    if let Some(first) = english.next() {
        english_led = english_lead.is_some_and(|input| first.pinyin == input);
        let slot = if english_led {
            0
        } else {
            priority_slot(&candidates)
        };
        candidates.insert(slot, first);
        english_seat = Some(slot);
    }
    if let Some(japanese) =
        japanese.filter(|row| !candidates.iter().any(|item| item.word == row.item.word))
    {
        let slot = if japanese.lead {
            usize::from(english_led)
        } else {
            priority_slot(&candidates)
        };
        if let Some(seat) = &mut english_seat {
            *seat += usize::from(slot <= *seat);
        }
        candidates.insert(slot, japanese.item);
    }
    // 首页英文上限（Windows `cn_en_mixed_input_first_page_count`）：第一行之后的英文紧跟它继续占首页的空位，
    // 首页放不下或只有一行时照旧接在列表末尾。第一行总能留位，所以 `first_page_count` 至少能放一个。
    if let Some(seat) = english_seat {
        let room = first_page_rows.saturating_sub(seat + 1);
        let extra = usize::min(first_page_count.saturating_sub(1), room);
        let extra: Vec<WordItem> = english.by_ref().take(extra).collect();
        candidates.splice(seat + 1..seat + 1, extra);
        candidates.extend(english);
    }
    anchor_expressive_rows(&mut candidates, emoji, kaomoji, first_page_rows);
    place_symbol_rows(&mut candidates, symbols);
    candidates
}

/// 九宫格的混排：英文行已经按九宫格自己的规则插进了列表，emoji、颜文字和符号按与 26 键相同的规则去重、定位（`insert_mixed_rows_with_japanese`）。
pub(crate) fn insert_expressive_rows(
    candidates: Vec<WordItem>,
    emoji: Vec<ExpressiveRow>,
    kaomoji: Vec<ExpressiveRow>,
    symbols: Vec<SymbolRow>,
) -> Vec<WordItem> {
    insert_mixed_rows_with_japanese(
        candidates,
        Vec::new(),
        emoji,
        kaomoji,
        symbols,
        None,
        None,
        0,
        0,
    )
}

/// 两段文字去掉 U+FE0F（emoji 样式的变体选择符）后相同。
fn same_without_variation_selector(left: &str, right: &str) -> bool {
    left.chars()
        .filter(|&character| character != '\u{FE0F}')
        .eq(right.chars().filter(|&character| character != '\u{FE0F}'))
}

/// 符号行接在它名称那个词（锚定词）后面，同一个词后面先符号、再 emoji、再颜文字（emoji 已经接好，插在锚定词下标 + 1 就把它们推到后面）：
///
/// - 锚定词在候选里：紧跟在第一个锚定词后面，几个名称给出同一个符号时取其中排得最靠前的；输入含糊（单音节名称、两个字母的首字母）时最早排在 `SYMBOL_AMBIGUOUS_SLOT`。
/// - 锚定词不在候选里：全拼两个音节以上和拉丁名称排在 `SYMBOL_UNANCHORED_SLOT`，单音节和首字母匹配不出。
///
/// 所有位置都 ≥ 1，列表空时不加，所以混排时符号不占首位。混排之后名称词还可能被挪走（只出单字、固定位置），那一步由 `keep_expressive_rows_off_the_lead` 兜住。位置超过列表长度时接在末尾。
fn place_symbol_rows(list: &mut Vec<WordItem>, mut symbols: Vec<SymbolRow>) {
    if symbols.is_empty() || list.is_empty() {
        return;
    }
    debug_assert!(symbols.len() <= MIXED_SYMBOL_LIMIT);
    // （插在第几行，组内第几行），排好序就是插入的先后。
    let mut placed = [(0_usize, 0_usize); MIXED_SYMBOL_LIMIT];
    let mut placed_length = 0;
    let length = list.len();
    with_first_position(list, |first_position| {
        for (index, row) in symbols.iter().enumerate() {
            let anchor = row
                .anchors
                .iter()
                .filter_map(|anchor| first_position(anchor))
                .min();
            let slot = match anchor {
                Some(anchor) if row.ambiguous => (anchor + 1).max(SYMBOL_AMBIGUOUS_SLOT),
                Some(anchor) => anchor + 1,
                None if row.unanchored => SYMBOL_UNANCHORED_SLOT,
                None => continue,
            };
            placed[placed_length] = (slot.min(length), index);
            placed_length += 1;
        }
    });
    let placed = &mut placed[..placed_length];
    placed.sort_unstable();
    // 从后往前插：后面的插入不移动前面的位置；同一个位置倒着插，插完正好是查询的先后。
    for &(slot, index) in placed.iter().rev() {
        list.insert(slot, std::mem::take(&mut symbols[index].item));
    }
}

/// 混排的 emoji、颜文字和符号行（来源 `Emoji`、`Kaomoji`）总跟在一个词后面，混排时不占首位；但混排之后列表还会变：只出单字筛掉了多字的名称词，固定位置把名称词挪到了后面，接在它后面的行就顶到了首位，空格会直接上屏它（W#842）。这一步在列表定型后补救：首位是这些行时，把后面第一个能挪的词提到首位，它前面的这些行各往后挪一位，填上它空出来的位置。
///
/// 能挪的词是没有固定位置、也不坐在线座位（云候选、AI）的行，前面夹着的固定词和在线行原地不动；没有这样的词时退而取第一个普通词（固定位置的词也算），仍然不碰在线行（占位席位不能被选中，Windows 候选窗也不画它，见 #11896）。整个列表都是这些行、或只剩在线行时不动。
pub(crate) fn keep_expressive_rows_off_the_lead(list: &mut [WordItem]) {
    let expressive = |item: &WordItem| {
        matches!(
            item.source,
            CandidateSource::Emoji | CandidateSource::Kaomoji
        )
    };
    if !list.first().is_some_and(expressive) {
        return;
    }
    let Some(word) = list
        .iter()
        .position(|item| {
            !expressive(item) && item.fixed_position == 0 && !item.source.takes_online_seat()
        })
        .or_else(|| {
            // 没有能挪的词时退而取第一个非表情行；在线行（云候选、AI 行和它们的占位席位）仍然原地不动。
            // 占位席位不是词，也选不中，Windows 候选窗还不画它，把它提到首位会让整页一个高亮行也没有（#11896）。
            list.iter()
                .position(|item| !expressive(item) && !item.source.takes_online_seat())
        })
    else {
        return;
    };
    // 从词的位置往前，逐个和前面的表情、符号行交换：词换到首位，这些行按原来的先后各占下一个这样的位置，中间的词不动。
    let mut at = word;
    for earlier in (0..word).rev() {
        if expressive(&list[earlier]) {
            list.swap(earlier, at);
            at = earlier;
        }
    }
}

/// 把「某个词在列表里第一次出现的位置」交给 `use_positions`。短列表直接线性找，不分配堆内存；26 键的列表常有几百行（`ji` 七百多行），每个词都从头扫一遍太慢，先把候选词连同位置排好序再二分查找，同一个词出现几次时取最前面的位置。
fn with_first_position<R>(
    list: &[WordItem],
    use_positions: impl FnOnce(&dyn Fn(&str) -> Option<usize>) -> R,
) -> R {
    if list.len() <= EXPRESSIVE_ANCHOR_LINEAR_LIMIT {
        use_positions(&|word: &str| list.iter().position(|candidate| candidate.word == word))
    } else {
        let mut words: Vec<(&str, usize)> = list
            .iter()
            .enumerate()
            .map(|(at, candidate)| (candidate.word.as_str(), at))
            .collect();
        words.sort_unstable();
        use_positions(&|word: &str| {
            let at = words.partition_point(|(known, _)| *known < word);
            words
                .get(at)
                .filter(|(known, _)| *known == word)
                .map(|(_, position)| *position)
        })
    }
}

/// 英文第一行默认的位置：首选之后；有云候选时在它之后。AI 候选不算：引擎把 AI 行排在最后，第一条显示在第一页最后一格（input-runtime 的 `normalize_online_slots`），英文行的位置因此在回答到达前后不变（#6888）。拼音拆不开、英文完全匹配时不用它，英文直接占首位（见 `insert_mixed_rows`）。
fn priority_slot(candidates: &[WordItem]) -> usize {
    let has_cloud = candidates.iter().any(|item| {
        matches!(
            item.source,
            CandidateSource::CloudSuggestion | CandidateSource::CloudPending
        )
    });
    (1 + usize::from(has_cloud)).min(candidates.len())
}

/// 一行 emoji 或颜文字的某个关键词正好是某个候选词时，紧接在第一个这样的候选后面；同一个词后每组只保留一行，其余行按查询顺序排到末尾，避免表情连续挤占首页。它总跟在一个词后面，所以不会占首选。接不上任何候选的行每组只留前 `MIXED_RESULT_LIMIT` 行，emoji 在前，排在列表末尾。只对插入前的行找词，混入的行不互相接。容量由调用方预留；有关键词时为候选词的有序索引分配一次。
fn anchor_expressive_rows(
    list: &mut Vec<WordItem>,
    mut emoji: Vec<ExpressiveRow>,
    mut kaomoji: Vec<ExpressiveRow>,
    first_page_rows: usize,
) {
    // （接在第几行后面，组，组内第几行），按字典序排好就是插入的先后。
    let mut anchored = [(0_usize, 0_usize, 0_usize); MIXED_FETCH_LIMIT * 2];
    let mut anchored_length = 0;
    let mut placed = [0_u64; 2];
    let mut anchored_slots = [(0_usize, 0_usize); MIXED_FETCH_LIMIT * 2];
    let mut anchored_slots_length = 0;
    let any_keywords = emoji
        .iter()
        .chain(kaomoji.iter())
        .any(|row| !row.keywords.is_empty());
    if any_keywords {
        let mut add_anchors = |first_position: &dyn Fn(&str) -> Option<usize>| {
            for (group, rows) in [&emoji, &kaomoji].into_iter().enumerate() {
                debug_assert!(rows.len() <= MIXED_FETCH_LIMIT);
                for (index, row) in rows.iter().enumerate() {
                    let anchor = row
                        .keywords
                        .split_whitespace()
                        .filter_map(first_position)
                        .min();
                    if let Some(anchor) = anchor {
                        let already_placed = anchored_slots[..anchored_slots_length]
                            .iter()
                            .filter(|&&(known_group, known_anchor)| {
                                known_group == group && known_anchor == anchor
                            })
                            .count()
                            >= MIXED_ANCHORED_RESULT_LIMIT;
                        if already_placed {
                            continue;
                        }
                        anchored[anchored_length] = (anchor, group, index);
                        anchored_length += 1;
                        anchored_slots[anchored_slots_length] = (group, anchor);
                        anchored_slots_length += 1;
                    }
                }
            }
        };
        with_first_position(list, |first_position| add_anchors(first_position));
    }
    let anchored = &mut anchored[..anchored_length];
    anchored.sort_unstable();
    let mut selected = [(0_usize, 0_usize, 0_usize); MIXED_FETCH_LIMIT * 2];
    let mut selected_length = 0;
    let mut inserted_before = 0;
    let enforce_first_page_limit = first_page_rows > 0 && list.len() >= first_page_rows;
    let mut first_page_expressive = list
        .iter()
        .take(first_page_rows)
        .filter(|item| {
            matches!(
                item.source,
                CandidateSource::Emoji | CandidateSource::Kaomoji
            )
        })
        .count();
    for &(anchor, group, index) in anchored.iter() {
        let position = anchor + 1 + inserted_before;
        let in_first_page = enforce_first_page_limit && position < first_page_rows;
        if in_first_page && first_page_expressive >= MIXED_FIRST_PAGE_EXPRESSIVE_LIMIT {
            continue;
        }
        selected[selected_length] = (anchor, group, index);
        selected_length += 1;
        inserted_before += 1;
        placed[group] |= 1 << index;
        if in_first_page {
            first_page_expressive += 1;
        }
    }
    // 从后往前插：后面的插入不移动前面的锚点；同一个锚点倒着插，插完正好是要的先后。
    for &(anchor, group, index) in selected[..selected_length].iter().rev() {
        let rows = if group == 0 { &mut emoji } else { &mut kaomoji };
        list.insert(anchor + 1, std::mem::take(&mut rows[index].item));
    }
    for (group, rows) in [emoji, kaomoji].into_iter().enumerate() {
        list.extend(
            rows.into_iter()
                .enumerate()
                .filter(|(index, _)| placed[group] & (1 << index) == 0)
                .take(MIXED_RESULT_LIMIT)
                .map(|(_, row)| row.item),
        );
    }
}

/// 用位掩码原地移除重复行，保留首次出现的顺序和原列表容量。
fn retain_masked_rows<T>(rows: &mut Vec<T>, mut mask: u64) {
    let mut index = 0;
    rows.retain(|_| {
        let keep = mask & 1 != 0;
        mask >>= 1;
        index += 1;
        debug_assert!(index <= u64::BITS as usize);
        keep
    });
}

/// 用位掩码记录每组候选的首次出现，避免为受协议限制的短列表分配布尔数组。
fn unique_mask<'a>(
    words: impl Iterator<Item = &'a str>,
    existing: &[WordItem],
    seen: &mut [Option<&'a str>; MIXED_DEDUP_CAPACITY],
    seen_length: &mut usize,
) -> u64 {
    words.enumerate().fold(0, |mask, (index, word)| {
        debug_assert!(index < u64::BITS as usize);
        let duplicate = existing
            .iter()
            .any(|candidate| candidate.word.as_str() == word)
            || seen[..*seen_length]
                .iter()
                .flatten()
                .any(|seen| *seen == word);
        if duplicate {
            return mask;
        }
        seen[*seen_length] = Some(word);
        *seen_length += 1;
        mask | (1_u64 << index)
    })
}


