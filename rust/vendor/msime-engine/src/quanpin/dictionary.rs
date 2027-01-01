//! `QuanpinDictionary` (`R/quanpin/quanpin_dictionary.cpp`, quanpin.md §4, §6, §7.5-§7.7, §9.9, §11, §13, §14): the query pipeline and its caches, plus the canonical-pinyin phrase writer learning uses (pins, removals and frequency learning go through `user_dictionary` directly, see `ime::registry`).

use std::borrow::Cow;
use std::cell::RefCell;
use std::collections::hash_map::DefaultHasher;
use std::collections::{HashMap, HashSet};
use std::hash::{Hash, Hasher};
use std::ops::{Deref, DerefMut};
use std::sync::{Arc, RwLockReadGuard};
use std::time::Duration;

use crate::assets::{MAIN_DICTIONARY, NEURAL_MODEL_KEYBOARD, USER_JOURNAL};
use crate::cache::FifoCache;
use crate::dictionary::pinyin::{PinyinDatabase, INSERTED_WEIGHT};
use crate::dictionary::DictRow;
use crate::error::{EngineError, Result};
use crate::ime::online_batch::{
    replace_cached_online_candidate_batch, replace_online_candidate_batch,
};
use crate::lattice::decode::{
    decode_constrained_sentences, decode_pinned, BeamPrefixCache, BeamResume, BigramMemo,
    PinnedSpan, SentenceNgramTables, SENTENCE_PATHS,
};
use crate::lattice::merge::{
    decode_lattice, decode_lattice_borrowed, lattice_accepts_pinyin_segments, merge_decoded,
    merge_decoded_borrowed, whole_sentence_insert_position, DecodedSentences,
};
use crate::lattice::neural::{
    shared_sentence_model, NeuralReranker, CONTEXT_CHARACTERS, MAX_RERANK_PATHS,
};
use crate::lattice::personal::{PersonalNgram, PersonalTransition};
use crate::lattice::{SentencePath, TypoEdgeSource};
use crate::paths::RuntimePaths;
use crate::pinyin::fuzzy::{
    fuzzy_abbreviation_paths, fuzzy_segmentations, fuzzy_variant_count, FUZZY_SEGMENTATION_LIMIT,
};
use crate::pinyin::graph::{
    build_syllable_graph, enumerate_complete_segmentations, SYLLABLE_GRAPH_PATH_LIMIT,
};
use crate::pinyin::jianpin::{split_initial_token_paths, QuerySource};
use crate::pinyin::segment::{
    cut_pinyin_by_mode, is_complete_pinyin_input, join_segments, split_segments, CutMode,
};
use crate::pinyin::syllables::{
    has_only_complete_pinyin_segments, is_intact, is_prefix, normalize_umlaut_aliases,
    sparse_pinyin_fallback_segments, syllable_matches_incomplete_prefix,
};
use crate::shared_string::SharedString;
use crate::text::{count_han_chars, last_characters};
use crate::time::Instant;
use crate::types::{
    autocorrect_type, fuzzy_rule, CandidateSource, FirstPageRows, FuzzyPinyinOptions,
    PersonalDictionaryKind, SentenceAssociationOptions, WordItem,
};
use crate::user_dictionary::journal::{record_user_insert, UserWeights};
use crate::user_dictionary::ngram_store::PersonalNgramStore;
use crate::user_dictionary::typo_profile::PersonalTypoProfile;

use super::fuzzy_completion_order::{
    lead_whole_fuzzy_before_completion, mark_fuzzy_tail_completions,
};
use super::series::{
    append_unique_words, defer_pooled_sentences, fold_reading, has_corrected_cut,
    lead_literal_abbreviation_phrases, lead_literal_mixed_abbreviation_words,
    mark_autocorrect_candidates, merge_alternative_rows, merge_alternative_segmentations,
    merge_series_by_coverage, merge_series_by_coverage_borrowed, resolve_series_query,
    series_cache_key, trailing_er_abbreviation, SeriesResolution,
    ALTERNATIVE_SEGMENTATION_CANDIDATE_LIMIT, AUTOCORRECT_CUT_KBEST, LONGER_PHRASE_EXTRA_SYLLABLES,
    LONGER_PHRASE_LIMIT, MAX_SYLLABLES_FOR_MULTIPLE_SEGMENTATIONS, SPARSE_LONGER_PHRASE_LIMIT,
    SPARSE_PHRASE_WORD_TARGET,
};
use super::typo_edges::{collect_typo_edges, EditWindowCache, EDIT_WINDOW_CACHE_CAPACITY};

#[cfg(test)]
mod marking_buffer_tests;

mod middle_initial;
mod page_copy;
mod path_page;

use path_page::PathPage;

pub const CACHE_CAPACITY: usize = 64;
/// 对外只暴露前 80 条（宿主 MAX_CANDIDATES）；热路径内部只保留略多于 80 条，
/// 避免每次按键克隆/排序数百条永不展示的候选（实测 dict 段 8ms 的主因）。
pub const HOT_RESULT_LIMIT: usize = 96;
/// 进程级模糊候选热缓存容量上限（旧拥有型 + 新共享型各一份；按真实输入压测，
/// 512 条在常见输入覆盖后常驻堆约 5 MB，收敛到 96 条保留热键命中并限制常驻内存）。
const HOT_FUZZY_CACHE_CAPACITY: usize = 48;
/// 只读词典模糊路径结果的全局热缓存（键：规则位 + 切分串）。
static HOT_FUZZY_CACHE: std::sync::OnceLock<std::sync::Mutex<std::collections::HashMap<(u32, String), Vec<WordItem>>>> =
    std::sync::OnceLock::new();
/// v0.9.101：模糊热结果的只读共享缓存（按规则分组、按切分串借用查询，无 key String 分配）。
/// 热路径直接借出 Arc<Vec<WordItem>> 并与精确结果合并，消除每键整份模糊候选 Vec 克隆。
static HOT_FUZZY_ARC_CACHE: std::sync::OnceLock<
    std::sync::Mutex<std::collections::HashMap<u32, std::collections::HashMap<String, Arc<Vec<WordItem>>>>>,
> = std::sync::OnceLock::new();

/// 释放进程级模糊候选缓存（宿主 shutdown/内存回收时调用）。
pub fn clear_hot_fuzzy_caches() {
    if let Some(cache) = HOT_FUZZY_CACHE.get() {
        if let Ok(mut map) = cache.lock() { map.clear(); }
    }
    if let Some(cache) = HOT_FUZZY_ARC_CACHE.get() {
        if let Ok(mut map) = cache.lock() { map.clear(); }
    }
}
pub const TYPO_SPAN_CACHE_CAPACITY: usize = 96;
/// 词网格的跨度查询结果按跨度缓存的条数。九键每按一键要对几十条切分各解一次词网格，这些切分大量共用同样的跨度，下一键又会重复上一键的大部分跨度，所以容量按一次长输入里出现的不同跨度数来定。
pub const LATTICE_SPAN_CACHE_CAPACITY: usize = 64;
/// 按切分缓存的词典原始行（`query_segments_keyed_flat`、单字母的 `query_initial`、`query_longer_phrases` 和模糊前缀的批量查询）每种的条数。`cache` 只有 128 条，九键一键的几十条切分会把它整个挤掉；这一层只存与查询方式无关的词典行，命中时与直接查库完全一样。
pub const ROW_CACHE_CAPACITY: usize = 64;
/// 按音节缓存的整句解码结果条数。九键每按一个数字要对二十条上下的切分各解一次整句，其中约三分之一是同一次刷新或上一个数字已经解过的音节串（同一条备选切分挂在好几条九键路径下）；一个长词打下来不同的音节串有两三百条。每条只存解码出的几条句子，内存很小。
pub const SENTENCE_DECODE_CACHE_CAPACITY: usize = 128;
/// `RowCacheBatch` 一段读事务最长持续的时间。词典的忙等待上限 `BUSY_TIMEOUT` 是 250 ms，这一段要远小于它，别的连接提交时才不会因为一次长刷新等到超时。
const ROW_CACHE_BATCH_SPAN: Duration = Duration::from_millis(20);
/// A single-letter query returns at most this many rows until `expand_initial_candidates`.
pub const INITIAL_CANDIDATE_LIMIT: usize = 24;
pub const SPARSE_FALLBACK_THRESHOLD: usize = 8;
/// Twice the series cache's capacity: more keys than that cannot all still be cached.
pub const PERSONAL_SCORED_KEY_LIMIT: usize = 256;
/// The reference's `INT_MAX` row limit, kept as a finite value so every `LIMIT` bind stays in range.
pub(crate) const UNLIMITED_ROWS: usize = i32::MAX as usize;
/// The budget of fuzzy paths one `fuzzy_candidates` call may query, shared by every prefix length (QD:1691).
const FUZZY_PATH_BUDGET: usize = 128;
/// 随附词库最长词表为 tbl_7_*（7 个音节）；tbl_others_* 只有用户长词，随附词库为空。
/// 长句输入（>7 音节）时逐键回查所有前缀会让候选查询随已输入音节数线性变慢，
/// 而 >7 音节的前缀本来查不到任何随附词库行，直接跳过不改变候选语义。
const MAX_DICTIONARY_SYLLABLES: usize = 7;
const FUZZY_ROW_LIMIT: usize = 128;
// k-best 纠错切分最多 9 条（合法全拼输入的纠错读法连主读法一起延后，见 `SeriesResolution::deferred_corrected_cuts`），再加上完整音节图最多 32 条。
const ALTERNATIVE_SEGMENTATION_SEEN_CAPACITY: usize =
    AUTOCORRECT_CUT_KBEST + SYLLABLE_GRAPH_PATH_LIMIT;
/// 纠错整句扣掉罚分后每处纠错比字面整句高出这么多，就坐第一条整句后面（第二位），不再排到整句块之后。胜过得更多的（`typo_lead_margin`，50）坐首位。整句块有好几条读法，块后的纠错句在手机候选栏上常常看不到：xianziawodayoduanhua 的「现在我打一段话」高出字面整句很多，却排在三条不成句的读法后面。罚分折扣 0.25（`QUANPIN_TYPO_PENALTY_SCALE`）下，10396 条原句里出纠错整句的 702 条、每处高出的中位数 4.4，超过 20 的 38 条，其中字面整句本来就是原句的只有 2 条（坐第二位不动首选，只把第二条字面读法往后挪一格）；1812 条合法拼音打错集里超过 20 的 503 条。
pub const TYPO_SECOND_SEAT_MARGIN: f64 = 20.0;
/// The masks whose lists depend on the typo profile and carry typo sentences.
const TYPO_EDGE_TYPES: u32 = autocorrect_type::TRANSPOSITION
    | autocorrect_type::NEIGHBOR
    | autocorrect_type::MISSING_OR_EXTRA;

#[derive(Clone)]
struct CachedResolution {
    key: String,
    resolution: SeriesResolution,
}

/// 同一输入按可用的别名类型复用自动切分，常见的全开和全关路径无需分配额外槽位。
#[derive(Clone, Default)]
struct CachedSegments {
    literal: Option<Vec<String>>,
    correction: Option<Vec<String>>,
    partial: Vec<(u32, Vec<String>)>,
}

impl CachedSegments {
    fn get(&self, mode: CutMode) -> Option<&Vec<String>> {
        match mode {
            CutMode::Greedy => self.literal.as_ref(),
            CutMode::Correction => self.correction.as_ref(),
            CutMode::CorrectionTypes(types) => self
                .partial
                .iter()
                .find_map(|(key, segments)| (*key == types).then_some(segments)),
        }
    }

    fn remember(&mut self, mode: CutMode, segments: Vec<String>) {
        match mode {
            CutMode::Greedy => self.literal = Some(segments),
            CutMode::Correction => self.correction = Some(segments),
            CutMode::CorrectionTypes(types) => self.partial.push((types, segments)),
        }
    }
}

#[derive(Clone)]
struct CachedFuzzyCandidates {
    rules: u32,
    segmentation: String,
    candidates: Vec<WordItem>,
}

#[derive(Clone)]
struct CachedDirectJianpin {
    rules: u32,
    raw: String,
    items: Vec<WordItem>,
}

#[derive(Clone)]
struct CachedFuzzyRows {
    rules: u32,
    /// 展开路径用的上限，经 [`fuzzy_row_key_limit`] 归一：路径不受上限截断时记作 `FUZZY_SEGMENTATION_LIMIT`，所以同一段读音在不同的剩余预算下仍是同一项。
    limit: usize,
    /// 这段读音，也是命中时每个候选的 `pinyin`：各候选与缓存共用这一份。
    typed: SharedString,
    /// 这一项查过的模糊路径条数。路径只由规则、上限和这段读音决定，所以命中时直接按它扣预算，不再把路径算一遍。
    path_count: usize,
    rows: Vec<FuzzyRow>,
}

/// 模糊前缀页的一行。文字字段是 `SharedString`，投影成候选时只加引用计数，候选与缓存页共用同一份字符串；任何一边原地改写时按写时复制先复制。
#[derive(Clone, Debug, PartialEq)]
struct FuzzyRow {
    key: SharedString,
    value: SharedString,
    weight: i64,
}

impl From<DictRow> for FuzzyRow {
    fn from(row: DictRow) -> Self {
        Self {
            key: row.key.into(),
            value: row.value.into(),
            weight: row.weight,
        }
    }
}

#[derive(Clone)]
struct CachedDecode {
    /// 解码时个人模型的版本；模型一变，条目作废。
    personal_version: u64,
    /// 本次解码是否展开了模糊跨度；命中解码缓存时据此决定是否标记模糊整句。
    fuzzy_expanded: bool,
    decoded: DecodedSentences,
}

#[derive(Clone)]
struct CachedLatticeSpan {
    span_limit: usize,
    span: String,
    rows: Vec<DictRow>,
}

enum ColdRows {
    Transfer,
    Borrow,
}

enum ProjectedRows {
    Selected(Vec<WordItem>),
    /// 只供借用冷页使用，谓词已全部接受，尚未复制字段。
    All,
}

impl From<Vec<WordItem>> for ProjectedRows {
    fn from(rows: Vec<WordItem>) -> Self {
        Self::Selected(rows)
    }
}

impl ProjectedRows {
    fn selected(self) -> Vec<WordItem> {
        match self {
            Self::Selected(rows) => rows,
            Self::All => unreachable!("只有借用冷页可以延后复制"),
        }
    }
}

/// The reference answered a failed write with `ERROR_CODE` and no message; callers map any failure to their own diagnostic.
const DICTIONARY_UNAVAILABLE: &str = "Pinyin dictionary is unavailable";
const ENTRY_REJECTED: &str = "Pinyin does not spell the word one syllable per character";

/// `QuanpinDictionary::row_cache_batch` 开的批，通过它调用词典的方法；丢弃时（包括 panic 展开时）提交读事务、恢复逐条对版本。
pub struct RowCacheBatch<'a> {
    dictionary: &'a mut QuanpinDictionary,
}

impl Deref for RowCacheBatch<'_> {
    type Target = QuanpinDictionary;

    fn deref(&self) -> &QuanpinDictionary {
        self.dictionary
    }
}

impl DerefMut for RowCacheBatch<'_> {
    fn deref_mut(&mut self) -> &mut QuanpinDictionary {
        self.dictionary
    }
}

impl Drop for RowCacheBatch<'_> {
    fn drop(&mut self) {
        self.dictionary.row_cache_batch = None;
        self.dictionary.database.end_read();
    }
}

pub struct QuanpinDictionary {
    database: PinyinDatabase,
    paths: RuntimePaths,
    sentence_tables: SentenceNgramTables,
    typo_profile: Arc<PersonalTypoProfile>,
    /// The profile generation the cached lists were built under.
    typo_generation: u64,
    personal: Arc<PersonalNgramStore>,
    /// The personal model version the personal-scored lists were built under.
    personal_version: u64,
    /// Series keys whose lists were scored with the personal model, dropped when its version moves.
    personal_scored_keys: HashSet<String>,
    /// 每条切分的词典页，完整展开页保留原来的拥有型表示。
    cache: FifoCache<String, PathPage>,
    /// Whole answers per series key, including online rows.
    series_cache: FifoCache<String, Vec<WordItem>>,
    segmentation_cache: FifoCache<String, CachedSegments>,
    /// Survives `reset_cache`: a resolution depends only on the input and the static correction tables, never on dictionary rows.
    resolution_cache: FifoCache<u64, CachedResolution>,
    /// Fuzzy rows are dictionary-dependent, but their composite key is indexed by hash so a cache hit does not allocate a formatted string.
    fuzzy_cache: FifoCache<u64, CachedFuzzyCandidates>,
    /// Rows of typo-variant span keys, empty answers included. Dictionary rows only, so it is cleared with the other caches.
    typo_span_cache: FifoCache<String, Vec<DictRow>>,
    /// 字母级纠错每个窗口的改法；只取决于字面音节和纠错开关，词库换代也不用清。
    typo_edit_cache: EditWindowCache,
    /// 词网格每个跨度的 `query_lattice_span` 结果，空结果也存。哈希只做索引，命中后再核对上限和原样跨度，避免每次命中都拼接键字符串。
    lattice_span_cache: FifoCache<u64, CachedLatticeSpan>,
    /// 每条切分的 `query_segments_keyed_flat` 结果，键是切分本身；单字母首屏与完整 `query_initial` 行分别以前缀 `\u{1}`、`\u{2}` 区分。
    segment_row_cache: FifoCache<String, Vec<DictRow>>,
    /// 每条切分的 `query_longer_phrases` 结果，键是切分本身。
    longer_row_cache: FifoCache<String, Vec<DictRow>>,
    /// v0.9.96：多字母简拼整句合成结果缓存（DP 生成，有界 64；只含合成整句，不污染普通词典页）。
    initialism_sentence_cache: FifoCache<String, Vec<WordItem>>,
    /// v0.9.129：整串简拼直查结果缓存（含空结果；跨键复用，避免每个未完整前缀重复查库/构造词条）。
    direct_jianpin_cache: FifoCache<u64, CachedDirectJianpin>,
    /// v0.9.95：单字母展开后的完整首字母表行（只读主词典，不随会话 commit/reset 清空；
    /// 只对 26 个首字母生效，内存上限为这些首字母的全部行，避免每次重开组字重复全表 SQL）。
    expanded_initial_cache: HashMap<String, Vec<WordItem>>,
    /// `fuzzy_candidates` 里每个前缀那一次批量查询的结果，键是模糊规则、路径上限和前缀切分；三者定下来，查的路径和返回的行就定了。
    fuzzy_row_cache: FifoCache<u64, CachedFuzzyRows>,
    /// 上面四个行缓存填入时的 `PRAGMA data_version`。它们只存词典行，随其他缓存一起清空；此外每次真正计算一个查询前都对一次版本，别的连接写过词典就先清掉，所以命中的行永远和此刻直接查库一样，不会像 `cache` 那样等到下次 `reset_cache_if_database_changed` 才更新。
    row_cache_version: Option<i64>,
    /// `RowCacheBatch` 存活期间为当前这段读事务开始的时刻：版本在这段开始时对过，段内的查询不再逐条对；一段超过 `ROW_CACHE_BATCH_SPAN` 就提交、重开并重新对版本。
    row_cache_batch: Option<Instant>,
    /// 外部词典版本检查节流（PRAGMA data_version 实测约 3–4ms/次；250ms 检查一次，进程内写入显式清缓存）。
    last_db_ping: Option<Instant>,
    last_row_version_ping: Option<Instant>,
    /// 词网格解码查二元分的备忘，跨查询保留；表不变它就一直有效，见 `BigramMemo`。
    bigram_memo: RefCell<BigramMemo>,
    /// 整句解码结果，键见 `sentence_decode_key`。解码只取决于音节、词典行、n 元表、个人模型和整句选项：词典行变了随行缓存清空，个人模型按条目记的版本核对，整句选项和纠错资料变了在各自的 setter 里清空。
    sentence_decode_cache: FifoCache<String, CachedDecode>,
    /// 最近几张整句图的非末列束状态，没命中 `sentence_decode_cache` 的解码从共用前缀的那张图接着解（`BeamPrefixCache`）。与 `sentence_decode_cache` 一起清空，个人模型版本另在每张存档里核对。
    beam_prefixes: BeamPrefixCache,
    rerankers: Vec<NeuralReranker>,
    /// 拼整句时给前缀打分的模型（`QueryRequest::sentence_scorer`），见 `lattice::decode::BeamModel`。换了就清掉整句缓存。
    sentence_scorer: crate::ordering::SentenceScorerHandle,
    /// 束搜索里模型分的备忘：文字 → 逐字平均对数概率，只对 `rescoring_context` 这一段上文和 `beam_model_owner` 这个模型成立，上文变了或换成另一个模型就清空。同一句话每次按键都重解一遍，前面几列的假设和上一键一样，备忘里都有，只有新的一列要跑模型。
    beam_model_memo: RefCell<HashMap<String, f32>>,
    /// 备忘里的分是哪个模型打的。拿掉打分器（换成 `None`）时备忘留着：跑不进逐键预算的设备上，模型只在停顿时挂上来重解（runtime 的 `settle_deferred_scorer`），一次停顿可能分几片才解完，每一片和下一次停顿都要接着用前面打过的分。只用来认出是不是同一个模型，所以是弱引用：「增强」关掉后模型照样放开，而弱引用还在时那块分配不会被新的模型占用，认不错。
    beam_model_owner: Option<std::sync::Weak<dyn crate::ordering::SentenceScorer>>,
    /// 这次查询的主读法的音节。整句打分器只进它的束搜索：同一串拼音的备选切分（`nian'gao` 之外的 `ni'an'ga'o`）每个都要整句解一遍，都让模型打分，一次按键要跑五六遍模型。
    beam_model_segments: Vec<String>,
    /// octagram `.gram` 语法模型；路径由 `set_sentence_association` 给定、经
    /// `GramDb::shared` 进程内共享，缺失或非法时为 `None` 退回无搭配打分。
    collocation_db: Option<Arc<crate::lattice::octagram::GramDb>>,
    sentence_fuzzy: FuzzyPinyinOptions,
    sentence_alternatives: bool,
    /// 每条切分至少解出几条整句读法，0 为默认的 [`SENTENCE_PATHS`]；宿主挂了逐键打分器时由 runtime 经 `QueryRequest::sentence_pool` 给出。
    sentence_pool: usize,
    sentence_association: SentenceAssociationOptions,
    /// 首页放得下几行，决定全长组的补全词是按权重并进来还是接在整组末尾；来自宿主的每页候选数（`QueryRequest::first_page_rows`）。存成 `FirstPageRows` 是为了让 0 在这里没有入口，全拼和九键的「0 当 1」只在 `FirstPageRows::new` 做一次。
    first_page_rows: FirstPageRows,
    rescoring_context: String,
    /// The reading and mask of the query being answered; marking and the typo edges read them within that query.
    pinyin_segmentation: String,
    /// Every non-primary correction cut, joined; marking compares against them on every query, cached or not.
    alternative_segmentations: Vec<String>,
    /// 这次查询的输入是合法全拼、纠错读法整组排在字面读法后面（`SeriesResolution::deferred_corrected_cuts`）；标记之后带纠错标记的行再统一挪到第二页开头，模糊音按字母数重排也挪不回首页。
    corrected_rows_deferred: bool,
    current_autocorrect_types: u32,
}

impl QuanpinDictionary {
    /// 这份词库的粗俗词表（词库带 `sentence_excluded` 时是那张表，否则是内嵌表），拼整句和候选排位读同一张。
    pub(crate) fn offensive_words(&self) -> &crate::lattice::offensive::OffensiveWords {
        self.sentence_tables.offensive_words()
    }

    /// Opens the generation's `msime-pinyin.db`, loads the n-gram tables, the personal context store and the typo profile off the keystroke path, and warms the statement cache (QD:231-268).
    pub fn new(paths: &RuntimePaths) -> Self {
        let database = PinyinDatabase::open(&paths.dictionary(MAIN_DICTIONARY));
        database.warm_up();
        // 构造时预热并保留表；共享缓存淘汰不能让按键查询重新映射和检查整张表。
        let mut sentence_tables = SentenceNgramTables::load(paths);
        sentence_tables.set_offensive_words(database.offensive_words());
        let journal = paths.user(USER_JOURNAL);
        let personal = PersonalNgramStore::for_journal(&journal);
        drop(personal.model());
        let personal_version = personal.version();
        let typo_profile = PersonalTypoProfile::shared(&journal);
        let typo_generation = typo_profile.generation();
        let mut dictionary = Self {
            database,
            paths: paths.clone(),
            sentence_tables,
            typo_profile,
            typo_generation,
            personal,
            personal_version,
            personal_scored_keys: HashSet::new(),
            cache: FifoCache::new(CACHE_CAPACITY),
            series_cache: FifoCache::new(CACHE_CAPACITY),
            segmentation_cache: FifoCache::new(CACHE_CAPACITY),
            resolution_cache: FifoCache::new(CACHE_CAPACITY),
            fuzzy_cache: FifoCache::new(CACHE_CAPACITY),
            typo_span_cache: FifoCache::new(TYPO_SPAN_CACHE_CAPACITY),
            typo_edit_cache: EditWindowCache::new(EDIT_WINDOW_CACHE_CAPACITY),
            lattice_span_cache: FifoCache::new(LATTICE_SPAN_CACHE_CAPACITY),
            segment_row_cache: FifoCache::new(ROW_CACHE_CAPACITY),
            longer_row_cache: FifoCache::new(ROW_CACHE_CAPACITY),
            initialism_sentence_cache: FifoCache::new(64),
            direct_jianpin_cache: FifoCache::new(64),
            expanded_initial_cache: HashMap::new(),
            fuzzy_row_cache: FifoCache::new(ROW_CACHE_CAPACITY),
            row_cache_version: None,
            row_cache_batch: None,
            last_db_ping: None,
            last_row_version_ping: None,
            bigram_memo: RefCell::default(),
            sentence_decode_cache: FifoCache::new(SENTENCE_DECODE_CACHE_CAPACITY),
            beam_prefixes: BeamPrefixCache::default(),
            rerankers: Vec::new(),
            sentence_scorer: Default::default(),
            beam_model_memo: RefCell::default(),
            beam_model_owner: None,
            beam_model_segments: Vec::new(),
            collocation_db: None,
            sentence_fuzzy: FuzzyPinyinOptions::default(),
            sentence_alternatives: false,
            sentence_pool: 0,
            sentence_association: SentenceAssociationOptions::default(),
            first_page_rows: FirstPageRows::default(),
            rescoring_context: String::new(),
            pinyin_segmentation: String::new(),
            alternative_segmentations: Vec::new(),
            corrected_rows_deferred: false,
            current_autocorrect_types: 0,
        };
        dictionary.reset_cache_if_database_changed();
        dictionary
    }

    /// `query_exact`, the fuzzy merge and letter-count sort, then autocorrect marking (QD:1711-1735). `segmentation` may be empty.
    pub fn query(
        &mut self,
        raw: &str,
        segmentation: &str,
        autocorrect_types: u32,
        fuzzy: FuzzyPinyinOptions,
    ) -> Vec<WordItem> {
        self.set_sentence_fuzzy(fuzzy);
        let mut result = self.query_exact(raw, segmentation, autocorrect_types);
        if fuzzy.rules != 0 && !raw.is_empty() {
            // Fuzzy rows are merged here, not in `query_exact`, so the ordinary cache slots stay free of preference-specific rows. The split is of the request's own segmentation, not the normalised one, so a typed `lue` expands under `lue` (quanpin.md §6).
            let normalized_segments = if segmentation.is_empty() {
                self.resolve_segments(raw, segmentation, autocorrect_types)
            } else {
                Vec::new()
            };
            let typed = fuzzy_segmentation(segmentation, &normalized_segments);
            let rows = {
                let _scope = crate::hot::Scope::new(crate::hot::FUZZY);
                let mut rows = self.fuzzy_candidates(typed.as_ref(), fuzzy);
                mark_fuzzy_tail_completions(&mut result, &rows, raw);
                if autocorrect_types & autocorrect_type::TRANSPOSITION != 0
                    && is_single_transposition(raw, &self.pinyin_segmentation)
                {
                    self.append_corrected_fuzzy_words(fuzzy, &mut rows);
                }
                drop_corrected_sentences_with_fuzzy_words(&mut result, &rows, raw);
                rows
            };
            // 单音节输入（如 si / kai / dun）的精确单字可能多达上百条，按词频把模糊同音字
            // 与精确候选合并竞争（是/时、该/改、东/动等才不会被 96 条截断或全部挤到精确单字之后）。
            // 多音节仍按覆盖度合并，再由 yield_stand_in 让整词模糊候选压过替补整句。
            if !segmentation.contains('\'') && segmentation.len() >= 2 {
                merge_single_syllable_fuzzy_by_weight(&mut result, rows);
                promote_learned_fuzzy_rows(&mut result, &self.paths.user(USER_JOURNAL));
            } else {
                merge_series_by_coverage(&mut result, rows);
                promote_learned_fuzzy_rows(&mut result, &self.paths.user(USER_JOURNAL));
                yield_stand_in_sentence_to_fuzzy_rows(&mut result);
            }
            lead_whole_fuzzy_before_completion(&mut result, raw);
            let corrected_cut = has_corrected_cut(
                raw,
                &self.pinyin_segmentation,
                &self.alternative_segmentations,
            );
            if corrected_cut {
                let literal_segment_count = if normalized_segments.is_empty() {
                    if segmentation.is_empty() {
                        0
                    } else {
                        segmentation.split('\'').filter(|s| !s.is_empty()).count()
                    }
                } else {
                    normalized_segments.len()
                };
                lead_literal_mixed_abbreviation_words(&mut result, raw, literal_segment_count);
            }
            if result.len() > HOT_RESULT_LIMIT { result.truncate(HOT_RESULT_LIMIT); }
            // 按字母数重排会把多一个字母的删字纠错（shng → shang）排回字面简拼整词前面，哪怕模糊音一行也没查到；纠错在作用时把 `query_exact` 定下的先后和保座再做一遍（#9903）。
            if corrected_cut {
                lead_literal_abbreviation_phrases(&mut result, raw, self.abbreviation_kept_seat());
            }
        }
        // v0.9.127：整串简拼直查（兼容元音开头缩写 payh/zgpa 与模糊声母展开 sgf→shgf），
        // 整词命中按权重前置，避免被切分后的前缀候选遮住。
        let direct_jianpin = self.direct_jianpin_items(raw, fuzzy);
        merge_direct_jianpin_prefix(&mut result, direct_jianpin);
        lead_incomplete_single_syllable_prefix(&mut result, raw);
        let effective_segmentation = if segmentation.is_empty() { self.pinyin_segmentation.as_str() } else { segmentation };
        lead_incomplete_multi_syllable_prefix(&mut result, raw, effective_segmentation);
        // Marking runs after every change, including the fuzzy merge, so every row the caller sees carries its mark.
        mark_autocorrect_candidates(
            &mut result,
            raw,
            &self.pinyin_segmentation,
            &self.alternative_segmentations,
        );
        // v0.9.96：多字母纯声母简拼（mtyqq / wmyqqgy / bjdx …）整句合成。
        // 只在输入无法完整切分为合法音节、无 apostrophe、4..8 个小写字母且不含元音（纯声母串）时启用；
        // 用真实词库 jianpin 索引做 DP/beam 组合（词频 + 多字词长度奖励），不硬编码任何短语；
        // 合成结果带 sentence_association + Generated 来源，追加在正常词候选之后（snapshot 来源隔离配额约束）。
        if let Some(synth) = self.initialism_sentence_rows(raw) {
            // 保留前 2 条原有正常候选顺序，其后插入合成的整句候选（来源 Generated + sentence_association，
            // 下游 Kotlin 来源隔离配额把长句变体限制在辅助区，不挤占正常首选）。
            let existing: HashSet<String> = result.iter().map(|i| i.word.to_string()).collect();
            let mut fresh = Vec::new();
            let mut seen = existing;
            for item in synth {
                if seen.insert(item.word.to_string()) {
                    fresh.push(item);
                }
            }
            let at = result.len().min(2);
            result.splice(at..at, fresh);
        }
        if self.corrected_rows_deferred {
            defer_corrected_rows(&mut result, self.first_page_rows.get());
        }
        self.prepend_vowel_elided_path_candidates(&mut result, raw);
        self.prepend_physical_neighbor_typo_candidates(&mut result, raw);
        self.prepend_double_physical_neighbor_typo_candidates(&mut result, raw);
        if result.len() > HOT_RESULT_LIMIT { result.truncate(HOT_RESULT_LIMIT); }
        result
    }

    /// 用漏元音整词恢复补入高频整词（zhnggu→中国、shanghi→上海、zhng→中、zhngg→中国）。
    /// 查询端要求至少一段真正漏了元音（不是普通前缀补全），只在找到比当前首位
    /// 更重的词时前置，不改已有强首选。
    fn prepend_vowel_elided_path_candidates(&mut self, result: &mut Vec<WordItem>, raw: &str) {
        if raw.len() < 3
            || raw.len() > 12
            || raw.contains('\'')
            || !raw.bytes().all(|b| b.is_ascii_lowercase())
        {
            return;
        }
        // 照原文字母读出的真实拼音（gong'yu、jin'ti、qin）已有完整/前缀补全首位，
        // 不再用漏元音去抢；只有首位是把原文拆成一串单字母声明的简拼（zh'n'g）时才继续。
        if result.first().is_some_and(|item| {
            item.pinyin
                .bytes()
                .filter(|b| b.is_ascii_lowercase())
                .eq(raw.bytes())
                && !item
                    .pinyin
                    .split('\'')
                    .filter(|part| !part.is_empty())
                    .all(|part| {
                        part.len() == 1 || matches!(part, "zh" | "ch" | "sh")
                    })
        }) {
            return;
        }
        let top_weight = result.first().map(|item| item.weight).unwrap_or(i64::MIN);
        let rows = self.database.query_vowel_elided_path_exact_rows(raw, 96);
        if rows.is_empty() {
            return;
        }
        let mut fresh: Vec<WordItem> = initial_items(rows)
            .into_iter()
            .filter(|item| item.weight > top_weight)
            .collect();
        if fresh.is_empty() {
            return;
        }
        fresh.sort_by_key(|item| std::cmp::Reverse(item.weight));
        let mut seen = HashSet::new();
        fresh.retain(|item| seen.insert(item.word.to_string()));
        fresh.truncate(16);
        let fresh_words: HashSet<String> = fresh.iter().map(|item| item.word.to_string()).collect();
        result.retain(|item| !fresh_words.contains(&item.word.to_string()));
        result.splice(0..0, fresh);
    }

    /// 物理单键误触救援（v0.9.242）：原文不是合法完整拼音时，对每个位置替换成 QWERTY 相邻键，
    /// 只查能完整切分为 2~4 个音节的整词；要求命中词为高频且比当前首位更重，避免长尾候选抢占。
    fn prepend_physical_neighbor_typo_candidates(&mut self, result: &mut Vec<WordItem>, raw: &str) {
        if raw.len() < 4
            || raw.len() > 12
            || raw.contains('\'')
            || !raw.bytes().all(|b| b.is_ascii_lowercase())
        {
            return;
        }
        if complete_pinyin_letters(raw) {
            return;
        }
        // 既有候选里若已有「漏打一个字母」的高频整词（xiexe→谢谢），保留原排序，
        // 不再用相邻键替换抢首位（xiede 写的 虽高频，但属于另一类误触假设）。
        // 短串（≤5 键）歧义大，优先保留已有纠错层；6 键以上仍让物理救援参与。
        if raw.len() <= 5
            && result.iter().take(5).any(|item| {
            if item.weight < 8000 {
                return false;
            }
            let letters: Vec<u8> = item
                .canonical_pinyin
                .bytes()
                .filter(|b| b.is_ascii_lowercase())
                .collect();
            // 只保护叠词漏一键（xiexie→xiexe）：两声母串完全重复，纠错层最确定。
            let half = letters.len() / 2;
            letters.len() % 2 == 0
                && letters[..half] == letters[half..]
                && is_one_deletion_away(&letters, raw.as_bytes())
        })
        {
            return;
        }
        let top_weight = result.first().map(|item| item.weight).unwrap_or(i64::MIN);
        let bytes = raw.as_bytes();
        let mut variants = Vec::new();
        // 1) 单键相邻替换（womeb：「我们」n→b）
        for i in 0..bytes.len() {
            if let Some(neighbors) = qwerty_neighbors(bytes[i]) {
                for &neighbor in neighbors {
                    let mut variant = bytes.to_vec();
                    variant[i] = neighbor;
                    if let Ok(variant) = String::from_utf8(variant) {
                        variants.push(variant);
                    }
                }
            }
        }
        // 2) 相邻换位（如 jiu'hsi 类误触，最多 len-1 个变体）
        for i in 0..bytes.len().saturating_sub(1) {
            if bytes[i] != bytes[i + 1] {
                let mut variant = bytes.to_vec();
                variant.swap(i, i + 1);
                if let Ok(variant) = String::from_utf8(variant) {
                    variants.push(variant);
                }
            }
        }
        if variants.is_empty() {
            return;
        }
        let rows = self
            .database
            .query_complete_pinyin_variants_exact_rows(&variants, 96);
        if rows.is_empty() {
            return;
        }
        let mut fresh: Vec<WordItem> = initial_items(rows)
            .into_iter()
            .filter(|item| item.weight >= 9000 && item.weight > top_weight)
            .collect();
        if fresh.is_empty() {
            return;
        }
        fresh.sort_by_key(|item| std::cmp::Reverse(item.weight));
        let mut seen = HashSet::new();
        fresh.retain(|item| seen.insert(item.word.to_string()));
        fresh.truncate(4);
        let fresh_words: HashSet<String> = fresh.iter().map(|item| item.word.to_string()).collect();
        result.retain(|item| !fresh_words.contains(&item.word.to_string()));
        result.splice(0..0, fresh);
    }

    /// 有界双键物理误触救援（v0.9.279）：单键救援未找到高频整词时，才尝试两处相邻键同时误触。
    /// 严格有界：仅 5–10 键、非合法完整拼音、无撇号；每位置只取 QWERTY 几何距离最近的两个邻键，
    /// 两两组合后最多 96 个变体一次批量查整词；只接受 weight>=15000 且重于当前首位的 2~4 音节整词，
    /// 最多补 2 条，不递归整句/模糊，也不改动已有强首选。命中结果仅来自词库整词，零分配缓存复用。
    fn prepend_double_physical_neighbor_typo_candidates(&mut self, result: &mut Vec<WordItem>, raw: &str) {
        if raw.len() < 5 || raw.len() > 10 || raw.contains('\'')
            || !raw.bytes().all(|b| b.is_ascii_lowercase())
            || complete_pinyin_letters(raw)
        {
            return;
        }
        let top_weight = result.first().map(|item| item.weight).unwrap_or(i64::MIN);
        let bytes = raw.as_bytes();
        // 仅当单键救援/既有首位已经是与原文相距 1 次编辑的高频真实整词时收手；
        // 合成短语（如 qpmem → 强平么么）自带高权但读音远不止 1 次编辑，不应阻断双键救援。
        fn one_edit_away(a: &[u8], b: &[u8]) -> bool {
            if a.len().abs_diff(b.len()) > 1 { return false; }
            if a.len() == b.len() {
                let diffs: Vec<usize> = (0..a.len()).filter(|&i| a[i] != b[i]).collect();
                if diffs.is_empty() { return true; }
                if diffs.len() == 1 { return true; }
                return diffs.len() == 2 && diffs[1] == diffs[0] + 1 && a[diffs[0]] == b[diffs[1]] && a[diffs[1]] == b[diffs[0]];
            }
            let (short, long) = if a.len() < b.len() { (a, b) } else { (b, a) };
            let (mut i, mut j, mut skipped) = (0usize, 0usize, false);
            while i < short.len() && j < long.len() {
                if short[i] == long[j] { i += 1; j += 1; }
                else if !skipped { skipped = true; j += 1; }
                else { return false; }
            }
            true
        }
        if result.first().is_some_and(|item| {
            if item.weight < 50_000 { return false; }
            let letters: Vec<u8> = item.canonical_pinyin.bytes().filter(|b| b.is_ascii_lowercase()).collect();
            one_edit_away(bytes, &letters)
        }) {
            return;
        }
        let mut nearest: [Vec<u8>; 10] = Default::default();
        for (i, &b) in bytes.iter().enumerate() {
            if let Some(neighbors) = qwerty_neighbors(b) {
                nearest[i] = neighbors.iter().copied().filter(|n| *n != b).take(2).collect();
            }
        }
        const MAX_VARIANTS: usize = 96;
        let mut variants: Vec<String> = Vec::new();
        'outer: for i in 0..bytes.len() {
            if nearest[i].is_empty() { continue; }
            for j in (i + 1)..bytes.len() {
                if nearest[j].is_empty() { continue; }
                for &ni in &nearest[i] {
                    for &nj in &nearest[j] {
                        let mut variant = bytes.to_vec();
                        variant[i] = ni;
                        variant[j] = nj;
                        if let Ok(variant) = String::from_utf8(variant) {
                            if !variants.contains(&variant) {
                                variants.push(variant);
                            }
                        }
                        if variants.len() >= MAX_VARIANTS { break 'outer; }
                    }
                }
            }
        }
        if variants.is_empty() { return; }
        let rows = self.database.query_complete_pinyin_variants_exact_rows(&variants, 48);
        if rows.is_empty() { return; }
        // 不拿合成短语（qpmem→强平么么）的高权做比较基准；只要求双键救援词本身是高频真实整词。
        let mut fresh: Vec<WordItem> = initial_items(rows)
            .into_iter()
            .filter(|item| item.weight >= 12_000)
            .collect();
        if fresh.is_empty() { return; }
        fresh.sort_by_key(|item| std::cmp::Reverse(item.weight));
        let mut seen = HashSet::new();
        fresh.retain(|item| seen.insert(item.word.to_string()));
        fresh.truncate(2);
        let fresh_words: HashSet<String> = fresh.iter().map(|item| item.word.to_string()).collect();
        result.retain(|item| !fresh_words.contains(&item.word.to_string()));
        result.splice(0..0, fresh);
    }

    /// v0.9.101：与 [query] 语义逐项一致，但把候选写入调用方复用缓冲 `out`，
    /// 并在精确/模糊缓存命中时直接向缓冲追加（不再每键新建整份 Vec<WordItem>）。
    pub fn query_into(
        &mut self,
        raw: &str,
        segmentation: &str,
        autocorrect_types: u32,
        fuzzy: FuzzyPinyinOptions,
        out: &mut Vec<WordItem>,
    ) {
        let pd = std::env::var_os("MILANIME_PROFILE_DICT").is_some();
        let t0 = pd.then(std::time::Instant::now);
        out.clear();
        self.query_exact_into(raw, segmentation, autocorrect_types, out);
        let t1 = pd.then(std::time::Instant::now);
        let mut tf = t1; let mut tm = t1; let mut ts = t1; let mut tc = t1;
        if fuzzy.rules != 0 && !raw.is_empty() {
            let normalized_segments = if segmentation.is_empty() {
                self.resolve_segments(raw, segmentation, autocorrect_types)
            } else {
                Vec::new()
            };
            let typed = fuzzy_segmentation(segmentation, &normalized_segments);
            let rows = {
                let _scope = crate::hot::Scope::new(crate::hot::FUZZY);
                self.fuzzy_candidates_arc(typed.as_ref(), fuzzy)
            };
            tf = pd.then(std::time::Instant::now);
            if !segmentation.contains('\'') && segmentation.len() >= 2 {
                merge_single_syllable_fuzzy_by_weight_borrowed(out, rows.as_slice());
            } else {
                merge_series_by_coverage_borrowed(out, rows.as_slice());
                yield_stand_in_sentence_to_fuzzy_rows(out);
            }
            tm = pd.then(std::time::Instant::now);
            let corrected_cut = has_corrected_cut(
                raw,
                &self.pinyin_segmentation,
                &self.alternative_segmentations,
            );
            if corrected_cut {
                let literal_segment_count = if normalized_segments.is_empty() {
                    if segmentation.is_empty() {
                        0
                    } else {
                        segmentation.split('\'').filter(|s| !s.is_empty()).count()
                    }
                } else {
                    normalized_segments.len()
                };
                lead_literal_mixed_abbreviation_words(out, raw, literal_segment_count);
            }
            if out.len() > HOT_RESULT_LIMIT { out.truncate(HOT_RESULT_LIMIT); }
            ts = pd.then(std::time::Instant::now);
            if corrected_cut {
                lead_literal_abbreviation_phrases(out, raw, self.abbreviation_kept_seat());
            }
            tc = pd.then(std::time::Instant::now);
        }
        let direct_jianpin = self.direct_jianpin_items(raw, fuzzy);
        merge_direct_jianpin_prefix(out, direct_jianpin);
        lead_incomplete_single_syllable_prefix(out, raw);
        let effective_segmentation = if segmentation.is_empty() { self.pinyin_segmentation.as_str() } else { segmentation };
        lead_incomplete_multi_syllable_prefix(out, raw, effective_segmentation);
        mark_autocorrect_candidates(
            out,
            raw,
            &self.pinyin_segmentation,
            &self.alternative_segmentations,
        );
        let t2 = pd.then(std::time::Instant::now);
        if let Some(synth) = self.initialism_sentence_rows(raw) {
            let existing: HashSet<String> = out.iter().map(|i| i.word.to_string()).collect();
            let mut fresh = Vec::new();
            let mut seen = existing;
            for item in synth {
                if seen.insert(item.word.to_string()) {
                    fresh.push(item);
                }
            }
            let at = out.len().min(2);
            out.splice(at..at, fresh);
        }
        self.prepend_vowel_elided_path_candidates(out, raw);
        self.prepend_physical_neighbor_typo_candidates(out, raw);
        self.prepend_double_physical_neighbor_typo_candidates(out, raw);
        let t3 = pd.then(std::time::Instant::now);
        if out.len() > HOT_RESULT_LIMIT { out.truncate(HOT_RESULT_LIMIT); }
        if let (true, Some(t0), Some(t1), Some(tf), Some(tm), Some(ts), Some(tc), Some(t2), Some(t3)) = (pd,t0,t1,tf,tm,ts,tc,t2,t3) {
            eprintln!("dict_profile raw={} exact={}us fuzzy={}us merge={}us stand={}us corr={}us mark={}us init={}us len={}",
                raw, (t1-t0).as_micros(), (tf-t1).as_micros(), (tm-tf).as_micros(), (ts-tm).as_micros(), (tc-ts).as_micros(), (t2-tc).as_micros(), (t3-t2).as_micros(), out.len());
        }
    }

    /// v0.9.127：整串简拼直查词库 jp 索引。
    /// 解决两类被普通音节切分漏掉的缩写：含元音开头音节（payh/zgpa/wmyqqgy），
    /// 以及模糊声母展开（sgf 经 s→sh 对齐 jp=shgf 的神火股份等）。
    /// v0.9.129：热路径零临时容器：变体在栈上展开（最多 8 个 × 20 字节），
    /// 直接按借用码查倒排索引，共享同一条 pinyin SharedString，并用有界缓存复用结果（含空结果）。
    fn direct_jianpin_items(&mut self, raw: &str, fuzzy: FuzzyPinyinOptions) -> Vec<WordItem> {
        if raw.is_empty() || raw.len() > 10 || raw.contains('\'') {
            return Vec::new();
        }
        let raw_bytes = raw.as_bytes();
        if !(2..=10).contains(&raw_bytes.len())
            || !raw_bytes.iter().all(|b| b.is_ascii_lowercase())
        {
            return Vec::new();
        }
        // 只有会参与简拼直查的平翘舌规则进入缓存键；其余模糊规则不影响本结果。
        let rules = fuzzy.rules & (fuzzy_rule::Z_ZH | fuzzy_rule::C_CH | fuzzy_rule::S_SH);
        let mut hasher = DefaultHasher::new();
        raw.hash(&mut hasher);
        rules.hash(&mut hasher);
        let hash = hasher.finish();
        if let Some(cached) = self.direct_jianpin_cache.get_ref(&hash) {
            if cached.rules == rules && cached.raw == raw {
                return cached.items.clone();
            }
        }
        let items = self.build_direct_jianpin_items(raw, rules);
        self.direct_jianpin_cache.insert(
            hash,
            CachedDirectJianpin {
                rules,
                raw: raw.to_owned(),
                items: items.clone(),
            },
        );
        items
    }

    fn build_direct_jianpin_items(&self, raw: &str, rules: u32) -> Vec<WordItem> {
        if is_complete_pinyin_input(raw) {
            return Vec::new();
        }
        const MAX_CODES: usize = 8;
        // 输入最多 10 字母，每个 z/c/s 最多多展开一个 h，变体最长 20 字节。
        const MAX_CODE_LEN: usize = 20;
        let mut codes = [[0u8; MAX_CODE_LEN]; MAX_CODES];
        let mut lens = [0usize; MAX_CODES];
        let mut count = 1usize;
        for &byte in raw.as_bytes() {
            let single = [byte];
            let (a0, a1): (&[u8], &[u8]) = match byte {
                b'z' if rules & fuzzy_rule::Z_ZH != 0 => (b"z", b"zh"),
                b'c' if rules & fuzzy_rule::C_CH != 0 => (b"c", b"ch"),
                b's' if rules & fuzzy_rule::S_SH != 0 => (b"s", b"sh"),
                _ => (&single, &[]),
            };
            let alts = [a0, a1];
            let alt_count = if a1.is_empty() { 1 } else { 2 };
            let mut next = [[0u8; MAX_CODE_LEN]; MAX_CODES];
            let mut next_lens = [0usize; MAX_CODES];
            let mut next_count = 0usize;
            'cartesian: for vi in 0..count {
                let prefix_len = lens[vi];
                for alt in alts.iter().take(alt_count) {
                    if next_count >= MAX_CODES {
                        break 'cartesian;
                    }
                    let new_len = prefix_len + alt.len();
                    next[next_count][..prefix_len].copy_from_slice(&codes[vi][..prefix_len]);
                    next[next_count][prefix_len..new_len].copy_from_slice(alt);
                    next_lens[next_count] = new_len;
                    next_count += 1;
                }
            }
            codes = next;
            lens = next_lens;
            count = next_count;
        }
        let typed_segmented = {
            let mut py = String::with_capacity(raw.len().saturating_mul(2));
            for (i, &b) in raw.as_bytes().iter().enumerate() {
                if i > 0 {
                    py.push('\'');
                }
                py.push(b as char);
            }
            SharedString::from(py)
        };
        let mut items: Vec<WordItem> = Vec::new();
        // 与原逻辑一致：某个词第一次出现但首变体音节数不匹配时，后续变体也不再收它。
        let mut skipped_words: Vec<String> = Vec::new();
        for vi in 0..count {
            let Ok(code) = std::str::from_utf8(&codes[vi][..lens[vi]]) else {
                continue;
            };
            let rows = self.database.query_jianpin_code_sorted(code, 24);
            for row in rows {
                if vi == 0 {
                    let syllables = row.key.split('\'').filter(|s| !s.is_empty()).count();
                    if syllables != lens[vi] {
                        if !items.iter().any(|it| it.word.as_str() == row.value.as_str())
                            && !skipped_words.iter().any(|w| w == &row.value)
                        {
                            skipped_words.push(row.value);
                        }
                        continue;
                    }
                }
                if items.iter().any(|it| it.word.as_str() == row.value.as_str())
                    || skipped_words.iter().any(|w| w == &row.value)
                {
                    continue;
                }
                items.push(WordItem {
                    pinyin: typed_segmented.clone(),
                    canonical_pinyin: SharedString::from(row.key),
                    word: SharedString::from(row.value),
                    weight: row.weight,
                    source: CandidateSource::Database,
                    ..WordItem::default()
                });
            }
        }
        items.sort_by(|a, b| b.weight.cmp(&a.weight));
        items.truncate(16);
        items
    }

    /// v0.9.96：多字母简拼整句合成（通用词库 DP，不硬编码词/不改标签）。
    /// 返回 None 表示输入不满足纯简拼条件或没有可用路径。
    fn initialism_sentence_rows(&mut self, raw: &str) -> Option<Vec<WordItem>> {
        // v0.9.106：先从字节流做长度/小写/元音门禁，长句每键不再先分配并收集 34 字符 String。
        let mut n = 0usize;
        for b in raw.bytes() {
            if b == b'\'' { continue; }
            if !b.is_ascii_lowercase() { return None; }
            n += 1;
            if n > 8 { return None; }
            if matches!(b, b'a' | b'e' | b'i' | b'o' | b'u') { return None; }
        }
        if n < 4 { return None; }
        let letters: String = raw.chars().filter(|&c| c != '\'').collect();
        if is_complete_pinyin_input(&letters) {
            return None;
        }
        if let Some(cached) = self.initialism_sentence_cache.get(&letters) {
            return Some(cached);
        }
        const BEAM: usize = 12;
        const SPAN_LIMIT: usize = 24;
        const FINAL_PER_PREFIX: usize = 16;
        #[derive(Clone)]
        struct Path {
            words: Vec<String>,
            keys: Vec<String>,
            score: f64,
        }
        let n = letters.len();
        let mut states: Vec<Vec<Path>> = vec![Vec::new(); n + 1];
        states[0].push(Path { words: Vec::new(), keys: Vec::new(), score: 0.0 });
        let mut span_rows: HashMap<String, Vec<(String, String, f64)>> = HashMap::new();
        let mut get_rows = |code: &str, db: &PinyinDatabase| -> Vec<(String, String, f64)> {
            if let Some(rows) = span_rows.get(code) {
                return rows.clone();
            }
            let mut rows: Vec<(String, String, f64)> = Vec::new();
            let codes = [code.to_owned()];
            for row in db.query_jianpin_codes(&codes, SPAN_LIMIT) {
                if row.value.chars().count() == code.len()
                    && row.value.chars().all(|c| ('\u{4e00}'..='\u{9fff}').contains(&c))
                    && !rows.iter().any(|(_, w, _)| w == &row.value)
                {
                    rows.push((row.key, row.value, crate::weight_codec::log_score(row.weight)));
                }
            }
            span_rows.insert(code.to_owned(), rows.clone());
            rows
        };
        for pos in 0..n {
            if states[pos].is_empty() {
                continue;
            }
            let prefixes = states[pos].clone();
            for span_len in 1..=4.min(n - pos) {
                let code = &letters[pos..pos + span_len];
                let rows = get_rows(code, &self.database);
                if rows.is_empty() {
                    continue;
                }
                let end = pos + span_len;
                for p in &prefixes {
                    for (key, word, log_w) in &rows {
                        // 4 字整词后不再接单字：避免「神火股份」+「了」这类 4+1 合成 5 字短语
                        // 压过真实简拼整词（如 sh'g'f'l 的「申购费率」）。
                        if span_len == 1 && p.words.last().is_some_and(|w| w.chars().count() >= 4) {
                            continue;
                        }
                        let score = p.score + log_w + 20.0 * (span_len as f64 - 1.0) - 1.0;
                        let mut nw = p.words.clone();
                        nw.push(word.clone());
                        let mut nk = p.keys.clone();
                        nk.push(key.clone());
                        states[end].push(Path { words: nw, keys: nk, score });
                    }
                }
                if end < n {
                    let bucket = &mut states[end];
                    bucket.sort_by(|a, b| b.score.partial_cmp(&a.score).unwrap_or(std::cmp::Ordering::Equal));
                    let mut seen = HashSet::new();
                    let mut kept = Vec::with_capacity(BEAM);
                    for p in bucket.drain(..) {
                        let sig = p.words.join("\u{1}");
                        if seen.insert(sig) {
                            kept.push(p);
                            if kept.len() >= BEAM { break; }
                        }
                    }
                    *bucket = kept;
                }
            }
        }
        if states[n].is_empty() {
            return Some(Vec::new());
        }
        states[n].sort_by(|a, b| b.score.partial_cmp(&a.score).unwrap_or(std::cmp::Ordering::Equal));
        let mut picked: Vec<Path> = Vec::new();
        let mut seen_sentence = HashSet::new();
        for p in states[n].iter().take(20) {
            let s = p.words.join("");
            if seen_sentence.insert(s) {
                picked.push(p.clone());
            }
        }
        let mut prefixes = Vec::<String>::new();
        for p in states[n].iter() {
            if p.words.is_empty() { continue; }
            let pref = p.words[..p.words.len() - 1].join("\u{1}");
            if !prefixes.contains(&pref) {
                prefixes.push(pref);
                if prefixes.len() >= 3 { break; }
            }
        }
        for pref in prefixes {
            let mut group: Vec<&Path> = states[n]
                .iter()
                .filter(|p| !p.words.is_empty() && p.words[..p.words.len() - 1].join("\u{1}") == pref)
                .collect();
            group.sort_by(|a, b| b.score.partial_cmp(&a.score).unwrap_or(std::cmp::Ordering::Equal));
            for p in group.into_iter().take(FINAL_PER_PREFIX) {
                let s = p.words.join("");
                if seen_sentence.insert(s) {
                    picked.push(p.clone());
                }
            }
        }
        picked.sort_by(|a, b| b.score.partial_cmp(&a.score).unwrap_or(std::cmp::Ordering::Equal));
        let mut out = Vec::with_capacity(picked.len().min(48));
        for p in picked.into_iter().take(48) {
            let word = p.words.join("");
            if word.is_empty() { continue; }
            // 简拼合成整句的 canonical 留空：它不是完整全拼键，避免下游把简拼误判成精确全拼句。
            let mut item = WordItem::new(
                &letters,
                word,
                (p.score * 1000.0) as i64,
                CandidateSource::Generated,
                "",
            );
            item.sentence_association = true;
            item.sentence_words = p.words.clone();
            out.push(item);
        }
        self.initialism_sentence_cache.insert(letters.clone(), out.clone());
        Some(out)
    }

    /// 九键同步借用完整行筛选；只有核对失效后的系列热页允许提前排名。
    pub(crate) fn query_filtered_rows(
        &mut self,
        raw: &str,
        segmentation: &str,
        fuzzy: FuzzyPinyinOptions,
        mut keep: impl FnMut(&WordItem, bool) -> bool,
    ) -> Vec<WordItem> {
        if fuzzy.rules != 0 {
            // 模糊合并的去重和站位必须先完成，避免被筛掉的词让另一条同文行复活。
            let mut rows = self.query(raw, segmentation, 0, fuzzy);
            rows.retain(|row| keep(row, false));
            return rows;
        }
        self.set_sentence_fuzzy(fuzzy);
        let mut result =
            self.query_exact_projected(raw, segmentation, 0, ColdRows::Borrow, |rows, cached| {
                match rows {
                    Cow::Owned(mut rows) => {
                        rows.retain(|row| keep(row, cached));
                        ProjectedRows::Selected(rows)
                    }
                    Cow::Borrowed(rows) => {
                        if !cached {
                            // 谓词全部成功前不淘汰缓存；全留时留给外层复用旧页复制。
                            let Some(rejected) = rows.iter().position(|row| !keep(row, false))
                            else {
                                return ProjectedRows::All;
                            };
                            let mut result = Vec::with_capacity(rows.len());
                            result.extend_from_slice(&rows[..rejected]);
                            result.extend(
                                rows[rejected + 1..]
                                    .iter()
                                    .filter(|row| keep(row, false))
                                    .cloned(),
                            );
                            return ProjectedRows::Selected(result);
                        }
                        // 容器预留完整行数，只跳过拒绝行的字段复制。
                        let mut result = Vec::with_capacity(rows.len());
                        result.extend(rows.iter().filter(|row| keep(row, cached)).cloned());
                        ProjectedRows::Selected(result)
                    }
                }
            });
        mark_autocorrect_candidates(
            &mut result,
            raw,
            &self.pinyin_segmentation,
            &self.alternative_segmentations,
        );
        result
    }

    /// 旧筛选接口只供冻结刷新与既有分配对照使用。
    #[cfg(test)]
    pub(crate) fn query_filtered(
        &mut self,
        raw: &str,
        segmentation: &str,
        fuzzy: FuzzyPinyinOptions,
        mut keep: impl FnMut(&str, &str, &str, bool) -> bool,
    ) -> Vec<WordItem> {
        self.query_filtered_rows(raw, segmentation, fuzzy, |row, _| {
            keep(&row.word, &row.pinyin, &row.canonical_pinyin, row.fuzzy)
        })
    }

    /// 个人上下文模型的只读视图（与同一份用户日志上的输入会话共用）。九键查一次简拼时取一次，按 `PersonalNgram::word_count` 把用户用过的简拼词排到前面（#6185）；拿着它时不要记录新的使用，记录要写锁。
    pub fn personal_model(&self) -> RwLockReadGuard<'_, PersonalNgram> {
        self.personal.model()
    }

    /// 把选中的词记进个人上下文模型，26 键也写进同一份。九键选词时调用（#6185）；只开放记录这一个写操作，不交出整个存储。
    pub fn record_personal_use(&self, transitions: &[PersonalTransition]) -> Result<()> {
        self.personal.record(transitions)
    }

    /// 简拼 `codes`（同样长度，一个字母一个音节）对应的词条，按权重从高到低最多 `limit` 行，见 `PinyinDatabase::query_jianpin_codes`。`pinyin` 和 `canonical_pinyin` 都是词条的全拼键，用户自己加的词（学习写进词库的整句、自造词）也在里面。
    pub fn query_jianpin_codes(&self, codes: &[String], limit: usize) -> Vec<WordItem> {
        initial_items(self.database.query_jianpin_codes(codes, limit))
    }

    /// 每张首字母表各取前 `table_limit` 行、合起来不再截断的简拼查询，见 `PinyinDatabase::query_jianpin_codes_per_table`。
    pub fn query_jianpin_codes_per_table(
        &self,
        codes: &[String],
        table_limit: usize,
    ) -> Vec<WordItem> {
        initial_items(
            self.database
                .query_jianpin_codes_per_table(codes, table_limit),
        )
    }

    /// 首字母的 24 行候选展开为全部行（QD:506-558），同时更新行缓存与产生该列表的查询槽。
    #[allow(dead_code)]
    pub fn expand_initial_candidates(
        &mut self,
        raw: &str,
        segmentation: &str,
        autocorrect_types: u32,
        code: &str,
        candidates: &mut Vec<WordItem>,
    ) -> bool {
        self.expand_initial_candidates_limited(raw, segmentation, autocorrect_types, code, candidates, UNLIMITED_ROWS)
    }

    /// v0.9.99/v0.9.101：宿主仅显示 top MAX_CANDIDATES（40）时，可按 row_limit 限制首字母展开查询/缓存规模，
    /// 保持权重降序前缀与展示顺序不变；vendor 默认入口仍传 UNLIMITED_ROWS 保持原语义。
    pub fn expand_initial_candidates_limited(
        &mut self,
        raw: &str,
        segmentation: &str,
        autocorrect_types: u32,
        code: &str,
        candidates: &mut Vec<WordItem>,
        row_limit: usize,
    ) -> bool {
        if code.len() != 1 {
            return false;
        }
        let row_limit = if row_limit == usize::MAX {
            UNLIMITED_ROWS
        } else {
            row_limit.max(INITIAL_CANDIDATE_LIMIT)
        };
        let is_limited_initial = |item: &WordItem| {
            item.source == CandidateSource::Database
                && item.pinyin == code
                && !item.fuzzy
                && item.corrected_from.is_empty()
        };
        let limited_count = candidates
            .iter()
            .filter(|item| is_limited_initial(item))
            .count();
        // Host snapshots may already have dropped a few of the capped 24 rows (autocorrect/mixed
        // filtering), so the visible count can be < INITIAL_CANDIDATE_LIMIT even though the
        // dictionary query itself was capped. Do not gate on exactly 24: query the full initial
        // rows and only report growth when there are actually more rows than shown.
        if limited_count == 0 || limited_count > INITIAL_CANDIDATE_LIMIT {
            return false;
        }
        let expanded = if let Some(cached) = self.expanded_initial_cache.get(code) {
            let take = cached.len().min(row_limit);
            cached[..take].to_vec()
        } else {
            let rows = matched_items(self.database.query_initial(code, row_limit), code);
            self.expanded_initial_cache.insert(code.to_string(), rows.clone());
            rows
        };
        self.merge_initial_candidates(raw, segmentation, autocorrect_types, code, candidates, expanded)
    }

    /// 辅助码使用完整基础候选，不依赖屏幕上恰有 24 行；筛选后的结果不写回普通拼音缓存。
    pub(super) fn complete_initial_candidates(
        &mut self,
        raw: &str,
        segmentation: &str,
        autocorrect_types: u32,
        candidates: &mut Vec<WordItem>,
    ) {
        debug_assert_eq!(raw.len(), 1);
        self.validate_row_caches();
        let key_bytes = [2, raw.as_bytes()[0]];
        let key = std::str::from_utf8(&key_bytes).expect("单字母拼音必须是 ASCII");
        let expanded = if let Some(rows) = self.segment_row_cache.get_ref_by(key) {
            let present = candidates
                .iter()
                .filter(|item| item.source == CandidateSource::Database && item.pinyin == raw)
                .count();
            if rows.len() <= present {
                return;
            }
            matched_items(rows.iter().cloned(), raw)
        } else {
            let rows = self.database.query_initial(raw, UNLIMITED_ROWS);
            let expanded = matched_items(rows.iter().cloned(), raw);
            self.segment_row_cache.insert(key.to_owned(), rows);
            expanded
        };
        self.merge_initial_candidates(
            raw,
            segmentation,
            autocorrect_types,
            raw,
            candidates,
            expanded,
        );
    }

    /// 手动展开与辅助码补查共用词典行替换及基础缓存回写，保留其他来源候选的原有站位。
    fn merge_initial_candidates(
        &mut self,
        raw: &str,
        segmentation: &str,
        autocorrect_types: u32,
        code: &str,
        candidates: &mut Vec<WordItem>,
        expanded: Vec<WordItem>,
    ) -> bool {
        let is_limited_initial =
            |item: &WordItem| item.source == CandidateSource::Database && item.pinyin == code;
        let limited_count = candidates
            .iter()
            .filter(|item| is_limited_initial(item))
            .count();
        if expanded.len() <= limited_count {
            return false;
        }
        let first_limited = candidates.iter().position(is_limited_initial).unwrap_or(0);
        candidates.reserve_exact(expanded.len() - limited_count);
        let mut removed = 0;
        candidates.retain(|item| {
            if is_limited_initial(item) {
                removed += 1;
                false
            } else {
                true
            }
        });
        debug_assert_eq!(removed, limited_count);
        candidates.splice(first_limited..first_limited, expanded.iter().cloned());
        self.cache.insert(code.to_string(), expanded.into());
        // 按参考规则写入不带 `C:` 的槽（QD:554）：单字母不纠错。根据调用方查询重算键，避免第二次光标前缀查询把整段输入的展开列表写入自己的槽。
        let cache_key =
            self.project_resolution(raw, segmentation, autocorrect_types, |resolution| {
                series_cache_key(raw, &resolution.segmentation, autocorrect_types)
            });
        let key = self.series_slot(&cache_key);
        self.series_cache.insert(key, candidates.clone());
        true
    }

    /// v0.9.101：只读共享模糊缓存（Arc 克隆零分配、按 &str 查找无 key String 分配）。
    /// 未命中时复用 [fuzzy_candidates] 计算一次并将结果移入 Arc 缓存，公开接口行为与分配计数不变。
    fn fuzzy_candidates_arc(
        &mut self,
        segmentation: &str,
        options: FuzzyPinyinOptions,
    ) -> Arc<Vec<WordItem>> {
        if options.rules == 0 || !self.database.is_open() {
            return Arc::new(Vec::new());
        }
        if let Some(hit) = HOT_FUZZY_ARC_CACHE
            .get_or_init(|| std::sync::Mutex::new(std::collections::HashMap::new()))
            .lock()
            .ok()
            .and_then(|map| {
                map.get(&options.rules)
                    .and_then(|inner| inner.get(segmentation))
                    .cloned()
            })
        {
            return hit;
        }
        let rows = Arc::new(self.fuzzy_candidates(segmentation, options));
        if let Ok(mut map) = HOT_FUZZY_ARC_CACHE
            .get_or_init(|| std::sync::Mutex::new(std::collections::HashMap::new()))
            .lock()
        {
            let total: usize = map.values().map(std::collections::HashMap::len).sum();
            if total < HOT_FUZZY_CACHE_CAPACITY {
                map.entry(options.rules)
                    .or_default()
                    .insert(segmentation.to_owned(), Arc::clone(&rows));
            }
        }
        rows
    }

    /// #12277：只补查乱序纠正后的主读法整词，不把每条纠错备选和每一级前缀再展开一遍。
    fn append_corrected_fuzzy_words(
        &mut self,
        fuzzy: FuzzyPinyinOptions,
        rows: &mut Vec<WordItem>,
    ) {
        let reading = self.pinyin_segmentation.as_str();
        if !reading.contains('\'') || !reading.split('\'').all(is_intact) {
            return;
        }
        let limit = FUZZY_SEGMENTATION_LIMIT;
        if append_cached_fuzzy_rows(&mut self.fuzzy_row_cache, fuzzy.rules, limit, reading, rows)
            .is_ok()
        {
            return;
        }
        let segments: Vec<_> = reading.split('\'').collect();
        let paths = fuzzy_segmentations(&segments, fuzzy, limit);
        if !paths.is_empty() {
            append_queried_fuzzy_rows(
                &self.database,
                &mut self.fuzzy_row_cache,
                &paths,
                fuzzy.rules,
                limit,
                reading,
                rows,
            );
        }
    }

    /// 切分的模糊候选按规则与读法缓存（QD:1680-1709），双拼也复用该路径。
    pub fn fuzzy_candidates(
        &mut self,
        segmentation: &str,
        options: FuzzyPinyinOptions,
    ) -> Vec<WordItem> {
        if options.rules == 0 || !self.database.is_open() {
            return Vec::new();
        }
        // 只读词典的模糊路径结果全局缓存（词典随版本替换，运行期只读）；
        // 会话 reset / 行缓存核对不再清掉它，预热后单键热路径为一次小 Vec 克隆。
        {
            let key = (options.rules, segmentation.to_string());
            if let Some(hit) = HOT_FUZZY_CACHE.get_or_init(|| std::sync::Mutex::new(std::collections::HashMap::new())).lock().ok()
                .and_then(|m| m.get(&key).cloned())
            {
                return hit;
            }
        }
        self.reset_cache_if_database_changed();
        let hash = fuzzy_cache_hash(options.rules, segmentation);
        if let Some(cached) = self.fuzzy_cache.get_ref(&hash) {
            if fuzzy_cache_key_matches(cached, options.rules, segmentation) {
                return cached.candidates.clone();
            }
        }
        self.validate_row_caches();
        let segments: Vec<CountedSyllable<'_>> = if segmentation.is_empty() {
            Vec::new()
        } else {
            let count = segmentation.bytes().filter(|&byte| byte == b'\'').count() + 1;
            let mut segments = Vec::with_capacity(count);
            let mut combinations = 1usize;
            segments.extend(segmentation.split('\'').map(|text| {
                combinations = combinations.saturating_mul(fuzzy_variant_count(text, options));
                CountedSyllable { text, combinations }
            }));
            segments
        };
        let mut result = Vec::new();
        let mut budget = FUZZY_PATH_BUDGET;
        let max_count = segments.len().min(MAX_DICTIONARY_SYLLABLES);
        let mut typed = segmentation;
        for _ in 0..segments.len().saturating_sub(max_count) {
            typed = typed.rsplit_once('\'').map_or("", |(prefix, _)| prefix);
        }
        for count in (1..=max_count).rev() {
            if budget <= 1 {
                break;
            }
            if count < max_count {
                typed = typed.rsplit_once('\'').map_or("", |(prefix, _)| prefix);
            }
            let combinations = segments[count - 1].combinations;
            let prefix = &segments[..count];
            let limit = FUZZY_SEGMENTATION_LIMIT.min(budget);
            if combinations > 1 {
                let key_limit = fuzzy_row_key_limit(combinations, limit);
                // 行缓存的键（规则、归一后的上限、这段读音）已经定下了路径，命中时按记下的路径条数扣预算，不再展开路径；九键开着模糊音时每键要走二三十条切分，展开路径是模糊音多出来的开销里的一大块（#10457）。
                let uncached = match append_cached_fuzzy_rows(
                    &mut self.fuzzy_row_cache,
                    options.rules,
                    key_limit,
                    typed,
                    &mut result,
                ) {
                    Ok(path_count) => {
                        budget -= path_count;
                        None
                    }
                    Err(uncached) => Some(uncached),
                };
                if let Some(uncached) = uncached {
                    let paths = fuzzy_segmentations(prefix, options, limit);
                    debug_assert_eq!(paths.len(), combinations.min(limit) - 1);
                    budget -= paths.len();
                    append_queried_fuzzy_rows(
                        &self.database,
                        &mut self.fuzzy_row_cache,
                        &paths,
                        options.rules,
                        key_limit,
                        uncached,
                        &mut result,
                    );
                }
            }
            let abbreviation_limit = limit.min(budget);
            if abbreviation_limit == 0 {
                continue;
            }
            let abbreviation_paths = fuzzy_abbreviation_paths(prefix, options, abbreviation_limit);
            if !abbreviation_paths.is_empty() {
                budget -= abbreviation_paths.len();
                append_cached_abbreviation_rows(
                    &self.database,
                    &mut self.fuzzy_row_cache,
                    &abbreviation_paths,
                    options.rules,
                    abbreviation_limit,
                    typed,
                    &mut result,
                );
            }
        }
        self.fuzzy_cache.insert(
            hash,
            CachedFuzzyCandidates {
                rules: options.rules,
                segmentation: segmentation.to_owned(),
                candidates: result.clone(),
            },
        );
        result
    }

    /// `replace_online_candidate_batch` on the series cache slot of `(raw, segmentation, autocorrect_types)` (QD:1737-1773).
    pub fn insert_online_words(
        &mut self,
        raw: &str,
        segmentation: &str,
        autocorrect_types: u32,
        words: &[String],
        source: CandidateSource,
    ) -> bool {
        if raw.is_empty() || words.is_empty() {
            return false;
        }
        // 按查询原规则重算键，使候选写入下次刷新读取的槽。
        let cache_key =
            self.project_resolution(raw, segmentation, autocorrect_types, |resolution| {
                match resolution {
                    Cow::Borrowed(resolution) => resolution.cache_key.clone(),
                    Cow::Owned(resolution) => resolution.cache_key,
                }
            });
        let key = self.series_slot(&cache_key);
        if let Some(list) = self.series_cache.get_mut(&key) {
            return replace_cached_online_candidate_batch(list, raw, words, source);
        }
        let mut list = Vec::new();
        if !replace_online_candidate_batch(&mut list, raw, words, source) {
            return false;
        }
        self.series_cache.insert(key, list);
        true
    }

    /// Remove one provider's rows from every cached answer while retaining the other provider and dictionary rows.
    pub fn clear_online_candidates(&mut self, source: CandidateSource) {
        self.series_cache.retain_mut(|_, rows| {
            rows.retain(|item| item.source != source);
            !rows.is_empty()
        });
    }

    pub(crate) fn grid_tail_completions(&self, segments: &[String], key: &str) -> Vec<WordItem> {
        matched_items(
            self.database.query_grid_tail_completions(segments, key),
            key,
        )
    }

    pub fn find_candidate(&self, key: &str, value: &str) -> Option<WordItem> {
        self.database
            .find_weight(key, value)
            .map(|weight| WordItem::new(key, value, weight, CandidateSource::Database, key))
    }

    pub fn knows_han_char(&self, han: &str) -> bool {
        self.database.han_char_exists(han)
    }

    /// `keys`（以 `'` 连接的完整音节）各自最好那一行的权重；没有行的键不出现。滑行输入用它给一笔可能拼出的串排序。
    pub fn best_weights(&self, keys: &[String]) -> HashMap<String, i64> {
        self.database
            .query_exact_keys_per_key(keys, 1)
            .into_iter()
            .filter_map(|(key, rows)| rows.first().map(|row| (key, row.weight)))
            .collect()
    }

    /// 整句改字的候选：读音恰为 `span`（完整音节）的词条，按权重从高到低，至多 `limit` 条。
    pub fn conversion_rows(&mut self, span: &[String], limit: usize) -> Vec<DictRow> {
        self.validate_row_caches();
        cached_lattice_span(&self.database, &mut self.lattice_span_cache, span, limit)
    }

    pub(crate) fn grid_sentence_enabled(&self) -> bool {
        self.sentence_association.word_lattice
    }

    /// 组码已限定音节和其中的辅助码时，先筛词边再解码，避免同音高频词提前挤掉匹配字。
    pub(crate) fn constrained_grid_sentences(
        &mut self,
        syllables: &[String],
        reading: &str,
        accepts: impl Fn(usize, &str) -> bool,
    ) -> Vec<WordItem> {
        self.validate_row_caches();
        let personal = self.personal.model();
        let mut options = self.sentence_tables.options(self.sentence_alternatives, syllables.len());
        options.personal = Some(&*personal);
        options.bigram_memo = Some(&self.bigram_memo);
        let database = &self.database;
        let span_cache = &mut self.lattice_span_cache;
        let mut lookup =
            |span: &[String]| cached_lattice_span(database, span_cache, span, UNLIMITED_ROWS);
        let mut paths = decode_constrained_sentences(syllables, &mut lookup, &options, accepts);
        if options.emit > 0 {
            paths.truncate(options.emit);
        }
        paths
            .into_iter()
            .map(|path| {
                let mut row = WordItem::new(
                    reading,
                    path.sentence,
                    (path.log_prob * 1000.0) as i64,
                    CandidateSource::Generated,
                    path.key,
                );
                row.sentence_association = true;
                row.sentence_words = path.words;
                row
            })
            .collect()
    }

    /// 整句改字的重新转换：与整句候选同一套词网格、n 元表和个人模型，钉住的段原样保留（`decode_pinned`）。
    pub fn convert_pinned(&mut self, syllables: &[String], pins: &[PinnedSpan]) -> Vec<PinnedSpan> {
        self.validate_row_caches();
        let personal = Arc::clone(&self.personal);
        let model = personal.model();
        let mut options = self.sentence_tables.options(false, syllables.len());
        options.personal = Some(&*model);
        options.bigram_memo = Some(&self.bigram_memo);
        let span_limit = options.span_limit;
        let database = &self.database;
        let lattice_spans = &mut self.lattice_span_cache;
        let mut lookup =
            |span: &[String]| cached_lattice_span(database, lattice_spans, span, span_limit);
        decode_pinned(syllables, &mut lookup, &options, pins)
    }

    /// 与 [`Self::convert_pinned`] 相同的钉住转换，但在选首选之前先让已加载的神经重排器对多条
    /// 候选整句路径重排：与 26 键全拼整句一致，用键盘句子模型在 `rescoring_context` 语境下挑出
    /// 更贴近语用的整句。没有重排器时退回原首选（等价于 [`Self::convert_pinned`]）。
    pub fn convert_pinned_reranked(
        &mut self,
        syllables: &[String],
        pins: &[PinnedSpan],
    ) -> Vec<PinnedSpan> {
        if self.rerankers.is_empty() {
            return self.convert_pinned(syllables, pins);
        }
        self.validate_row_caches();
        let personal = Arc::clone(&self.personal);
        let model = personal.model();
        let mut options = self.sentence_tables.options(false, syllables.len());
        options.personal = Some(&*model);
        options.bigram_memo = Some(&self.bigram_memo);
        // 神经重排要对多条候选打分，先让格解码多出几条。
        options.nbest = MAX_RERANK_PATHS;
        options.emit = MAX_RERANK_PATHS;
        let span_limit = options.span_limit;
        let database = &self.database;
        let lattice_spans = &mut self.lattice_span_cache;
        let mut lookup =
            |span: &[String]| cached_lattice_span(database, lattice_spans, span, span_limit);
        let mut paths =
            crate::lattice::decode::decode_pinned_paths(syllables, &mut lookup, &options, pins);
        let context = self.rescoring_context.clone();
        for reranker in &mut self.rerankers {
            reranker.rerank(&mut paths, &context);
        }
        let Some(best) = paths.into_iter().next() else {
            return Vec::new();
        };
        crate::lattice::decode::pinned_spans_from_path(best, syllables.len())
    }

    /// Umlaut-normalised canonical key, one complete syllable per Han character, no re-cut; an existing row is OK without a journal write (QD:1215-1268).
    pub fn create_word_from_canonical_pinyin(&mut self, pinyin: &str, word: &str) -> Result<()> {
        // Online rows arrive with the typed spelling; they are stored under the nve/lve/ju keys queries resolve to.
        let mut segments = split_segments(pinyin);
        normalize_umlaut_aliases(&mut segments);
        // The caller gave an explicit segmentation, and these checks already prove one complete syllable per character. Validating through a re-cut would erase the boundaries and cut qi'e'huan as qie'huan, rejecting a valid phrase.
        if segments.is_empty()
            || segments.len() != count_han_chars(word)
            || segments
                .iter()
                .any(|segment| segment.is_empty() || !is_complete_pinyin_input(segment))
        {
            return Err(EngineError::invalid(ENTRY_REJECTED));
        }
        self.insert_new_word(&join_segments(&segments), word)
    }

    fn set_sentence_fuzzy(&mut self, fuzzy: FuzzyPinyinOptions) {
        if self.sentence_fuzzy != fuzzy {
            self.sentence_fuzzy = fuzzy;
            self.series_cache.clear();
            self.sentence_decode_cache.clear();
            self.beam_prefixes.clear();
        }
    }

    /// A change clears the row and series caches.
    pub fn set_sentence_alternatives(&mut self, enabled: bool) {
        if self.sentence_alternatives == enabled {
            return;
        }
        self.sentence_alternatives = enabled;
        // The cached lists were assembled under the previous answer.
        self.cache.clear();
        self.series_cache.clear();
        self.sentence_decode_cache.clear();
        self.beam_prefixes.clear();
    }

    /// 整句读法条数下限（[`crate::Session::set_sentence_pool`]）。改了就清掉按旧条数解出、拼好的整句和整条答案，同 `set_sentence_alternatives`；按切分查出的词库行与它无关，留着。
    pub fn set_sentence_pool(&mut self, paths: usize) {
        if self.sentence_pool == paths {
            return;
        }
        self.sentence_pool = paths;
        self.series_cache.clear();
        self.sentence_decode_cache.clear();
        self.beam_prefixes.clear();
    }

    /// 首页行数只决定补全词是按权重并进来还是接在整组末尾；改了就清掉按旧门槛组装的整条答案（照 `set_sentence_alternatives`）。`cache` 存的是按切分查出来的词库行，补全词是查完它才并进来的，所以这里动不了它，清掉只会白白丢掉 128 行、再查一次 SQLite。
    pub fn set_first_page_rows(&mut self, rows: FirstPageRows) {
        if self.first_page_rows == rows {
            return;
        }
        self.first_page_rows = rows;
        self.series_cache.clear();
    }

    /// 全辅音输入里原来打头的纠错候选最多退到的座位：首页最后一个，最小为 1（`lead_literal_abbreviation_phrases`）。
    fn abbreviation_kept_seat(&self) -> usize {
        self.first_page_rows.get().saturating_sub(1).max(1)
    }

    /// Loads the keyboard sentence model from the resource bundle when its switch is on. The desktop model is not the engine's: only the runtime's settled reranker runs it. A change resets the caches (neural-association.patch:2667-2682), as shuangpin does, so a cached online row does not come back after the options are switched away and back.
    pub fn set_sentence_association(&mut self, options: SentenceAssociationOptions) {
        if self.sentence_association == options {
            return;
        }
        // 模型路径为空或不可载时回退 `None`：与 `msime-bigram.bin` 缺失的既有降级一致。
        self.collocation_db = if options.collocation_model.as_os_str().is_empty() {
            None
        } else {
            crate::lattice::octagram::GramDb::shared(&options.collocation_model)
        };
        self.sentence_association = options.clone();
        self.rerankers.clear();
        if options.neural_keyboard {
            if let Some(model) = shared_sentence_model(&self.paths.resource(NEURAL_MODEL_KEYBOARD))
            {
                self.rerankers
                    .push(NeuralReranker::new(CandidateSource::NeuralKeyboard, model));
            }
        }
        self.reset_cache();
    }

    /// 同上，但调用方给的是引用：内容没变时不再复制一份。混输每次候选查询都会同步一次，
    /// `session::tests` 的 preedit 用例按分配次数盯这条路径。
    pub fn set_sentence_association_ref(&mut self, options: &SentenceAssociationOptions) {
        if self.sentence_association == *options {
            return;
        }
        self.set_sentence_association(options.clone());
    }

    /// Keeps the part of the committed text the rerankers read; while they run it is part of every series slot (`series_slot`).
    pub fn set_rescoring_context(&mut self, context: &str) {
        // The models only ever see the last `CONTEXT_CHARACTERS`, so committed text beyond that window changes nothing.
        let trimmed = last_characters(context, CONTEXT_CHARACTERS);
        if self.rescoring_context != trimmed {
            self.rescoring_context = trimmed.to_string();
            self.beam_model_memo.borrow_mut().clear();
        }
    }

    /// 拼整句时给前缀打分的模型，见 [`crate::ordering::SentenceScorer`]。换了（按指针比较）就清掉按旧模型解出的整句；模型分备忘只在换成另一个模型时清掉，拿掉模型时留着，见 `beam_model_owner`。
    pub fn set_sentence_scorer(&mut self, scorer: &crate::ordering::SentenceScorerHandle) {
        if self.sentence_scorer == *scorer {
            return;
        }
        self.sentence_scorer = scorer.clone();
        self.series_cache.clear();
        self.sentence_decode_cache.clear();
        self.beam_prefixes.clear();
        if let Some(model) = &scorer.0 {
            let model = Arc::downgrade(model);
            if !self
                .beam_model_owner
                .as_ref()
                .is_some_and(|owner| owner.ptr_eq(&model))
            {
                self.beam_model_owner = Some(model);
                self.beam_model_memo.borrow_mut().clear();
            }
        }
    }

    /// The series cache slot of a resolution's key (overlays.md §1.6.2). The association switches decide which sentence rows a list carries, so they are always part of the slot. The reference bypassed the cache while a neural model ran, because its scores came from an asynchronous worker; scoring here is synchronous, so a reranked list is cached under the trimmed context it was scored with and a commit moves the next query to a fresh slot instead of clearing every list.
    fn series_slot(&self, cache_key: &str) -> String {
        series_slot_key(
            cache_key,
            &self.sentence_association,
            !self.rerankers.is_empty() || self.sentence_scorer.0.is_some(),
            &self.rescoring_context,
        )
    }

    /// Clears everything except the resolution memo (QD:1400-1407).
    pub fn reset_cache(&mut self) {
        self.cache.clear();
        self.series_cache.clear();
        self.personal_scored_keys.clear();
        self.segmentation_cache.clear();
        self.fuzzy_cache.clear();
        self.typo_span_cache.clear();
        self.clear_row_caches();
    }

    fn clear_row_caches(&mut self) {
        // 整句是从这些行解出来的。
        self.sentence_decode_cache.clear();
        self.beam_prefixes.clear();
        self.lattice_span_cache.clear();
        self.segment_row_cache.clear();
        self.longer_row_cache.clear();
        self.initialism_sentence_cache.clear();
        self.direct_jianpin_cache.clear();
        self.fuzzy_row_cache.clear();
    }

    /// 九键一次刷新要连着查几十条切分。批开始时开一个读事务（见 `PinyinDatabase::begin_read`），在事务里对一次版本，之后到返回的 `RowCacheBatch` 被丢弃为止的查询都读同一份快照，行缓存也不再逐条对版本。词典是回滚日志模式，读事务拿着共享锁时别的连接提交不了，只能在 `BUSY_TIMEOUT` 内忙等，所以每段事务最多持续 `ROW_CACHE_BATCH_SPAN`，到时在下一次真正计算查询前提交、重开并重新对版本，别的连接写词典最多多等这一段。批在 `Drop` 里结束，查询中途 panic（宿主在 FFI 边界 `catch_unwind` 后继续运行）也不会把事务和共享锁留在连接上。
    pub fn row_cache_batch(&mut self) -> RowCacheBatch<'_> {
        self.row_cache_batch = None;
        self.database.begin_read();
        self.validate_row_caches();
        self.row_cache_batch = Some(Instant::now());
        RowCacheBatch { dictionary: self }
    }

    /// 只读当前版本号，不改 `database_changed` 记下的那份，所以其他缓存何时重置和以前完全一样。读不到版本（词典没打开或读取失败）时每次都清空，等于不缓存。
    fn validate_row_caches(&mut self) {
        if let Some(started) = self.row_cache_batch {
            if started.elapsed() < ROW_CACHE_BATCH_SPAN {
                return;
            }
            // 这一段读事务够长了，让别的连接有机会提交，再从新快照接着读。
            self.database.end_read();
            self.database.begin_read();
            self.row_cache_batch = Some(Instant::now());
        }
        let now = Instant::now();
        if self.last_row_version_ping.is_some_and(|t| now.duration_since(t) < std::time::Duration::from_millis(250)) {
            return;
        }
        self.last_row_version_ping = Some(now);
        let version = self.database.data_version();
        if version.is_none() || version != self.row_cache_version {
            self.clear_row_caches();
            self.row_cache_version = version;
        }
    }

    /// QD:320-482.
    fn query_exact(&mut self, raw: &str, segmentation: &str, types: u32) -> Vec<WordItem> {
        self.query_exact_projected(raw, segmentation, types, ColdRows::Transfer, |rows, _| {
            rows.into_owned()
        })
    }

    /// v0.9.101：把精确候选写入复用缓冲；系列热命中时直接 extend_from_slice 到已有容量。
    fn query_exact_into(
        &mut self,
        raw: &str,
        segmentation: &str,
        types: u32,
        out: &mut Vec<WordItem>,
    ) {
        let _ = self.query_exact_projected_impl(
            raw,
            segmentation,
            types,
            ColdRows::Transfer,
            |rows, _| rows.into_owned(),
            Some(out),
        );
    }

    /// 同步投影只能筛选、复制或移交原行，不改字段和顺序；冷页全保留时可交换副本与原页。
    /// 回调的布尔值只标识核对失效后的系列热命中，借用的冷页仍为 `false`。
    fn query_exact_projected<P: Into<ProjectedRows>>(
        &mut self,
        raw: &str,
        segmentation: &str,
        types: u32,
        cold: ColdRows,
        project: impl FnOnce(Cow<'_, [WordItem]>, bool) -> P,
    ) -> Vec<WordItem> {
        self.query_exact_projected_impl(raw, segmentation, types, cold, project, None)
            .expect("无复用输出时必须返回候选")
    }

    fn query_exact_projected_impl<P: Into<ProjectedRows>>(
        &mut self,
        raw: &str,
        segmentation: &str,
        types: u32,
        cold: ColdRows,
        project: impl FnOnce(Cow<'_, [WordItem]>, bool) -> P,
        mut out: Option<&mut Vec<WordItem>>,
    ) -> Option<Vec<WordItem>> {
        if raw.is_empty() {
            if let Some(out) = out.as_deref_mut() {
                out.clear();
                return None;
            }
            return Some(project(Cow::Owned(Vec::new()), false).into().selected());
        }
        self.current_autocorrect_types = types;
        if types & TYPO_EDGE_TYPES != 0 {
            // v0.9.105：热路径把日志文件戳核对节流到 250ms（同进程写入即时更新共享 generation）。
            // Lists built without a mask never depend on the profile.
            self.typo_profile.refresh_if_changed_throttled();
            let generation = self.typo_profile.generation();
            if generation != self.typo_generation {
                self.typo_generation = generation;
                self.series_cache.clear();
                // 纠错整句按纠错资料规划。
                self.sentence_decode_cache.clear();
                self.beam_prefixes.clear();
                self.personal_scored_keys.clear();
            }
        }
        let mut segments = None;
        let segmentation_cache = &mut self.segmentation_cache;
        let association = self.sentence_association.clone();
        let has_rerankers = !self.rerankers.is_empty() || self.sentence_scorer.0.is_some();
        let context = &self.rescoring_context;
        let pinyin_segmentation = &mut self.pinyin_segmentation;
        let (resolution_hash, (resolution, marking_alternatives, deferred, slot)) =
            project_cached_resolution_with(
                &mut self.resolution_cache,
                raw,
                segmentation,
                types,
                || {
                    let segments = segments.get_or_insert_with(|| {
                        resolve_cached_segments(segmentation_cache, raw, segmentation, types)
                    });
                    resolve_series_query(raw, segments, types)
                },
                |resolution| {
                    // 热命中也发布本次标记；高成本读法仍算纠错。
                    pinyin_segmentation.clone_from(&resolution.segmentation);
                    let alternatives = resolution
                        .alternative_corrected_cuts
                        .iter()
                        .chain(&resolution.costlier_corrected_cuts)
                        .chain(&resolution.deferred_corrected_cuts)
                        .map(|cut| join_segments(cut))
                        .collect();
                    let deferred = !resolution.deferred_corrected_cuts.is_empty();
                    let slot = series_slot_key(
                        &resolution.cache_key,
                        &association,
                        has_rerankers,
                        context,
                    );
                    let owned = match resolution {
                        Cow::Borrowed(_) => None,
                        Cow::Owned(resolution) => Some(resolution),
                    };
                    (owned, alternatives, deferred, slot)
                },
            );
        self.alternative_segmentations = marking_alternatives;
        self.corrected_rows_deferred = deferred;
        self.drop_personal_scored_results();
        if self.series_cache.contains(&slot) {
            let ch = self.database_changed_throttled();
            if ch {
                // 清空切分备忘前取得重建需要的音节，保留原先的缓存复用与分配成本。
                segments.get_or_insert_with(|| self.resolve_segments(raw, segmentation, types));
                self.reset_cache();
            }
            if let Some(cached) = self.series_cache.get_ref(&slot) {
                if let Some(out) = out.as_deref_mut() {
                    out.clear();
                    out.extend_from_slice(cached);
                    return None;
                }
                return Some(project(Cow::Borrowed(cached), true).into().selected());
            }
        }

        let segments = segments.unwrap_or_else(|| self.resolve_segments(raw, segmentation, types));

        // 候选槽失效不会改解析备忘；复用已核对的索引，避免重复哈希和完整键校验。
        let resolution = resolution.unwrap_or_else(|| {
            self.resolution_cache
                .get_ref(&resolution_hash)
                .expect("候选失效检查必须保留解析备忘")
                .resolution
                .clone()
        });

        // 下面每一次读词典都可能走行缓存，先确认它们还和库里一致。
        self.validate_row_caches();
        let alternatives = alternative_segmentations(raw, &segments, &resolution, types);
        let primary_segmentation = resolution.segmentation.as_str();
        // 不挂整句打分器时不记，冷查询的分配次数与以前相同。
        if self.sentence_scorer.0.is_some() {
            let primary = if resolution.corrected_input {
                &resolution.corrected
            } else {
                &segments
            };
            let beam_segments = if Self::retains_complete_prefix_sentence(primary) {
                &primary[..primary.len() - 1]
            } else {
                primary.as_slice()
            };
            self.beam_model_segments.clear();
            self.beam_model_segments.extend_from_slice(beam_segments);
        }
        let mut result;
        if resolution.corrected_input {
            // The corrected reading is the primary key, so selection and weight updates land on the right rows; the literal reading stays behind it as a fallback tail.
            result = self.query_series(raw, primary_segmentation, &resolution.corrected);
            let literal = if segmentation.is_empty() {
                let literal_segmentation = join_segments(&segments);
                self.query_series(raw, &literal_segmentation, &segments)
            } else {
                self.query_series(raw, segmentation, &segments)
            };
            append_unique_words(&mut result, literal);
            // Same-cost readings of the typo compete with the primary cut on dictionary frequency, and the best keeps a protected slot near the top.
            if !alternatives.is_empty() {
                result = self.merge_alternatives(
                    raw,
                    primary_segmentation,
                    &resolution.corrected,
                    &alternatives,
                    result,
                );
                if resolution.unreadable_input {
                    result = self.merge_alternative_tails(
                        raw,
                        primary_segmentation,
                        &resolution.corrected,
                        &alternatives,
                        result,
                    );
                }
            }
            // Costlier readings go below the whole primary tier, so a frequent dearer correction (gau -> gai, weight 13) never precedes the cheaper one (gau -> gua, weight 10).
            for costlier in &resolution.costlier_corrected_cuts {
                let rows = self.query_series(raw, &join_segments(costlier), costlier);
                append_unique_words(&mut result, rows);
            }
            // 全辅音输入是简拼：字面简拼读满全部按键的多字词条排到纠错读法前面，打头的纠错候选最多退到首页最后一个座位，首位永远不让给它（#9903）。
            lead_literal_abbreviation_phrases(&mut result, raw, self.abbreviation_kept_seat());
            lead_literal_mixed_abbreviation_words(&mut result, raw, segments.len());
        } else {
            result = self.query_series(raw, primary_segmentation, &segments);
            if !alternatives.is_empty() {
                result = self.merge_alternatives(
                    raw,
                    primary_segmentation,
                    &segments,
                    &alternatives,
                    result,
                );
            }
            self.append_near_pinyin_full_words(raw, primary_segmentation, &segments, &mut result);
            // 合法全拼输入的纠错读法先接在字面读法的全部候选后面，`query` 标记之后再挪到第二页开头，不抢首选也不上首页（#11772）。
            for cut in &resolution.deferred_corrected_cuts {
                let rows = self.query_series(raw, &join_segments(cut), cut);
                append_unique_words(&mut result, rows);
            }
        }
        if let Some(abbreviation) =
            trailing_er_abbreviation(&segments).filter(|_| is_literal_segmentation(raw, &segments))
        {
            self.merge_tail_abbreviation(&mut result, &abbreviation);
        }
        // 只保留展示上限附近的候选：宿主最多取 80 条，当前/备选/纠错都已合并排序完毕。
        if result.len() > HOT_RESULT_LIMIT {
            result.truncate(HOT_RESULT_LIMIT);
        }
        let (cached, projected) = match cold {
            ColdRows::Transfer => {
                let cached = result.clone();
                (
                    Some(cached),
                    project(Cow::Owned(result), false).into().selected(),
                )
            }
            ColdRows::Borrow => {
                match project(Cow::Borrowed(&result), false).into() {
                    ProjectedRows::All => (None, result),
                    ProjectedRows::Selected(projected) => {
                        if projected.len() == result.len() {
                            // 既有投影回调已复制的全页仍直接入缓存。
                            (Some(projected), result)
                        } else {
                            // 外层富余容量不随整页转移而长期留在 FIFO 中。
                            result.shrink_to_fit();
                            (Some(result), projected)
                        }
                    }
                }
            }
        };
        // 单音节主路径也可能沿完整备选切分组句，需要跟随个人模型失效。
        let personal_scored = segments.len() >= 2
            || resolution.corrected.len() >= 2
            || resolution
                .deferred_corrected_cuts
                .iter()
                .any(|cut| cut.len() >= 2)
            || alternatives
                .iter()
                .any(|path| path.len() >= 2 && is_literal_segmentation(raw, path));
        let personal_slot = personal_scored.then(|| slot.clone());
        if let Some(cached) = cached {
            self.series_cache.insert(slot, cached);
        } else {
            let (cached, previous) = self.series_cache.insert_with_previous(slot, Vec::new());
            *cached = page_copy::clone_rows_reusing(&projected, previous.unwrap_or_default());
        }
        if let Some(slot) = personal_slot {
            self.remember_personal_scored_key(slot);
        }
        if let Some(out) = out.as_deref_mut() {
            *out = projected;
            None
        } else {
            Some(projected)
        }
    }

    /// 三个及以上完整音节没有整词命中时，按单字母差异的合法拼音音节查整词近读音兜底
    /// （如 zhang→chang、fu→fo、dou→du、lei→le）；只作为纠错层保留，不改主读音排序。
    fn append_near_pinyin_full_words(
        &mut self,
        raw: &str,
        primary_segmentation: &str,
        segments: &[String],
        result: &mut Vec<WordItem>,
    ) {
        if segments.len() < 3
            || segments.len() > MAX_DICTIONARY_SYLLABLES
            || raw.contains('\'')
            || !has_only_complete_pinyin_segments(segments)
        {
            return;
        }
        let mut variant_keys = Vec::new();
        let mut variant = segments.to_vec();
        for index in 0..segments.len() {
            let original = variant[index].clone();
            for &neighbor in near_pinyin_syllable_neighbors(&original) {
                // 模糊音层已经负责 zh/z、sh/s、n/l 等读音，近读音兜底不重复竞争，避免抢走其更高层来源。
                if crate::pinyin::fuzzy::is_fuzzy_variant(&original, neighbor) {
                    continue;
                }
                variant[index] = neighbor.to_owned();
                variant_keys.push(join_segments(&variant));
            }
            variant[index] = original;
        }
        if variant_keys.is_empty() {
            return;
        }
        let rows_by_key = self.database.query_exact_keys_per_key(&variant_keys, 16);
        let mut rows: Vec<DictRow> = rows_by_key.into_values().flatten().collect();
        rows.sort_by(|left, right| {
            right
                .weight
                .cmp(&left.weight)
                .then_with(|| left.key.cmp(&right.key))
                .then_with(|| left.value.cmp(&right.value))
        });
        let folded_raw = fold_reading(raw);
        let mut seen_near = HashSet::new();
        let mut near_items = Vec::new();
        for row in rows {
            if near_items.len() >= 12 {
                break;
            }
            if !seen_near.insert(row.value.clone()) {
                continue;
            }
            if let Some(position) = result
                .iter()
                .position(|item| item.word.as_str() == row.value.as_str())
            {
                let existing = &result[position];
                if existing.source == CandidateSource::Database && !existing.sentence_association {
                    continue;
                }
                // 整句/兜底行同词面但不读完整词典键时，用近读音整词行替换，避免重复字被首条劣质行占住。
                result.remove(position);
            }
            let pinyin = row.key.clone();
            let mut item = WordItem::new(pinyin, row.value, row.weight, CandidateSource::Database, row.key);
            item.corrected_from = folded_raw.as_str().into();
            near_items.push(item);
        }
        if near_items.is_empty() {
            return;
        }
        let insert_at = result
            .iter()
            .take_while(|item| item.pinyin == primary_segmentation)
            .count();
        result.splice(insert_at..insert_at, near_items);
    }

    /// 补查末字的简拼读法，首页仍留给完整字面读法及其原候选。
    fn merge_tail_abbreviation(&self, result: &mut Vec<WordItem>, segments: &[String]) {
        let rows = self.database.query_segments_keyed_flat(
            segments,
            ALTERNATIVE_SEGMENTATION_CANDIDATE_LIMIT,
            QuerySource::Quanpin,
        );
        let original_count = result.len();
        append_unique_words(result, matched_items(rows, &join_segments(segments)));
        let extra_count = result.len() - original_count;
        let seat = self.first_page_rows.get().min(original_count);
        result[seat..].rotate_right(extra_count);
    }

    /// 完整词继续按词频合并，字面备选另外补齐前缀和整句，不能叠加一层纠错。
    fn merge_alternatives(
        &mut self,
        raw: &str,
        primary_segmentation: &str,
        primary_segments: &[String],
        alternatives: &[Vec<String>],
        result: Vec<WordItem>,
    ) -> Vec<WordItem> {
        let mut result = self.merge_alternative_full(
            raw,
            primary_segmentation,
            primary_segments,
            alternatives,
            result,
        );
        let mut supplemental = Vec::new();
        // 相同音节前缀在多条完整路径中会重复出现；它们的行和消费范围相同，只查一次。
        let mut queried_prefixes = HashMap::new();
        if is_literal_segmentation(raw, primary_segments) {
            for count in 1..primary_segments.len() {
                let key = join_segments(&primary_segments[..count]);
                if let Some(rows) = self.cache.get_ref_by(&key) {
                    queried_prefixes.insert(key, rows.len());
                }
            }
        }
        for path in alternatives {
            if is_literal_segmentation(raw, path) {
                let rows = self.query_series_with_typos(
                    raw,
                    &join_segments(path),
                    path,
                    false,
                    Some(&mut queried_prefixes),
                );
                supplemental.extend(rows);
            }
        }
        if !supplemental.is_empty() {
            merge_series_by_coverage(&mut result, supplemental);
            if self.sentence_pool > SENTENCE_PATHS {
                defer_pooled_sentences(&mut result, raw, SENTENCE_PATHS);
            }
        }
        result
    }

    /// `merge_alternative_segmentations` 的完整词查询部分，升位与合并规则在 `series`。
    fn merge_alternative_full(
        &mut self,
        raw: &str,
        primary_segmentation: &str,
        primary_segments: &[String],
        alternatives: &[Vec<String>],
        result: Vec<WordItem>,
    ) -> Vec<WordItem> {
        let rows = self.database.query_exact_segmentations_keyed_flat(
            alternatives,
            ALTERNATIVE_SEGMENTATION_CANDIDATE_LIMIT,
        );
        if rows.is_empty() {
            return result;
        }
        let alternative_full = rows
            .into_iter()
            .map(|row| {
                WordItem::new(
                    row.key.clone(),
                    row.value,
                    row.weight,
                    CandidateSource::Database,
                    row.key,
                )
            })
            .collect();
        self.merge_into_primary_page(
            raw,
            primary_segmentation,
            primary_segments,
            alternative_full,
            result,
        )
    }

    /// 带简拼尾巴的同成本读法（`dhis` 的 `shi's`）：完整音节的精确查询查不到它们，按简拼级联查出后与主读法按词频合并。只给按字面读不通的输入用，读得通的输入照旧只取主读法。
    fn merge_alternative_tails(
        &mut self,
        raw: &str,
        primary_segmentation: &str,
        primary_segments: &[String],
        alternatives: &[Vec<String>],
        result: Vec<WordItem>,
    ) -> Vec<WordItem> {
        let mut rows = Vec::new();
        for cut in alternatives {
            if cut.last().is_some_and(|tail| !is_intact(tail)) {
                let found = self.database.query_segments_keyed_flat(
                    cut,
                    ALTERNATIVE_SEGMENTATION_CANDIDATE_LIMIT,
                    QuerySource::Quanpin,
                );
                rows.extend(matched_items(found, &join_segments(cut)));
            }
        }
        if rows.is_empty() {
            return result;
        }
        rows.sort_by_key(|item| std::cmp::Reverse(item.weight));
        self.merge_into_primary_page(raw, primary_segmentation, primary_segments, rows, result)
    }

    /// 备选读法的行与主读法吃完全部按键的行按词频合并，`alternative_full` 须按词频降序。
    fn merge_into_primary_page(
        &mut self,
        raw: &str,
        primary_segmentation: &str,
        primary_segments: &[String],
        alternative_full: Vec<WordItem>,
        result: Vec<WordItem>,
    ) -> Vec<WordItem> {
        let cache_key = path_cache_key(raw, primary_segmentation);
        enum PrimaryPage<'a> {
            Cached(&'a PathPage),
            Owned(Vec<WordItem>),
        }
        let primary_full = if let Some(primary_full) = self.cache.get_ref_by(cache_key) {
            PrimaryPage::Cached(primary_full)
        } else {
            PrimaryPage::Owned(self.query_single_path_miss(
                cache_key,
                primary_segmentation,
                primary_segments,
            ))
        };
        match primary_full {
            PrimaryPage::Cached(page) => {
                merge_alternative_rows(result, page.cloned_rows(cache_key), alternative_full)
            }
            PrimaryPage::Owned(rows) => {
                merge_alternative_segmentations(result, rows, alternative_full)
            }
        }
    }

    fn append_query_rows(result: &mut Vec<WordItem>, rows: Vec<WordItem>) {
        if result.is_empty() && result.capacity() == 0 {
            *result = rows;
            return;
        }
        result.reserve(rows.len());
        result.extend(rows);
    }

    /// 对应 QD:560-730：从长到短查前缀组，再合并词网格、纠错整句与稀疏回退。
    fn query_series(
        &mut self,
        raw: &str,
        segmentation: &str,
        segments: &[String],
    ) -> Vec<WordItem> {
        self.query_series_with_typos(raw, segmentation, segments, true, None)
    }

    fn query_series_with_typos(
        &mut self,
        raw: &str,
        segmentation: &str,
        segments: &[String],
        include_typos: bool,
        mut queried_prefixes: Option<&mut HashMap<String, usize>>,
    ) -> Vec<WordItem> {
        if segments.is_empty() {
            return self.query_single_path(raw, segmentation, segments);
        }
        let mut result = Vec::new();
        let mut skipped_prefix_rows = 0usize;
        let retain_prefix_sentence = Self::retains_complete_prefix_sentence(segments);
        let prefix_key = series_prefix_key(segmentation, segments);
        let mut partial_segmentation = prefix_key.as_ref();
        let mut trimmed_count = segments.len();
        for count in (1..=segments.len()).rev() {
            while trimmed_count > count {
                partial_segmentation = partial_segmentation
                    .rsplit_once('\'')
                    .map_or("", |(prefix, _)| prefix);
                trimmed_count -= 1;
            }
            // 完整输入始终处理（含长词/备用扩展）；更短的前缀只需回查到词库最长表。
            if count < segments.len() && count > MAX_DICTIONARY_SYLLABLES {
                continue;
            }
            let partial = &segments[..count];
            if count < segments.len() {
                if let Some(prefixes) = queried_prefixes.as_deref_mut() {
                    if let Some(&count) = prefixes.get(partial_segmentation) {
                        skipped_prefix_rows = skipped_prefix_rows.saturating_add(count);
                        continue;
                    }
                }
                let before = result.len();
                if retain_prefix_sentence && count + 1 == segments.len() {
                    let mut prefix_rows =
                        self.query_single_path(raw, partial_segmentation, partial);
                    self.append_initial_split_rows(&mut prefix_rows, raw, partial);
                    self.merge_prefix_sentences(
                        &mut prefix_rows,
                        raw,
                        partial_segmentation,
                        partial,
                    );
                    if result.is_empty() {
                        Self::append_query_rows(&mut result, prefix_rows);
                    } else {
                        append_unique_words(&mut result, prefix_rows);
                    }
                } else {
                    self.append_single_path(&mut result, raw, partial_segmentation, partial);
                    self.append_initial_split_rows(&mut result, raw, partial);
                }
                if let Some(prefixes) = queried_prefixes.as_deref_mut() {
                    prefixes.insert(partial_segmentation.to_owned(), result.len() - before);
                }
                continue;
            }
            let mut rows = self.query_single_path(raw, partial_segmentation, partial);
            if self.append_initial_split_rows(&mut rows, raw, partial) {
                rows.sort_by_key(|item| std::cmp::Reverse(item.weight));
            }
            if count == segments.len() {
                // 同长度表里常常只剩冷僻同音词：ping'guo 只有 苹果 1143881、评过 1180、平果 169、平锅 1，而 苹果电脑 21495、苹果公司 19725 在 tbl_4_p，同长度查询看不到，第二位就落到冷僻同音词上。所以更长的补全词按权重并入这一组，权重出自同一语料，跨表可比。`pinyin` 仍是键入的切分（上屏只消耗已键入的音节），`canonical_pinyin` 保留完整读音供持久化。
                // 但首位只留给读音和键入完全一致的同长度行里最重的那一行：补全词上屏会多出用户没打的字，权重再高也不能抢首选（#7345：dacuozi 的首选曾是 打错字了，doumeiren 的首选曾是 都没人管理）。补全词只和其余同长度行竞争第二位起的位置，苹果电脑 仍排在 平锅 前面。同长度查询没有精确键时会退到前缀区间（zhi'liang'jian 只查到 zhi'liang'jiang 的 质量奖），那一行的读音并不是键入的读音，不钉首位，和补全词一起按权重排；同长度查询一行都没有时同样按权重排，整句块随后由 `whole_sentence_insert_position` 插到首位。
                // 精确同音词自己够填首页时，补全词不再按权重挤进来，改成接在整组末尾：首页的座位仍归同音词（qi'shi 的首屏曾是 其实 骑士 其实是 企事业单位），但往后翻还翻得到它们（zhongguo、shide 的精确表本来就够一页，直接丢掉等于让「中国人民」「是的话」从候选里消失，词库以后给 ping'guo 多加几个冷僻同音词，「苹果电脑」也会整个不见）。整组本身至少就有 `first_page_rows` 行，所以接在末尾的补全词一定落在首页之后。一页几行取宿主的每页候选数（`first_page_rows`）；首页上还有整句块、AI 位、云候选位和后插入的用户词，这个门槛看不见它们，但补全词只是被推后，不再消失。
                let exact_rows = rows
                    .iter()
                    .filter(|item| item.canonical_pinyin == partial_segmentation)
                    .count();
                // 精确同音词过少且输入已被该切分完整消费（如 da'yu）时，补入末音节扩展的同音节词
                // （da'yue/da'yuan/da'yun 的 2 字词），作为补全候选排在精确同音词之后；
                // 前缀切分（zhong'gu 从 zhongguo 截短而来）不触发，避免把无关拼音补进来。
                let raw_letters = raw.bytes().filter(|b| b.is_ascii_lowercase()).count();
                let consumed_letters: usize = partial.iter().map(String::len).sum();
                let complete_exact_key = raw_letters == consumed_letters
                    && partial.len() >= 2
                    && has_only_complete_pinyin_segments(partial);
                let mut sibling_extras = 0usize;
                let mut max_sibling_weight = i64::MIN;
                if complete_exact_key {
                    // 不论同音词稠密与否都查末音节扩展：hei'ji 这类输入虽然已有多个精确同音词，
                    // 但未打完韵母的 bei'jing（北京/背景）仍可能以更高词频进入首屏；精确首位不动。
                    let extras = self.database.query_prefix_sibling_rows(partial);
                    if !extras.is_empty() {
                        let mut seen: std::collections::HashSet<String> =
                            rows.iter().map(|item| item.word.to_string()).collect();
                        for item in matched_items(extras, partial_segmentation) {
                            if seen.insert(item.word.to_string()) {
                                max_sibling_weight = max_sibling_weight.max(item.weight);
                                rows.push(item);
                                sibling_extras += 1;
                            }
                        }
                    }
                }
                // 精确同音词本身稀疏（如 yi'ge 6、huo'zhe 2）时，放宽词库长词上限到 24；
                // 同音节近音补全词不计入稀疏判断，否则几十个近音词会把真正的长词续接整批挤出候选池
                // （shouji 的 手机上/手机号、youxi 的 游戏里/游戏中 曾因此完全不可见）。
                let sparse_words = exact_rows;
                let expand_longer = complete_exact_key && sparse_words < SPARSE_PHRASE_WORD_TARGET;
                let longer = if expand_longer {
                    // ni'hao / yi'ge 这类精确与补全词稀疏的完整输入，多给词库已有的真实长词，
                    // 而不是让首音节单字填满剩余候选格。
                    self.longer_phrase_candidates_with_limit(
                        partial_segmentation,
                        partial,
                        SPARSE_LONGER_PHRASE_LIMIT,
                    )
                } else {
                    self.longer_phrase_candidates(partial_segmentation, partial)
                };
                // 多音节未打完韵母（zhon'gu / zhongu → zhong'guo 中国）：从原始键入串还原每段
                // 未完成前缀（zhon、gu），枚举完整音节组合精确查词，把补齐后的整词加入当前行池
                // 按词频竞争。至少一段漏韵母、各段 ≥2 字母（无单字母简拼段）且组合数受限才触发。
                let mut incomplete_prefix_extras = 0usize;
                let restored = typed_incomplete_segments(raw, partial);
                let expand_complete_segments = restored.is_some();
                let typed_incomplete = restored.or_else(|| {
                    if !has_only_complete_pinyin_segments(partial)
                        && partial.len() >= 2
                        && partial.len() <= 4
                        && partial.iter().all(|segment| segment.len() >= 2 && is_prefix(segment))
                    {
                        Some(partial.to_vec())
                    } else {
                        None
                    }
                });
                if let Some(typed_incomplete) = typed_incomplete {
                    let extras = self.database.query_incomplete_prefix_exact_rows(
                        &typed_incomplete,
                        &partial,
                        expand_complete_segments,
                        96,
                    );
                    if !extras.is_empty() {
                        let mut seen: std::collections::HashSet<String> =
                            rows.iter().map(|item| item.word.to_string()).collect();
                        for item in matched_items(extras, partial_segmentation) {
                            if seen.insert(item.word.to_string()) {
                                rows.push(item);
                                incomplete_prefix_extras += 1;
                            }
                        }
                        if incomplete_prefix_extras > 0 {
                            rows.sort_by_key(|item| std::cmp::Reverse(item.weight));
                        }
                    }
                }
                if sibling_extras > 0 || !longer.is_empty() {
                    let leader_weight = rows
                        .iter()
                        .find(|item| item.canonical_pinyin == partial_segmentation)
                        .map(|item| item.weight);
                    // 只有末音节补全词里有明显更重的词（词典对数权重高出 500≈1.65 倍，
                    // 如 bei'ji→北京、shi'jia→时间、zhong'gu→中国）时，才让补全词插到
                    // 其余精确同音词之前；否则保留精确读音全部分层在前，避免略重的补全词
                    //（da'yu 的 大约仅高 324）打乱完整全拼的精确优先顺序。
                    let promote_siblings = sibling_extras > 0
                        && leader_weight.is_none_or(|leader| max_sibling_weight >= leader.saturating_add(500));
                    if promote_siblings {
                        if leader_weight.is_some() {
                            rows[1..].sort_by_key(|item| std::cmp::Reverse(item.weight));
                        } else if rows.len() > 1 {
                            rows.sort_by_key(|item| std::cmp::Reverse(item.weight));
                        }
                    }
                    if !longer.is_empty() {
                        let dense_before = exact_rows.saturating_add(sibling_extras) >= SPARSE_PHRASE_WORD_TARGET;
                        if dense_before && rows.len() >= 24 {
                            // 稠密键保留前 24 个两字词（精确/末音节补全按词频混排），其余两字词与
                            // 多音节长词按词频竞争少量补充槽位，保持总量只比原块多 3 条，
                            // 既让 手机上/手机号 等真实长词可见，也不把单字兜底挤出候选上限。
                            let original_len = rows.len();
                            let mut rest = rows.split_off(24);
                            rest.extend(longer);
                            rest.sort_by_key(|item| std::cmp::Reverse(item.weight));
                            let pool_keep = original_len.saturating_add(3).saturating_sub(rows.len());
                            rest.truncate(pool_keep);
                            rows.extend(rest);
                        } else {
                            let mut longer = longer;
                            longer.sort_by_key(|item| std::cmp::Reverse(item.weight));
                            rows.extend(longer);
                        }
                    }
                }
            }
            Self::append_query_rows(&mut result, rows);
        }

        if segments.len() >= 2 && lattice_accepts_pinyin_segments(segments) {
            let _scope = crate::hot::Scope::new(crate::hot::DECODE);
            if include_typos {
                self.merge_sentences(&mut result, raw, segmentation, segments);
                self.retain_matching_tail_sentence(&mut result, raw, segmentation, segments);
            } else {
                self.merge_sentences_with_typos(&mut result, raw, segmentation, segments, false);
            }
        }

        // 跳过的重复行仍计入原路径的稀疏门槛，不能因此额外触发读音回退。
        if result.len().saturating_add(skipped_prefix_rows) < SPARSE_FALLBACK_THRESHOLD {
            for fallback in sparse_pinyin_fallback_segments(segments) {
                if fallback.is_empty() {
                    continue;
                }
                let fallback_segmentation = join_segments(&fallback);
                let rows = self.query_single_path(raw, &fallback_segmentation, &fallback);
                append_unique_words(&mut result, rows);
            }
        }
        result
    }

    /// 末尾是未完成音节、且整串本身不走词网格时，保留其前面最长完整前缀的整句候选（#11795）。
    /// 逐键输入长句时刚按下新音节声母或半个音节会形成单个未完成尾音节，词网格跳过整串；
    /// 保留最长完整前缀的整句可避免候选栏瞬间退回短词并闪烁。
    fn retains_complete_prefix_sentence(segments: &[String]) -> bool {
        if segments.len() < 3 || lattice_accepts_pinyin_segments(segments) {
            return false;
        }
        segments.split_last().is_some_and(|(last, leading)| {
            !is_intact(last) && lattice_accepts_pinyin_segments(leading)
        })
    }

    /// 自动切分里的双字母声母另试单字母读法；手动边界不改，完整音节不拆。
    fn append_initial_split_rows(
        &mut self,
        result: &mut Vec<WordItem>,
        raw: &str,
        segments: &[String],
    ) -> bool {
        // 单独的声母前缀仍只查单字，避免把错误拼写开头的 sh 扩成「上好」并遮住纠错关闭的边界。
        if segments.len() < 2 || raw.contains('\'') {
            return false;
        }
        let before = result.len();
        for path in split_initial_token_paths(segments, SYLLABLE_GRAPH_PATH_LIMIT) {
            let code = join_segments(&path);
            let rows = self.query_single_path(raw, &code, &path);
            append_unique_words(result, rows);
        }
        result.len() != before
    }

    /// The lattice sentence block and the typo sentence (QD:644-721, overlays.md §1.6.2). Both rank below a dictionary row that already answers the whole key, which is what `whole_sentence_insert_position` computes; inserting at index 0 once turned 百依百顺 into 白一百顺 and 颁布实施 into 版不是是.
    fn merge_sentences(
        &mut self,
        result: &mut Vec<WordItem>,
        raw: &str,
        segmentation: &str,
        segments: &[String],
    ) {
        self.merge_sentences_with_typos(result, raw, segmentation, segments, true);
    }

    fn merge_sentences_with_typos(
        &mut self,
        result: &mut Vec<WordItem>,
        raw: &str,
        segmentation: &str,
        segments: &[String],
        include_typos: bool,
    ) {
        self.merge_sentences_with_options(result, raw, segmentation, segments, include_typos, None);
    }

    /// 为未完成尾音节前的最长完整前缀合入整句候选。
    /// 不叠加纠错整句（避免给前缀行打上整串 `corrected_from` 导致选词错扣按键），
    /// 同时把输出条数收在首页常留名额内（长句最多 3 条、两音节最多 1 条），
    /// 防止挂着整句池且整串存在词条或延后纠错行时把大量前缀读法铺满候选表。
    fn merge_prefix_sentences(
        &mut self,
        result: &mut Vec<WordItem>,
        raw: &str,
        segmentation: &str,
        segments: &[String],
    ) {
        const LONG_PREFIX_SYLLABLES: usize = 3;
        const LONG_PREFIX_SENTENCE_LIMIT: usize = 3;
        let emit_limit = if self.sentence_alternatives && segments.len() >= LONG_PREFIX_SYLLABLES {
            LONG_PREFIX_SENTENCE_LIMIT
        } else {
            1
        };
        self.merge_sentences_with_options(
            result,
            raw,
            segmentation,
            segments,
            false,
            Some(emit_limit),
        );
    }

    fn merge_sentences_with_options(
        &mut self,
        result: &mut Vec<WordItem>,
        raw: &str,
        segmentation: &str,
        segments: &[String],
        include_typos: bool,
        emit_limit: Option<usize>,
    ) {
        // v0.9.188：自动切分在等音节数时偏向短首音节（fan'gan），会把更高频的边界读法
        // （fang'an＝方案、dang'an＝档案）挡在整句词格外。整句解码前按相邻两音节的
        // 词库最高词频做一次局部边界校正，只改整句读法，不改普通候选的分组与排序。
        let refined = refine_sentence_segments(&self.database, segments);
        let segments = &refined;
        let association = self.sentence_association.clone();
        let has_collocation =
            self.collocation_db.is_some() && association.collocation_weight != 0.0;
        // 〔搭配〕行即解码最优路径：模型在且显示开关开时才出。
        let include_collocation_best = association.collocation_rerank && has_collocation;
        if !association.word_lattice && self.rerankers.is_empty() && !include_collocation_best {
            return;
        }
        // Held for the whole merge: the options borrow the model.
        let personal = Arc::clone(&self.personal);
        let model = personal.model();
        let mut options = self.sentence_tables.options(self.sentence_alternatives, segments.len());
        if let Some(limit) = emit_limit {
            options.emit = if options.emit == 0 {
                limit
            } else {
                options.emit.min(limit)
            };
        }
        if !self.rerankers.is_empty() {
            options.nbest = MAX_RERANK_PATHS;
        }
        options.nbest = options.nbest.max(self.sentence_pool);
        options.include_lattice_best = association.word_lattice;
        options.include_collocation_best = include_collocation_best;
        options.show_next_on_duplicate = association.show_next_on_duplicate;
        options.personal = Some(&*model);
        options.bigram_memo = Some(&self.bigram_memo);
        options.opens_sentence = crate::lattice::decode::opens_sentence(&self.rescoring_context);
        // 挂着整句打分器时，束搜索里每一列都让模型打分，见 `lattice::decode::BeamModel`。
        let sentence_scorer = self
            .sentence_scorer
            .0
            .clone()
            .filter(|_| segments == self.beam_model_segments.as_slice());
        let model_context = self.rescoring_context.clone();
        options.beam_model =
            sentence_scorer
                .as_deref()
                .map(|scorer| crate::lattice::decode::BeamModel {
                    scorer,
                    context: &model_context,
                    weight: crate::lattice::decode::BEAM_MODEL_WEIGHT,
                    memo: &self.beam_model_memo,
                });
        // 搭配项逐边叠加字级搭配分，与二元/三元在同一 Viterbi 里竞争；
        // query() 是自然对数域，乘 LN_TO_LOG10 换到主分的域。
        let scorer;
        if has_collocation {
            let db = self.collocation_db.as_ref().expect("collocation db loaded");
            let config = association.collocation_grammar;
            scorer = move |tail: &str, word: &str, is_rear: bool| {
                db.query(tail, word, is_rear, &config) * std::f64::consts::LOG10_E
            };
            options.collocation_scorer = Some(&scorer);
            options.collocation_weight = association.collocation_weight;
        }

        let typed = if segmentation.is_empty() {
            raw
        } else {
            segmentation
        };
        let types = self.current_autocorrect_types;
        // 纠错整句只在至少三个音节时规划（`lattice::merge::decode_graph_sentences_with_policy`），
        // 两音节路径始终不带纠错整句，合并进同一缓存键可避免未完成尾音节重复解码。
        let typo_eligible = include_typos
            && segments.len() >= 3
            && types & TYPO_EDGE_TYPES != 0
            && !raw.contains('\'');
        let span_limit = options.span_limit;
        let database = &self.database;
        let span_cache = &mut self.typo_span_cache;
        let edit_cache = &mut self.typo_edit_cache;
        let profile = &*self.typo_profile;
        let mut typo_edges = |literal_best: &SentencePath| {
            collect_typo_edges(
                database,
                span_cache,
                edit_cache,
                profile,
                segments,
                literal_best,
                types,
            )
        };
        let typo_source: Option<&mut TypoEdgeSource<'_>> = if typo_eligible {
            Some(&mut typo_edges)
        } else {
            None
        };
        // 模型已按需重载，此刻的版本就是这次解码用的版本。
        let personal_version = personal.version();
        let model_context_key = options.beam_model.map(|model| model.context);
        let cached = lookup_sentence_decode_cache(
            &self.sentence_decode_cache,
            segments,
            types,
            typo_eligible,
            options.opens_sentence,
            model_context_key,
            personal_version,
        )
        .or_else(|| {
            (!include_typos && segments.len() >= 3 && types & TYPO_EDGE_TYPES != 0)
                .then(|| {
                    lookup_sentence_decode_cache(
                        &self.sentence_decode_cache,
                        segments,
                        types,
                        true,
                        options.opens_sentence,
                        model_context_key,
                        personal_version,
                    )
                })
                .flatten()
        });
        let (typo, fuzzy_expanded) = if let Some(cached) = cached {
            let typo = merge_decoded_borrowed(
                result,
                segments,
                typed,
                &options,
                &mut self.rerankers,
                &self.rescoring_context,
                &cached.decoded,
            );
            (
                if include_typos { typo } else { None },
                cached.fuzzy_expanded,
            )
        } else {
            let decode_key = sentence_decode_key(
                segments,
                types,
                typo_eligible,
                options.opens_sentence,
                model_context_key,
            );
            let span_count = lattice_span_count(segments.len(), options.max_phrase_syllables);
            let fuzzy = self.sentence_fuzzy;
            // 只在整句全为完整音节时展开模糊跨度，与双拼一致；含未完成前缀时走字面词格，避免把字面补全句误标为模糊。
            let expand = fuzzy.rules != 0
                && has_only_complete_pinyin_segments(segments)
                && segments
                    .iter()
                    .any(|part| fuzzy_variant_count(part, fuzzy) > 1)
                // 已有覆盖全输入的模糊整词时走字面词格，保留既有的精确词先于替补整句顺序。
                && !crate::lattice::fuzzy::has_whole_word(database, segments, fuzzy);
            let decoded = if !expand && span_count <= LATTICE_SPAN_CACHE_CAPACITY {
                warm_lattice_span_cache(
                    database,
                    &mut self.lattice_span_cache,
                    segments,
                    span_limit,
                    options.max_phrase_syllables,
                );
                let lattice_spans = &self.lattice_span_cache;
                let mut lookup = |span: &[String]| {
                    cached_lattice_span_ref(lattice_spans, span, span_limit)
                        .expect("warmed lattice span cache entry")
                };
                let mut resume = BeamResume {
                    syllables: segments,
                    cache: &mut self.beam_prefixes,
                    personal_version,
                    fuzzy_expanded: false,
                };
                decode_lattice_borrowed(
                    segments,
                    &mut lookup,
                    &options,
                    typo_source,
                    Some(&mut resume),
                )
            } else {
                let lattice_spans = &mut self.lattice_span_cache;
                let mut exact = |span: &[String]| {
                    cached_lattice_span(database, lattice_spans, span, span_limit)
                };
                let mut lookup = |span: &[String]| {
                    if expand {
                        crate::lattice::fuzzy::lookup(&mut exact, span, span_limit, fuzzy)
                    } else {
                        exact(span)
                    }
                };
                let mut resume = BeamResume {
                    syllables: segments,
                    cache: &mut self.beam_prefixes,
                    personal_version,
                    fuzzy_expanded: expand,
                };
                decode_lattice(
                    segments,
                    &mut lookup,
                    &options,
                    typo_source,
                    Some(&mut resume),
                )
            };
            if let Some(decoded) = &decoded {
                self.sentence_decode_cache.insert(
                    decode_key,
                    CachedDecode {
                        personal_version,
                        fuzzy_expanded: expand,
                        decoded: decoded.clone(),
                    },
                );
            }
            (
                decoded.and_then(|decoded| {
                    merge_decoded(
                        result,
                        segments,
                        typed,
                        &options,
                        &mut self.rerankers,
                        &self.rescoring_context,
                        decoded,
                    )
                }),
                expand,
            )
        };

        if fuzzy_expanded {
            for row in result.iter_mut().filter(|row| row.sentence_association) {
                row.fuzzy =
                    !crate::lattice::fuzzy::follows_typed_reading(&row.canonical_pinyin, segments);
            }
        }

        // A sentence that reads one or more syllables as a typo of another. It leads only when it beats the literal sentence by the lead margin per typo, sits right behind the first sentence row when it beats it by the second-seat margin, and otherwise follows the whole-sentence rows, so a weaker correction is offered without displacing what was typed.
        let Some(typo) = typo else {
            return;
        };
        if result.iter().any(|item| item.word == typo.sentence) {
            return;
        }
        let mut at = whole_sentence_insert_position(result, segments);
        if !typo.leads(options.typo_lead_margin) {
            if typo.leads(TYPO_SECOND_SEAT_MARGIN)
                && result.get(at).is_some_and(|item| item.sentence_association)
            {
                // 明显胜过字面整句的纠错句坐第一条整句后面；runtime 降位时保住这个座位（`ordering::runner_up_order_pinned`）。
                at += 1;
            } else {
                while at < result.len() && result[at].sentence_association {
                    at += 1;
                }
            }
        }
        let mut sentence = WordItem::new(
            typed,
            typo.sentence,
            (typo.score * 1000.0) as i64,
            CandidateSource::Generated,
            typo.key,
        );
        sentence.sentence_association = true;
        sentence.sentence_words = typo.words;
        sentence.corrected_from = fold_reading(raw).into();
        result.insert(at, sentence);
    }

    /// 完整音节的长词续接（QD:732-749）：输入切分作为 `pinyin`，完整长键作为规范键。
    fn longer_phrase_candidates(
        &mut self,
        segmentation: &str,
        segments: &[String],
    ) -> Vec<WordItem> {
        if let Some(rows) = self.longer_row_cache.get_ref_by(segmentation) {
            return matched_items(rows.iter().cloned(), segmentation);
        }
        let rows = self.database.query_longer_phrases(
            segments,
            LONGER_PHRASE_EXTRA_SYLLABLES,
            LONGER_PHRASE_LIMIT,
        );
        self.longer_row_cache
            .insert(segmentation.to_owned(), rows.clone());
        matched_items(rows, segmentation)
    }

    /// 稀疏精确键专用：放宽长词上限，并以带 limit 后缀的独立缓存键复用结果，
    /// 不污染默认 3 条长词缓存，也不让重复输入同一拼音每键重查索引。
    fn longer_phrase_candidates_with_limit(
        &mut self,
        segmentation: &str,
        segments: &[String],
        limit: usize,
    ) -> Vec<WordItem> {
        if limit == LONGER_PHRASE_LIMIT {
            return self.longer_phrase_candidates(segmentation, segments);
        }
        let cache_key = format!("{segmentation}\u{1}{limit}");
        if let Some(rows) = self.longer_row_cache.get_ref_by(&cache_key) {
            return matched_items(rows.iter().cloned(), segmentation);
        }
        let rows = self.database.query_longer_phrases(
            segments,
            LONGER_PHRASE_EXTRA_SYLLABLES,
            limit,
        );
        self.longer_row_cache.insert(cache_key, rows.clone());
        matched_items(rows, segmentation)
    }

    /// 单条切分的词典页按原键缓存（QD:751-765），空查询仍为空。
    fn query_single_path(
        &mut self,
        raw: &str,
        segmentation: &str,
        segments: &[String],
    ) -> Vec<WordItem> {
        let cache_key = path_cache_key(raw, segmentation);
        if let Some(cached) = self.cache.get_ref_by(cache_key) {
            return cached.copy_rows(cache_key);
        }
        self.query_single_path_miss(cache_key, segmentation, segments)
    }

    /// 较短热前缀直接克隆到最终结果，避免建立随后立即搬走的中间候选页。
    fn append_single_path(
        &mut self,
        result: &mut Vec<WordItem>,
        raw: &str,
        segmentation: &str,
        segments: &[String],
    ) {
        if result.is_empty() && result.capacity() == 0 {
            *result = self.query_single_path(raw, segmentation, segments);
            return;
        }
        let cache_key = path_cache_key(raw, segmentation);
        if let Some(rows) = self.cache.get_ref_by(cache_key) {
            rows.append_to(cache_key, result);
            return;
        }
        let rows = self.query_single_path_miss(cache_key, segmentation, segments);
        Self::append_query_rows(result, rows);
    }

    /// 冷页仍保存紧凑副本并交出原查询结果；两个入口共用同一次未命中处理。
    fn query_single_path_miss(
        &mut self,
        cache_key: &str,
        segmentation: &str,
        segments: &[String],
    ) -> Vec<WordItem> {
        let _scope = crate::hot::Scope::new(crate::hot::SQL);
        let result = self.query_database(segments, segmentation);
        self.cache.insert(
            cache_key.to_owned(),
            PathPage::from_dictionary(cache_key, &result),
        );
        result
    }

    /// QD:830-869：单字母查首字母表，最多 24 行；其它输入走原级联查询。
    fn query_database(&mut self, segments: &[String], segmentation: &str) -> Vec<WordItem> {
        if segments.len() == 1 && segments[0].len() == 1 {
            let matched_code = if segmentation.is_empty() {
                segments[0].as_str()
            } else {
                segmentation
            };
            // 单字节 UTF-8 音节必为 ASCII；局部键只供查找，前缀与普通切分键分开。
            let key_bytes = [1, segments[0].as_bytes()[0]];
            let key = std::str::from_utf8(&key_bytes).expect("单字节音节与缓存前缀必须是 ASCII");
            if let Some(rows) = self.segment_row_cache.get_ref_by(key) {
                return matched_items(rows.iter().cloned(), matched_code);
            }
            let rows = self
                .database
                .query_initial(&segments[0], INITIAL_CANDIDATE_LIMIT);
            self.segment_row_cache
                .insert(format!("\u{1}{}", segments[0]), rows.clone());
            return matched_items(rows, matched_code);
        }
        // 音节已在 `resolve_segments` 规范化一次，直接使用标准键查找。
        let code = segmentation.is_empty().then(|| join_segments(segments));
        let key = code.as_deref().unwrap_or(segmentation);
        if let Some(rows) = self.segment_row_cache.get_ref_by(key) {
            return matched_items(rows.iter().cloned(), key);
        }
        let rows =
            self.database
                .query_segments_keyed_flat(segments, UNLIMITED_ROWS, QuerySource::Quanpin);
        self.segment_row_cache.insert(key.to_owned(), rows.clone());
        matched_items(rows, key)
    }

    /// 显式和自动切分共用一次别名规范化，进入查询管线的音节保持标准拼写（QD:767-775）；自动切分按纠错掩码隔离字面与纠错别名缓存。
    fn resolve_segments(&mut self, raw: &str, segmentation: &str, types: u32) -> Vec<String> {
        resolve_cached_segments(&mut self.segmentation_cache, raw, segmentation, types)
    }

    /// 拥有型解析入口只保留作旧查询的测试对照；产品按已核对的索引延迟取得副本。
    #[cfg(test)]
    fn resolution(
        &mut self,
        raw: &str,
        segmentation: &str,
        segments: &[String],
        types: u32,
    ) -> SeriesResolution {
        project_cached_resolution(
            &mut self.resolution_cache,
            raw,
            segmentation,
            segments,
            types,
            |resolution| resolution.into_owned(),
        )
        .1
    }

    /// 热投影不构造音节；冷未命中保留原音节备忘和解析副本，并交出计算结果。
    fn project_resolution<T>(
        &mut self,
        raw: &str,
        segmentation: &str,
        types: u32,
        project: impl FnOnce(Cow<'_, SeriesResolution>) -> T,
    ) -> T {
        let segmentation_cache = &mut self.segmentation_cache;
        project_cached_resolution_with(
            &mut self.resolution_cache,
            raw,
            segmentation,
            types,
            || {
                let segments =
                    resolve_cached_segments(segmentation_cache, raw, segmentation, types);
                resolve_series_query(raw, &segments, types)
            },
            project,
        )
        .1
    }

    /// Insert a row that is not there yet and journal it as the user's own (QD:1200-1212, QD:1234-1266). A row already present is success without a journal write.
    fn insert_new_word(&mut self, key: &str, word: &str) -> Result<()> {
        if !self.database.is_open() {
            return Err(EngineError::failed(DICTIONARY_UNAVAILABLE));
        }
        if self.database.find_weight(key, word).is_some() {
            return Ok(());
        }
        self.database.insert_word(key, word)?;
        // The reference ignored a failed journal write. The row is in the working dictionary either way, so the caches are reset first; the error still reaches the caller, because a row missing from the journal is lost at the next generation.
        let journaled = record_user_insert(
            &self.paths.user(USER_JOURNAL),
            PersonalDictionaryKind::Pinyin,
            key,
            word,
            INSERTED_WEIGHT,
            "",
        );
        self.reset_cache();
        journaled
    }

    /// QD:1409-1432.
    fn database_changed_throttled(&mut self) -> bool {
        let now = Instant::now();
        if self.last_db_ping.is_some_and(|t| now.duration_since(t) < std::time::Duration::from_millis(250)) {
            return false;
        }
        self.last_db_ping = Some(now);
        self.database.database_changed()
    }

    fn reset_cache_if_database_changed(&mut self) {
        if self.database.database_changed() {
            self.expanded_initial_cache.clear();
            self.reset_cache();
        }
    }

    /// QD:283-293.
    fn drop_personal_scored_results(&mut self) {
        // Reading the model reloads it when another store or process changed the tables.
        drop(self.personal.model());
        let version = self.personal.version();
        if version == self.personal_version {
            return;
        }
        self.personal_version = version;
        for key in self.personal_scored_keys.drain() {
            self.series_cache.remove(&key);
        }
    }

    /// QD:271-281.
    fn remember_personal_scored_key(&mut self, key: String) {
        self.personal_scored_keys.insert(key);
        // The series cache evicts on its own, so keys it no longer holds are dropped here; otherwise the set grows for as long as the model's version stays put.
        if self.personal_scored_keys.len() > PERSONAL_SCORED_KEY_LIMIT {
            let series_cache = &self.series_cache;
            self.personal_scored_keys
                .retain(|key| series_cache.contains(key));
        }
    }
}

/// 模糊行默认留在字面候选之后；用户调频过的模糊行要和同覆盖的字典行按新权重比较，否则它永远跨不过字面候选组（#11321）。只在日志确认这条权重由用户写入时启用，保留未学习模糊候选的原有站位。
fn promote_learned_fuzzy_rows(rows: &mut [WordItem], user_db: &std::path::Path) {
    let is_candidate = |row: &WordItem| row.fuzzy && row.source.is_dictionary();
    if !rows.iter().any(is_candidate) {
        return;
    }
    let Some(weights) = UserWeights::open(user_db, PersonalDictionaryKind::Pinyin) else {
        return;
    };
    // 每行只查一次：`xin` 这类首音节会展开几百个模糊行，在排序比较里现查会让每个键多出几十毫秒（#12547）。
    let mut ranks: Vec<i64> = Vec::with_capacity(rows.len());
    let mut learned = false;
    for row in rows.iter() {
        let matched =
            is_candidate(row) && weights.matches(&row.canonical_pinyin, &row.word, row.weight);
        learned |= matched;
        ranks.push(if matched || !row.fuzzy {
            row.weight
        } else {
            i64::MIN
        });
    }
    if !learned {
        return;
    }
    let mut start = 0;
    while start < rows.len() {
        let coverage = rows[start]
            .pinyin
            .bytes()
            .filter(|&byte| byte != b'\'')
            .count();
        let end = start
            + rows[start..]
                .iter()
                .take_while(|row| {
                    row.pinyin.bytes().filter(|&byte| byte != b'\'').count() == coverage
                })
                .count();
        let positions: Vec<usize> = (start..end)
            .filter(|&index| rows[index].source.is_dictionary())
            .collect();
        let mut order = positions.clone();
        order.sort_by_key(|&index| std::cmp::Reverse(ranks[index]));
        let dictionary: Vec<WordItem> = order.iter().map(|&index| rows[index].clone()).collect();
        for (index, row) in positions.into_iter().zip(dictionary) {
            rows[index] = row;
        }
        start = end;
    }
}

/// 按缓存字段拆分借用，使调用方能同时读取系列槽配置；完整键核对和冷副本规则集中保留。
#[cfg(test)]
fn project_cached_resolution<T>(
    cache: &mut FifoCache<u64, CachedResolution>,
    raw: &str,
    segmentation: &str,
    segments: &[String],
    types: u32,
    project: impl FnOnce(Cow<'_, SeriesResolution>) -> T,
) -> (u64, T) {
    project_cached_resolution_with(
        cache,
        raw,
        segmentation,
        types,
        || resolve_series_query(raw, segments, types),
        project,
    )
}

/// 解析热命中不调用构造闭包；常规查询因此可把音节拥有值延迟到真正未命中时。
fn project_cached_resolution_with<T>(
    cache: &mut FifoCache<u64, CachedResolution>,
    raw: &str,
    segmentation: &str,
    types: u32,
    resolve: impl FnOnce() -> SeriesResolution,
    project: impl FnOnce(Cow<'_, SeriesResolution>) -> T,
) -> (u64, T) {
    let hash = resolution_cache_hash(types, raw, segmentation);
    if let Some(cached) = cache.get_ref(&hash) {
        if resolution_cache_key_matches(&cached.key, types, raw, segmentation) {
            return (hash, project(Cow::Borrowed(&cached.resolution)));
        }
    }
    let resolution = resolve();
    let key = format!("{types}\u{1f}{raw}\u{1f}{segmentation}");
    cache.insert(
        hash,
        CachedResolution {
            key,
            resolution: resolution.clone(),
        },
    );
    (hash, project(Cow::Owned(resolution)))
}

/// v0.9.127：整串简拼直查结果前置合并，并把旧结果中的同词副本移除，保持新读法/来源唯一。
fn merge_direct_jianpin_prefix(result: &mut Vec<WordItem>, direct: Vec<WordItem>) {
    if direct.is_empty() {
        return;
    }
    if result.is_empty() {
        *result = direct;
        if result.len() > HOT_RESULT_LIMIT {
            result.truncate(HOT_RESULT_LIMIT);
        }
        return;
    }
    let mut merged = direct;
    let old = std::mem::take(result);
    for item in old {
        if merged.len() >= HOT_RESULT_LIMIT {
            break;
        }
        // 直查结果最多 16 条，线性按词面去重比建 HashSet<String> 更省分配。
        if merged.iter().any(|m| m.word == item.word) {
            continue;
        }
        merged.push(item);
    }
    if merged.len() > HOT_RESULT_LIMIT {
        merged.truncate(HOT_RESULT_LIMIT);
    }
    *result = merged;
}

/// 与给定合法音节编辑距离恰为 1 的其他合法拼音音节（惰性构建一次）。
fn near_pinyin_syllable_neighbors(syllable: &str) -> &'static [&'static str] {
    static NEIGHBORS: std::sync::OnceLock<HashMap<&'static str, Vec<&'static str>>> =
        std::sync::OnceLock::new();
    let neighbors = NEIGHBORS.get_or_init(|| {
        let syllables = crate::pinyin::syllables::intact_pinyin_list();
        let mut map = HashMap::with_capacity(syllables.len());
        for &source in syllables {
            let mut matches = Vec::new();
            for &target in syllables {
                if source != target && pinyin_syllables_differ_by_one_edit(source, target) {
                    matches.push(target);
                }
            }
            map.insert(source, matches);
        }
        map
    });
    neighbors
        .get(syllable)
        .map(Vec::as_slice)
        .unwrap_or(&[])
}

fn pinyin_syllables_differ_by_one_edit(left: &str, right: &str) -> bool {
    let left = left.as_bytes();
    let right = right.as_bytes();
    if left.len() == right.len() {
        let mut differences = 0usize;
        for (&a, &b) in left.iter().zip(right) {
            if a != b {
                differences += 1;
                if differences > 1 {
                    return false;
                }
            }
        }
        return differences == 1;
    }
    if left.len().abs_diff(right.len()) != 1 {
        return false;
    }
    let (shorter, longer) = if left.len() < right.len() {
        (left, right)
    } else {
        (right, left)
    };
    let (mut i, mut j, mut skipped) = (0usize, 0usize, false);
    while i < shorter.len() && j < longer.len() {
        if shorter[i] == longer[j] {
            i += 1;
            j += 1;
        } else if skipped {
            return false;
        } else {
            skipped = true;
            j += 1;
        }
    }
    true
}

/// 直接构造拥有型候选；缓存行可用惰性克隆迭代，避免完整的中间行页。
fn matched_items(rows: impl IntoIterator<Item = DictRow>, matched_code: &str) -> Vec<WordItem> {
    rows.into_iter()
        .map(|row| {
            WordItem::new(
                matched_code,
                row.value,
                row.weight,
                CandidateSource::Database,
                row.key,
            )
        })
        .collect()
}

/// `tbl_1_<c>` 的行转成 `WordItem(key, value, weight, Database, key)`。
fn initial_items(rows: Vec<DictRow>) -> Vec<WordItem> {
    rows.into_iter()
        .map(|row| {
            WordItem::new(
                row.key.clone(),
                row.value,
                row.weight,
                CandidateSource::Database,
                row.key,
            )
        })
        .collect()
}

/// `query_lattice_span` 经过跨度缓存；哈希碰撞时重新查库，不混用不同跨度或上限的结果。
/// 跨度来自已切分的音节，每项不含撇号，因此分隔符编码能核对原样音节边界。
fn cached_lattice_span(
    database: &PinyinDatabase,
    cache: &mut FifoCache<u64, CachedLatticeSpan>,
    span: &[String],
    span_limit: usize,
) -> Vec<DictRow> {
    let hash = lattice_span_cache_hash(span_limit, span);
    if let Some(cached) = cache.get_ref(&hash) {
        if lattice_span_cache_key_matches(cached, span_limit, span) {
            return cached.rows.clone();
        }
    }
    let rows = if has_only_complete_pinyin_segments(span) {
        database.query_lattice_span(span, span_limit)
    } else {
        database.query_lattice_span_with_incomplete_segments(span, span_limit)
    };
    let mut key = String::with_capacity(span.iter().map(|syllable| syllable.len() + 1).sum());
    for syllable in span {
        key.push('\'');
        key.push_str(syllable);
    }
    cache.insert(
        hash,
        CachedLatticeSpan {
            span_limit,
            span: key,
            rows: rows.clone(),
        },
    );
    rows
}

fn ensure_cached_lattice_span(
    database: &PinyinDatabase,
    cache: &mut FifoCache<u64, CachedLatticeSpan>,
    span: &[String],
    span_limit: usize,
) {
    let hash = lattice_span_cache_hash(span_limit, span);
    if let Some(cached) = cache.get_ref(&hash) {
        if lattice_span_cache_key_matches(cached, span_limit, span) {
            // 预热批次可能命中上一轮缓存；把命中项移到队尾，避免后续冷跨度插入时把本轮早先命中的项驱逐，导致借用查询找不到刚预热的行。
            cache.promote(&hash);
            return;
        }
    }
    let rows = if has_only_complete_pinyin_segments(span) {
        database.query_lattice_span(span, span_limit)
    } else {
        database.query_lattice_span_with_incomplete_segments(span, span_limit)
    };
    let mut key = String::with_capacity(span.iter().map(|syllable| syllable.len() + 1).sum());
    for syllable in span {
        key.push('\'');
        key.push_str(syllable);
    }
    cache.insert(
        hash,
        CachedLatticeSpan {
            span_limit,
            span: key,
            rows,
        },
    );
}

fn cached_lattice_span_ref<'a>(
    cache: &'a FifoCache<u64, CachedLatticeSpan>,
    span: &[String],
    span_limit: usize,
) -> Option<&'a [DictRow]> {
    let hash = lattice_span_cache_hash(span_limit, span);
    let cached = cache.get_ref(&hash)?;
    lattice_span_cache_key_matches(cached, span_limit, span).then_some(cached.rows.as_slice())
}

fn warm_lattice_span_cache(
    database: &PinyinDatabase,
    cache: &mut FifoCache<u64, CachedLatticeSpan>,
    syllables: &[String],
    span_limit: usize,
    max_phrase_syllables: usize,
) {
    let max_len = max_phrase_syllables.max(1);
    for start in 0..syllables.len() {
        for end in start + 1..=syllables.len().min(start + max_len) {
            ensure_cached_lattice_span(database, cache, &syllables[start..end], span_limit);
        }
    }
}

/// `sentence_decode_cache` 的键：音节串、这次查询的纠错类型、是否规划纠错整句、是不是一句话的开头，以及挂着整句打分器时的上文。纠错整句只在纠错类型和规划允许时才解，句首的语气词要扣分（`LatticeOptions::opens_sentence`），同一串音节在这些情况下的结果不同。
fn format_sentence_decode_key(
    out: &mut impl std::fmt::Write,
    segments: &[String],
    types: u32,
    typo_eligible: bool,
    opens_sentence: bool,
    model_context: Option<&str>,
) -> std::fmt::Result {
    for (index, segment) in segments.iter().enumerate() {
        if index > 0 {
            out.write_char('\'')?;
        }
        out.write_str(segment)?;
    }
    write!(
        out,
        "\u{1f}{types}{}{}",
        if typo_eligible { 't' } else { '-' },
        if opens_sentence { 's' } else { '-' }
    )?;
    // 挂着整句打分器时，解出来的整句随上文而变。
    if let Some(context) = model_context {
        out.write_char('\u{1f}')?;
        out.write_str(context)?;
    }
    Ok(())
}

fn sentence_decode_key(
    segments: &[String],
    types: u32,
    typo_eligible: bool,
    opens_sentence: bool,
    model_context: Option<&str>,
) -> String {
    let mut key = String::with_capacity(
        segments
            .iter()
            .map(|segment| segment.len() + 1)
            .sum::<usize>()
            + 12
            + model_context.map_or(0, |context| context.len() + 1),
    );
    let _ = format_sentence_decode_key(
        &mut key,
        segments,
        types,
        typo_eligible,
        opens_sentence,
        model_context,
    );
    key
}

/// 常规长度的解码缓存键在栈上拼接查询，热命中时不产生堆分配。
struct StackDecodeKey {
    buf: [u8; 160],
    len: usize,
}

impl std::fmt::Write for StackDecodeKey {
    fn write_str(&mut self, s: &str) -> std::fmt::Result {
        let bytes = s.as_bytes();
        let next = self.len.checked_add(bytes.len()).ok_or(std::fmt::Error)?;
        if next > self.buf.len() {
            return Err(std::fmt::Error);
        }
        self.buf[self.len..next].copy_from_slice(bytes);
        self.len = next;
        Ok(())
    }
}

fn lookup_sentence_decode_cache<'a>(
    cache: &'a FifoCache<String, CachedDecode>,
    segments: &[String],
    types: u32,
    typo_eligible: bool,
    opens_sentence: bool,
    model_context: Option<&str>,
    personal_version: u64,
) -> Option<&'a CachedDecode> {
    let mut stack = StackDecodeKey {
        buf: [0; 160],
        len: 0,
    };
    if format_sentence_decode_key(
        &mut stack,
        segments,
        types,
        typo_eligible,
        opens_sentence,
        model_context,
    )
    .is_ok()
    {
        let key = std::str::from_utf8(&stack.buf[..stack.len])
            .expect("stack decode key only receives valid UTF-8");
        return cache
            .get_ref_by(key)
            .filter(|cached| cached.personal_version == personal_version);
    }
    let key = sentence_decode_key(
        segments,
        types,
        typo_eligible,
        opens_sentence,
        model_context,
    );
    cache
        .get_ref(&key)
        .filter(|cached| cached.personal_version == personal_version)
}

fn lattice_span_count(syllable_count: usize, max_phrase_syllables: usize) -> usize {
    let max_len = max_phrase_syllables.max(1);
    (0..syllable_count)
        .map(|start| syllable_count.min(start.saturating_add(max_len)) - start)
        .sum()
}

fn lattice_span_cache_hash(span_limit: usize, span: &[String]) -> u64 {
    let mut hasher = DefaultHasher::new();
    span_limit.hash(&mut hasher);
    span.hash(&mut hasher);
    hasher.finish()
}

fn lattice_span_cache_key_matches(
    cached: &CachedLatticeSpan,
    span_limit: usize,
    span: &[String],
) -> bool {
    if cached.span_limit != span_limit {
        return false;
    }
    let mut remaining = cached.span.as_str();
    for syllable in span {
        let Some(rest) = remaining.strip_prefix('\'') else {
            return false;
        };
        let Some(rest) = rest.strip_prefix(syllable) else {
            return false;
        };
        remaining = rest;
    }
    remaining.is_empty()
}

// 只有参数字节恰好等于音节拼接结果才借用，保留空段、别名及嵌入撇号的旧键。
fn series_prefix_key<'a>(segmentation: &'a str, segments: &[String]) -> Cow<'a, str> {
    let mut remaining = segmentation;
    for (index, segment) in segments.iter().enumerate() {
        if index != 0 {
            let Some(rest) = remaining.strip_prefix('\'') else {
                return Cow::Owned(join_segments(segments));
            };
            remaining = rest;
        }
        let Some(rest) = remaining.strip_prefix(segment.as_str()) else {
            return Cow::Owned(join_segments(segments));
        };
        remaining = rest;
    }
    if remaining.is_empty() {
        Cow::Borrowed(segmentation)
    } else {
        Cow::Owned(join_segments(segments))
    }
}

#[cfg(test)]
fn truncate_last_segment(segmentation: &mut String) {
    if let Some(boundary) = segmentation.rfind('\'') {
        segmentation.truncate(boundary);
    } else {
        segmentation.clear();
    }
}

/// `longer` 是否是 `raw` 插入一个任意小写字母得到的（即用户漏打一键的纠错读法）。
fn is_one_deletion_away(longer: &[u8], raw: &[u8]) -> bool {
    if longer.len() != raw.len() + 1 {
        return false;
    }
    let mut i = 0usize;
    while i < raw.len() && longer[i] == raw[i] {
        i += 1;
    }
    longer[i + 1..] == raw[i..]
}

/// 原文是否本身就是一串合法完整音节（允许任意 1~6 字母音节拼接）。用于保护
/// `zengzong`、`gongyu`、`shijia` 这类合法全拼的既有精确首位，不触发单键误触救援。
fn complete_pinyin_letters(raw: &str) -> bool {
    if raw.is_empty() || raw.len() > 12 || !raw.bytes().all(|b| b.is_ascii_lowercase()) {
        return false;
    }
    let bytes = raw.as_bytes();
    let mut dp = vec![false; bytes.len() + 1];
    dp[0] = true;
    for i in 0..bytes.len() {
        if !dp[i] {
            continue;
        }
        for k in 1..=6.min(bytes.len() - i) {
            if is_intact(&raw[i..i + k]) {
                dp[i + k] = true;
            }
        }
    }
    dp[bytes.len()]
}

/// QWERTY 26 键物理邻键（含上下排斜邻），用于单键误触救援。
fn qwerty_neighbors(letter: u8) -> Option<&'static [u8]> {
    Some(match letter {
        b'q' => b"wa",
        b'w' => b"qeasz",
        b'e' => b"wrsdx",
        b'r' => b"etdfc",
        b't' => b"ryfgv",
        b'y' => b"tughb",
        b'u' => b"yihjn",
        b'i' => b"uojkm",
        b'o' => b"ipkl",
        b'p' => b"ol",
        b'a' => b"qwsz",
        b's' => b"weadzx",
        b'd' => b"ersfxc",
        b'f' => b"rtdgcv",
        b'g' => b"tyfhvb",
        b'h' => b"yugjbn",
        b'j' => b"uihknm",
        b'k' => b"iojlm",
        b'l' => b"opk",
        b'z' => b"wasx",
        b'x' => b"esdzc",
        b'c' => b"rdfxv",
        b'v' => b"tfgcb",
        b'b' => b"yghvn",
        b'n' => b"uhjbm",
        b'm' => b"ijkn",
        _ => return None,
    })
}

fn series_slot_key(
    cache_key: &str,
    options: &SentenceAssociationOptions,
    has_rerankers: bool,
    rescoring_context: &str,
) -> String {
    let context_suffix = if has_rerankers {
        rescoring_context.len() + 1
    } else {
        0
    };
    let mut slot = String::with_capacity(cache_key.len() + 5 + context_suffix);
    slot.push_str(cache_key);
    slot.push('\u{1f}');
    slot.push('S');
    slot.push(if options.word_lattice { '1' } else { '0' });
    slot.push(if options.neural_keyboard { '1' } else { '0' });
    slot.push(if options.show_next_on_duplicate {
        '1'
    } else {
        '0'
    });
    if has_rerankers {
        slot.push('\u{1f}');
        slot.push_str(rescoring_context);
    }
    slot
}

fn is_single_transposition(raw: &str, reading: &str) -> bool {
    let mut typed = raw.bytes();
    let mut corrected = reading.bytes().filter(|&byte| byte != b'\'');
    while let (Some(a), Some(b)) = (typed.next(), corrected.next()) {
        if a != b {
            return typed.next() == Some(b) && corrected.next() == Some(a) && typed.eq(corrected);
        }
    }
    false
}

fn fuzzy_segmentation<'a>(segmentation: &'a str, normalized_segments: &[String]) -> Cow<'a, str> {
    if segmentation.is_empty() {
        Cow::Owned(join_segments(normalized_segments))
    } else {
        Cow::Borrowed(segmentation)
    }
}

fn fuzzy_cache_hash(rules: u32, segmentation: &str) -> u64 {
    let mut hasher = DefaultHasher::new();
    rules.hash(&mut hasher);
    segmentation.hash(&mut hasher);
    hasher.finish()
}

fn fuzzy_cache_key_matches(cached: &CachedFuzzyCandidates, rules: u32, segmentation: &str) -> bool {
    cached.rules == rules && cached.segmentation == segmentation
}

/// 行缓存命中时把热页直接投影进结果，返回那一项记下的路径条数；没命中时什么也不做，把读音原样交回，给 [`append_queried_fuzzy_rows`] 去查。
fn append_cached_fuzzy_rows<'a>(
    cache: &mut FifoCache<u64, CachedFuzzyRows>,
    rules: u32,
    limit: usize,
    typed: impl Into<Cow<'a, str>>,
    result: &mut Vec<WordItem>,
) -> std::result::Result<usize, Cow<'a, str>> {
    let typed = typed.into();
    let hash = fuzzy_row_cache_hash(rules, limit, &typed);
    match cache.get_ref(&hash) {
        Some(cached) if fuzzy_row_cache_key_matches(cached, rules, limit, &typed) => {
            append_fuzzy_items(&cached.rows, &cached.typed, result);
            Ok(cached.path_count)
        }
        _ => Err(typed),
    }
}

/// 行缓存没命中：按展开好的路径查库，整页连同这段读音存进行缓存，再像命中时一样投影进结果，候选与缓存页共用文字字段。
fn append_queried_fuzzy_rows<'a>(
    database: &PinyinDatabase,
    cache: &mut FifoCache<u64, CachedFuzzyRows>,
    paths: &[Vec<String>],
    rules: u32,
    limit: usize,
    typed: impl Into<Cow<'a, str>>,
    result: &mut Vec<WordItem>,
) {
    // 按长度复制一份：缓存页一直留着它，调用方交来的缓冲区可能带着多余的容量。
    let typed = SharedString::from(typed.into().as_ref());
    let hash = fuzzy_row_cache_hash(rules, limit, &typed);
    let page = database.query_exact_segmentations_keyed_flat(paths, FUZZY_ROW_LIMIT);
    // 按行数申请：原地收集会沿用 SQLite 页按上限预留的整块缓冲区，缓存页就一直占着它。
    let mut rows = Vec::with_capacity(page.len());
    rows.extend(page.into_iter().map(FuzzyRow::from));
    append_fuzzy_items(&rows, &typed, result);
    cache.insert(
        hash,
        CachedFuzzyRows {
            rules,
            limit,
            typed,
            path_count: paths.len(),
            rows,
        },
    );
}

/// 简拼/混合简拼模糊结果走完整级联（精确→前缀→混合→纯简拼），只接受改变过段的路径。
fn query_abbreviation_fuzzy_rows(
    database: &PinyinDatabase,
    paths: &[Vec<String>],
    limit: usize,
) -> Vec<DictRow> {
    let mut rows = Vec::new();
    for path in paths {
        rows.extend(database.query_single_cut_keyed(path, limit, QuerySource::Quanpin));
    }
    rows.sort_by(|left, right| {
        right
            .weight
            .cmp(&left.weight)
            .then_with(|| left.key.cmp(&right.key))
            .then_with(|| left.value.cmp(&right.value))
    });
    let mut seen = HashSet::new();
    rows.retain(|row| seen.insert(row.value.clone()));
    rows.truncate(limit);
    rows
}

/// 简拼模糊缓存用带后缀的缓存键，避免与同读法的全拼模糊缓存碰撞。
fn append_cached_abbreviation_rows(
    database: &PinyinDatabase,
    cache: &mut FifoCache<u64, CachedFuzzyRows>,
    paths: &[Vec<String>],
    rules: u32,
    limit: usize,
    typed: &str,
    result: &mut Vec<WordItem>,
) {
    let cache_tag = format!("{typed}\0abbr");
    let hash = fuzzy_row_cache_hash(rules, limit, &cache_tag);
    if let Some(cached) = cache.get_ref(&hash) {
        if fuzzy_row_cache_key_matches(cached, rules, limit, &cache_tag) {
            append_fuzzy_items(&cached.rows, &cached.typed, result);
            return;
        }
    }
    let rows: Vec<FuzzyRow> = query_abbreviation_fuzzy_rows(database, paths, limit)
        .into_iter()
        .map(FuzzyRow::from)
        .collect();
    let cache_typed = SharedString::from(typed);
    append_fuzzy_items(&rows, &cache_typed, result);
    cache.insert(
        hash,
        CachedFuzzyRows {
            rules,
            limit,
            typed: cache_typed,
            path_count: paths.len(),
            rows,
        },
    );
}

/// 把一页模糊行投影成候选：读音、完整拼音和词面都只加引用计数。
fn append_fuzzy_items(rows: &[FuzzyRow], typed: &SharedString, result: &mut Vec<WordItem>) {
    result.reserve(rows.len());
    result.extend(rows.iter().map(|row| WordItem {
        pinyin: typed.clone(),
        canonical_pinyin: row.key.clone(),
        word: row.value.clone(),
        weight: row.weight,
        source: CandidateSource::Database,
        fuzzy: true,
        ..WordItem::default()
    }));
}

/// 模糊合并切开的一个音节，连同到它为止的前缀的读法组合数（各音节读法个数饱和相乘），即这一前缀不受上限截断时能展开的路径条数加一。
struct CountedSyllable<'a> {
    text: &'a str,
    combinations: usize,
}

impl AsRef<str> for CountedSyllable<'_> {
    fn as_ref(&self) -> &str {
        self.text
    }
}

/// 行缓存键里的上限。同一组音节展开出的路径只取决于 `limit` 与读法组合数 `combinations` 中较小的那个（见 [`fuzzy_segmentations`]），所以不受上限截断（`combinations <= limit`）时一律记作 `FUZZY_SEGMENTATION_LIMIT`：九键一键的二三十条切分各自剩下的预算不同，同一段读音前缀原来会因为上限不同而反复查库（#10457）。受截断时保留实际上限。键里的数总是「用它展开会得到同样的路径」，所以命中项与重新查库完全相同。
fn fuzzy_row_key_limit(combinations: usize, limit: usize) -> usize {
    if combinations <= limit {
        FUZZY_SEGMENTATION_LIMIT
    } else {
        limit
    }
}

fn fuzzy_row_cache_hash(rules: u32, limit: usize, typed: &str) -> u64 {
    let mut hasher = DefaultHasher::new();
    rules.hash(&mut hasher);
    limit.hash(&mut hasher);
    typed.hash(&mut hasher);
    hasher.finish()
}

fn fuzzy_row_cache_key_matches(
    cached: &CachedFuzzyRows,
    rules: u32,
    limit: usize,
    typed: &str,
) -> bool {
    cached.rules == rules && cached.limit == limit && cached.typed == typed
}

fn path_cache_key<'a>(raw: &'a str, segmentation: &'a str) -> &'a str {
    if segmentation.is_empty() {
        raw
    } else {
        segmentation
    }
}

/// 自动切分的冷副本先写入备忘，别名规范化只修改返回值，保留原有缓存容量与内容。
fn resolve_cached_segments(
    cache: &mut FifoCache<String, CachedSegments>,
    raw: &str,
    segmentation: &str,
    types: u32,
) -> Vec<String> {
    let mode = CutMode::for_autocorrect_types(types);
    let mut segments = if segmentation.is_empty() {
        if let Some(cached) = lookup_cached_segments(cache, raw, mode) {
            cached
        } else {
            let segments = first_cut_by_mode(raw, mode).unwrap_or_default();
            if let Some(entry) = cache.get_mut_by(raw) {
                entry.remember(mode, segments.clone());
            } else {
                let mut entry = CachedSegments::default();
                entry.remember(mode, segments.clone());
                cache.insert(raw.to_owned(), entry);
            }
            segments
        }
    } else {
        split_segments(segmentation)
    };
    normalize_umlaut_aliases(&mut segments);
    segments
}

fn lookup_cached_segments(
    cache: &FifoCache<String, CachedSegments>,
    key: &str,
    mode: CutMode,
) -> Option<Vec<String>> {
    cache.get_ref_by(key)?.get(mode).cloned()
}

fn resolution_cache_hash(types: u32, raw: &str, segmentation: &str) -> u64 {
    let mut hasher = DefaultHasher::new();
    types.hash(&mut hasher);
    raw.hash(&mut hasher);
    segmentation.hash(&mut hasher);
    hasher.finish()
}

fn resolution_cache_key_matches(key: &str, types: u32, raw: &str, segmentation: &str) -> bool {
    let mut parts = key.split('\u{1f}');
    parts.next().and_then(|part| part.parse().ok()) == Some(types)
        && parts.next() == Some(raw)
        && parts.next() == Some(segmentation)
        && parts.next().is_none()
}

/// 整句词格的局部切分校正：自动切分只按“最少音节、同数短首音节”决定边界，
/// 于是 fangan 会稳定切成 fan'gan，长句里“方案”永远进不了词格。对相邻两个音节，
/// 枚举所有等长的合法两音节切法，用词库完整两音节词的最高权重比较；只有备选读法
/// 明显更常见（至少 3 倍且权重达到常用词门槛）才替换，避免低频噪声改变读法。
fn refine_sentence_segments(database: &PinyinDatabase, segments: &[String]) -> Vec<String> {
    if segments.len() < 2 {
        return segments.to_vec();
    }
    let mut out = segments.to_vec();
    let mut index = 0;
    while index + 1 < out.len() {
        let letters = format!("{}{}", out[index], out[index + 1]);
        let graph = build_syllable_graph(&letters);
        let paths = enumerate_complete_segmentations(&graph, 8);
        if paths.len() > 1 {
            let top_weight = |path: &[String]| -> i64 {
                database
                    .query_lattice_span(path, 1)
                    .first()
                    .map_or(0, |row| row.weight)
            };
            let current = vec![out[index].clone(), out[index + 1].clone()];
            let current_weight = top_weight(&current);
            let mut best_weight = current_weight;
            let mut best: Option<Vec<String>> = None;
            for path in paths {
                if path.len() != 2 || path == current {
                    continue;
                }
                let weight = top_weight(&path);
                if weight > best_weight {
                    best_weight = weight;
                    best = Some(path);
                }
            }
            if let Some(path) = best {
                // 定点对数域：原 3 倍词频 ≈ 对数差 ln(3)*1000；原 2,000 门槛 ≈ 7601。
                const RATIO_3_LOG_Q: i64 = 1099;
                const REFINE_MIN_Q: i64 = 7601;
                if best_weight - current_weight >= RATIO_3_LOG_Q && best_weight >= REFINE_MIN_Q {
                    out[index] = path[0].clone();
                    out[index + 1] = path[1].clone();
                }
            }
        }
        index += 1;
    }
    out
}

/// The readings that compete with the primary one (QD:394-443): with a mask, the same-cost corrections and then every correction-mode cut; for a short all-complete input, every complete segmentation of the letters. Deduplicated against the primary and the costlier cuts, at most 32.
fn alternative_segmentations(
    raw: &str,
    segments: &[String],
    resolution: &SeriesResolution,
    types: u32,
) -> Vec<Vec<String>> {
    let mut alternatives = Vec::new();
    // Seeding the costlier and deferred cuts keeps them out of the frequency-competing tier; they are appended after it.
    let mut seen: [Option<String>; ALTERNATIVE_SEGMENTATION_SEEN_CAPACITY] =
        std::array::from_fn(|_| None);
    let mut seen_length = 0;
    let primary_segmentation = resolution.segmentation.as_str();
    for cut in resolution
        .costlier_corrected_cuts
        .iter()
        .chain(&resolution.deferred_corrected_cuts)
    {
        remember_segmentation_key(
            &mut seen,
            &mut seen_length,
            primary_segmentation,
            join_segments(cut),
        );
    }
    let mut append = |candidate: Vec<String>| {
        let key = join_segments(&candidate);
        if !key.is_empty()
            && alternatives.len() < SYLLABLE_GRAPH_PATH_LIMIT
            && remember_segmentation_key(&mut seen, &mut seen_length, primary_segmentation, key)
        {
            if alternatives.is_empty() {
                alternatives.reserve(SYLLABLE_GRAPH_PATH_LIMIT);
            }
            alternatives.push(candidate);
        }
    };
    // Correction-mode alternatives follow the autocorrect switch; offering them unconditionally made a misspelled "sahng" produce the corrected word with autocorrection turned off. Correction alternatives go first: they explain the letters actually typed, which the alias readings after them do not.
    if types != 0 {
        for cut in &resolution.alternative_corrected_cuts {
            append(cut.to_vec());
        }
        for cut in cut_pinyin_by_mode(raw, CutMode::for_autocorrect_types(types)) {
            append(cut);
        }
    }
    if !raw.contains('\'')
        && segments.len() <= MAX_SYLLABLES_FOR_MULTIPLE_SEGMENTATIONS
        && has_only_complete_pinyin_segments(segments)
    {
        let graph = build_syllable_graph(raw);
        for path in enumerate_complete_segmentations(&graph, SYLLABLE_GRAPH_PATH_LIMIT) {
            append(path);
        }
    }
    alternatives
}

fn remember_segmentation_key(
    seen: &mut [Option<String>; ALTERNATIVE_SEGMENTATION_SEEN_CAPACITY],
    seen_length: &mut usize,
    primary: &str,
    key: String,
) -> bool {
    if key == primary
        || *seen_length == ALTERNATIVE_SEGMENTATION_SEEN_CAPACITY
        || seen[..*seen_length]
            .iter()
            .flatten()
            .any(|existing| existing == &key)
    {
        return false;
    }
    seen[*seen_length] = Some(key);
    *seen_length += 1;
    true
}

/// 仅接受没有手动边界、没有替换字母的完整切分。
fn is_literal_segmentation(raw: &str, segments: &[String]) -> bool {
    !raw.contains('\'')
        && has_only_complete_pinyin_segments(segments)
        && segments
            .iter()
            .flat_map(|segment| segment.bytes())
            .eq(raw.bytes())
}

/// 单音节全拼的模糊同音字与精确同音字按词频合并（稳定排序，同权重精确在前），
/// 再按词面去重；避免精确单字数量很多时模糊候选被 96 条热上限整体截掉。
fn dedup_word_rows(rows: &mut Vec<WordItem>) {
    let mut write = 0usize;
    for read in 0..rows.len() {
        if rows[..write].iter().any(|kept| kept.word == rows[read].word) {
            continue;
        }
        if write != read {
            rows.swap(write, read);
        }
        write += 1;
    }
    rows.truncate(write);
}

fn merge_single_syllable_fuzzy_by_weight(result: &mut Vec<WordItem>, supplemental: Vec<WordItem>) {
    if supplemental.is_empty() {
        return;
    }
    result.extend(supplemental);
    result.sort_by(|a, b| b.weight.cmp(&a.weight));
    dedup_word_rows(result);
}

fn merge_single_syllable_fuzzy_by_weight_borrowed(result: &mut Vec<WordItem>, supplemental: &[WordItem]) {
    if supplemental.is_empty() {
        return;
    }
    result.extend_from_slice(supplemental);
    result.sort_by(|a, b| b.weight.cmp(&a.weight));
    dedup_word_rows(result);
}

/// 多音节未打完韵母（如 zhon'gu / zhongu）：从原始键入串还原每段未完成音节前缀，并要求每段
/// 都是对应标准音节的合法前缀、至少一段漏了韵母、各段 ≥2 字母（排除单字母简拼与整串纠错），
/// 且逐段拼接后正好等于原键入字母。返回还原出的前缀段供补齐整词查询/前置使用。
fn typed_incomplete_segments(raw: &str, canonical: &[String]) -> Option<Vec<String>> {
    if canonical.len() < 2
        || canonical.len() > 4
        || !has_only_complete_pinyin_segments(canonical)
    {
        return None;
    }
    if raw.contains('\'') {
        let typed: Vec<String> = raw
            .split('\'')
            .filter(|part| !part.is_empty())
            .map(str::to_ascii_lowercase)
            .collect();
        if typed.len() != canonical.len()
            || typed.iter().any(|part| part.len() < 2 || !part.bytes().all(|b| b.is_ascii_lowercase()))
            || !typed.iter().zip(canonical).all(|(part, syllable)| {
                part.len() <= syllable.len()
                    && syllable.starts_with(part.as_str())
                    && is_prefix(part)
            })
            || typed.iter().zip(canonical).all(|(part, syllable)| part == syllable)
        {
            return None;
        }
        return Some(typed);
    }
    let letters: String = raw.chars().filter(|c| c.is_ascii_lowercase()).collect();
    let minimum: usize = canonical.len() * 2;
    let maximum: usize = canonical.iter().map(String::len).sum();
    if letters.len() < minimum || letters.len() >= maximum {
        return None;
    }
    fn split_prefixes(
        letters: &str,
        canonical: &[String],
        pos: usize,
        out: &mut Vec<String>,
    ) -> bool {
        if canonical.is_empty() {
            return pos == letters.len();
        }
        let syllable = &canonical[0];
        let remaining_min: usize = canonical[1..].iter().map(|s| 2.min(s.len())).sum();
        let max_len = syllable.len().min(letters.len().saturating_sub(pos).saturating_sub(remaining_min));
        for len in (2..=max_len).rev() {
            if pos + len > letters.len() {
                continue;
            }
            let part = &letters[pos..pos + len];
            if syllable.starts_with(part) && is_prefix(part) {
                out.push(part.to_owned());
                if split_prefixes(letters, &canonical[1..], pos + len, out) {
                    return true;
                }
                out.pop();
            }
        }
        false
    }
    let mut out = Vec::with_capacity(canonical.len());
    if !split_prefixes(&letters, canonical, 0, &mut out) {
        return None;
    }
    let shorter = out
        .iter()
        .zip(canonical)
        .any(|(part, syllable)| part.len() < syllable.len());
    shorter.then_some(out)
}

/// 多音节未打完韵母补齐出的整词（如 中国 canonical zhong'guo 对应键入 zhon'gu / zhongu）：
/// 与保留精确同音首位的完整拼音不同，这里有漏韵母，使用词频把补齐整词稳定前置。
fn lead_incomplete_multi_syllable_prefix(result: &mut [WordItem], raw: &str, segmentation: &str) {
    if result.is_empty() {
        return;
    }
    let canonical: Vec<String> = segmentation
        .split('\'')
        .filter(|part| !part.is_empty())
        .map(str::to_owned)
        .collect();
    let typed = typed_incomplete_segments(raw, &canonical).or_else(|| {
        if canonical.len() >= 2
            && !has_only_complete_pinyin_segments(&canonical)
            && canonical.iter().all(|segment| segment.len() >= 2 && is_prefix(segment))
        {
            Some(canonical.clone())
        } else {
            None
        }
    });
    let Some(typed) = typed else {
        return;
    };
    let qualifies = |item: &WordItem| -> bool {
        let syllables: Vec<&str> = item
            .canonical_pinyin
            .split('\'')
            .filter(|syllable| !syllable.is_empty())
            .collect();
        syllables.len() == typed.len()
            && syllables
                .iter()
                .zip(typed.iter())
                .all(|(syllable, typed_segment)| {
                    syllable_matches_incomplete_prefix(syllable, typed_segment.as_str())
                })
    };
    if !result.iter().any(qualifies) {
        return;
    }
    result.sort_by_key(|item| {
        if qualifies(item) {
            (0u8, std::cmp::Reverse(item.weight))
        } else {
            (1u8, std::cmp::Reverse(0))
        }
    });
}

/// 未打完韵母的单音节输入（如 chon → chong/cong）：本键前缀直接补全的词条（canonical 以键入串
/// 开头）稳定前置，再保留模糊展开/纠错备选原有的权重顺序。否则「从」这类超高词频模糊字会把
/// 直接前缀补全的「冲/重/充」挤出首屏。
fn lead_incomplete_single_syllable_prefix(result: &mut [WordItem], raw: &str) {
    if raw.len() < 2
        || raw.contains('\'')
        || !raw.bytes().all(|b| b.is_ascii_lowercase())
        || !is_prefix(raw)
        || is_intact(raw)
    {
        return;
    }
    if result.iter().any(|item| item.canonical_pinyin.starts_with(raw)) {
        result.sort_by_key(|item| !item.canonical_pinyin.starts_with(raw));
    }
}

/// Letters of a row's matched code, what the fuzzy merge sorts by.
fn matched_letters(pinyin: &str) -> usize {
    pinyin.bytes().filter(|&byte| byte != b'\'').count()
}

/// 整句只按原拼音解码，`whole_sentence_insert_position` 把它放在原拼音覆盖整个输入的词库行之后；它排到首位，通常是因为原拼音没有这样的词，这时它只是替补。开了模糊音，按模糊读法覆盖整个输入的词库行就是这个输入的整词，替补要让给它：`zongguo` 开 z=zh 时「中国」排到整句「总国」前面。同一档里只要还有原拼音覆盖整个输入的精确词库行（整词、另一种切分的整词，哪怕排在更长的补全词后面），就一行也不动，精确仍先于模糊；补全出的更长词条不算覆盖。挪动只在覆盖整个输入的那一档里做，模糊行之间、其余行之间的先后都不变。不开模糊音时不经过这里。
fn yield_stand_in_sentence_to_fuzzy_rows(result: &mut [WordItem]) {
    let Some(first) = result.first() else {
        return;
    };
    if !first.sentence_association {
        return;
    }
    let letters = matched_letters(&first.pinyin);
    let bucket = result
        .iter()
        .take_while(|item| matched_letters(&item.pinyin) == letters)
        .count();
    let typed_reading_answers = result[..bucket].iter().any(|item| {
        !item.fuzzy
            && item.source.is_dictionary()
            && (matched_letters(&item.canonical_pinyin) == letters
                // 未打完韵母的精确补全（如 ni'ha → ni'hao 你好）同样是对键入读法的直接回答：
                // 末音节继续补几个字母、没有跨到下一个音节，不应被整词模糊替换（历法）压到后面。
                || item.canonical_pinyin.strip_prefix(item.pinyin.as_str()).is_some_and(|tail| {
                    !tail.is_empty() && !tail.starts_with('\'')
                }))
    });
    if typed_reading_answers {
        // 数据库已有对键入读法的直接回答（精确同音词或末音节补全，如 ni'ha → 你好）时，
        // 词网格替补整句（如「你哈」）让位到这些真实词条之后；只在确有直接回答时移动。
        if first.sentence_association {
            result[..bucket].sort_by_key(|item| item.sentence_association);
        }
        return;
    }
    // 稳定排序：只把覆盖全输入的模糊词库行挪到替补整句前面，不把低分模糊整句提到高分字面整句前面。
    result[..bucket].sort_by_key(|item| !(item.fuzzy && item.source.is_dictionary()));
}

/// 同一个词既能由纠错整句拼出（`xinqisan` 当作漏打 g 的 `xingqisan`），又是用户开启的模糊音读得到的词库整词时，留词库整词。合并按词去重、先到先留，纠错整句会顶掉整词，再连同纠错标记一起被 [`defer_corrected_rows`] 推到后面（#12303）。
fn drop_corrected_sentences_with_fuzzy_words(
    result: &mut Vec<WordItem>,
    fuzzy_rows: &[WordItem],
    raw: &str,
) {
    let letters = matched_letters(raw);
    result.retain(|item| {
        !(item.sentence_association
            && !item.corrected_from.is_empty()
            && fuzzy_rows.iter().any(|row| {
                row.source.is_dictionary()
                    && row.word == item.word
                    && matched_letters(&row.pinyin) == letters
            }))
    });
}

/// 带纠错标记的行整组从第二页开头接上（字面行不够一页时接在全部字面行后面），两组内部先后不变。只在输入是合法全拼、纠错读法被延后时调用（#11772）：首页和首选归字面读法，打错了的用户翻一页仍看得到改正。
fn defer_corrected_rows(result: &mut [WordItem], first_page_rows: usize) {
    let corrected = |item: &WordItem| !item.corrected_from.is_empty();
    if !result.iter().any(corrected) {
        return;
    }
    // Stable sort keeps each group's order; then the corrected block is rotated back to the seat.
    result.sort_by_key(corrected);
    let literal = result.iter().take_while(|item| !corrected(item)).count();
    let seat = first_page_rows.min(literal);
    let moved = result.len() - literal;
    result[seat..].rotate_right(moved);
}

fn first_cut_by_mode(pinyin: &str, mode: CutMode) -> Option<Vec<String>> {
    cut_pinyin_by_mode(pinyin, mode).into_iter().next()
}

#[cfg(test)]
mod tests;

#[cfg(test)]
#[path = "dictionary/alternative_series_tests.rs"]
mod alternative_series_tests;

#[cfg(test)]
#[path = "dictionary/lattice_span_cache_tests.rs"]
mod lattice_span_cache_tests;

#[cfg(test)]
#[path = "dictionary/sentence_decode_cache_tests.rs"]
mod sentence_decode_cache_tests;

#[cfg(test)]
#[path = "dictionary/incomplete_tail_sentence_tests.rs"]
mod incomplete_tail_sentence_tests;

#[cfg(test)]
#[path = "dictionary/row_projection_tests.rs"]
mod row_projection_tests;

#[cfg(test)]
#[path = "dictionary/initial_expansion_projection_tests.rs"]
mod initial_expansion_projection_tests;

#[cfg(test)]
#[path = "dictionary/fuzzy_row_projection_tests.rs"]
mod fuzzy_row_projection_tests;

#[cfg(test)]
#[path = "dictionary/resolution_projection_tests.rs"]
mod resolution_projection_tests;

#[cfg(test)]
#[path = "dictionary/primary_segmentation_tests.rs"]
mod primary_segmentation_tests;

#[cfg(test)]
#[path = "dictionary/series_hit_resolution_tests.rs"]
mod series_hit_resolution_tests;

#[cfg(test)]
#[path = "dictionary/lazy_segments_tests.rs"]
mod lazy_segments_tests;

#[cfg(test)]
#[path = "dictionary/slot_key_ownership_tests.rs"]
mod slot_key_ownership_tests;

#[cfg(test)]
#[path = "dictionary/series_prefix_borrow_tests.rs"]
mod series_prefix_borrow_tests;

#[cfg(test)]
#[path = "dictionary/initial_row_key_tests.rs"]
mod initial_row_key_tests;

#[cfg(test)]
#[path = "dictionary/fuzzy_typed_borrow_tests.rs"]
mod fuzzy_typed_borrow_tests;

#[cfg(test)]
#[path = "dictionary/fuzzy_input_borrow_tests.rs"]
mod fuzzy_input_borrow_tests;

#[cfg(test)]
#[path = "dictionary/prefix_row_stream_tests.rs"]
mod prefix_row_stream_tests;

#[cfg(test)]
mod alternative_row_stream_tests;

#[cfg(test)]
mod filtered_query_tests;

#[cfg(test)]
mod empty_projection_tests;

#[cfg(test)]
mod evicted_page_tests;

#[cfg(test)]
mod online_cache_update_tests;

#[cfg(test)]
#[path = "dictionary/online_beam_context_tests.rs"]
mod online_beam_context_tests;

#[cfg(test)]
#[path = "dictionary/fuzzy_sentence_tests.rs"]
mod fuzzy_sentence_tests;
