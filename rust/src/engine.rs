//! msime-engine 适配层：把引擎的 Session 生命周期包装成 milanime 需要的 5 个操作。
//!
//! 文件系统约定（全部由 Kotlin 传入的 dict_dir 推导，均为绝对路径）：
//! - resources = dict_dir                         （Kotlin 侧为 filesDir/dict，阶段 5 负责解压到这里）
//! - user_data = dict_dir 的父目录/msime/user      （学习日志、工作词库）
//! - cache     = dict_dir 的父目录/msime/cache     （引擎缓存）
//!
//! 线程模型：msime-engine 的 Session 不保证 Send；输入法把全部 NativeBridge 调用串行到
//! 专用 `milanime-engine` 线程，所以这里用 thread_local + RefCell 保存单例（不使用跨线程 Mutex）。
//! 该文件只保留会话生命周期、按键/选择状态机与快照组装；累计次数学习/有界异步写回在
//! `engine/usage_store.rs`，候选/重排阈值策略集中在 `engine_policy.rs`，学习库裁剪在 `learning_store.rs`。

use std::cell::{Cell, RefCell};
use std::borrow::Cow;
use std::collections::{HashMap, HashSet, VecDeque};
use std::hash::{Hash, Hasher};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{sync_channel, SyncSender};
use std::sync::{Arc, Mutex, OnceLock};

use crate::rerank::Reranker;
use crate::context_charlm::CharLm as ContextCharLm;
use msime_engine::{
    CandidateSource, Command, DictionaryAccess, FrequencyAdjustmentMode, NgramTable,
    FrequencyAdjustmentOptions, FuzzyPinyinOptions, RuntimePaths, SchemeSet, SchemeType, Session,
    SessionOptions, fuzzy_rule, prepare_runtime_paths_without_english,
    request_autocorrect_mask_with_missing_extra, reset_learned_data_without_english,
};

/// v0.9.287：产品只提供 26 键全拼与九宫格数字页，不提供双拼/五笔/日文/粤语等多方案入口。
/// 收窄 `enabled_schemes` 后引擎只为全拼构造 provider，避免双拼/五笔重复打开主词库并预热 n-gram。
fn product_enabled_schemes() -> SchemeSet {
    SchemeSet::of(&[SchemeType::Quanpin])
}

/// 从随包 `msime-pinyin.qj` 的 META 段读取版本号（由 tools/lexicon/DICT_VERSION 驱动构建），
/// 再派生 msime 的“代次 id”（只允许 [0-9A-Za-z_-]，长度 1..=128）。
/// 单一真源：换词库只需重生成词典与清单，不再改 Rust 常量或重编 `.so`。
fn runtime_dict_content_id(resources: &Path) -> Option<String> {
    const QJ_FILE: &str = "msime-pinyin.qj";
    const HEADER_SIZE: usize = 32;
    const SECTION_ENTRY_SIZE: usize = 24;
    // v0.9.265：APK 资产按切片 mmap，只触碰 header/META 页；桌面/旧安装仍映射私有文件。
    let map = msime_engine::map_asset_or_file(&resources.join(QJ_FILE))?;
    let data: &[u8] = &map;
    if data.len() < HEADER_SIZE || &data[0..8] != b"QINGJIAN" {
        return None;
    }
    let section_count = u32::from_le_bytes(data[12..16].try_into().ok()?) as usize;
    for i in 0..section_count {
        let base = HEADER_SIZE + i.checked_mul(SECTION_ENTRY_SIZE)?;
        let end = base.checked_add(SECTION_ENTRY_SIZE)?;
        if end > data.len() {
            return None;
        }
        if &data[base..base + 4] != b"META" {
            continue;
        }
        let offset = u64::from_le_bytes(data[base + 8..base + 16].try_into().ok()?) as usize;
        let length = u64::from_le_bytes(data[base + 16..base + 24].try_into().ok()?) as usize;
        let meta_end = offset.checked_add(length)?;
        let text = std::str::from_utf8(data.get(offset..meta_end)?).ok()?;
        for line in text.lines() {
            let Some(rest) = line.trim().strip_prefix("version") else {
                continue;
            };
            let Some(value) = rest.trim_start().strip_prefix('=') else {
                continue;
            };
            let version = value.trim().trim_matches('"');
            if version.is_empty()
                || !version.chars().all(|c| c.is_ascii_alphanumeric() || c == '.' || c == '_' || c == '-')
            {
                return None;
            }
            let content_id = format!("dict-v{}", version.replace('.', "_"));
            if content_id.len() > 128 {
                return None;
            }
            return Some(content_id);
        }
        return None;
    }
    None
}

/// 供 correction 模块做音节计数：全拼音节表（已排序，支持二分）。
pub(crate) fn pinyin_syllables() -> &'static [&'static str] {
    PINYIN_SYLLABLES
}

use crate::engine_policy::*;
use crate::learning_store::prune_learning_db;
mod usage_store;
use self::usage_store::{
    apply_permutation, apply_usage_order, apply_usage_order_to, effective_usage_count_now,
    learn_selected_candidate, load_usage_cache, normalize_usage_context, UsageEntry,
};
pub use self::usage_store::{learned_usage_count, note_backspace};
pub use crate::engine_policy::{RESCORE_DEBOUNCE_MS, RESCORE_MAX_WAIT_MS, RESCORE_POLL_INTERVAL_MS};

/// 全拼音节表（无声调，已排序）：供 `is_complete_pinyin_syllable` 判断混合缩写/补全片段是否为合法完整音节。
pub(crate) const PINYIN_SYLLABLES: &[&str] = &[
    "a", "ai", "an", "ang", "ao", "ba",
    "bai", "ban", "bang", "bao", "bei", "ben",
    "beng", "bi", "bian", "biang", "biao", "bie",
    "bin", "bing", "bo", "bu", "ca", "cai",
    "can", "cang", "cao", "ce", "cei", "cen",
    "ceng", "cha", "chai", "chan", "chang", "chao",
    "che", "chen", "cheng", "chi", "chong", "chou",
    "chu", "chua", "chuai", "chuan", "chuang", "chui",
    "chun", "chuo", "ci", "cong", "cou", "cu",
    "cuan", "cui", "cun", "cuo", "da", "dai",
    "dan", "dang", "dao", "de", "dei", "den",
    "deng", "di", "dia", "dian", "diao", "die",
    "ding", "diu", "dong", "dou", "du", "duan",
    "dui", "dun", "duo", "e", "ei", "en",
    "eng", "er", "fa", "fan", "fang", "fei",
    "fen", "feng", "fo", "fou", "fu", "ga",
    "gai", "gan", "gang", "gao", "ge", "gei",
    "gen", "geng", "gong", "gou", "gu", "gua",
    "guai", "guan", "guang", "gui", "gun", "guo",
    "ha", "hai", "han", "hang", "hao", "he",
    "hei", "hen", "heng", "hong", "hou", "hu",
    "hua", "huai", "huan", "huang", "hui", "hun",
    "huo", "ji", "jia", "jian", "jiang", "jiao",
    "jie", "jin", "jing", "jiong", "jiu", "ju",
    "juan", "jue", "jun", "ka", "kai", "kan",
    "kang", "kao", "ke", "kei", "ken", "keng",
    "kong", "kou", "ku", "kua", "kuai", "kuan",
    "kuang", "kui", "kun", "kuo", "la", "lai",
    "lan", "lang", "lao", "le", "lei", "leng",
    "li", "lia", "lian", "liang", "liao", "lie",
    "lin", "ling", "liu", "lo", "long", "lou",
    "lu", "luan", "lun", "luo", "lv", "lve",
    "ma", "mai", "man", "mang", "mao", "me",
    "mei", "men", "meng", "mi", "mian", "miao",
    "mie", "min", "ming", "miu", "mo", "mou",
    "mu", "na", "nai", "nan", "nang", "nao",
    "ne", "nei", "nen", "neng", "ni", "nian",
    "niang", "niao", "nie", "nin", "ning", "niu",
    "nong", "nou", "nu", "nuan", "nun", "nuo",
    "nv", "nve", "o", "ou", "pa", "pai",
    "pan", "pang", "pao", "pei", "pen", "peng",
    "pi", "pian", "piao", "pie", "pin", "ping",
    "po", "pou", "pu", "qi", "qia", "qian",
    "qiang", "qiao", "qie", "qin", "qing", "qiong",
    "qiu", "qu", "quan", "que", "qun", "ran",
    "rang", "rao", "re", "ren", "reng", "ri",
    "rong", "rou", "ru", "ruan", "rui", "run",
    "ruo", "sa", "sai", "san", "sang", "sao",
    "se", "sen", "seng", "sha", "shai", "shan",
    "shang", "shao", "she", "shei", "shen", "sheng",
    "shi", "shou", "shu", "shua", "shuai", "shuan",
    "shuang", "shui", "shun", "shuo", "si", "song",
    "sou", "su", "suan", "sui", "sun", "suo",
    "ta", "tai", "tan", "tang", "tao", "te",
    "tei", "teng", "ti", "tian", "tiao", "tie",
    "ting", "tong", "tou", "tu", "tuan", "tui",
    "tun", "tuo", "wa", "wai", "wan", "wang",
    "wei", "wen", "weng", "wo", "wu", "xi",
    "xia", "xian", "xiang", "xiao", "xie", "xin",
    "xing", "xiong", "xiu", "xu", "xuan", "xue",
    "xun", "ya", "yan", "yang", "yao", "ye",
    "yi", "yin", "ying", "yo", "yong", "you",
    "yu", "yuan", "yue", "yun", "za", "zai",
    "zan", "zang", "zao", "ze", "zei", "zen",
    "zeng", "zha", "zhai", "zhan", "zhang", "zhao",
    "zhe", "zhei", "zhen", "zheng", "zhi", "zhong",
    "zhou", "zhu", "zhua", "zhuai", "zhuan", "zhuang",
    "zhui", "zhun", "zhuo", "zi", "zong", "zou",
    "zu", "zuan", "zui", "zun", "zuo",
];

/// 是否是完整拼音音节（供混合缩写词组组合层做形状判断；`PINYIN_SYLLABLES` 已排序）。
pub(crate) fn is_complete_pinyin_syllable(seg: &str) -> bool {
    PINYIN_SYLLABLES.binary_search(&seg).is_ok()
}

/// 是否是某个完整拼音音节的前缀（`zhon` → `zhong`）。用于区分「正在打一个音节」
/// 与「混合简拼」：前者不能触发缩写整句合成。
pub(crate) fn is_pinyin_syllable_prefix(prefix: &str) -> bool {
    !prefix.is_empty()
        && PINYIN_SYLLABLES
            .iter()
            .any(|syllable| syllable.starts_with(prefix))
}

/// 一个已初始化的引擎实例：持有词典租约 + 组字会话
/// 候选来源标签（v0.9.96：Rust 快照 -> JNI -> Kotlin CandidateFilter/CandidateRanker 配额隔离共用）。
/// 0 精确全拼 / 1 简拼 / 2 模糊 / 3 纠错 / 4 混输 / 5 联想 / 6 动态（生成整句/快捷短语/个人/兜底）
/// / 7 补全（候选只读完前缀或扩展了输入，不是本次输入的完整精确读法）
/// / 8 行内上下文建议（日期/时间/星期等系统候选，保持原位置、不参与纠错/模糊降权重排）
/// / 9 前缀候选（只消费了输入的一部分，如 ni'hao 的「你还」；低于纠错/模糊，用于精确候选不足时兜底）。
pub const CAND_SOURCE_EXACT: u8 = 0;
pub const CAND_SOURCE_JIANPIN: u8 = 1;
pub const CAND_SOURCE_FUZZY: u8 = 2;
pub const CAND_SOURCE_CORRECTION: u8 = 3;
pub const CAND_SOURCE_MIXED: u8 = 4;
pub const CAND_SOURCE_PREDICTION: u8 = 5;
pub const CAND_SOURCE_DYNAMIC: u8 = 6;
pub const CAND_SOURCE_COMPLETION: u8 = 7;
pub const CAND_SOURCE_INLINE: u8 = 8;
pub const CAND_SOURCE_PREFIX: u8 = 9;
/// 完整多音节输入且已有精确词时，模糊同音/人名从主层后置到补全之后，优先露出真正的前缀补全短语。
pub const CAND_SOURCE_FUZZY_DEFERRED: u8 = 10;

/// 分层：精确/简拼/行内建议 → 补全 → 纠错 → 后置模糊 → 混输/联想/动态/前缀。
/// 模糊在单音节/输入未成完整多音节时仍与精确竞争（保证 s/sh、un/ong 可见）；
/// 但完整多音节且已有精确词时，低质模糊同音/人名后置，避免挤掉真正有用的补全短语（ni'hao → 你好像）。
#[inline]
fn candidate_layer(source: u8) -> u8 {
    match source {
        CAND_SOURCE_EXACT | CAND_SOURCE_JIANPIN | CAND_SOURCE_FUZZY | CAND_SOURCE_INLINE => 0,
        CAND_SOURCE_COMPLETION => 1,
        CAND_SOURCE_CORRECTION => 2,
        CAND_SOURCE_FUZZY_DEFERRED => 3,
        _ => 4,
        // 前缀（9）及混输/联想/动态同属最低辅助桶；精确/模糊/纠错不足时才展示。
    }
}

/// 完整多音节输入且已有精确候选时，把模糊候选后置到补全短语之后。
fn defer_fuzzy_when_exact(snap: &mut UiSnapshot, preedit: &str) {
    let shape = InputShape::from_preedit(preedit);
    if shape.pure_initial {
        return;
    }
    let syllables = preedit.split('\'').filter(|s| !s.is_empty()).count();
    if syllables < 2 {
        return;
    }
    // 不完整多音节（如 pengyo）的模糊后置已在 snapshot_of_into 的权重感知阶段完成：
    // 只有低权模糊同音会被后置，混输里覆盖全部输入的模糊词库整词（sen'huo'g'f → 神火股份）
    // 会被保留在主层。这里不再无条件降级，避免二次收尾把已保留的整词又推到纠错之后。
    if !shape.complete {
        return;
    }
    let suspect_correction = !shape.pure_initial
        && shape.raw.len() >= 3
        && (!shape.complete || shape.has_repeat);
    let first_strong = snap.sources.iter().position(|&s| {
        s == CAND_SOURCE_EXACT
            || s == CAND_SOURCE_COMPLETION
            || (s == CAND_SOURCE_CORRECTION && suspect_correction)
    });
    let first_fuzzy = snap.sources.iter().position(|&s| s == CAND_SOURCE_FUZZY);
    // 完整合法拼音下，只有精确/补全原本就排在模糊候选之前时才后置模糊；纠错候选（CORRECTION）
    // 只表示改写过输入，不能代表输入读法已精确，不能压掉模糊整词（水杉 0.11.0 #12598 同类边界）。
    // 输入本身像错拼（不完整/重复字母）时，纠错候选仍是强候选，避免 sahng 之类被模糊垃圾词淹没。
    // 若高权重模糊整词（zongguo → 中国）已排在低权精确词之前，保留其主层竞争位置。
    // 例外：完整整句（≥5 字）的精确读法优先于模糊读法（zhen'hao → 真好 优于 zheng'hao → 正好）。
    // 判定集中在 host_policy，并标注上游 fuzzy_completion_order 的对应边界。
    let long_exact_sentence = crate::host_policy::should_defer_fuzzy_when_exact(
        first_strong,
        first_fuzzy,
        |i| {
            snap.candidates
                .get(i)
                .is_some_and(|word| word.chars().count() >= 5)
        },
    );
    let exact_precedes_fuzzy =
        matches!((first_strong, first_fuzzy), (Some(s), Some(f)) if s < f);
    if !long_exact_sentence && !exact_precedes_fuzzy {
        return;
    }
    for src in &mut snap.sources {
        if *src == CAND_SOURCE_FUZZY {
            *src = CAND_SOURCE_FUZZY_DEFERRED;
        }
    }
}

/// 重排缓存签名：只保存两次 64 位哈希 + 长度，避免每键 clone preedit 与整份候选列表。
/// 哈希采用两套独立种子/乘数（FNV-1a + 多项式滚动），碰撞概率可忽略；长度也参与比较。
#[derive(Clone, Copy, PartialEq, Eq)]
struct RerankSignature {
    pre_len: usize,
    pre_a: u64,
    pre_b: u64,
    cand_len: usize,
    cand_a: u64,
    cand_b: u64,
}

#[inline]
fn hash_bytes_pair(bytes: &[u8], mut a: u64, mut b: u64) -> (u64, u64) {
    for &x in bytes {
        a ^= x as u64;
        a = a.wrapping_mul(0x100000001b3);
        b = b.wrapping_mul(0x9e3779b97f4a7c15).wrapping_add(x as u64);
    }
    (a, b)
}

fn rerank_signature(preedit: &str, candidates: &[String]) -> RerankSignature {
    let (pre_a, pre_b) = hash_bytes_pair(preedit.as_bytes(), 0xcbf29ce484222325, 0x243f6a8885a308d3);
    let mut ca = 0xcbf29ce484222325u64;
    let mut cb = 0x243f6a8885a308d3u64;
    for word in candidates {
        // 长度前缀避免 ["ab","c"] 与 ["a","bc"] 同哈希
        (ca, cb) = hash_bytes_pair(&(word.len() as u64).to_le_bytes(), ca, cb);
        (ca, cb) = hash_bytes_pair(word.as_bytes(), ca, cb);
    }
    RerankSignature {
        pre_len: preedit.len(),
        pre_a,
        pre_b,
        cand_len: candidates.len(),
        cand_a: ca,
        cand_b: cb,
    }
}

/// v0.9.99：开放寻址去重表（容量 256，固定 1KB），每个候选槽存 候选下标+1。
/// 跨键复用同一块内存，避免每键为每个候选分配一个 Vec（旧 HashMap<u64, Vec<usize>> 每键 ~80 次堆分配）。
struct CandidateDedup {
    slots: Vec<u32>,
    mask: usize,
}

impl CandidateDedup {
    fn new() -> Self {
        let cap = 256usize;
        Self { slots: vec![0u32; cap], mask: cap - 1 }
    }
    #[inline]
    fn clear(&mut self) {
        self.slots.fill(0);
    }
    /// 返回应插入的槽位，或已存在同词候选的槽位（duplicate）。
    #[inline]
    fn find(&self, hash: u64, word: &str, out: &[String]) -> (usize, bool) {
        let mut slot = (hash as usize) & self.mask;
        loop {
            let v = self.slots[slot];
            if v == 0 {
                return (slot, false);
            }
            let idx = (v - 1) as usize;
            if out.get(idx).is_some_and(|existing| existing.as_str() == word) {
                return (slot, true);
            }
            slot = (slot + 1) & self.mask;
        }
    }
    #[inline]
    fn occupy(&mut self, slot: usize, idx: usize) {
        self.slots[slot] = idx as u32 + 1;
    }
}

struct Engine {
    /// init 时传入的词典目录，用于判断重复 init 是否同一份数据
    dict_dir: String,
    /// 运行时路径（学习日志/工作词库位置），“重置学习数据”时要重新传回引擎
    paths: RuntimePaths,
    session: Session,
    /// 会话期间持有共享租约（与“重置学习”等维护操作互斥）。
    /// 字段声明在 `session` 之后：Rust 结构体字段按声明顺序 drop，这样会话先结束
    /// （写完学习日志、落 settled 记录），租约随后才释放，与引擎 `Session` Drop
    /// “结束时仍持有词典租约”的约定一致；若把租约放在前面，它会先于会话被释放。
    _access: DictionaryAccess,
    /// 当前会话是否允许学习（敏感输入框会临时关闭，需重建会话）
    learning: bool,
    /// 离线因果 Transformer 重排层（权重缺失时 None，完全回退引擎原排序）
    reranker: Option<Reranker>,
    /// v0.9.96 4.5 MiB 键盘句模型宿主侧重排器：真实加载 SentenceModel 并在每键对整键候选评分；
    /// 与 vendor 词格 NeuralKeyboard 行不同，不裁剪整句多读法候选（全量路径保持原顺序）。
    sentence_reranker: Option<msime_engine::SentenceReranker>,
    /// v0.9.97: 句模型资源路径，供后台推理线程按需取得同一个进程内 Arc<SentenceModel>。
    sentence_model_path: Option<String>,
    /// 上一次句模型评分的哈希签名，候选池不变时跳过重复打分。
    last_sentence_key: Option<RerankSignature>,
    /// 最近上屏上下文（最多 8 个字符），供重排层前缀 KV 使用
    context: String,
    /// v0.9.282：更长上下文（最多 64 个字符），用于下一词联想神经重排与跨句条件，不影响短键既有口径。
    full_context: String,
    /// v0.9.279：跨句上下文——最近一句结束标点之前最多 12 个字符，与当前句尾拼接后送入整句重排器。
    prev_sentence: String,
    /// v0.9.279：词条领域/语体属性表（离线只读 TSV；缺失时为 None，自动退化）。
    word_attrs: Option<crate::word_attrs::WordAttrs>,
    /// 上一次重排时的哈希签名：候选池与上次完全一致时跳过重排，命中时不 clone 任何候选/字符串；
    /// 前缀 KV 与候选顺序都已就绪，避免对同一池重复打分。
    last_rerank_key: Option<RerankSignature>,
    /// v0.9.95：当前已展开的单字母预编辑串（如 "d"）。同一候选状态重复取快照时跳过
    /// Session::expand_initial_candidates 的前缀刷新；任何按键/选词/重置都会清空此标记。
    expanded_initial: Option<String>,
    /// v0.9.98 丝滑度：当前 snapshot_buf 是否有效；仅状态变更时重算，重复快照刷新直接命中。
    snapshot_valid: bool,
    /// v0.9.98：句模型后台评分尚未返回，允许同状态的后续快照重试缓存并稳定回填（不重算词格）。
    sentence_pending: bool,
    /// v0.9.135 混合简拼词组组合：当前快照中由组合层合成的整句（点选时直接上屏并 Cancel 组字）。
    synth_phrases: Vec<String>,
    /// v0.9.135 词对连贯性表（离线稀疏 bigram；资源缺失时为 None，组合排序自动退化为词频）。
    bigram_table: Option<Arc<NgramTable>>,
    /// v0.9.156 前词语境调频：NWX1 下一词只读索引（mmap；缺失时为 None 自动跳过）。
    next_word_index: Option<msime_engine::NextWordIndex>,
    /// v0.9.246 统一纠错解码器：直接基于 `.qj` 键索引做带权编辑距离搜索。
    correction_index: Option<crate::correction::CorrectionIndex>,
    /// v0.9.192 上下文重排器二级特征：轻量字符 bigram 模型（缺失时只保留 NWX1 表重排）。
    context_charlm: Option<ContextCharLm>,
    /// 上下文重排器开关（环境变量/宿主回归可关闭，不影响确定性召回）。
    context_rerank_enabled: bool,
    /// 字符模型相对首选的最小置信优势（自然对数域）。
    context_lm_margin: f64,
    /// 当前快照中最强精确/补全/纠错词库候选的权重（无则为 0），供错音提示判断是否允许置顶。
    snapshot_leader_weight: i64,
    /// 当前快照命中错音目标词时，目标词词库权重最大值（目标不在候选池则为 0）。
    snapshot_cuoyin_target_weight: i64,
    /// 当前快照候选词的静态词频表（词哈希 -> 最高权重）；按词面查表，不随重排/插入错位。
    snapshot_weights: Vec<(u64, i64)>,
    /// v0.9.96 热路径复用：当前输出快照（候选 Vec/sources/preedit 容量跨键保留），JNI/基准直接借用填充。
    snapshot_buf: UiSnapshot,
    /// v0.9.96 热路径复用：快照词面去重哈希桶（hash -> 候选下标列表，精确比较词面避免哈希碰撞误删），
    /// clear() 保留容量；替代每键新建 HashSet<&str>。
    seen_buckets: CandidateDedup,
    /// 累计次数库路径（供异步写线程按需懒启动）。
    usage_db_path: PathBuf,
    /// v0.9.101 累计频率学习：初始化时一次性载入的 (编码/上下文 -> 候选词 -> 选择次数) 内存缓存；
    /// 选择/排序热路径只读写内存，不访问 SQLite，避免与后台写线程争锁或触碰文件系统。
    usage_cache: HashMap<String, HashMap<String, UsageEntry>>,
    /// usage_cache 的总词条数（用于 O(1) 判断是否需要淘汰冷门条目）。
    usage_cache_entries: usize,
    /// 当前库里是否已存在任何累计次数行；false 时热路径直接跳过排序/上下文归一化零分配。
    usage_any_learned: bool,
    /// 异步批量持久化线程（首次选择才启动，避免 init/未选择会话增加线程与 RSS）。
    usage_writer: Option<usage_store::UsageWriter>,
    /// 最近上屏记录（最多 4 条）：退格把刚上屏的文字整段删光后重打同一段拼音并换词时，
    /// 撤销上一次学习写回；与青简 apply_retraction 语义一致。
    recent_commits: VecDeque<usage_store::RecentCommit>,
    /// 最近一次按键/上屏/重置时间：空闲整句重排按它计算 80ms 防抖，避免每次按键立刻入队。
    last_key_at: Option<std::time::Instant>,
    /// 当前一轮长句空闲重排开始轮询的时间：用于 2s 超时封顶，防止后台任务异常时无限轮询。
    rescore_started_at: Option<std::time::Instant>,
}


thread_local! {
    /// 当前线程的引擎单例；None 表示尚未 init 或已 shutdown
    static ENGINE: RefCell<Option<Engine>> = const { RefCell::new(None) };
    /// init 重建会话时使用的学习开关（默认开启；敏感输入框切换时临时改 false）
    static LEARNING_ENABLED: Cell<bool> = const { Cell::new(true) };
    /// 是否启用本地神经整句重排（36.9 KB int8 重排权重，离线运行；设置页可关闭）
    // v0.9.96：按用户明确要求恢复默认开启（Prefs/设置页开关保留，可手动关闭）。
    static NEURAL_ENABLED: Cell<bool> = const { Cell::new(true) };
    static FUZZY_ENABLED: Cell<bool> = const { Cell::new(true) };
    /// 是否启用拼音自动纠错（相邻键误触/字母颠倒/漏打多打）；设置页可关闭。
    static AUTOCORRECT_ENABLED: Cell<bool> = const { Cell::new(true) };
    /// 宿主同步的本机上下文预测候选（LocalPredictor 的上一词→下一词排序提示），供 Rust CandidateRanker 使用。
    static CONTEXT_PREDICTIONS: RefCell<Vec<String>> = RefCell::new(Vec::new());
    /// 宿主异步纠错探测结果（preedit → 纠错词列表）；只在 preedit 与当前快照一致时合并。
    static CORRECTION_STATE: RefCell<(String, Vec<String>)> = RefCell::new((String::new(), Vec::new()));
    /// 宿主同步的已上屏记忆（规范拼音键 → 上次上屏文本）；仅在允许时提升到候选首位。
    static TYPED_HISTORY: RefCell<HashMap<String, String>> = RefCell::new(HashMap::new());
    /// 是否允许「已上屏记忆」提升（私有输入 / 关闭学习时宿主同步 false）。
    static TYPED_HISTORY_ALLOWED: Cell<bool> = const { Cell::new(true) };
    /// 最近一次按键同步路径的分段耗时（微秒）：送引擎组字 / 取展示快照 / 本地重排层。
    /// 供主机基准拆分热点，不暴露输入内容。
    static HOT_CHAR_US: Cell<u64> = const { Cell::new(0) };
    static HOT_SNAP_US: Cell<u64> = const { Cell::new(0) };
    static HOT_RERANK_US: Cell<u64> = const { Cell::new(0) };
    /// v0.9.192：上下文重排器单次耗时（微秒），用于 1ms 预算门禁观测。
    static HOT_CONTEXT_RERANK_US: Cell<u64> = const { Cell::new(0) };
    /// 最近一次 init 是否真的加载了 sentence-model.safetensors（host 基准/测试可观测）。
    static SENTENCE_MODEL_LOADED: Cell<bool> = const { Cell::new(false) };
    /// 最近一次实际 SentenceModel::load 耗时（微秒，缓存命中时不更新）。
    static SENTENCE_MODEL_LOAD_US: Cell<u64> = const { Cell::new(0) };
}

// v0.9.97：句模型推理移到后台线程后，观测计数改为进程级原子量（初始化/重置时清零）。
static SENTENCE_INFER_CALLS: AtomicU64 = AtomicU64::new(0);
static SENTENCE_INFER_CANDIDATES: AtomicU64 = AtomicU64::new(0);
static SENTENCE_INFER_PROMOTIONS: AtomicU64 = AtomicU64::new(0);
static SENTENCE_INFER_LAST_US: AtomicU64 = AtomicU64::new(0);
static SENTENCE_CACHE_HITS: AtomicU64 = AtomicU64::new(0);
static SENTENCE_CACHE_MISSES: AtomicU64 = AtomicU64::new(0);
static SENTENCE_CACHE_QUEUED: AtomicU64 = AtomicU64::new(0);
static SENTENCE_CACHE_DROPPED: AtomicU64 = AtomicU64::new(0);
static SNAPSHOT_FULL_REFRESHES: AtomicU64 = AtomicU64::new(0);
static SNAPSHOT_CACHE_HITS: AtomicU64 = AtomicU64::new(0);

/// 句模型结果记忆化：key 为 (模型路径, context, preedit, 可比较候选词面) 的 64-bit 哈希。
/// 只缓存分数（每候选每字 log-prob），候选重排仍由主线程按当前候选顺序应用，避免缓存陈旧排序。
const SENTENCE_SCORE_CACHE_CAPACITY: usize = 256;
struct SentenceScoreCache {
    results: HashMap<u64, Vec<f32>>,
    pending: HashSet<u64>,
}
static SENTENCE_SCORE_CACHE: OnceLock<Mutex<SentenceScoreCache>> = OnceLock::new();
fn sentence_score_cache() -> &'static Mutex<SentenceScoreCache> {
    SENTENCE_SCORE_CACHE.get_or_init(|| {
        Mutex::new(SentenceScoreCache {
            results: HashMap::new(),
            pending: HashSet::new(),
        })
    })
}

struct SentenceScoreJob {
    key: u64,
    model_path: String,
    context: String,
    texts: Vec<String>,
}

enum SentenceScoreCommand {
    Job(SentenceScoreJob),
    /// 丢弃后台线程持有的 Reranker 前缀缓存（内存压力/关闭时）。
    Clear,
}
static SENTENCE_SCORE_SENDER: OnceLock<SyncSender<SentenceScoreCommand>> = OnceLock::new();

fn sentence_score_key(model_path: &str, context: &str, preedit: &str, texts: &[&str]) -> u64 {
    let mut hasher = std::collections::hash_map::DefaultHasher::new();
    model_path.hash(&mut hasher);
    0xFFu8.hash(&mut hasher);
    context.hash(&mut hasher);
    0xFFu8.hash(&mut hasher);
    preedit.hash(&mut hasher);
    for text in texts {
        0xFFu8.hash(&mut hasher);
        text.hash(&mut hasher);
    }
    hasher.finish()
}

fn sentence_score_worker(receiver: std::sync::mpsc::Receiver<SentenceScoreCommand>) {
    // 单个后台线程持有每个模型路径一个 Reranker，保留其前缀 KV / 候选续算缓存。
    let mut rerankers: HashMap<String, msime_engine::SentenceReranker> = HashMap::new();
    while let Ok(command) = receiver.recv() {
        let mut job = match command {
            SentenceScoreCommand::Clear => {
                rerankers.clear();
                continue;
            }
            SentenceScoreCommand::Job(job) => job,
        };
        // 只保留排队中最新的输入状态，丢弃连续暂停产生的过期长句任务，避免模型队列拖慢最新结果。
        while let Ok(newer) = receiver.try_recv() {
            let mut cache = sentence_score_cache().lock().unwrap_or_else(|e| e.into_inner());
            cache.pending.remove(&job.key);
            match newer {
                SentenceScoreCommand::Job(newer) => job = newer,
                SentenceScoreCommand::Clear => {
                    rerankers.clear();
                }
            }
        }
        let mut scores = Vec::new();
        let started = std::time::Instant::now();
        if let Some(model) = msime_engine::shared_sentence_model(Path::new(&job.model_path)) {
            let reranker = rerankers
                .entry(job.model_path.clone())
                .or_insert_with(|| msime_engine::SentenceReranker::new(model));
            let refs: Vec<&str> = job.texts.iter().map(String::as_str).collect();
            scores = reranker.log_probabilities(&job.context, &refs);
        }
        let elapsed = started.elapsed().as_micros() as u64;
        SENTENCE_INFER_CALLS.fetch_add(1, Ordering::Relaxed);
        SENTENCE_INFER_CANDIDATES.fetch_add(job.texts.len() as u64, Ordering::Relaxed);
        SENTENCE_INFER_LAST_US.store(elapsed, Ordering::Relaxed);
        let mut cache = sentence_score_cache().lock().unwrap_or_else(|e| e.into_inner());
        cache.pending.remove(&job.key);
        if cache.results.len() >= SENTENCE_SCORE_CACHE_CAPACITY && !cache.results.contains_key(&job.key) {
            cache.results.clear();
        }
        cache.results.insert(job.key, scores);
    }
}

fn sentence_score_sender() -> &'static SyncSender<SentenceScoreCommand> {
    SENTENCE_SCORE_SENDER.get_or_init(|| {
        let (sender, receiver) = sync_channel(8);
        let _ = std::thread::Builder::new()
            .name("milanime-sentence-score".to_owned())
            .spawn(move || {
                // 后台长句重排降低线程优先级：即使模型推理尚未结束，输入解码线程也优先获得 CPU。
                #[cfg(unix)]
                unsafe {
                    unsafe extern "C" {
                        fn setpriority(which: i32, who: u32, prio: i32) -> i32;
                    }
                    setpriority(0, 0, 10);
                }
                sentence_score_worker(receiver);
            });
        sender
    })
}

/// 测试/基准用：清空句模型分数缓存与观测计数（不影响模型权重缓存）。
pub fn sentence_cache_reset() {
    let mut cache = sentence_score_cache().lock().unwrap_or_else(|e| e.into_inner());
    cache.results.clear();
    cache.pending.clear();
    SENTENCE_INFER_CALLS.store(0, Ordering::Relaxed);
    SENTENCE_INFER_CANDIDATES.store(0, Ordering::Relaxed);
    SENTENCE_INFER_PROMOTIONS.store(0, Ordering::Relaxed);
    SENTENCE_INFER_LAST_US.store(0, Ordering::Relaxed);
    SENTENCE_CACHE_HITS.store(0, Ordering::Relaxed);
    SENTENCE_CACHE_MISSES.store(0, Ordering::Relaxed);
    SENTENCE_CACHE_QUEUED.store(0, Ordering::Relaxed);
    SENTENCE_CACHE_DROPPED.store(0, Ordering::Relaxed);
    SNAPSHOT_FULL_REFRESHES.store(0, Ordering::Relaxed);
    SNAPSHOT_CACHE_HITS.store(0, Ordering::Relaxed);
    ENGINE.with(|cell| {
        if let Some(engine) = cell.borrow_mut().as_mut() {
            engine.snapshot_valid = false;
            engine.sentence_pending = false;
            engine.last_sentence_key = None;
        }
    });
}

/// v0.9.98 丝滑度观测：(完整快照重算次数, 重复快照命中缓存次数)。
pub fn snapshot_cache_metrics() -> (u64, u64) {
    (
        SNAPSHOT_FULL_REFRESHES.load(Ordering::Relaxed),
        SNAPSHOT_CACHE_HITS.load(Ordering::Relaxed),
    )
}

/// v0.9.97：句模型异步缓存观测：(命中, 未命中, 入队, 丢弃, 后台完成调用, 累计候选, 提升次数, 最近耗时微秒)。
pub fn sentence_cache_metrics() -> (u64, u64, u64, u64, u64, u64, u64, u64) {
    (
        SENTENCE_CACHE_HITS.load(Ordering::Relaxed),
        SENTENCE_CACHE_MISSES.load(Ordering::Relaxed),
        SENTENCE_CACHE_QUEUED.load(Ordering::Relaxed),
        SENTENCE_CACHE_DROPPED.load(Ordering::Relaxed),
        SENTENCE_INFER_CALLS.load(Ordering::Relaxed),
        SENTENCE_INFER_CANDIDATES.load(Ordering::Relaxed),
        SENTENCE_INFER_PROMOTIONS.load(Ordering::Relaxed),
        SENTENCE_INFER_LAST_US.load(Ordering::Relaxed),
    )
}

/// v0.9.254：诊断 ZIP 用的纯计数快照（不含任何输入内容）。
/// 每项固定为 `key=value`，覆盖快照/句模型缓存命中与丢弃、异步学习写丢弃、阶段耗时等。
pub fn diagnostic_lines() -> Vec<String> {
    let (full, hits) = snapshot_cache_metrics();
    let (s_hit, s_miss, s_queued, s_drop, s_calls, s_cands, s_promos, s_last) =
        sentence_cache_metrics();
    let (model_loaded, model_load_us) = sentence_model_status();
    let (char_us, snap_us, rerank_us) = hot_metrics();
    let vendor = hot_vendor();
    let mut lines = vec![
        format!("snapshot_full_refresh={full}"),
        format!("snapshot_cache_hits={hits}"),
        format!("sentence_cache_hits={s_hit}"),
        format!("sentence_cache_misses={s_miss}"),
        format!("sentence_cache_queued={s_queued}"),
        format!("sentence_cache_dropped={s_drop}"),
        format!("sentence_infer_calls={s_calls}"),
        format!("sentence_infer_candidates={s_cands}"),
        format!("sentence_infer_promotions={s_promos}"),
        format!("sentence_infer_last_us={s_last}"),
        format!("sentence_model_loaded={model_loaded}"),
        format!("sentence_model_load_us={model_load_us}"),
        format!("usage_write_dropped={}", usage_store::usage_write_dropped()),
        format!("hot_char_us={char_us}"),
        format!("hot_snapshot_us={snap_us}"),
        format!("hot_rerank_us={rerank_us}"),
    ];
    const VENDOR_NAMES: [&str; 11] = [
        "vendor_session_char_us", "vendor_refresh_us", "vendor_dict_us", "vendor_fuzzy_us",
        "vendor_decode_us", "vendor_sql_us", "vendor_scheme_us", "vendor_mixed_us",
        "vendor_quick_us", "vendor_english_us", "vendor_personal_us",
    ];
    for (name, value) in VENDOR_NAMES.iter().zip(vendor.iter()) {
        lines.push(format!("{name}={value}"));
    }
    lines
}

/// v0.9.96：可观测的键盘句模型加载状态：(是否成功加载进会话, 最近实际加载耗时微秒)。
pub fn sentence_model_status() -> (bool, u64) {
    (
        SENTENCE_MODEL_LOADED.with(|c| c.get()),
        SENTENCE_MODEL_LOAD_US.with(|c| c.get()),
    )
}

/// v0.9.96：键盘句模型真实推理观测：(调用次数, 累计评分候选数, 因模型评分提升候选次数, 最近耗时微秒)。
pub fn sentence_model_inference_metrics() -> (u64, u64, u64, u64) {
    (
        SENTENCE_INFER_CALLS.load(Ordering::Relaxed),
        SENTENCE_INFER_CANDIDATES.load(Ordering::Relaxed),
        SENTENCE_INFER_PROMOTIONS.load(Ordering::Relaxed),
        SENTENCE_INFER_LAST_US.load(Ordering::Relaxed),
    )
}

/// 读取最近一次按键同步路径的分段耗时：(引擎组字, 展示快照, 本地重排层)，单位微秒。
pub fn hot_metrics() -> (u64, u64, u64) {
    (
        HOT_CHAR_US.with(|c| c.get()),
        HOT_SNAP_US.with(|c| c.get()),
        HOT_RERANK_US.with(|c| c.get()),
    )
}

/// v0.9.192：最近一次上下文重排器耗时（微秒）；仅统计 `context_reranker::rerank` 本身。
pub fn context_rerank_last_us() -> u64 {
    HOT_CONTEXT_RERANK_US.with(|c| c.get())
}

/// 读取 vendor 引擎内部各阶段累计耗时（微秒）：
/// [SESSION_CHAR, REFRESH, DICT, FUZZY, DECODE, SQL, SCHEME, MIXED, QUICK, ENGLISH, PERSONAL]，
/// 定义见 `msime_engine::hot`。
pub fn hot_vendor() -> [u64; 11] {
    msime_engine::hot::stages()
}

/// 清零 vendor 内部阶段计数（基准轮次之间调用，避免跨键累加污染分位统计）。
pub fn hot_vendor_reset() {
    msime_engine::hot::reset();
}

/// prepare(dict_dir)：只在后台准备运行目录/代次副本（不创建 Session、不占用 thread_local 引擎）。
/// 可由后台线程调用；完成后再在主线程 init 会命中已就绪代次快速路径，避免主线程复制大词库。
pub fn prepare(dict_dir: &str) -> bool {
    let resources = Path::new(dict_dir);
    // v0.9.265：先登记宿主写入的 APK 资产偏移表，后续词库/模型读取直接 mmap APK 切片。
    msime_engine::register_apk_asset_map(&resources.join("apk_assets.tsv"));
    let Some(base) = resources.parent() else {
        return false;
    };
    let Some(content_id) = runtime_dict_content_id(resources) else {
        return false;
    };
    let work = base.join("msime");
    let user_data = work.join("user");
    let cache = work.join("cache");
    prepare_runtime_paths_without_english(resources, &user_data, &cache, &content_id).is_ok()
}

/// 当前线程配置的模糊音规则位：init 与宿主纠错变体生成器共用同一口径。
fn configured_fuzzy_rules() -> u32 {
    let diag = |name: &str| std::env::var(name).map(|v| v == "1").unwrap_or(false);
    let mut fuzzy = if FUZZY_ENABLED.with(|c| c.get()) { FUZZY_RULES } else { 0 };
    if diag("MILANIME_NO_EXTENDED_FUZZY") {
        fuzzy &= !fuzzy_rule::R_L;
    }
    if diag("MILANIME_NO_FUZZY") {
        fuzzy = 0;
    }
    fuzzy
}

/// 当前线程配置的引擎全拼纠错掩码：引擎选项与宿主纠错规则位生成共用同一口径。
fn configured_autocorrect_mask() -> u32 {
    let diag = |name: &str| std::env::var(name).map(|v| v == "1").unwrap_or(false);
    let mut mask = if AUTOCORRECT_ENABLED.with(|c| c.get()) {
        request_autocorrect_mask_with_missing_extra(true, true, true, true)
    } else {
        0
    };
    if diag("MILANIME_NO_TRANSPOSE") {
        mask &= !msime_engine::autocorrect_type::TRANSPOSITION;
    }
    if diag("MILANIME_NO_NEIGHBOR") {
        mask &= !msime_engine::autocorrect_type::NEIGHBOR;
    }
    if diag("MILANIME_NO_DELETION") {
        mask &= !msime_engine::autocorrect_type::DELETION;
    }
    if diag("MILANIME_NO_INSERTION") {
        mask &= !msime_engine::autocorrect_type::INSERTION;
    }
    if diag("MILANIME_NO_AUTOCORRECT") {
        mask = 0;
    }
    mask
}

/// init(dict_dir)：准备运行目录并创建会话。幂等：同一目录重复调用直接返回 true。
///
/// 对应 msime-engine 的固定调用序：
/// prepare_runtime_paths → DictionaryAccess::try_session → Session::new(SessionOptions::new(paths))
pub fn init(dict_dir: &str) -> bool {
    // 幂等检查：同目录已初始化则直接成功
    let already_inited = ENGINE.with(|cell| match &*cell.borrow() {
        Some(engine) => engine.dict_dir == dict_dir,
        None => false,
    });
    if already_inited {
        return true;
    }
    // 阈值表与 `.qj` 权重编码版本必须一起升级；不匹配时在调试构建立即暴露。
    debug_assert_eq!(
        crate::engine_policy::PRODUCTION_POLICY.weight_encoding_version,
        msime_engine::weight_codec::STATIC_WEIGHT_ENCODING_VERSION,
    );

    let resources = Path::new(dict_dir);
    msime_engine::register_apk_asset_map(&resources.join("apk_assets.tsv"));
    // dict_dir 约定为 <filesDir>/dict，父目录即应用私有目录
    let Some(base) = resources.parent() else {
        return false;
    };
    let work = base.join("msime");
    let user_data = work.join("user");
    let cache = work.join("cache");

    // 第一步：校验路径、建好 user_data/cache，并准备词库“代次”目录（首次会复制词库并回放学习日志）
    let Some(content_id) = runtime_dict_content_id(resources) else {
        return false;
    };
    let Ok(paths) = prepare_runtime_paths_without_english(resources, &user_data, &cache, &content_id) else {
        return false;
    };

    // 第二步：拿共享租约，防止维护操作同时改词库
    let Ok(Some(access)) = DictionaryAccess::try_session(&paths.user_data, &paths.dictionaries)
    else {
        return false;
    };

    // 第三步：建会话。SessionOptions::new 的引擎库默认值就是：全拼、小鹤双拼、学习开；
    // 这里在默认值之上打开全拼模糊音、个人语境与内置快捷短语并入候选，其余保持引擎默认
    let learning = LEARNING_ENABLED.with(|c| c.get());
    // 诊断用隔离开关（环境变量，默认全关即与生产一致）：置 1 可分别关闭模糊音 / 扩展模糊音 /
    // 快捷短语 / 中英混输 / 自动纠错 / 个人语境 / 内置键盘模型，用于主机基准 A/B 与失败归因，
    // 不参与任何候选排序或学习语义。
    let diag = |name: &str| std::env::var(name).map(|v| v == "1").unwrap_or(false);
    let mut options = SessionOptions::new(paths.clone());
    // 只启用全拼，避免未使用的双拼/五笔/日文 provider 在启动时构造与预热。
    options.enabled_schemes = product_enabled_schemes();
    // 学习读取始终开启：排序/个人模型不随输入框类型变化。
    // 学习写入由运行期 set_learning_writes_enabled 单独静音（私有输入只吞写入，不重建会话、不改排序）。
    options.learning = true;
    options.fuzzy_pinyin = FuzzyPinyinOptions { rules: configured_fuzzy_rules() };
    // 自动纠错（拼音打字容错）：开启「相邻键误触 + 字母颠倒」，并自动附带漏打/多打字母纠错
    // （引擎的独立纠错掩码：四类开关分别映射 TRANSPOSITION/NEIGHBOR/DELETION/INSERTION；
    // 三个及以上完整音节输入时还会给出整句纠错候选；用户按原样上屏时引擎会记住不再纠正该串）
    options.autocorrect_types = configured_autocorrect_mask();
    // 个人语境：上屏后把上下文交给引擎，配合个人 ngram 提高下一词联想命中率
    options.personal_context = true;
    // v0.9.101 累计频率学习：关闭 vendor 的「最近一次选中钉首(Pin)」/阶梯调频，避免后选 B
    // 仅因更近就压过累计选 3 次的 A；真正排序由宿主在候选生成/重排之后按持久化选择次数
    // 稳定降序完成（次数相同保持原有静态/神经/句模型顺序），见 apply_usage_order。
    options.frequency = FrequencyAdjustmentOptions {
        mode: FrequencyAdjustmentMode::Disabled,
        trigger_count: 1,
        linear_step: 1,
    };
    // v0.9.97 精简回拼音核心：保留 mixed 总开关给中文符号/表情等现有能力，
    // 但英文候选扫描/注入/补全/纠错路径已按用户要求移除，english.mixed_candidates 固定关闭。
    options.mixed_candidates = true;
    options.english.mixed_candidates = false;
    options.english.minimum_prefix = 3;
    options.english.first_page_count = 1;
    // 内置快捷短语（词典 quick_parases 表，随基线/壳库更新）按编码并入普通候选；宿主不再维护个人短语表。
    // 首页行数设为 4：短语默认落在第 4 个候选位置，4 槽 / 5 槽候选栏都能直接看到（引擎默认 6 会排到第 6 位被挡住）。
    options.quick_phrase_candidates = true;
    options.first_page_rows = 4;
    if diag("MILANIME_NO_QUICK") {
        options.quick_phrase_candidates = false;
    }
    if diag("MILANIME_NO_MIXED") {
        options.mixed_candidates = false;
        options.english.mixed_candidates = false;
    }
    if diag("MILANIME_NO_PERSONAL") {
        options.personal_context = false;
    }
    // 整句多读法候选：默认开启，长句输入时返回格点 k-best 整句（如 意见/一件、只是/知识），由宿主排序裁剪；
    // snapshot_of 对 <=3 音节的短输入只保留首条整句，避免短错拼候选被近形整句变体挤出前 8。
    // 环境变量 MILANIME_NO_SENTENCE_ALTS=1 可关闭用于 A/B。
    options.sentence_alternatives = !diag("MILANIME_NO_SENTENCE_ALTS");
    // v0.9.96：按用户明确要求恢复并默认启用 4.5 MiB 键盘句模型（sentence-model.safetensors）。
    // 真实接线：DictInstaller.RUNTIME_FILES 把它复制到 filesDir/dict，初始化在后台引擎线程通过
    // preload_sentence_model 只读 mmap 解析到进程 LRU；随后由 Engine 持有 SentenceReranker，
    // 在每键快照上对整键候选做真实模型评分并参与排序（保留全部整句 k-best，不再用 vendor
    // neural_keyboard 行裁剪整句多读法候选——该路径只输出 2 条整句导致长句 Top5 46/62 退化）。
    // 模型缺失/损坏时 None 自动降级，不影响字面候选。MILANIME_NO_NEURAL_KEYBOARD=1 仅供 A/B。
    let neural_keyboard = !diag("MILANIME_NO_NEURAL_KEYBOARD");
    options.sentence_association.neural_keyboard = false;
    // v0.9.186：接入 rime-qwen-freq 蒸馏的 Rime octagram 语法模型（qwen14b-zh-hans.gram）。
    // 引擎侧 `octagram::GramDb` 已是只读 mmap 静态查表，不引入运行时大模型；模型缺失时自动回退原链路。
    // 离线评测（eval_engine，rerank on）：zh_eval Top1 50/62→51/62，holdout 22/40→23/40；
    // v0.9.188 起默认权重 1.6（长句集 Top1 68→69、Top8 82→83，且修正「确认」压过「缺人」）；
    // 权重 2.0 仍会纠正「辉/会」「笨/版」，但会在「体重/题中」「确认/缺人」上过度干预。
    // MILANIME_NO_GRAM=1 可整层关闭；MILANIME_GRAM_PATH / MILANIME_GRAM_WEIGHT 供离线 A/B。
    // v0.9.190：`.gram` 不参与句尾单字候选重排（只做整句/多音节搭配打分），已用真实资产
    // 回归 he/zai/ye/ni 前文上屏后首选仍为 和/在/也/你，详见 tests/gram_tail_hijack_regression.rs。
    let gram_path = std::env::var("MILANIME_GRAM_PATH")
        .ok()
        .filter(|path| !path.is_empty())
        .map(std::path::PathBuf::from)
        .unwrap_or_else(|| paths.resource("qwen14b-zh-hans.gram"));
    if !diag("MILANIME_NO_GRAM") && gram_path.is_file() {
        options.sentence_association.collocation_model = gram_path;
        options.sentence_association.collocation_weight = std::env::var("MILANIME_GRAM_WEIGHT")
            .ok()
            .and_then(|value| value.parse::<f64>().ok())
            .unwrap_or(1.6);
    }
    let model_path = paths.resource("sentence-model.safetensors");
    if neural_keyboard {
        let _ = msime_engine::preload_sentence_model(&model_path);
    }
    // 自动造词边界（P1 D11）：只学习用户明确点选的词与搭配；回车原样上屏的临时英文/拼不成音节的
    // 字母串不自动写入英文词库，避免误触/输入中间态污染自动学习词库。
    options.learn_typed_spellings_on_enter = false;
    // 阶段 11：打开引擎自带的下一词预测（联想）。
    // 上屏后引擎用个人 ngram 召回最多 8 行，快照的 prediction=true、preedit 为空；
    // 选预测行仍然走 Session::select(index)，上屏后还会继续给出下一轮联想。
    options.next_word_prediction = true;
    let Ok(mut session) = Session::new(options) else {
        return false;
    };
    // v0.9.245：整句 k-best 池从引擎默认 6 提高到 16。长句评测中金标准常排在第 7~9 条，
    // 多解 10 条可把正解带进候选池，交给句模型/上下文重排裁决；可用环境变量覆盖（0=默认 6）。
    // v0.9.279：试跑候选池 32 会使 lexicon_lookup_regression 的「斯大林格勒」从近音纠错兜底 Top40
    // 被合成搭配挤出（实测失败），故默认保持 16，仅保留跨句上下文与句模型 8 候选；需要时可环境变量覆盖。
    let sentence_pool = std::env::var("MILANIME_SENTENCE_POOL")
        .ok()
        .and_then(|v| v.parse::<usize>().ok())
        .unwrap_or(16);
    if sentence_pool > 0 {
        session.set_sentence_pool(sentence_pool);
    }
    // 私有输入框启动/恢复时保持学习读取，仅静音写入；不重建会话、不清当前组字。
    session.set_learning_writes_enabled(learning);
    // v0.9.98：在引擎初始化（非按键/选词热路径）预热个人 ngram 连接与 next_words 只读连接。
    session.prewarm_personal_context();
    // v0.9.99：冷启动准备——首个按键的词典/前缀/SQLite 语句冷启动约 11–13ms、8MB 分配；
    // 在 init（宿主放后台线程）先跑一次首字母展开再 Cancel，保持会话为空态，把冷启动从首次输入移走。
    // 不写学习数据、不改变任何排序语义；MILANIME_NO_FIRST_KEY_PREWARM=1 可回滚。
    if !diag("MILANIME_NO_FIRST_KEY_PREWARM") {
        let _ = session.character(b'n', false);
        let _ = session.expand_initial_candidates_limited(80);
        session.command(Command::Cancel);
    }
    // v0.9.98：选词后的联想查询走后台预取 + 快照轮询回填，避免选词瞬间 SQLite 阻塞 3–60ms；
    // MILANIME_NO_ASYNC_PREDICTION=1 可回滚同步联想（vendor 单测本身默认同步）。
    session.set_async_prediction(!diag("MILANIME_NO_ASYNC_PREDICTION"));
    // v0.9.97 新装冷启动修复：确保学习日志库存在（空库+schema，不写输入内容）。
    // 缺失 msime_user.db 时 vendor 每次按键会走失败探测回退，host 实测 p50 约 5ms；建库后回到约 0.3ms。
    let user_db_path = paths.user("msime_user.db");
    let _ = msime_engine::ensure_user_journal(&user_db_path);
    // v0.9.101 累计频率学习：同一 msime_user.db 中维护 (编码/上下文, 候选词) 选择次数；
    // 重置学习数据会换新空 journal 从而清空本表，下次 init 自动重建。
    let (usage_cache, usage_any_learned) = load_usage_cache(&user_db_path);
    let usage_cache_entries: usize = usage_cache.values().map(HashMap::len).sum();
    // 会话创建时 set_sentence_association 已触发 shared_sentence_model 加载：
    // 查询同一资源路径的进程内模型缓存，确认 4.5 MiB 模型真的被读取且解析成功，而不是只打开开关。
    let model_loaded = neural_keyboard && msime_engine::sentence_model_loaded(&model_path);
    SENTENCE_MODEL_LOADED.with(|c| c.set(model_loaded));
    SENTENCE_MODEL_LOAD_US.with(|c| c.set(msime_engine::sentence_model_load_micros()));

    sentence_cache_reset();
    ENGINE.with(|cell| {
        // 先丢弃旧会话（会写下学习并归还连接），再放入新会话
        let reranker = Reranker::load(&resources.join("msime-rerank.bin"));
        let sentence_reranker = if neural_keyboard {
            msime_engine::shared_sentence_model(&model_path).map(msime_engine::SentenceReranker::new)
        } else {
            None
        };
        let sentence_model_path = sentence_reranker
            .as_ref()
            .map(|_| model_path.to_string_lossy().into_owned());
        let bigram_table = NgramTable::shared(&paths.dictionary("msime-bigram.bin"));
        let next_word_index = msime_engine::NextWordIndex::load(&paths.dictionary("msime-nextword.bin"))
            .or_else(|| msime_engine::NextWordIndex::load(&resources.join("msime-nextword.bin")));
        // 优先与 Session 共用运行代次里的同一份 `.qj`（同一 inode 的页缓存），
        // 避免纠错探针把 APK/assets 里的第二份 19MB 索引也读进页缓存。
        let qj_path = {
            let runtime = paths.dictionary("msime-pinyin.qj");
            if runtime.is_file() { runtime } else { resources.join("msime-pinyin.qj") }
        };
        let correction_index = crate::correction::CorrectionIndex::load(&qj_path);
        let context_rerank_enabled = !diag("MILANIME_NO_CONTEXT_RERANK");
        let context_charlm = if context_rerank_enabled && !diag("MILANIME_NO_CONTEXT_LM") {
            let p = paths.dictionary("msime-contextlm.bin");
            let p = if p.is_file() { p } else { resources.join("msime-contextlm.bin") };
            ContextCharLm::load(&p)
        } else {
            None
        };
        let word_attrs = crate::word_attrs::WordAttrs::load(&{
            let p = paths.dictionary("msime-word-attrs.tsv");
            if p.is_file() { p } else { resources.join("msime-word-attrs.tsv") }
        });
        let context_lm_margin = std::env::var("MILANIME_CONTEXT_LM_MARGIN")
            .ok()
            .and_then(|v| v.parse::<f64>().ok())
            .filter(|v| *v > 0.0)
            .unwrap_or(crate::context_reranker::DEFAULT_LM_MARGIN);
        *cell.borrow_mut() = Some(Engine {
            dict_dir: dict_dir.to_owned(),
            paths,
            session,
            _access: access,
            learning,
            reranker,
            sentence_reranker,
            sentence_model_path,
            last_sentence_key: None,
            context: String::new(),
            full_context: String::new(),
            prev_sentence: String::new(),
            word_attrs,
            last_rerank_key: None,
            expanded_initial: None,
            snapshot_valid: false,
            sentence_pending: false,
            synth_phrases: Vec::new(),
            bigram_table,
            next_word_index,
            correction_index,
            context_charlm,
            context_rerank_enabled,
            context_lm_margin,
            snapshot_leader_weight: 0,
            snapshot_cuoyin_target_weight: 0,
            snapshot_weights: Vec::with_capacity(MAX_CANDIDATES),
            snapshot_buf: UiSnapshot::default(),
            seen_buckets: CandidateDedup::new(),
            usage_db_path: user_db_path,
            usage_cache,
            usage_cache_entries,
            usage_any_learned,
            usage_writer: None,
            recent_commits: VecDeque::new(),
            last_key_at: None,
            rescore_started_at: None,
        });
    });
    true
}

/// pushKey：推入一个按键，返回当前候选列表（UTF-8 字符串）。
///
/// 按键约定与 KeyboardView 一致：
/// - "a".."z"：交给 session.character(byte, false)
/// - "backspace"：交给 session.command(Command::Backspace)
/// - " "（空格）：阶段 4 暂不处理；空格上屏语义属于 select(0)，在阶段 6 由上层调用 select 实现
/// 其它值忽略。未 init 时返回空数组。
pub fn push_key(key: &str) -> Vec<String> {
    ENGINE.with(|cell| {
        let mut borrow = cell.borrow_mut();
        let Some(engine) = borrow.as_mut() else {
            return Vec::new();
        };
        apply_key(engine, key);
        let pre = engine.session.display_snapshot().preedit;
        let bytes = pre.as_bytes();
        if bytes.len() == 1 && bytes[0].is_ascii_lowercase() && engine.expanded_initial.as_deref() != Some(pre.as_str()) {
            engine.expanded_initial = Some(pre);
            engine.session.expand_initial_candidates();
        } else if !(bytes.len() == 1 && bytes[0].is_ascii_lowercase()) {
            engine.expanded_initial = None;
        }
        engine
            .session
            .display_snapshot()
            .candidates
            .iter()
            .take(MAX_CANDIDATES)
            .map(|item| item.word.to_string())
            .collect()
    })
}

/// 把按键送进会话（push_key 与 push_key_snapshot 共用）
fn apply_key(engine: &mut Engine, key: &str) {
    // 任何按键（含退格）都会改变组字状态，清除单字母展开标记，下一次快照按需重新展开。
    engine.expanded_initial = None;
    engine.snapshot_valid = false;
    engine.sentence_pending = false;
    match key {
        "backspace" => {
            engine.session.command(Command::Backspace);
        }
        " " => {}
        _ => {
            // 接受单个 ASCII 字母，统一按小写进入组字（物理键盘/大写输入不再被丢弃）。
            let mut chars = key.chars();
            if let (Some(c), None) = (chars.next(), chars.next()) {
                if c.is_ascii_alphabetic() {
                    engine.session.character(c.to_ascii_lowercase() as u8, false);
                }
            }
        }
    }
}

/// 一次展示快照打包的结果：候选栏刷新所需的全部信息，只走一次 display_snapshot()
#[derive(Default, Clone)]
pub struct UiSnapshot {
    pub composing: bool,
    pub prediction: bool,
    pub preedit: String,
    pub candidates: Vec<String>,
    /// 与 candidates 一一对应的来源标签（CAND_SOURCE_*）。
    pub sources: Vec<u8>,
    /// 首选是否为完整匹配输入拼音的词库整词（四字成语等）：句模型不改写该强命中。
    pub exact_dict_leader: bool,
}

/// 单字母输入（d/s/n/a…）引擎默认只查首字母表前 24 行；扩展宿主接口会把它展开为
/// 该首字母字典的全部可用单字，随后 snapshot_of/去重/MAX_CANDIDATES=40 统一截取。
/// 多字母输入不触发，避免每次按键重复 refresh_prefix_candidates 的开销。
/// v0.9.98：基于已算好的 snapshot_buf.preedit 展开单字母，避免为了读一个 preedit 再调
/// 一次昂贵的 session.display_snapshot()。返回是否新发起展开（调用方需重新 snapshot_of_into）。
fn expand_single_letter_from_buf(engine: &mut Engine) -> bool {
    let single = {
        let pre = engine.snapshot_buf.preedit.as_str();
        let bytes = pre.as_bytes();
        if engine.snapshot_buf.composing && bytes.len() == 1 && bytes[0].is_ascii_lowercase() {
            if engine.expanded_initial.as_deref() == Some(pre) {
                false
            } else {
                engine.expanded_initial = Some(pre.to_owned());
                true
            }
        } else {
            engine.expanded_initial = None;
            false
        }
    };
    // v0.9.101：只展开足够覆盖展示上限 40 + 去重/过滤余量的行（80，原 160），继续减少大 Vec 克隆。
    single && engine.session.expand_initial_candidates_limited(80)
}

/// 混合前缀输入：前面的分段都是完整音节（或 zh/ch/sh 声母），末段是单个声母字母。
/// 例：da'g、an'x、ni'h、sh'g。这类输入应按「整音节 + 末音节补全」取候选；
/// 整串简拼直查把每个字母当独立声母会召回「档案馆 / 安宁县 / 烧火棍」等音节数不符的词，需剔除。
fn mixed_trailing_initial_segments(preedit: &str) -> Option<usize> {
    if !preedit.contains('\'') {
        return None;
    }
    let mut count = 0usize;
    let mut last = "";
    for seg in preedit.split('\'') {
        if seg.is_empty() {
            return None;
        }
        if count > 0 {
            if last.len() < 2 {
                return None;
            }
            if !(last == "zh" || last == "ch" || last == "sh"
                || msime_engine::is_complete_pinyin_input(last))
            {
                return None;
            }
        }
        last = seg;
        count += 1;
    }
    if count < 2 || last.len() != 1 || !last.as_bytes()[0].is_ascii_lowercase() {
        return None;
    }
    // a/e/o 本身就是完整零声母音节：zhong'guo'o / shi'jie'e 是重复尾字母笔误，不是「完整音节 + 末声母」。
    if matches!(last, "a" | "e" | "o") {
        return None;
    }
    Some(count)
}

/// 混合前导声母输入：首段是声母缩写（单字母或 zh/ch/sh），其余各段都是完整音节。
/// 例：s'chen、z'guo、sh'cheng。与「完整音节 + 末尾声母」（mixed_trailing_initial_segments）互为镜像；
/// 简拼读法（深沉 shen'chen）与模糊音读法（生成 sheng'cheng）都读完了整条输入，是同级合法候选。
fn mixed_leading_initial_full_tail(preedit: &str) -> bool {
    if !preedit.contains('\'') {
        return false;
    }
    let mut segs = preedit.split('\'');
    let Some(first) = segs.next() else {
        return false;
    };
    let first_is_initial = (first.len() == 1
        && first.as_bytes()[0].is_ascii_lowercase()
        && !matches!(first, "a" | "e" | "o"))
        || matches!(first, "zh" | "ch" | "sh");
    if !first_is_initial {
        return false;
    }
    let mut tail = 0usize;
    for seg in segs {
        if seg.len() < 2
            || !(matches!(seg, "zh" | "ch" | "sh") || msime_engine::is_complete_pinyin_input(seg))
        {
            return false;
        }
        tail += 1;
    }
    tail > 0
}

/// 混合前导声母输入下，把简拼（JIANPIN）与模糊音（FUZZY）整词按词频同台排序。
/// 上游先把非模糊简拼词全部排在模糊词之前，会让「邵辰/水陈/神尘」这类低频词压住
/// 「生成/声称/商城/速成」等高频模糊整词（s'chen）。仅在这两类候选之间按权重降序重排，
/// 同权保持上游顺序（sort_by 稳定）。
fn merge_jianpin_fuzzy_by_weight(snap: &mut UiSnapshot, weights: &[(u64, i64)]) {
    let n = snap.candidates.len().min(snap.sources.len());
    let mut positions: Vec<usize> = Vec::new();
    let mut items: Vec<(String, u8, i64)> = Vec::new();
    for i in 0..n {
        let src = snap.sources[i];
        if src == CAND_SOURCE_JIANPIN || src == CAND_SOURCE_FUZZY {
            positions.push(i);
            items.push((
                snap.candidates[i].clone(),
                src,
                lookup_snapshot_weight(weights, snap.candidates[i].as_str()),
            ));
        }
    }
    if items.len() < 2 {
        return;
    }
    items.sort_by(|a, b| b.2.cmp(&a.2));
    for (pos, (word, src, _)) in positions.into_iter().zip(items) {
        snap.candidates[pos] = word;
        snap.sources[pos] = src;
    }
}

/// 当前按键串的形状（每次快照只算一次，避免逐候选重复切分/分配）。
struct InputShape {
    raw: String,
    complete: bool,
    has_repeat: bool,
    pure_initial: bool,
}

impl InputShape {
    fn from_preedit(preedit: &str) -> Self {
        let raw: String = preedit
            .bytes()
            .filter(|b| b.is_ascii_lowercase())
            .map(char::from)
            .collect();
        let complete = !raw.is_empty() && msime_engine::is_complete_pinyin_input(&raw);
        let has_repeat = raw.as_bytes().windows(2).any(|w| w[0] == w[1]);
        let pure_initial = preedit.contains('\'')
            && preedit.split('\'').all(|seg| seg.len() <= 1);
        Self { raw, complete, has_repeat, pure_initial }
    }
}

/// 两个纯字母拼音串是否至多相差一次编辑（增/删/改/相邻换位）。
/// 用来确认候选“读的是整条输入改一个键”，而不是只读了前面几个音节、把剩余按键丢掉的普通前缀。
fn within_one_edit(raw: &str, read: &str) -> bool {
    let a = raw.as_bytes();
    let b = read.as_bytes();
    let (la, lb) = (a.len(), b.len());
    if la.abs_diff(lb) > 1 || la == 0 || lb == 0 {
        return false;
    }
    if la == lb {
        let mut i = 0usize;
        while i < la && a[i] == b[i] {
            i += 1;
        }
        if i == la {
            return true;
        }
        // 单次替换，或一次相邻换位。
        if a[i + 1..] == b[i + 1..] {
            return true;
        }
        i + 1 < la && a[i] == b[i + 1] && a[i + 1] == b[i] && a[i + 2..] == b[i + 2..]
    } else {
        let (short, long) = if la < lb { (a, b) } else { (b, a) };
        let mut i = 0usize;
        while i < short.len() && short[i] == long[i] {
            i += 1;
        }
        short[i..] == long[i + 1..]
    }
}

/// 末音节是完整音节被更长音节扩展（如 da'yu → da'yue）：属于前缀补全而非简拼缩写。
fn is_terminal_syllable_extension(pinyin: &str, canonical: &str) -> bool {
    let short: Vec<&str> = pinyin.split('\'').filter(|s| !s.is_empty()).collect();
    let full: Vec<&str> = canonical.split('\'').filter(|s| !s.is_empty()).collect();
    if short.len() < 2 || short.len() != full.len() {
        return false;
    }
    if short[..short.len() - 1] != full[..full.len() - 1] {
        return false;
    }
    let s = short[short.len() - 1];
    let f = full[full.len() - 1];
    s.len() >= 2
        && f.len() > s.len()
        && f.starts_with(s)
        && msime_engine::is_complete_pinyin_input(s)
}

fn classify_candidate(
    preedit: &str,
    shape: &InputShape,
    item: &msime_engine::WordItem,
    source: CandidateSource,
    prediction: bool,
) -> u8 {
    if prediction {
        return CAND_SOURCE_PREDICTION;
    }
    // 末尾重复字母笔误（如 wan'shang'hao'o）的字面句即使被模糊规则标成 fuzzy，
    // 也不能占主层压过删去重复字母后的纠错词（晚上好）。
    if item.sentence_association
        && source != CandidateSource::Database
        && item.corrected_from.is_empty()
        && !shape.pure_initial
        && crate::host_policy::has_doubled_tail_letter(preedit)
    {
        return CAND_SOURCE_DYNAMIC;
    }
    if item.fuzzy {
        // 单字母展开（如 s）时引擎会把首字母词标为 fuzzy；它们只能留在后层，
        // 否则会挤掉展开出的单字（s 的前 40 应全部是单字）。
        if preedit.len() == 1 {
            return CAND_SOURCE_COMPLETION;
        }
        // 模糊前缀兜底只消费了输入字母的严格前缀（如 nihkao 的 ni'h → 厉害）：
        // 它没有读完整条输入，不能占主层压过整词纠错；降到最低前缀桶保留兜底。
        let raw_letters = preedit.bytes().filter(|b| b.is_ascii_lowercase());
        let pinyin_letters = item.pinyin.bytes().filter(|b| b.is_ascii_lowercase());
        if pinyin_letters.clone().next().is_some()
            && !raw_letters.clone().eq(pinyin_letters.clone())
            && letters_starts_with(raw_letters, pinyin_letters)
        {
            return CAND_SOURCE_PREFIX;
        }
        return CAND_SOURCE_FUZZY;
    }
    if !item.corrected_from.is_empty() {
        return CAND_SOURCE_CORRECTION;
    }
    let word = item.word.as_str();
    let has_han = word.chars().any(|c| ('\u{4e00}'..='\u{9fff}').contains(&c));
    let has_ascii = word.chars().any(|c| c.is_ascii_alphabetic());
    if has_han && has_ascii {
        return CAND_SOURCE_MIXED;
    }
    if !has_han && has_ascii {
        return CAND_SOURCE_MIXED;
    }
    let raw = preedit.bytes().filter(|b| b.is_ascii_lowercase());
    // 整句候选按真实输入路径归类：全拼整句（canonical 与输入字母一致）为精确来源，
    // 多字母纯声母简拼合成整句（输入无元音）为简拼来源；二者都是正常候选，不应当作动态变体。
    // 其余整句（纠错/替代/兜底/联想）才是动态来源，由 Kotlin 配额层限制其不得压过正常首选。
    if item.sentence_association && has_han {
        if !item.canonical_pinyin.is_empty()
            && (item.source == CandidateSource::Database || same_syllable_segments(preedit, item.canonical_pinyin.as_str()))
        {
            let canon = item.canonical_pinyin.bytes().filter(|b| b.is_ascii_lowercase());
            if raw.clone().eq(canon) {
                // 短生成整句（如 zongguo →「纵谷哦」）不得冒充精确词压住模糊/补全词。
                // 重复尾字母笔误（zhong'guo'o →「中国哦」、shi'jie'e →「世界额」）的字面句
                // 只是把多打的一个零声母音节硬拼成“哦/额”，必须降到动态层，让删去重复字母的
                // 纠错整词（中国/世界）在纠错桶中居首；长整句（≥4 字）与词库成词仍保持精确来源。
                if crate::host_policy::has_doubled_tail_letter(preedit) && source != CandidateSource::Database {
                    return CAND_SOURCE_DYNAMIC;
                }
                if word.chars().count() >= 4 || source == CandidateSource::Database {
                    return CAND_SOURCE_EXACT;
                }
            }
        }
        // v0.9.99：不再每候选分配 Vec<u8> 收集 raw_letters；直接流式判断 4..=8 位纯声母简拼。
        let mut n = 0usize;
        let mut pure = true;
        for b in preedit.bytes() {
            if !b.is_ascii_lowercase() {
                continue;
            }
            n += 1;
            if matches!(b, b'a' | b'e' | b'i' | b'o' | b'u') {
                pure = false;
            }
        }
        let pure_initialism = (4..=8).contains(&n) && pure;
        if pure_initialism && source == CandidateSource::Generated {
            return CAND_SOURCE_JIANPIN;
        }
    }
    // 行内日期/时间/星期等 Generated 非整句建议保持原位置（如 sj 的“时间/下午…”），
    // 它们不是纠错/模糊候选，也不应被硬分层挤到 40 名之外。
    if source == CandidateSource::Generated
        && !item.sentence_association
        && raw.clone().eq(item.pinyin.bytes().filter(|b| b.is_ascii_lowercase()))
    {
        return CAND_SOURCE_INLINE;
    }
    if item.sentence_association
        || matches!(
            source,
            CandidateSource::Generated
                | CandidateSource::NeuralKeyboard
                | CandidateSource::Collocation
                | CandidateSource::QuickPhrase
                | CandidateSource::Fallback
        )
    {
        return CAND_SOURCE_DYNAMIC;
    }
    // v0.9.103：不再把所有 canonical != 输入的行笼统归为“简拼”。
    // vendor 对前缀补全（如 zhong'guo'o 的「中国」、ni'hao 的「你还」）和未标记纠错的近似读法
    // 也会返回 Database 行；若它们被当作精确/简拼桶，Kotlin 的纠错提升或频次就会让非精确读法压过精确候选。
    let pinyin = item.pinyin.bytes().filter(|b| b.is_ascii_lowercase());
    let canon = item.canonical_pinyin.bytes().filter(|b| b.is_ascii_lowercase());
    if raw.clone().eq(canon.clone()) {
        return CAND_SOURCE_EXACT;
    }
    let abbreviated = is_segment_abbreviation(item.pinyin.as_str(), item.canonical_pinyin.as_str())
        || fuzzy_initialism_matches(item.pinyin.as_str(), item.canonical_pinyin.as_str());
    if raw.clone().eq(pinyin.clone()) {
        return if is_terminal_syllable_extension(item.pinyin.as_str(), item.canonical_pinyin.as_str()) {
            // 末音节完整但被更长音节扩展（da'yu → 大约 da'yue）：是同拼写前缀补全，
            // 放补全桶排在精确同音词之后，不能冒充简拼挤到精确词前面。
            CAND_SOURCE_COMPLETION
        } else if abbreviated {
            CAND_SOURCE_JIANPIN
        } else {
            // 输入全部读完、候选是更长词（如 ni'hao → 你好像）：作为补全桶，排在精确之后。
            CAND_SOURCE_COMPLETION
        };
    }
    if letters_starts_with(raw.clone(), pinyin.clone()) {
        // 候选读音比用户实际按键短（如 xiexe→谢谢 只读了 xie'x，zhongguoo→中国 只读了 zhong'guo）：
        // 绝不能因为只看了一部分按键就冒充简拼/精确候选。
        // 只有“整条输入改一个键（含重复多打）”且候选是成词（≥2 汉字）时才进纠错桶；
        // 只读了前面音节的单字/残词（如 nihkao→您、你还）仍按前缀兜底，不能挤进纠错桶冒充整词纠错。
        let word_chars = item.word.chars().count();
        // 栈上缓冲拼出规范字母串，避免为每个前缀候选分配 String。
        let mut canon_buf = [0u8; 64];
        let mut canon_len = 0usize;
        let mut canon_fits = true;
        for b in item.canonical_pinyin.bytes() {
            if b.is_ascii_lowercase() {
                if canon_len >= canon_buf.len() {
                    canon_fits = false;
                    break;
                }
                canon_buf[canon_len] = b;
                canon_len += 1;
            }
        }
        let canon_letters = std::str::from_utf8(&canon_buf[..canon_len]).unwrap_or("");
        let whole_input_correction = canon_fits
            && word_chars >= 2
            && (!shape.complete || shape.has_repeat)
            && (crate::host_policy::is_repeated_extra_letter(&shape.raw, canon_letters)
                || within_one_edit(&shape.raw, canon_letters));
        return if whole_input_correction {
            CAND_SOURCE_CORRECTION
        } else {
            CAND_SOURCE_PREFIX
        };
    }
    if letters_starts_with(pinyin.clone(), raw.clone())
        || letters_starts_with(canon.clone(), raw.clone())
    {
        // 拼音本身是规范音节的简写（xie'x、ni'h、w'm'y'q）仍按简拼主桶；
        // 否则只是“只读了一部分输入”的前缀/扩展候选。
        return if abbreviated {
            CAND_SOURCE_JIANPIN
        } else {
            CAND_SOURCE_PREFIX
        };
    }
    // 既不是精确全拼、也不是简拼/补全/前缀。只有“成词且整条输入只差一次编辑”的读法
    // 才归纠错桶；其余只读了部分输入的音节/残词（如 nihkao 的「您」、你还）放最低前缀桶。
    let word_chars = word.chars().count();
    let mut canon_buf = [0u8; 64];
    let mut canon_len = 0usize;
    let mut canon_fits = true;
    for b in item.canonical_pinyin.bytes() {
        if b.is_ascii_lowercase() {
            if canon_len >= canon_buf.len() {
                canon_fits = false;
                break;
            }
            canon_buf[canon_len] = b;
            canon_len += 1;
        }
    }
    let canon_letters = std::str::from_utf8(&canon_buf[..canon_len]).unwrap_or("");
    if canon_fits
        && word_chars >= 2
        && !shape.pure_initial
        && (!shape.complete || shape.has_repeat)
        && within_one_edit(&shape.raw, canon_letters)
    {
        CAND_SOURCE_CORRECTION
    } else {
        CAND_SOURCE_PREFIX
    }
}

/// 生成整句的规范音节切分必须与当前展示的输入切分一致，才能视为「读完整条输入」的精确整句；
/// 如 ka'yi'xia 与 ka'yi'xi'a 字母串相同但音节数不同，后者只是另一条切分的兜底整句，不能冒充精确候选。
fn same_syllable_segments(preedit: &str, canonical: &str) -> bool {
    if !preedit.contains('\'') {
        return true;
    }
    let mut left = preedit.split('\'').filter(|seg| !seg.is_empty());
    let mut right = canonical.split('\'').filter(|seg| !seg.is_empty());
    loop {
        match (left.next(), right.next()) {
            (None, None) => return true,
            (Some(a), Some(b)) if a.eq_ignore_ascii_case(b) => {}
            _ => return false,
        }
    }
}

/// short 是 long 的非空字母前缀。
fn letters_starts_with<L, S>(long: L, short: S) -> bool
where
    L: Iterator<Item = u8>,
    S: Iterator<Item = u8>,
{
    let mut long = long;
    let mut short = short;
    let Some(first) = short.next() else {
        return false;
    };
    if long.next() != Some(first) {
        return false;
    }
    short.all(|b| long.next() == Some(b))
}

/// `h'l'l` 对 `hui'lai'le`、`xie'x` 对 `xie'xie`：每个音节都是完整音节的非空前缀。
fn is_segment_abbreviation(pinyin: &str, canonical: &str) -> bool {
    if pinyin.is_empty() || canonical.is_empty() {
        return false;
    }
    let mut short = pinyin.split('\'');
    let mut full = canonical.split('\'');
    let mut any_shorter = false;
    loop {
        match (short.next(), full.next()) {
            (None, None) => break,
            (Some(s), Some(c)) if !s.is_empty() && !c.is_empty() && c.starts_with(s) => {
                if s.len() < c.len() {
                    any_shorter = true;
                }
            }
            _ => return false,
        }
    }
    any_shorter
}

/// 模糊声母简拼：键入字母逐个允许平翘舌展开（z→zh、c→ch、s→sh）后，
/// 与规范全拼各音节首字母串一致。例：sgf 展开 s→sh 对齐 jp=shgf 的「神火股份」。
fn fuzzy_initialism_matches(pinyin: &str, canonical: &str) -> bool {
    // v0.9.129：栈上数组完成匹配（最多 10 个键入字母 / 20 个规范音节首字母），
    // 每候选零 Vec 分配；原先每个候选构造 typed/initials/reachable/next 4~5 个 Vec，
    // 是快照阶段每键数百次分配的主因之一。
    let mut typed = [0u8; 10];
    let mut typed_len = 0usize;
    for b in pinyin.bytes() {
        if b.is_ascii_lowercase() {
            if typed_len >= typed.len() {
                return false;
            }
            typed[typed_len] = b;
            typed_len += 1;
        }
    }
    if typed_len == 0 {
        return false;
    }
    let mut initials = [0u8; 20];
    let mut initials_len = 0usize;
    for syllable in canonical.split('\'').filter(|s| !s.is_empty()) {
        let Some(&first) = syllable.as_bytes().first() else {
            return false;
        };
        if !first.is_ascii_lowercase() || initials_len >= initials.len() {
            return false;
        }
        initials[initials_len] = first;
        initials_len += 1;
    }
    if initials_len < typed_len || initials_len > typed_len * 2 {
        return false;
    }
    let mut reachable = [false; 21];
    let mut next = [false; 21];
    reachable[0] = true;
    for &b in &typed[..typed_len] {
        next[..=initials_len].fill(false);
        for i in 0..=initials_len {
            if !reachable[i] {
                continue;
            }
            let mut mark = |part: &[u8]| {
                let end = i + part.len();
                if end <= initials_len && initials[i..end] == *part {
                    next[end] = true;
                }
            };
            match b {
                b'z' => {
                    mark(b"z");
                    mark(b"zh");
                }
                b'c' => {
                    mark(b"c");
                    mark(b"ch");
                }
                b's' => {
                    mark(b"s");
                    mark(b"sh");
                }
                _ => mark(&[b]),
            }
        }
        reachable[..=initials_len].copy_from_slice(&next[..=initials_len]);
        if !reachable[..=initials_len].iter().any(|&hit| hit) {
            return false;
        }
    }
    reachable[initials_len]
}

#[inline]
fn word_hash_u64(word: &str) -> u64 {
    let (ah, bh) = hash_bytes_pair(word.as_bytes(), 0xcbf29ce484222325, 0x243f6a8885a308d3);
    ah ^ bh.rotate_left(29) ^ (word.len() as u64).wrapping_mul(0x9e3779b97f4a7c15)
}

/// 按词面哈希从当前快照词频表取静态词频；合成/未知候选返回 0。
#[inline]
fn lookup_snapshot_weight(table: &[(u64, i64)], word: &str) -> i64 {
    if table.is_empty() {
        return 0;
    }
    let h = word_hash_u64(word);
    table
        .iter()
        .find(|(hash, _)| *hash == h)
        .map(|(_, weight)| *weight)
        .unwrap_or(0)
}

/// v0.9.99：复用已有 String 的堆缓冲写入候选词，避免每键为 40 个候选重新分配。
#[inline]
fn write_string_at(out: &mut Vec<String>, idx: usize, value: &str) {
    if let Some(slot) = out.get_mut(idx) {
        slot.clear();
        slot.push_str(value);
    } else {
        out.push(value.to_owned());
    }
}


/// 完整匹配输入拼音的词库整词（非整句合成/纠错/模糊）：四字成语等词典条目应优先于逐词拼出的同音句。
/// 输入完整命中词库同词同音（不考虑权重阈值）；用于保护低权但真实的词库整词首选
/// 不被异步句模型替换（如「年年有余」权重仅 13，但确为词库四字词）。
fn is_exact_dictionary_entry(preedit: &str, item: &msime_engine::WordItem) -> bool {
    if item.sentence_association
        || item.fuzzy
        || !item.corrected_from.is_empty()
        || item.word.chars().count() < 2
    {
        return false;
    }
    let raw = preedit.bytes().filter(|b| b.is_ascii_lowercase());
    let canon = item.canonical_pinyin.bytes().filter(|b| b.is_ascii_lowercase());
    raw.clone().eq(canon.clone()) && raw.clone().next().is_some()
}

fn is_full_dictionary_hit(preedit: &str, item: &msime_engine::WordItem) -> bool {
    if item.weight < MIN_FULL_DICTIONARY_HIT_WEIGHT {
        return false;
    }
    if is_exact_dictionary_entry(preedit, item) {
        return true;
    }
    if item.sentence_association
        || item.fuzzy
        || !item.corrected_from.is_empty()
        || item.word.chars().count() < 2
    {
        return false;
    }
    // 简拼整词（如 g'l'd'q -> 格力电器、sgf 经 s→sh 模糊展开 -> 神火股份）：
    // 候选读音与输入逐段缩写，或键入缩写可经模糊声母展开对齐规范全拼首字母串。
    let raw = preedit.bytes().filter(|b| b.is_ascii_lowercase());
    let typed_py = item.pinyin.bytes().filter(|b| b.is_ascii_lowercase());
    raw.eq(typed_py)
        && (is_segment_abbreviation(&item.pinyin, &item.canonical_pinyin)
            || fuzzy_initialism_matches(&item.pinyin, &item.canonical_pinyin))
}

/// 把完整词库命中稳定前置到同层候选前，保持其余候选相对顺序不变。
///
/// 模糊整词（如 sen'huo'gu'fen → 神火股份）不再由宿主额外标记为“完整命中”：
/// 水杉引擎的 `yield_stand_in_sentence_to_fuzzy_rows` / `lead_whole_fuzzy_before_completion`
/// 已在原始行顺序中保证覆盖全部输入的模糊词库整词不被同音整句或更长补全压住。
/// 宿主只在 `snapshot_of_into` 保留权重感知后置（处理补全词/简拼词与模糊候选的跨层竞争），
/// 不再重复维护一套“模糊整词完整命中”判定。
fn promote_full_dictionary_hits(
    snap: &mut UiSnapshot,
    flags: &[bool; CANDIDATE_POOL_LIMIT],
    exact_flags: &mut [bool; CANDIDATE_POOL_LIMIT],
) -> bool {
    let n = snap.candidates.len().min(CANDIDATE_POOL_LIMIT);
    let hits = flags[..n].iter().filter(|&&f| f).count();
    if hits == 0 {
        return false;
    }
    if hits == n {
        return true;
    }
    let mut order = [0usize; CANDIDATE_POOL_LIMIT];
    let mut w = 0usize;
    for (i, &flag) in flags[..n].iter().enumerate() {
        if flag { order[w] = i; w += 1; }
    }
    for (i, &flag) in flags[..n].iter().enumerate() {
        if !flag { order[w] = i; w += 1; }
    }
    if !(0..n).all(|i| order[i] == i) {
        let mut dest = [0usize; CANDIDATE_POOL_LIMIT];
        for (new_pos, &old_idx) in order[..n].iter().enumerate() {
            dest[old_idx] = new_pos;
        }
        apply_permutation(&mut snap.candidates[..n], &dest[..n]);
        apply_permutation(&mut snap.sources[..n], &dest[..n]);
        apply_permutation(&mut exact_flags[..n], &dest[..n]);
    }
    true
}

/// 纯简拼逐字拼接出的四字候选若只是“词 + 的/得/地/对/但”等虚词叠用（如 管理的的/过来了的），
/// 对用户没有实际组词价值，过滤掉，避免展开面板铺满同音垃圾组合。
fn is_low_quality_jianpin_completion(word: &str, item: &msime_engine::WordItem) -> bool {
    if !item.sentence_association || !item.canonical_pinyin.is_empty() {
        return false;
    }
    let chars: Vec<char> = word.chars().collect();
    if chars.len() != 4 {
        return false;
    }
    let is_particle = |c: char| matches!(c, '的' | '得' | '地' | '了' | '着' | '过' | '对' | '但' | '吗' | '呢' | '吧' | '啊');
    // 4 字纯简拼合成句第 3 字是“的/得/地”时，几乎都是“管理+的+等/都/到…”这类虚词拼接，无词库整词支撑。
    let particle_middle = matches!(chars[2], '的' | '得' | '地');
    let repeated_particle = chars.windows(2).any(|w| w[0] == w[1] && is_particle(w[0]));
    particle_middle || repeated_particle
}

/// 简拼输入尾随单个声母（如 g'l'd'd 的最后一个 d）：映射为最常见的高频虚词，用于补全“词库整词 + 的/了/吗”类短语。
fn trailing_particle_for_initial(initial: &str) -> Option<&'static str> {
    match initial {
        "d" => Some("的"),
        "l" => Some("了"),
        "m" => Some("吗"),
        "b" => Some("吧"),
        "a" => Some("啊"),
        "n" => Some("呢"),
        "y" => Some("呀"),
        "z" => Some("着"),
        "o" => Some("哦"),
        "g" => Some("过"),
        _ => None,
    }
}

/// 判断是否为纯声母简拼（每个分段恰好 1 个 ASCII 字母，如 g'l'd'd）。
fn is_pure_initial_preedit(preedit: &str) -> bool {
    let mut any = false;
    for seg in preedit.split('\'') {
        if seg.is_empty() { continue; }
        any = true;
        if seg.len() != 1 || !seg.as_bytes()[0].is_ascii_lowercase() { return false; }
    }
    any
}

/// 词库整词读音恰好是简拼输入去掉最后一个声母前缀时，返回补全后的短语（如 高利贷 + d → 高利贷的）。
fn synthesize_jianpin_particle_completion(preedit: &str, item: &msime_engine::WordItem) -> Option<String> {
    if !item.sentence_association && item.source == msime_engine::CandidateSource::Database
        && !item.fuzzy && item.corrected_from.is_empty()
        // 只给 2~3 字词补虚词（高利贷→高利贷的）；4 字词本身已是完整缩写，
        // 再拼“了/的”会造出「神火股份了」这类不存在的 5 字短语并挤掉真实词库整词（申购费率）。
        && (2..=3).contains(&item.word.chars().count())
        && is_pure_initial_preedit(preedit)
        && is_pure_initial_preedit(&item.pinyin)
    {
        let pre_segs: Vec<&str> = preedit.split('\'').filter(|s| !s.is_empty()).collect();
        let word_segs: Vec<&str> = item.pinyin.split('\'').filter(|s| !s.is_empty()).collect();
        if pre_segs.len() == word_segs.len() + 1 && pre_segs[..word_segs.len()] == word_segs[..] {
            let suffix = trailing_particle_for_initial(pre_segs[word_segs.len()])?;
            let word = item.word.as_str();
            if !word.ends_with(suffix) {
                return Some(format!("{word}{suffix}"));
            }
        }
    }
    None
}

/// 把当前引擎展示快照填充到 engine.snapshot_buf（候选 Vec/preedit/去重表跨键复用，保持原顺序/去重/40 上限）。
/// v0.9.99：普通全拼/联想路径直接借用 vendor 候选切片，不再调用 display_snapshot() 复制整份 SessionSnapshot
/// （候选 Vec、WordItem、sources/annotations/answers 多个 Vec、preedit/segmentation 等字符串）。
/// 纠错桶内的质量纪律：同一层里，词库整词（Database，如 nihkao→你好）排在生成猜句
/// （Generated，如 您靠）之前；其余相对顺序保持不变。必须在 enforce_snapshot_layers 之前调用，
/// 此时 `dict_rows` 与候选一一对应；分层稳定排序会保留桶内新顺序。
fn prefer_dictionary_rows_in_correction_bucket(
    snap: &mut UiSnapshot,
    dict_rows: &[bool],
    dict_hits: &mut [bool],
    exact_hits: &mut [bool],
) {
    let n = snap.candidates.len().min(snap.sources.len()).min(dict_rows.len()).min(CANDIDATE_POOL_LIMIT);
    let mut order = [0usize; CANDIDATE_POOL_LIMIT];
    let mut m = 0usize;
    // 先收集当前顺序下纠错桶里的词库整词，再收集纠错桶里的生成猜句。
    for want_dict in [true, false] {
        for i in 0..n {
            if snap.sources.get(i).copied().map(candidate_layer) == Some(2) && dict_rows[i] == want_dict {
                order[m] = i;
                m += 1;
            }
        }
    }
    if m < 2 {
        return;
    }
    let mut next = 0usize;
    let mut dest = [0usize; CANDIDATE_POOL_LIMIT];
    for i in 0..n {
        dest[i] = i;
    }
    for i in 0..n {
        if snap.sources.get(i).copied().map(candidate_layer) == Some(2) {
            dest[order[next]] = i;
            next += 1;
        }
    }
    apply_permutation(&mut snap.candidates[..n], &dest[..n]);
    apply_permutation(&mut snap.sources[..n], &dest[..n]);
    if dict_hits.len() >= n {
        apply_permutation(&mut dict_hits[..n], &dest[..n]);
        apply_permutation(&mut exact_hits[..n], &dest[..n]);
    }
}

/// 简拼桶内的质量纪律：同一层里，词库整词（Database，如 `sh'g'f'l`→申购费率）排在
/// 多词拼接的合成简拼整句（Generated，如 上海国富论）之前；无词库整词时合成句顺序保持不变。
fn prefer_dictionary_rows_in_jianpin_bucket(
    snap: &mut UiSnapshot,
    dict_rows: &[bool],
    dict_hits: &mut [bool],
    exact_hits: &mut [bool],
) {
    let n = snap.candidates.len().min(snap.sources.len()).min(dict_rows.len()).min(CANDIDATE_POOL_LIMIT);
    let mut positions = [0usize; CANDIDATE_POOL_LIMIT];
    let mut m = 0usize;
    for i in 0..n {
        if snap.sources.get(i).copied() == Some(CAND_SOURCE_JIANPIN) {
            positions[m] = i;
            m += 1;
        }
    }
    if m < 2 {
        return;
    }
    let mut dest = [0usize; CANDIDATE_POOL_LIMIT];
    for i in 0..n {
        dest[i] = i;
    }
    let mut next = 0usize;
    for want_dict in [true, false] {
        for &pos in &positions[..m] {
            if dict_rows[pos] == want_dict {
                // dest[旧下标] = 新下标；apply_permutation 按旧下标写入新位置。
                dest[pos] = positions[next];
                next += 1;
            }
        }
    }
    apply_permutation(&mut snap.candidates[..n], &dest[..n]);
    apply_permutation(&mut snap.sources[..n], &dest[..n]);
    if dict_hits.len() >= n {
        apply_permutation(&mut dict_hits[..n], &dest[..n]);
        apply_permutation(&mut exact_hits[..n], &dest[..n]);
    }
}

/// v0.9.135：把 `ni'h'b'j` 这类混合缩写切块查词并合成整句候选，插到快照最前。
/// 仅当 preedit 同时含完整音节与至少两个缩写段时触发；纯全拼/纯简拼不进入。
fn augment_abbrev_phrase_candidates(engine: &mut Engine) {
    engine.synth_phrases.clear();
    if !engine.snapshot_buf.composing
        || engine.snapshot_buf.prediction
        || engine.snapshot_buf.preedit.is_empty()
    {
        return;
    }
    let preedit = engine.snapshot_buf.preedit.clone();
    if !crate::abbrev_phrase::looks_like_abbrev_phrase(&preedit) {
        return;
    }
    let phrases = crate::abbrev_phrase::build_abbrev_phrases(
        &mut engine.session,
        &preedit,
        engine.bigram_table.as_deref(),
        engine.context_charlm.as_ref(),
    );
    if phrases.is_empty() {
        return;
    }
    const MAX_SYNTH: usize = 10;
    let mut inserted: Vec<String> = Vec::with_capacity(MAX_SYNTH);
    for w in phrases {
        if inserted.len() >= MAX_SYNTH {
            break;
        }
        inserted.push(w);
    }
    if inserted.is_empty() {
        return;
    }
    let insert_n = inserted.len();
    let old_cands = std::mem::take(&mut engine.snapshot_buf.candidates);
    let old_srcs = std::mem::take(&mut engine.snapshot_buf.sources);
    let mut new_c = Vec::with_capacity(MAX_CANDIDATES);
    let mut new_s = Vec::with_capacity(MAX_CANDIDATES);
    new_c.extend(inserted.iter().cloned());
    new_s.resize(insert_n, CAND_SOURCE_JIANPIN);
    let mut old_added = 0usize;
    for (word, src) in old_cands.into_iter().zip(old_srcs.into_iter()) {
        if new_c.len() >= MAX_CANDIDATES {
            break;
        }
        // 合成层已重排到前排的词从旧列表移除，避免重复；否则原候选若已是
        // 「你好北京」却排在别处，会因“已存在”跳过而挤不进 Top1。
        if inserted.iter().any(|x| x == &word) {
            continue;
        }
        new_c.push(word);
        new_s.push(src);
        old_added += 1;
        let _ = old_added;
    }
    engine.snapshot_buf.candidates = new_c;
    engine.snapshot_buf.sources = new_s;
    engine.snapshot_buf.exact_dict_leader = false;
    engine.synth_phrases = inserted;
}

fn snapshot_of_into(engine: &mut Engine) {
    let Engine {
        session,
        snapshot_buf: out,
        seen_buckets,
        snapshot_leader_weight: out_leader_weight,
        snapshot_cuoyin_target_weight: out_cuoyin_target_weight,
        snapshot_weights: out_weights,
        ..
    } = engine;
    let Some((prediction, cands)) = session.display_candidates_borrowed() else {
        // 九键网格等非 26 键路径：保留原有 display_snapshot 语义（宿主主路径不会走到）。
        let snap = session.display_snapshot();
        let preedit = snap.preedit.as_str();
        let pre_composing = !preedit.is_empty();
        let syllable_count = preedit.split('\'').filter(|seg| !seg.is_empty()).count();
        let keep_all_sentences = syllable_count >= 5;
        out.composing = pre_composing;
        out.prediction = snap.prediction;
        out.preedit.clear();
        if pre_composing {
            out.preedit.push_str(preedit);
        }
        out.sources.clear();
        out_weights.clear();
        seen_buckets.clear();
        // 每个分桶最多保留一条短整句（避免纠错整句先出现而把精确整句过滤掉）。
        let mut kept_sentence = [false; 5];
        let mut out_count = 0usize;
        let mut layer0_count = 0usize;
        for (idx, item) in snap.candidates.iter().enumerate() {
            if out_count >= CANDIDATE_POOL_LIMIT || layer0_count >= MAX_CANDIDATES {
                break;
            }
            let word = item.word.as_str();
            if word.is_empty() {
                continue;
            }
            if item.sentence_association && crate::candidate_hygiene::sentence_has_rare_han(word) {
                continue;
            }
            if item.sentence_association
                && matches!(item.source, CandidateSource::Generated)
                && word.chars().count() <= 3
                && item.weight < 0
            {
                continue;
            }
            let (ah, bh) = hash_bytes_pair(word.as_bytes(), 0xcbf29ce484222325, 0x243f6a8885a308d3);
            let h = ah ^ bh.rotate_left(29) ^ (word.len() as u64).wrapping_mul(0x9e3779b97f4a7c15);
            let (slot, duplicate) = seen_buckets.find(h, word, &out.candidates[..out_count]);
            if duplicate {
                continue;
            }
            let src = snap
                .candidate_sources
                .get(idx)
                .copied()
                .unwrap_or(item.source);
            let shape = InputShape::from_preedit(preedit);
            let src_code = classify_candidate(preedit, &shape, item, src, snap.prediction);
            let bucket = candidate_layer(src_code) as usize;
            if item.sentence_association && !keep_all_sentences {
                if kept_sentence[bucket] {
                    continue;
                }
                kept_sentence[bucket] = true;
            }
            write_string_at(&mut out.candidates, out_count, word);
            out.sources.push(src_code);
            out_weights.push((h, item.weight));
            seen_buckets.occupy(slot, out_count);
            out_count += 1;
            if bucket == 0 {
                layer0_count += 1;
            }
        }
        out.candidates.truncate(out_count);
        out.sources.truncate(out_count);
        enforce_snapshot_layers(out);
        out.candidates.truncate(MAX_CANDIDATES);
        out.sources.truncate(MAX_CANDIDATES);
        // 九键等非主路径：同样记录强候选/错音目标权重，避免错音与主路径口径不一致。
        let cuoyin_targets: Vec<&str> = crate::cuoyin::entries_for(preedit).map(|e| e.word).collect();
        let shape = InputShape::from_preedit(preedit);
        let mut leader = 0i64;
        let mut target = 0i64;
        for (idx, item) in snap.candidates.iter().enumerate() {
            if item.word.is_empty() || item.sentence_association {
                continue;
            }
            let src = snap.candidate_sources.get(idx).copied().unwrap_or(item.source);
            let src_code = classify_candidate(preedit, &shape, item, src, snap.prediction);
            if src_code == CAND_SOURCE_EXACT {
                leader = leader.max(item.weight);
            }
            if !cuoyin_targets.is_empty() && cuoyin_targets.iter().any(|w| *w == item.word.as_str()) {
                target = target.max(item.weight);
            }
            if idx + 1 >= MAX_CANDIDATES {
                break;
            }
        }
        *out_leader_weight = leader.max(0);
        *out_cuoyin_target_weight = target.max(0);
        return;
    };
    let preedit_cow = session.display_preedit_borrowed();
    let preedit = preedit_cow.as_ref();
    let pre_composing = !preedit.is_empty();
    let syllable_count = preedit.split('\'').filter(|seg| !seg.is_empty()).count();
    out.composing = pre_composing;
    out.prediction = prediction;
    out.preedit.clear();
    if pre_composing {
        out.preedit.push_str(preedit);
    }
    out.sources.clear();
    out_weights.clear();
    seen_buckets.clear();
    let shape = InputShape::from_preedit(preedit);
    // 简拼（每段单字母，如 mtyqq）即使出现相邻相同字母也不是笔误，仍需保留多条整句供排序。
    // 仅完整拼音的重复字母笔误（含长句尾多打 o）收敛为一条字面整句，避免近形整句把纠错词挤出前 5。
    let pure_initial_simplified = preedit
        .split('\'')
        .filter(|seg| !seg.is_empty())
        .all(|seg| seg.len() == 1);
    let keep_all_sentences = syllable_count >= 5 && (!shape.has_repeat || pure_initial_simplified);
    let mixed_trailing_initial = mixed_trailing_initial_segments(preedit);
    let mut mixed_initial_two_char_kept = 0usize;
    // 完整单音节且未显式隔音：若同时存在 canonical 无撇号、与 raw 完全相等的单字，
    // 则 li'ang 这类重切词组只是同拼写下的低频歧义，不应压过常用单字。
    let single_syllable_complete = !preedit.contains('\'')
        && shape.complete
        && cands.iter().any(|item| {
            matches!(item.source, CandidateSource::Database)
                && !item.fuzzy
                && item.corrected_from.is_empty()
                && !item.sentence_association
                && !item.canonical_pinyin.as_str().contains('\'')
                && item.canonical_pinyin.as_str().eq_ignore_ascii_case(shape.raw.as_str())
                && item.word.as_str().chars().count() == 1
        });
    let mut dict_hit_flags = [false; CANDIDATE_POOL_LIMIT];
    let mut dict_row_flags = [false; CANDIDATE_POOL_LIMIT];
    let mut exact_dict_flags = [false; CANDIDATE_POOL_LIMIT];
    let mut synth_front: Vec<String> = Vec::new();
    // 每个分桶最多保留一条短整句（避免纠错整句先出现而把精确整句过滤掉）。
    let mut kept_sentence = [false; 5];
    let mut out_count = 0usize;
    let mut layer0_count = 0usize;
    let mut top_fuzzy_weight = i64::MIN;
    let mut top_fuzzy_whole_word = false;
    let mut top_strong_weight = i64::MIN;
    // 错音门控只比较“同码精确词库词”的最高权重；补全/纠错候选（如 liuan 的六安市、
    // nuoda 的挪到）不参与，避免补全词权重虚高压住本来要召回的错音目标。
    let mut top_exact_weight = i64::MIN;
    // 纠错只能“加”不能“盖”：非法/重复尾字母等疑似错拼输入时，精确桶最多占 36 席，
    // 余下至少 4 席留给模糊/纠错桶；层 0 满额后继续扫描低层候选（不能直接 break，
    // 否则供应商候选表前面 40 条整句同音垃圾会把后面真正想纠的「晚上好」永久挡在池外）。
    // 单字母/两字母是正在逐键输入的声母或半音节（如 n → 40 单字、zh → 张/这），不是错拼；
    // 只有 3 个字母以上且不完整/含重复字母时才为纠错候选预留席位。
    let suspect_correction = !shape.pure_initial
        && shape.raw.len() >= 3
        && (!shape.complete || shape.has_repeat);
    let layer0_limit = if suspect_correction { MAX_CANDIDATES - 4 } else { MAX_CANDIDATES };
    for item in cands.iter() {
        if out_count >= CANDIDATE_POOL_LIMIT {
            break;
        }
        let word_cow = session.display_candidate_word(item, prediction);
        let word = word_cow.as_ref();
        if is_low_quality_jianpin_completion(word, item) {
            continue;
        }
        if synth_front.len() < 4 {
            if let Some(syn) = synthesize_jianpin_particle_completion(preedit, item) {
                if !synth_front.iter().any(|w| w == &syn) {
                    synth_front.push(syn);
                }
            }
        }
        if word.is_empty() {
            continue;
        }
        if single_syllable_complete
            && !matches!(item.source, CandidateSource::UserDatabase | CandidateSource::QuickPhrase)
            && item.weight < MIN_SINGLE_SYLLABLE_RESPLIT_WEIGHT
            && item.canonical_pinyin.as_str().contains('\'')
            && word.chars().filter(|c| ('\u{4E00}'..='\u{9FFF}').contains(c)).count() >= 2
        {
            continue;
        }
        if let Some(input_segments) = mixed_trailing_initial {
            if matches!(item.source, CandidateSource::Database) && word.chars().count() >= 2 {
                let canonical_segments = item
                    .canonical_pinyin
                    .as_str()
                    .split('\'')
                    .filter(|seg| !seg.is_empty())
                    .count();
                if canonical_segments != input_segments {
                    continue;
                }
                let word_chars = word.chars().count();
                let pure_han_word = word
                    .chars()
                    .all(|c| ('\u{4e00}'..='\u{9fff}').contains(&c));
                if pure_han_word && word_chars == input_segments {
                    // 完整音节 + 末声母：同一音节数的主力候选按词频取前 24 个，超配额的低频尾部
                    // 仍按 600 兜底。
                    // v0.9.227：raw 50 的高门槛只适用于二字节词；三字及以上整词同键候选本身
                    // 稀疏（如 deng'ji'l 的 登记了/登机了/等急了），套用二字节门槛会把低频但
                    // 常用的口语词整批筛掉，这里仅对二字节词保留 raw 50 门槛。
                    if word_chars == 2 && item.weight < MIN_MIXED_INITIAL_TWO_CHAR_WEIGHT {
                        continue;
                    }
                    if mixed_initial_two_char_kept >= MIXED_INITIAL_TWO_CHAR_QUOTA
                        && item.weight < MIN_MIXED_INITIAL_COMPLETION_WEIGHT
                    {
                        continue;
                    }
                    mixed_initial_two_char_kept += 1;
                } else if item.weight < MIN_MIXED_INITIAL_COMPLETION_WEIGHT {
                    continue;
                }
            }
        }
        if item.sentence_association && crate::candidate_hygiene::sentence_has_rare_han(word) {
            continue;
        }
        let src = item.source;
        if item.sentence_association
            && matches!(src, CandidateSource::Generated)
            && word.chars().count() <= 3
            && item.weight < 0
        {
            // 负权生成整句只是词库兜底的低质拼接（如 peng'yo → 捧哟 -11601），不得压住补全词。
            continue;
        }
        let (ah, bh) = hash_bytes_pair(word.as_bytes(), 0xcbf29ce484222325, 0x243f6a8885a308d3);
        let h = ah ^ bh.rotate_left(29) ^ (word.len() as u64).wrapping_mul(0x9e3779b97f4a7c15);
        let (slot, duplicate) = seen_buckets.find(h, word, &out.candidates[..out_count]);
        if duplicate {
            continue;
        }
        let src_code = classify_candidate(preedit, &shape, item, src, prediction);
        if src_code == CAND_SOURCE_FUZZY {
            if item.weight > top_fuzzy_weight {
                top_fuzzy_weight = item.weight;
                top_fuzzy_whole_word = src == CandidateSource::Database
                    && !item.sentence_association;
            }
        } else if (matches!(src_code, CAND_SOURCE_EXACT | CAND_SOURCE_COMPLETION)
            || (src_code == CAND_SOURCE_CORRECTION && suspect_correction))
            && !item.sentence_association
        {
            // 读法精确/补全的真实词库词才配把模糊整词后置；完整合法输入下的纠错候选（CORRECTION，
            // 如 xinqiyi 的辛弃疾）不能凭静态词频压掉覆盖全部输入的模糊整词（水杉 0.11.0 #12598 同类）；
            // 输入本身像错拼（不完整/重复字母）时保留纠错候选的强候选资格，避免 sahng → 上 被模糊词淹没。
            // Generated 合成整句（如 sen'huo'gu'fen 的「森或股份 / 文火股份」）即使权重略高，
            // 也不能把高权词库整词「神火股份」压到补全层。
            top_strong_weight = top_strong_weight.max(item.weight);
        }
        if src_code == CAND_SOURCE_EXACT && !item.sentence_association {
            top_exact_weight = top_exact_weight.max(item.weight);
        }
        let bucket = candidate_layer(src_code) as usize;
        if bucket == 0 && layer0_count >= layer0_limit {
            continue;
        }
        if item.sentence_association && !keep_all_sentences {
            if kept_sentence[bucket] {
                continue;
            }
            kept_sentence[bucket] = true;
        }
        write_string_at(&mut out.candidates, out_count, word);
        out.sources.push(src_code);
        out_weights.push((h, item.weight));
        if bucket == 0 && is_full_dictionary_hit(preedit, item) {
            dict_hit_flags[out_count] = true;
        }
        if matches!(src, CandidateSource::Database) {
            dict_row_flags[out_count] = true;
            if bucket == 0 && is_exact_dictionary_entry(preedit, item) {
                exact_dict_flags[out_count] = true;
            }
        }
        seen_buckets.occupy(slot, out_count);
        out_count += 1;
        if bucket == 0 {
            layer0_count += 1;
        }
    }
    out.candidates.truncate(out_count);
    out.sources.truncate(out_count);
    prefer_dictionary_rows_in_correction_bucket(
        out,
        &dict_row_flags[..out_count],
        &mut dict_hit_flags[..out_count],
        &mut exact_dict_flags[..out_count],
    );
    prefer_dictionary_rows_in_jianpin_bucket(
        out,
        &dict_row_flags[..out_count],
        &mut dict_hit_flags[..out_count],
        &mut exact_dict_flags[..out_count],
    );
    let dict_leader = promote_full_dictionary_hits(out, &dict_hit_flags, &mut exact_dict_flags);
    let mut synth_added = false;
    // 已有完整匹配输入的词库简拼整词（如 w's'm -> 为什么）时不再合成“我是吗”；仅在没有全输入整词时补全。
    if !dict_leader {
        for syn in synth_front.iter().rev() {
            // 供应商候选池里已存在的“词+虚词”补全（如 g'l'd'd 的高利贷的）也要提到首屏，
            // 不能因去重直接跳过而留在低频同音组合之后。
            if let Some(pos) = out.candidates.iter().position(|w| w == syn) {
                if pos == 0 {
                    continue;
                }
                out.candidates.remove(pos);
                if pos < out.sources.len() {
                    out.sources.remove(pos);
                }
            }
            out.candidates.insert(0, syn.clone());
            out.sources.insert(0, CAND_SOURCE_JIANPIN);
            synth_added = true;
        }
    }
    if out.candidates.len() > CANDIDATE_POOL_LIMIT {
        out.candidates.truncate(CANDIDATE_POOL_LIMIT);
        out.sources.truncate(CANDIDATE_POOL_LIMIT);
    }
    // 低权但真实的词库整词首选同样视为精确词库首候选：不得被异步句模型改成同音句。
    out.exact_dict_leader = dict_leader || synth_added || exact_dict_flags[0];
    // 权重感知的模糊后置：强候选（精确/补全/纠错）实际权重高于模糊候选时才后置，
    // 既让 pengyo→朋友 这类高权补全胜过低权模糊串，也保留 zongguo→中国 这类高权模糊整词。
    // 混输（全拼+缩写）里的模糊词库整词（sen'huo'g'f → 神火股份）本身已经读完全部输入，
    // 不能仅因输入含缩写段（shape.complete=false）就后置到纠错整句之后。
    // 但若已有简拼整词（buff → 不丰富），仍让简拼整词优先，模糊词后置。
    let has_jianpin_leader = out.sources[..out_count].contains(&CAND_SOURCE_JIANPIN);
    let fuzzy_whole_word_can_lead = crate::host_policy::fuzzy_whole_word_can_lead(
        top_fuzzy_whole_word,
        top_strong_weight,
        top_fuzzy_weight,
        has_jianpin_leader,
    );
    // v0.9.272：混合前导声母输入（如 s'chen = 声母 + 完整音节）没有精确全拼候选，
    // 简拼读法与模糊整词都读完了整条输入：不让模糊整词一律后置，而是按词频与简拼整词同台排序。
    let merge_leading_initial_mixed = mixed_leading_initial_full_tail(preedit)
        && !out.sources.iter().any(|&s| {
            matches!(
                s,
                CAND_SOURCE_EXACT
                    | CAND_SOURCE_COMPLETION
                    | CAND_SOURCE_CORRECTION
                    | CAND_SOURCE_PREDICTION
                    | CAND_SOURCE_MIXED
            )
        });
    let defer_fuzzy_weighted = if merge_leading_initial_mixed {
        false
    } else {
        crate::host_policy::should_defer_fuzzy_weighted(
            shape.pure_initial,
            shape.complete,
            top_fuzzy_weight,
            top_strong_weight,
            fuzzy_whole_word_can_lead,
        )
    };
    if defer_fuzzy_weighted {
        for src in &mut out.sources {
            if *src == CAND_SOURCE_FUZZY {
                *src = CAND_SOURCE_FUZZY_DEFERRED;
            }
        }
    }
    if merge_leading_initial_mixed {
        merge_jianpin_fuzzy_by_weight(out, out_weights);
    }
    enforce_snapshot_layers(out);
    apply_short_jianpin_typo_alias(out, preedit);
    out.candidates.truncate(MAX_CANDIDATES);
    out.sources.truncate(MAX_CANDIDATES);
    // 记录本快照的强候选/错音目标词权重，供收尾阶段做“错音不压常用词”判定。
    let cuoyin_targets: Vec<&str> = crate::cuoyin::entries_for(preedit).map(|e| e.word).collect();
    let mut target_weight = 0i64;
    if !cuoyin_targets.is_empty() {
        for item in cands.iter() {
            if cuoyin_targets.iter().any(|w| *w == item.word.as_str()) {
                target_weight = target_weight.max(item.weight);
            }
        }
    }
    *out_leader_weight = if top_exact_weight == i64::MIN { 0 } else { top_exact_weight.max(0) };
    *out_cuoyin_target_weight = target_weight.max(0);
}

/// 极高频双字母简拼的一键容错表：只收“正确缩写与键入缩写仅差一个字母，且正确词频
/// 远超同缩写全部真实候选”的词（如 wn 与我们的 wm 相差一个 n/m，但 我们 权重 47 万、
/// 同缩写最高仅 9 千）。命中时把词库真实词提到首位并标记为强首候选，防止同缩写
/// 低频词（无奈/温暖）长期占据第一选择；不影响该缩写的其余候选与前缀输入。
const SHORT_JIANPIN_TYPO_ALIASES: &[(&str, &str)] = &[("wn", "我们")];

fn apply_short_jianpin_typo_alias(out: &mut UiSnapshot, preedit: &str) {
    // 必须是恰好两个字母的纯声母简拼（允许撇号，如 w'n 或 wn）。
    let mut raw = [0u8; 2];
    let mut len = 0usize;
    for b in preedit.bytes() {
        if b == b'\'' {
            continue;
        }
        if !b.is_ascii_lowercase() || len >= raw.len() {
            return;
        }
        raw[len] = b;
        len += 1;
    }
    if len != 2 {
        return;
    }
    let key = match &raw[..2] {
        [a, b] => [*a, *b],
        _ => return,
    };
    let Some(&(_, target)) = SHORT_JIANPIN_TYPO_ALIASES
        .iter()
        .find(|(alias, _)| alias.as_bytes() == key)
    else {
        return;
    };
    if let Some(pos) = out.candidates.iter().position(|w| w == target) {
        if pos == 0 {
            out.exact_dict_leader = true;
            return;
        }
        out.candidates.remove(pos);
        if pos < out.sources.len() {
            out.sources.remove(pos);
        }
    } else if out.candidates.len() >= CANDIDATE_POOL_LIMIT {
        // 候选池已满时挤掉最后一条，确保极高频词进入可见列表。
        out.candidates.pop();
        if out.sources.len() > out.candidates.len() {
            out.sources.pop();
        }
    }
    out.candidates.insert(0, target.to_owned());
    out.sources.insert(0, CAND_SOURCE_JIANPIN);
    out.exact_dict_leader = true;
}

/// v0.9.103：按来源硬分桶稳定重排快照（精确/简拼 → 模糊/补全 → 纠错 → 辅助）。
/// 只在桶间重排，桶内相对顺序（词频/上下文/神经重排结果）原样保留；不分配堆内存。
fn enforce_snapshot_layers(snap: &mut UiSnapshot) {
    let n = snap.candidates.len().min(snap.sources.len()).min(CANDIDATE_POOL_LIMIT);
    if n < 2 {
        return;
    }
    let mut order = [0usize; CANDIDATE_POOL_LIMIT];
    let mut next = [0usize; 5];
    for &src in &snap.sources[..n] {
        next[candidate_layer(src) as usize] += 1;
    }
    let mut cursor = [0usize; 5];
    cursor[0] = 0;
    for b in 1..5 {
        cursor[b] = cursor[b - 1] + next[b - 1];
    }
    for (i, &src) in snap.sources[..n].iter().enumerate() {
        let b = candidate_layer(src) as usize;
        order[cursor[b]] = i;
        cursor[b] += 1;
    }
    if (0..n).all(|i| order[i] == i) {
        return;
    }
    let mut dest = [0usize; CANDIDATE_POOL_LIMIT];
    for (new_pos, &old_idx) in order[..n].iter().enumerate() {
        dest[old_idx] = new_pos;
    }
    apply_permutation(&mut snap.candidates[..n], &dest[..n]);
    apply_permutation(&mut snap.sources[..n], &dest[..n]);
}

/// 把重排层的候选池 log Z 精排应用到快照（权重缺失或未启用时原样返回）。
/// v0.9.96：签名缓存改为哈希签名，命中/未命中都不再 clone preedit/候选 Vec。
/// 纯声母且不少于 4 个音节（如 h'h'x'x、n'h'b'j）的简拼跳过神经重排。
fn pure_initial_long_skip_rerank(preedit: &str) -> bool {
    let mut count = 0usize;
    for seg in preedit.split('\'').filter(|s| !s.is_empty()) {
        // 双字母声母（zh/ch/sh）同样属于纯简拼：分段明确但同音词/合成短语竞争激烈，
        // 36KB 小模型易把低频词库整词（申购费率）压到多词合成短语（上海国富论）之后。
        // 不能把 ni/zh 类的完整音节（如 ni'h'b'j）算进来：那些要继续走重排。
        let is_initial = match seg.len() {
            1 => seg.bytes().all(|b| b.is_ascii_lowercase()),
            2 => matches!(seg, "zh" | "ch" | "sh"),
            _ => false,
        };
        if !is_initial {
            return false;
        }
        count += 1;
    }
    count >= 4
}

fn rerank_snapshot_buf(
    reranker: &mut Option<Reranker>,
    context: &mut String,
    last_rerank_key: &mut Option<RerankSignature>,
    snap: &mut UiSnapshot,
) {
    if snap.candidates.len() < 2 {
        return;
    }
    let neural_enabled = NEURAL_ENABLED.with(|c| c.get());
    if !neural_enabled {
        *last_rerank_key = None;
        return;
    }
    // 纯声母长简拼（4 段及以上，如 h'h'x'x）的候选歧义来自同声母词条竞争，
    // 字典权重/组合排序才准确；36KB 神经重排对小模型未见过的高歧义缩写会误判，
    // 曾把高频整词「好好休息」从第 2 位压到第 7 位。此类输入跳过神经重排。
    if pure_initial_long_skip_rerank(&snap.preedit) {
        *last_rerank_key = None;
        return;
    }
    let sig = rerank_signature(&snap.preedit, &snap.candidates);
    if last_rerank_key.as_ref() == Some(&sig) {
        return;
    }
    let reranked = if let Some(rr) = reranker.as_mut() {
        rr.rerank_with_sources(
            &snap.preedit,
            snap.prediction,
            context,
            &mut snap.candidates,
            &mut snap.sources,
        )
    } else {
        false
    };
    // 神经重排只允许在桶内精排；跨来源桶的移动在此恢复硬分层。
    enforce_snapshot_layers(snap);
    // v0.9.106：仅实际改序时重算签名；未改序时快照与原签名一致，省掉每键第二次全候选哈希。
    *last_rerank_key = Some(if reranked {
        rerank_signature(&snap.preedit, &snap.candidates)
    } else {
        sig
    });
}

/// v0.9.96：4.5 MiB 句模型在快照上的真实评分/排序。
/// 每键对最多 6 条“整键候选”（字符数=音节数，排除中英混输）调用 SentenceModel 评分（<=3 音节键）；
/// 保留全部候选（不裁剪整句多读法）。首选若是精确/简拼整词命中则尊重词典不覆盖；
/// 其余情况若模型最高分候选明显优于当前首选则前移（仅前移一条，保持其余相对顺序）。
fn sentence_async_disabled() -> bool {
    static DISABLED: OnceLock<bool> = OnceLock::new();
    *DISABLED.get_or_init(|| std::env::var_os("MILANIME_NO_ASYNC_SENTENCE").is_some())
}

/// v0.9.282 神经下一词联想：一次最多重排 12 条、总分领先原首选 0.35 nat 才改序。
const PREDICTION_NEURAL_LIMIT: usize = 12;
const PREDICTION_NEURAL_MARGIN: f32 = 0.35;

fn sentence_rerank_margin(syllables: usize) -> f32 {
    if syllables <= 3 {
        0.02
    } else if syllables <= 6 {
        0.22
    } else {
        0.20
    }
}

fn sentence_margin_override() -> Option<f32> {
    static MARGIN: OnceLock<Option<f32>> = OnceLock::new();
    *MARGIN.get_or_init(|| {
        std::env::var("MILANIME_SENTENCE_MARGIN")
            .ok()
            .and_then(|v| v.parse::<f32>().ok())
            .filter(|v| v.is_finite() && *v >= 0.0)
    })
}

/// v0.9.282 神经下一词联想组合器：按候选总对数概率（逐字平均 × 字数）排序，仅在
/// 新首选领先原首选 `margin` nat 时改序；只重排前 `limit` 条并同步 sources，返回是否发生改序。
fn apply_prediction_neural_scores(snap: &mut UiSnapshot, limit: usize, scores: &[f32], margin: f32) -> bool {
    let limit = limit.min(snap.candidates.len()).min(scores.len());
    if limit < 2 {
        return false;
    }
    let mut totals = [f32::NEG_INFINITY; PREDICTION_NEURAL_LIMIT];
    for i in 0..limit {
        let chars = snap.candidates[i].chars().count().max(1) as f32;
        let total = scores[i] * chars;
        totals[i] = if total.is_nan() { f32::NEG_INFINITY } else { total };
    }
    let mut best = 0usize;
    for i in 1..limit {
        if totals[i] > totals[best] {
            best = i;
        }
    }
    if best == 0 || !(totals[best] > totals[0] + margin) {
        return false;
    }
    let mut order: Vec<usize> = (0..limit).collect();
    order.sort_by(|&a, &b| totals[b].total_cmp(&totals[a]));
    let old_candidates: Vec<String> = snap.candidates[..limit].to_vec();
    let old_sources: Vec<u8> = snap.sources.iter().copied().take(limit).collect();
    for (pos, &old) in order.iter().enumerate() {
        snap.candidates[pos] = old_candidates[old].clone();
        if let Some(src) = snap.sources.get_mut(pos) {
            *src = old_sources.get(old).copied().unwrap_or(*src);
        }
    }
    true
}

/// v0.9.282：句模型重排的单调混合分。纯神经分只看逐字平均对数概率，容易被低频同音
/// 拼接句的局部顺畅度带偏；混入静态词频证据（λ 默认 0.7，可用 MILANIME_SENTENCE_LAMBDA
/// 离线扫描）后只在综合分明确领先时改首选，保持层级单调且减少来回翻转。
fn sentence_hybrid_lambda() -> f64 {
    static LAMBDA: OnceLock<f64> = OnceLock::new();
    *LAMBDA.get_or_init(|| {
        std::env::var("MILANIME_SENTENCE_LAMBDA")
            .ok()
            .and_then(|v| v.parse::<f64>().ok())
            .filter(|v| v.is_finite() && *v >= 0.0 && *v <= 1.0)
            .unwrap_or(0.7)
    })
}

fn apply_sentence_scores(
    snap: &mut UiSnapshot,
    eligible: &[usize],
    m: usize,
    scores: &[f32],
    margin: f32,
    weights: &[(u64, i64)],
) {
    if scores.len() != m {
        return;
    }
    let lambda = sentence_hybrid_lambda();
    let mut combined = [0.0f64; 8];
    let mut chars = [0usize; 8];
    for i in 0..m {
        let word = snap.candidates[eligible[i]].as_str();
        chars[i] = word.chars().count().max(1);
        let neural_total = scores[i] as f64 * chars[i] as f64;
        let static_score = crate::candidate_ranker::static_log_score(lookup_snapshot_weight(weights, word));
        combined[i] = static_score + lambda * (neural_total - static_score);
    }
    let mut best_pos = 0usize;
    for j in 1..m {
        if combined[j] > combined[best_pos] {
            best_pos = j;
        }
    }
    let required = margin as f64 * chars[0] as f64;
    if best_pos > 0 && combined[best_pos] > combined[0] + required {
        let best = snap.candidates[eligible[best_pos]].clone();
        let best_src = snap.sources.get(eligible[best_pos]).copied();
        for pos in (1..=best_pos).rev() {
            snap.candidates[eligible[pos]] = snap.candidates[eligible[pos - 1]].clone();
            let prev = snap.sources.get(eligible[pos - 1]).copied();
            if let (Some(src_slot), Some(prev)) = (snap.sources.get_mut(eligible[pos]), prev) {
                *src_slot = prev;
            }
        }
        snap.candidates[eligible[0]] = best;
        if let (Some(slot), Some(src)) = (snap.sources.get_mut(eligible[0]), best_src) {
            *slot = src;
        }
        // 句模型同样只能加而不盖：若最高分来自更低优先级桶，恢复到分桶顺序（桶内提前仍保留）。
        enforce_snapshot_layers(snap);
        SENTENCE_INFER_PROMOTIONS.fetch_add(1, Ordering::Relaxed);
    }
}

fn sentence_keyboard_rerank_buf(engine: &mut Engine, allow_infer: bool) {
    let Engine {
        snapshot_buf: snap,
        sentence_reranker,
        sentence_model_path,
        last_sentence_key,
        sentence_pending,
        context,
        full_context,
        prev_sentence,
        synth_phrases,
        snapshot_weights,
        ..
    } = engine;
    let rerank_context = if prev_sentence.is_empty() {
        context.clone()
    } else {
        let mut merged = String::with_capacity(prev_sentence.len() + context.len());
        merged.push_str(prev_sentence);
        merged.push_str(context);
        merged
    };
    if snap.prediction {
        *sentence_pending = false;
        // v0.9.282 神经下一词联想：上屏后的空闲刷新里，用同一 4.5 MiB 句模型对上屏后
        // 联想候选池按「最近 64 字上文 + 候选总对数概率」重排；只在非按键路径运行，
        // 并保留个人习惯/词库分层，失败或无上下文时保持原顺序。
        if !allow_infer || snap.candidates.len() < 2 || full_context.is_empty() {
            return;
        }
        let Some(reranker) = sentence_reranker.as_mut() else { return; };
        let sig = rerank_signature(&snap.preedit, &snap.candidates);
        if last_sentence_key.as_ref() == Some(&sig) {
            return;
        }
        let limit = snap.candidates.len().min(PREDICTION_NEURAL_LIMIT);
        let mut texts = [""; PREDICTION_NEURAL_LIMIT];
        for (slot, word) in texts[..limit].iter_mut().zip(snap.candidates[..limit].iter()) {
            *slot = word.as_str();
        }
        let t0 = std::time::Instant::now();
        let scores = reranker.log_probabilities(full_context.as_str(), &texts[..limit]);
        let elapsed = t0.elapsed().as_micros() as u64;
        SENTENCE_INFER_CALLS.fetch_add(1, Ordering::Relaxed);
        SENTENCE_INFER_CANDIDATES.fetch_add(limit as u64, Ordering::Relaxed);
        SENTENCE_INFER_LAST_US.store(elapsed, Ordering::Relaxed);
        if scores.len() == limit
            && apply_prediction_neural_scores(snap, limit, &scores, PREDICTION_NEURAL_MARGIN)
        {
            SENTENCE_INFER_PROMOTIONS.fetch_add(1, Ordering::Relaxed);
        }
        *last_sentence_key = Some(rerank_signature(&snap.preedit, &snap.candidates));
        return;
    }
    if sentence_reranker.is_none() || snap.preedit.is_empty() || snap.candidates.len() < 2 {
        *sentence_pending = false;
        return;
    }
    // v0.9.135：混合缩写组合候选已带词频+词对/命名实体先验，不再让逐字小模型改写其排序。
    if !synth_phrases.is_empty() {
        *sentence_pending = false;
        return;
    }
    // 纯声母长简拼（4 段及以上，含 zh/ch/sh）歧义来自同声母词条竞争，4.5MiB 逐字句模型
    // 会把「上海国富论」这类多词合成句顶到真实词库整词（申购费率）之前；此类输入跳过句模型。
    if pure_initial_long_skip_rerank(&snap.preedit) {
        *last_sentence_key = None;
        *sentence_pending = false;
        return;
    }
    let sig = rerank_signature(&snap.preedit, &snap.candidates);
    if last_sentence_key.as_ref() == Some(&sig) {
        *sentence_pending = false;
        return;
    }
    let syllables = snap
        .preedit
        .split('\'')
        .filter(|s| !s.is_empty())
        .count()
        .max(1);
    // 长句只在用户停顿后由空闲轮询送入后台模型；按键线程仅消费缓存结果，不增加按键延迟。
    if syllables > 24 {
        *last_sentence_key = None;
        *sentence_pending = false;
        return;
    }
    if snap.exact_dict_leader {
        // 完整匹配的词库整词（含四字成语）优先于模型猜测，避免被同音拼接句替换。
        *last_sentence_key = Some(sig);
        *sentence_pending = false;
        return;
    }
    let leader_src = snap.sources.first().copied().unwrap_or(0);
    let trusted_leader = leader_src == CAND_SOURCE_EXACT || leader_src == CAND_SOURCE_JIANPIN;
    if trusted_leader && syllables <= 3 {
        // 精确/简拼整词首选：短键尊重词典强命中，不覆盖（避免把你好型精确命中换成低频同音）。
        *last_sentence_key = Some(sig);
        *sentence_pending = false;
        return;
    }
    let mut eligible = [0usize; 8];
    let mut m = 0usize;
    for i in 0..snap.candidates.len().min(16) {
        let src = snap.sources.get(i).copied().unwrap_or(0);
        if snap.candidates[i].chars().count() == syllables
            && src != CAND_SOURCE_MIXED
            && src != CAND_SOURCE_PREDICTION
        {
            if m < eligible.len() {
                eligible[m] = i;
                m += 1;
            }
        }
    }
    if m < 2 || eligible[0] != 0 {
        *last_sentence_key = Some(sig);
        *sentence_pending = false;
        return;
    }
    let Some(model_path) = sentence_model_path.as_deref() else {
        *sentence_pending = false;
        return;
    };
    let mut texts = [""; 8];
    for (slot, &idx) in texts[..m].iter_mut().zip(eligible[..m].iter()) {
        *slot = snap.candidates[idx].as_str();
    }
    // 4–6 音节存在较多词典强短语，只有模型明显更优时才改首选；v0.9.208 将 7 音节以上
    // 长句 margin 从 0.02 校准到 0.20：长句集 v1 73→81、v2 8→10、v3 42→44，
    // 同时避免 0.02 下「找回/召回」「掩饰/演示」等近似候选被轻微分数差翻转。
    // MILANIME_SENTENCE_MARGIN 仅供离线 A/B 扫描覆盖，未设置时保持默认阈值。
    let margin = sentence_margin_override().unwrap_or_else(|| sentence_rerank_margin(syllables));
    if sentence_async_disabled() {
        // A/B 与一键回滚路径：v0.9.97 同步推理语义（仅用于同机对照基准，默认不走此处）。
        let Some(reranker) = sentence_reranker.as_mut() else {
            return;
        };
        let t0 = std::time::Instant::now();
        let scores = reranker.log_probabilities(rerank_context.as_str(), &texts[..m]);
        let elapsed = t0.elapsed().as_micros() as u64;
        SENTENCE_INFER_CALLS.fetch_add(1, Ordering::Relaxed);
        SENTENCE_INFER_CANDIDATES.fetch_add(m as u64, Ordering::Relaxed);
        SENTENCE_INFER_LAST_US.store(elapsed, Ordering::Relaxed);
        apply_sentence_scores(snap, &eligible[..m], m, &scores, margin, snapshot_weights);
        *sentence_pending = false;
        *last_sentence_key = Some(rerank_signature(&snap.preedit, &snap.candidates));
        return;
    }
    let key = sentence_score_key(model_path, rerank_context.as_str(), snap.preedit.as_str(), &texts[..m]);
    // v0.9.97：按键关键路径不再同步跑句模型。命中分数缓存立即应用；
    // 未命中则投递后台线程（有界队列去重/丢弃，单线程持有 Reranker 前缀缓存），
    // 下一次同一状态刷新快照时若结果已到即可稳定补充排序，按键零等待长推理。
    let (cached, queue_now) = {
        let mut cache = sentence_score_cache().lock().unwrap_or_else(|e| e.into_inner());
        if let Some(scores) = cache.results.get(&key) {
            SENTENCE_CACHE_HITS.fetch_add(1, Ordering::Relaxed);
            (Some(scores.clone()), false)
        } else {
            SENTENCE_CACHE_MISSES.fetch_add(1, Ordering::Relaxed);
            (None, cache.pending.insert(key))
        }
    };
    if queue_now && !allow_infer && syllables > 3 {
        // 4 音节以上的长句只在用户停顿后的空闲轮询入队；短键保留原行为，避免改变既有短词体验。
        let mut cache = sentence_score_cache().lock().unwrap_or_else(|e| e.into_inner());
        cache.pending.remove(&key);
        *last_sentence_key = None;
        *sentence_pending = true;
        return;
    }
    if queue_now {
        let job = SentenceScoreJob {
            key,
            model_path: model_path.to_owned(),
            context: rerank_context.clone(),
            texts: texts[..m].iter().map(|s| (*s).to_owned()).collect(),
        };
        let queued = sentence_score_sender().try_send(SentenceScoreCommand::Job(job)).is_ok();
        if queued {
            SENTENCE_CACHE_QUEUED.fetch_add(1, Ordering::Relaxed);
        } else {
            SENTENCE_CACHE_DROPPED.fetch_add(1, Ordering::Relaxed);
            let mut cache = sentence_score_cache().lock().unwrap_or_else(|e| e.into_inner());
            cache.pending.remove(&key);
        }
    }
    let Some(scores) = cached else {
        // 不在按键线程等待推理：后台完成后，同一状态的后续快照刷新会命中并稳定排序。
        *last_sentence_key = None;
        *sentence_pending = true;
        return;
    };
    apply_sentence_scores(snap, &eligible[..m], m, &scores, margin, snapshot_weights);
    *sentence_pending = false;
    *last_sentence_key = Some(rerank_signature(&snap.preedit, &snap.candidates));
}

/// 重新计算 engine.snapshot_buf（快照 + 单字展开 + 重排）；未变更的重复快照直接复用。
fn refresh_snapshot(engine: &mut Engine, allow_sentence_infer: bool) {
    // 后台联想预取完成后在本次刷新无阻塞回填（未完成时保持空，后续刷新再取）。
    if engine.session.poll_prediction() {
        engine.snapshot_valid = false;
    }
    if engine.snapshot_valid && !engine.sentence_pending {
        SNAPSHOT_CACHE_HITS.fetch_add(1, Ordering::Relaxed);
        return;
    }
    SNAPSHOT_FULL_REFRESHES.fetch_add(1, Ordering::Relaxed);
    snapshot_of_into(engine);
    if expand_single_letter_from_buf(engine) {
        snapshot_of_into(engine);
    }
    augment_abbrev_phrase_candidates(engine);
    rerank_snapshot_buf(
        &mut engine.reranker,
        &mut engine.context,
        &mut engine.last_rerank_key,
        &mut engine.snapshot_buf,
    );
    sentence_keyboard_rerank_buf(engine, allow_sentence_infer);
    // apply_usage_order 的比较器先按硬分层桶号排序，因此它返回后桶序已保证单调；
    // 无需在末尾重复做一次全量分层（此前每次收尾都多跑一遍 40 候选分桶）。
    apply_usage_order(engine);
    finalize_snapshot_buf(engine);
    engine.snapshot_valid = true;
}

/// 整句异步重排统一调度状态（与青简 RescoringScheduler 相同的语义，数值按本项目验收基线）：
/// 按键后 80ms 防抖再入队/取结果，由宿主每 20ms 轮询 `poll_rescoring()`，单轮最长等 6s（覆盖慢速 CI/低端设备上的句模型推理）。

/// 宿主空闲轮询入口（必须在引擎线程 FIFO 调用）：
/// - 返回 0：尚未到 80ms 防抖，或后台推理尚未完成，继续按 20ms 轮询；
/// - 返回 1：本轮结果已应用到当前快照（命中缓存/推理完成），宿主刷新候选栏后可停止轮询；
/// - 返回 -1：无待处理任务或等待超过 6s 超时，宿主停止轮询。
pub fn poll_rescoring() -> i32 {
    ENGINE.with(|cell| {
        let mut borrow = cell.borrow_mut();
        let Some(engine) = borrow.as_mut() else {
            return 0;
        };
        if !engine.sentence_pending {
            return -1;
        }
        let now = std::time::Instant::now();
        let Some(last_key) = engine.last_key_at else {
            // 不是按键产生的待重排状态（例如外部刷新），允许立即处理。
            engine.rescore_started_at.get_or_insert(now);
            refresh_snapshot(engine, true);
            return if engine.sentence_pending { 0 } else { 1 };
        };
        if now.duration_since(last_key) < std::time::Duration::from_millis(RESCORE_DEBOUNCE_MS) {
            return 0;
        }
        let started = *engine.rescore_started_at.get_or_insert(now);
        if now.duration_since(started) > std::time::Duration::from_millis(RESCORE_MAX_WAIT_MS) {
            engine.sentence_pending = false;
            engine.rescore_started_at = None;
            return -1;
        }
        refresh_snapshot(engine, true);
        if engine.sentence_pending {
            0
        } else {
            engine.rescore_started_at = None;
            1
        }
    })
}

/// v0.9.221：完整单音节下保护高置信精确首选，避免不同音节的模糊高频单字接管
/// （v0.9.221 的典型场景为 n/l → le「了」；v0.9.228 已取消 n/l，保护逻辑对其他模糊音仍生效）
/// 压过精确同音首选（ne →「呢」）。只在主候选为模糊单字、存在精确单字且模糊权重未达到
/// 精确一个数量级时把首个精确单字稳定移到首位；保留 si → 是 等低置信精确字的既有模糊接管。
fn promote_confident_exact_single_syllable(
    preedit: &str,
    words: &mut Vec<String>,
    sources: &mut Vec<u8>,
    weights: &[(u64, i64)],
) {
    if words.len() < 2 || sources.len() != words.len() {
        return;
    }
    if sources[0] != CAND_SOURCE_FUZZY {
        return;
    }
    let raw: String = preedit
        .bytes()
        .filter(|b| b.is_ascii_lowercase())
        .map(char::from)
        .collect();
    if raw.is_empty() || crate::candidate_ranker::segment_count(&raw) != 1 {
        return;
    }
    let is_single_han = |w: &str| crate::candidate_ranker::is_pure_han(w) && w.chars().count() == 1;
    if !is_single_han(&words[0]) {
        return;
    }
    let Some(pos) = (1..words.len()).find(|&i| {
        sources[i] == CAND_SOURCE_EXACT && is_single_han(&words[i])
    }) else {
        return;
    };
    let exact_weight = lookup_snapshot_weight(weights, &words[pos]);
    let fuzzy_weight = lookup_snapshot_weight(weights, &words[0]);
    if !crate::host_policy::prefer_exact_single_over_fuzzy(exact_weight, fuzzy_weight) {
        return;
    }
    let word = words.remove(pos);
    words.insert(0, word);
    let source = sources.remove(pos);
    sources.insert(0, source);
}

/// pushKeySnapshot(key)：推入按键并一次性返回组成状态 + 预编辑串 + 是否联想 + 候选列表。
/// 生产路径（JNI）使用 with 版本直接借用 engine 内部复用的快照缓冲，避免每键分配/克隆。
/// v0.9.148：Rust 引擎侧候选卫生过滤（原 Kotlin CandidateFilter 迁入）。
/// 在静态/神经/句模型重排与累计词频排序之后执行，保持其余候选相对顺序不变。
fn finalize_snapshot_buf(engine: &mut Engine) {
    let Engine {
        snapshot_buf: snap,
        synth_phrases,
        context,
        recent_commits,
        next_word_index,
        context_charlm,
        context_rerank_enabled,
        context_lm_margin,
        word_attrs,
        snapshot_leader_weight,
        snapshot_cuoyin_target_weight,
        snapshot_weights,
        usage_any_learned,
        usage_cache,
        ..
    } = engine;
    crate::candidate_policy::filter_in_place(
        snap.preedit.as_str(),
        &mut snap.candidates,
        &mut snap.sources,
    );
    // 组字态：Ranker + 来源配额 → 纠错合并 → 已上屏记忆提升，顺序与旧产品管线
    // `filter → ranker+quota → 纠错合并 → 记忆提升` 保持一致。
    if snap.composing {
        let preedit = snap.preedit.clone();
        if !snap.candidates.is_empty() {
            CONTEXT_PREDICTIONS.with(|cell| {
                let predicted = cell.borrow();
                crate::candidate_ranker::rerank_in_place(
                    preedit.as_str(),
                    &mut snap.candidates,
                    &mut snap.sources,
                    &predicted,
                );
            });
            promote_confident_exact_single_syllable(
                preedit.as_str(),
                &mut snap.candidates,
                &mut snap.sources,
                snapshot_weights,
            );
        }
        // Ranker 已在精确/模糊同层按权重排序：只有精确/补全/纠错确实领先时才把模糊后置，
        // 避免低权精确词（zongguo→纵谷）压掉高权模糊整词（中国）。
        defer_fuzzy_when_exact(snap, preedit.as_str());
        // 纠错合并：仅当宿主同步的纠错结果对应当前 preedit 时生效（含空候选从纠错补出）。
        CORRECTION_STATE.with(|cell| {
            let state = cell.borrow();
            if !state.0.is_empty() && state.0 == preedit && !state.1.is_empty() {
                crate::correction_merge::apply_corrections(
                    preedit.as_str(),
                    &state.1,
                    &mut snap.candidates,
                    &mut snap.sources,
                    synth_phrases,
                );
            }
        });
        // 合并可能把纠错词/既有纠错候选插在精确与辅助桶之间；收尾恢复硬分层，避免 0→2→辅助→2 回跳。
        enforce_snapshot_layers(snap);
        // 已上屏记忆提升：私有输入 / 关闭学习时宿主把 allowed 置 false。
        if TYPED_HISTORY_ALLOWED.with(|c| c.get()) {
            TYPED_HISTORY.with(|history| {
                let history = history.borrow();
                if !history.is_empty() {
                    let mut aligned_weights: Vec<i64> = snap
                        .candidates
                        .iter()
                        .map(|w| lookup_snapshot_weight(snapshot_weights, w))
                        .collect();
                    crate::typed_history::promote_in_place_with_weights(
                        preedit.as_str(),
                        &mut snap.candidates,
                        &mut snap.sources,
                        &mut aligned_weights,
                        &history,
                        synth_phrases,
                    );
                }
            });
        }
        if snap.composing && !snap.prediction && !snap.preedit.is_empty() {
            // v0.9.198：已上屏记忆提升后再按累计频率校正一次——同一上下文选过 ≥2 次的词
            // 优先于最近只选过 1 次的记忆词，保证「经常打的字/词」排前面。
            apply_usage_order_to(snap, *usage_any_learned, usage_cache, snapshot_weights);
            // v0.9.155：数字后量词调频（1 + jin → 斤），复用已上屏上下文最后几位。
            let _ = crate::context_rules::promote_classifier(
                snap.preedit.as_str(),
                context.as_str(),
                &mut snap.candidates,
                &mut snap.sources,
            );
            // v0.9.192：可插拔上下文重排器——NWX1 短/词级/长后缀表一级证据，
            // 无命中时才用轻量字符 bigram 模型做二级置信重排；只重排当前池、不跨硬分层。
            if *context_rerank_enabled && !context.is_empty() && snap.candidates.len() >= 2 {
                let t_ctx = std::time::Instant::now();
                let aligned_weights: Vec<i64> = snap
                    .candidates
                    .iter()
                    .map(|w| lookup_snapshot_weight(snapshot_weights, w))
                    .collect();
                let context_key = normalize_usage_context(snap.preedit.as_str());
                let user_eff: Vec<f64> = usage_cache
                    .get(context_key.as_ref())
                    .map(|counts| {
                        snap.candidates
                            .iter()
                            .map(|w| {
                                counts
                                    .get(w)
                                    .map(effective_usage_count_now)
                                    .unwrap_or(0.0)
                            })
                            .collect()
                    })
                    .unwrap_or_default();
                let _ = crate::context_reranker::rerank_weighted(
                    context.as_str(),
                    &mut snap.candidates,
                    &mut snap.sources,
                    Some(&aligned_weights),
                    if user_eff.is_empty() { None } else { Some(&user_eff) },
                    next_word_index.as_ref(),
                    context_charlm.as_ref(),
                    *context_lm_margin,
                    crate::context_reranker::MAX_RERANK_CANDIDATES,
                );
                HOT_CONTEXT_RERANK_US.with(|c| c.set(t_ctx.elapsed().as_micros() as u64));
            }
            // v0.9.279：词条领域/语体属性——按上下文领域在同层且权重接近时做局部换位。
            if word_attrs.is_some() && snap.candidates.len() >= 2 && !context.is_empty() {
                let aligned_weights: Vec<i64> = snap
                    .candidates
                    .iter()
                    .map(|w| lookup_snapshot_weight(snapshot_weights, w))
                    .collect();
                let _ = crate::word_attrs::rerank_domain_pref(
                    word_attrs.as_ref(),
                    context.as_str(),
                    &mut snap.candidates,
                    &mut snap.sources,
                    &aligned_weights,
                );
            }
            // v0.9.155：回头码掉头——上屏后整段退格删光，重打同一编码时把上次所选词降到第二位。
            let deleted_previous = recent_commits.back().and_then(|last| {
                if last.remaining_chars == 0 && last.context.as_str() == normalize_usage_context(snap.preedit.as_str()).as_ref() {
                    Some(last.word.as_str())
                } else {
                    None
                }
            });
            let _ = crate::context_rules::swap_fallback(
                snap.preedit.as_str(),
                deleted_previous,
                &mut snap.candidates,
                &mut snap.sources,
            );
            // v0.9.154：万象式错音/错字提示——命中错误码时把目标词提到首位，并在收尾后不再重排。
            // v0.9.184：权重门控，生僻目标词不得压过高频同音常用词（导航/道行、均线/浚县）；
            // 未通过门控的目标词仍补到第 2 位保持可召回（秘鲁/浚县/谄媚不会彻底消失）。
            let cuoyin_changed =
                if crate::cuoyin::should_promote(*snapshot_leader_weight, *snapshot_cuoyin_target_weight) {
                    crate::cuoyin::promote_candidates(snap.preedit.as_str(), &mut snap.candidates, &mut snap.sources)
                } else {
                    crate::cuoyin::offer_behind_leader(snap.preedit.as_str(), &mut snap.candidates, &mut snap.sources)
                };
            if cuoyin_changed {
                let limit = MAX_CANDIDATES.min(snap.sources.len());
                snap.candidates.truncate(limit);
                snap.sources.truncate(limit);
            }
            // v0.9.279 符号名混输：组字串恰为内置符号名称时，在词库同音词之后补入符号（不抢首位）。
            if !snap.prediction {
                let preedit_letters: String = snap.preedit.chars().filter(|c| c.is_ascii_lowercase()).collect();
                if let Some(sym) = crate::symbol_names::lookup(preedit_letters.as_str()) {
                    let sym = sym.to_string();
                    if !snap.candidates.iter().any(|c| c == &sym) {
                        // 有词库精确层时排在第二位（名称词之后）；无精确层时按 EXACT 层归位到最前。
                        let at = if snap.candidates.is_empty() {
                            0
                        } else if crate::candidate_ranker::layer_of(snap.sources[0]) == 0 {
                            1
                        } else {
                            0
                        };
                        snap.candidates.insert(at, sym);
                        snap.sources.insert(at, CAND_SOURCE_EXACT);
                        let limit = MAX_CANDIDATES.min(snap.sources.len());
                        snap.candidates.truncate(limit);
                        snap.sources.truncate(limit);
                    }
                }
            }
        }
    }
}

pub fn push_key_snapshot_with<R>(key: &str, f: impl FnOnce(&UiSnapshot) -> R) -> R {
    ENGINE.with(|cell| {
        let mut borrow = cell.borrow_mut();
        let Some(engine) = borrow.as_mut() else {
            let empty = UiSnapshot::default();
            return f(&empty);
        };
        let t_char = std::time::Instant::now();
        apply_key(engine, key);
        engine.last_key_at = Some(t_char);
        engine.rescore_started_at = None;
        HOT_CHAR_US.with(|c| c.set(t_char.elapsed().as_micros() as u64));
        let t_snap = std::time::Instant::now();
        engine.session.poll_prediction();
        SNAPSHOT_FULL_REFRESHES.fetch_add(1, Ordering::Relaxed);
        snapshot_of_into(engine);
        // 单字母输入展开被首字母首屏 24 行限制暂存的同首字母候选（d/s/n/a 等），
        // 让折叠横滑与展开网格都能看到最多 40 个单字（仍受 MAX_CANDIDATES 约束）。
        if expand_single_letter_from_buf(engine) {
            snapshot_of_into(engine);
        }
        augment_abbrev_phrase_candidates(engine);
        HOT_SNAP_US.with(|c| c.set(t_snap.elapsed().as_micros() as u64));
        let t_rerank = std::time::Instant::now();
        rerank_snapshot_buf(
            &mut engine.reranker,
            &mut engine.context,
            &mut engine.last_rerank_key,
            &mut engine.snapshot_buf,
        );
        sentence_keyboard_rerank_buf(engine, false);
        apply_usage_order(engine);
        finalize_snapshot_buf(engine);
        engine.snapshot_valid = true;
        HOT_RERANK_US.with(|c| c.set(t_rerank.elapsed().as_micros() as u64));
        f(&engine.snapshot_buf)
    })
}

/// 兼容测试/评测示例的拥有型封装（内部仍复用缓冲，仅返回时拷贝一份快照）。
pub fn push_key_snapshot(key: &str) -> UiSnapshot {
    push_key_snapshot_with(key, |snap| snap.clone())
}

/// snapshot()：只读当前展示快照（select / reset 之后刷新候选栏用）
pub fn snapshot_with<R>(f: impl FnOnce(&UiSnapshot) -> R) -> R {
    ENGINE.with(|cell| {
        let mut borrow = cell.borrow_mut();
        let Some(engine) = borrow.as_mut() else {
            let empty = UiSnapshot::default();
            return f(&empty);
        };
        refresh_snapshot(engine, true);
        f(&engine.snapshot_buf)
    })
}

pub fn snapshot() -> UiSnapshot {
    snapshot_with(|snap| snap.clone())
}

/// candidates()：阶段 6 补充接口，只读当前候选快照，不改变任何状态。
///
/// 用于 select 之后刷新候选栏（引擎的 select 可能只吃掉候选覆盖的那段字母，
/// 剩余字母继续组字，此时需要拿到剩余部分的新候选）。
pub fn candidates() -> Vec<String> {
    ENGINE.with(|cell| match cell.borrow().as_ref() {
        Some(engine) => engine
            .session
            .display_snapshot()
            .candidates
            .iter()
            .take(MAX_CANDIDATES)
            .map(|item| item.word.to_string())
            .collect(),
        None => Vec::new(),
    })
}

/// v0.9.154：若展示下标指向错音提示合成的目标词，返回其词面。
fn cuoyin_phrase_at(engine: &Engine, display_index: usize) -> Option<String> {
    let word = engine.snapshot_buf.candidates.get(display_index)?;
    crate::cuoyin::is_target_word(engine.snapshot_buf.preedit.as_str(), word).then(|| word.clone())
}

/// v0.9.135：若展示下标指向混合缩写组合层合成的整句，返回其词面；
/// 否则 None，继续走引擎原始候选选择。只读取当前快照，不触发展开。
fn synthetic_phrase_at(engine: &Engine, display_index: usize) -> Option<String> {
    if engine.synth_phrases.is_empty() {
        return None;
    }
    let word = engine.snapshot_buf.candidates.get(display_index)?;
    engine.synth_phrases.iter().find(|w| *w == word).cloned()
}

/// select(index)：选中第 index 个候选，返回要上屏的文本；没有上屏内容时返回空串。
pub fn select(index: usize) -> String {
    ENGINE.with(|c| if let Some(e) = c.borrow_mut().as_mut() { e.expanded_initial = None; });
    ENGINE.with(|cell| {
        let mut borrow = cell.borrow_mut();
        let Some(engine) = borrow.as_mut() else {
            return String::new();
        };
        engine.snapshot_valid = false;
        engine.sentence_pending = false;
        engine.last_key_at = None;
        engine.rescore_started_at = None;
        let usage_context = if engine.learning {
            let pre = engine.session.display_preedit_borrowed();
            normalize_usage_context(pre.as_ref()).into_owned()
        } else {
            String::new()
        };
        if let Some(word) = cuoyin_phrase_at(engine, index) {
            engine.session.command(Command::Cancel);
            engine.expanded_initial = None;
            if !usage_context.is_empty() {
                learn_selected_candidate(engine, &usage_context, &word);
            }
            return word;
        }
        if let Some(word) = synthetic_phrase_at(engine, index) {
            engine.session.command(Command::Cancel);
            engine.expanded_initial = None;
            if !usage_context.is_empty() {
                learn_selected_candidate(engine, &usage_context, &word);
            }
            return word;
        }
        let text = engine.session.select(index).commit.unwrap_or_default();
        if !usage_context.is_empty() && !text.is_empty() {
            learn_selected_candidate(engine, &usage_context, &text);
        }
        text
    })
}

/// 把界面展示快照下标映射回引擎原始候选下标。
/// 展示快照在 `snapshot_of_into` 会去重，并可能被神经重排改序（例如输入 `sj`
/// 时行内时间候选会插到前面、把「设计」挪到别的下标），而 `Session::select(index)` 只认
/// 未去重/未重排的原始候选表。直接传展示下标会选错词，因此先按当前展示顺序取回目标词，
/// 再在原始候选表中找到它的位置。
fn resolve_display_index(engine: &mut Engine, display_index: usize) -> usize {
    refresh_snapshot(engine, true);
    // 联想态：Session::select 直接按预测行下标取词，不需要映射。
    if engine.snapshot_buf.prediction {
        return display_index;
    }
    // v0.9.99：直接借用展示词面查询原始下标，不再 clone 选中词 String。
    let Engine { session, snapshot_buf, .. } = engine;
    let Some(word) = snapshot_buf.candidates.get(display_index) else {
        return display_index;
    };
    // v0.9.98：Session::raw_candidate_index 读已缓存的原始候选切片，
    // 不再 display_snapshot() 整份 clone SessionSnapshot（选词 p50 1.4ms 的主要来源）。
    session.raw_candidate_index(word).unwrap_or(display_index)
}

/// select_snapshot(index)：选中展示快照第 index 个候选并同时返回上屏文本 + 选后快照。
/// with 版本让 JNI 直接借用复用缓冲；旧拥有型封装仅测试使用。
pub fn select_snapshot_with<R>(index: usize, f: impl FnOnce(&str, &UiSnapshot) -> R) -> R {
    ENGINE.with(|c| if let Some(e) = c.borrow_mut().as_mut() { e.expanded_initial = None; });
    ENGINE.with(|cell| {
        let mut borrow = cell.borrow_mut();
        let Some(engine) = borrow.as_mut() else {
            let empty = UiSnapshot::default();
            return f("", &empty);
        };
        // v0.9.154：错音提示目标词可能不在原始候选表里，直接上屏并清空本次组字。
        if let Some(word) = cuoyin_phrase_at(engine, index) {
            let context = if engine.learning && !engine.snapshot_buf.preedit.is_empty() {
                normalize_usage_context(&engine.snapshot_buf.preedit).into_owned()
            } else {
                String::new()
            };
            engine.session.command(Command::Cancel);
            engine.expanded_initial = None;
            engine.snapshot_valid = false;
            engine.sentence_pending = false;
            engine.last_key_at = None;
            engine.rescore_started_at = None;
            engine.synth_phrases.clear();
            if !context.is_empty() {
                learn_selected_candidate(engine, &context, &word);
            }
            refresh_snapshot(engine, true);
            return f(&word, &engine.snapshot_buf);
        }
        // v0.9.135：混合缩写组合整句不在引擎原始候选表里，直接上屏并清空本次组字。
        // 必须在 resolve_display_index 改写快照前处理，避免按词面反查落到别的同音/下标候选。
        if let Some(word) = synthetic_phrase_at(engine, index) {
            let context = if engine.learning && !engine.snapshot_buf.preedit.is_empty() {
                normalize_usage_context(&engine.snapshot_buf.preedit).into_owned()
            } else {
                String::new()
            };
            engine.session.command(Command::Cancel);
            engine.expanded_initial = None;
            engine.snapshot_valid = false;
            engine.sentence_pending = false;
            engine.synth_phrases.clear();
            if !context.is_empty() {
                learn_selected_candidate(engine, &context, &word);
            }
            refresh_snapshot(engine, true);
            return f(&word, &engine.snapshot_buf);
        }
        let raw_index = resolve_display_index(engine, index);
        engine.snapshot_valid = false;
        engine.sentence_pending = false;
        // v0.9.101：在选词前抓取当前组字上下文与展示候选词面；真正上屏同一词时累计使用次数。
        let usage = if engine.learning
            && !engine.snapshot_buf.prediction
            && !engine.snapshot_buf.preedit.is_empty()
        {
            let context = normalize_usage_context(&engine.snapshot_buf.preedit).into_owned();
            engine
                .snapshot_buf
                .candidates
                .get(index)
                .map(|word| (context, word.clone()))
        } else {
            None
        };
        let text = engine.session.select(raw_index).commit.unwrap_or_default();
        if let Some((context, word)) = usage {
            if !context.is_empty() && text == word {
                learn_selected_candidate(engine, &context, &word);
            }
        }
        // 选词后若仍残留单个字母（如 dd 选掉首字剩 d），refresh_snapshot 会重新展开到 40 单字。
        refresh_snapshot(engine, true);
        f(&text, &engine.snapshot_buf)
    })
}

pub fn select_snapshot(index: usize) -> (String, UiSnapshot) {
    select_snapshot_with(index, |text, snap| (text.to_owned(), snap.clone()))
}

/// 纠错门控（对齐青简 correction::unlikely_pinyin / eligible）：
/// 只有长度 4..=24 的纯小写字母、切不成完整拼音，或属于两类高置信可恢复笔误
/// （末尾重复字母、6+ 字母同音节数相邻换位）时才允许进入一处编辑纠错探测；
/// 正常合法拼音与纯声母简拼直接跳过，避免误纠与无谓枚举。
fn correction_probe_allowed(preedit: &str, original: &str) -> bool {
    if original.len() < 4 || original.len() > 24 {
        return false;
    }
    if !original.bytes().all(|b| b.is_ascii_lowercase()) {
        return false;
    }
    if preedit.contains('\'') {
        let segs: Vec<&str> = preedit.split('\'').filter(|s| !s.is_empty()).collect();
        if segs.len() >= 2 && segs.iter().all(|s| s.len() == 1) {
            return false;
        }
    }
    if !msime_engine::is_complete_pinyin_input(original) {
        return true;
    }
    let bytes = original.as_bytes();
    if bytes.len() >= 4 && bytes[bytes.len() - 1] == bytes[bytes.len() - 2] {
        let collapsed = &original[..original.len() - 1];
        if msime_engine::is_complete_pinyin_input(collapsed) {
            return true;
        }
    }
    if bytes.len() >= 6 {
        for i in 0..bytes.len() - 1 {
            if bytes[i] == bytes[i + 1] {
                continue;
            }
            let mut swapped = original.to_owned();
            // ASCII 小写串按字节换位，保持 UTF-8 合法。
            swapped.replace_range(i..i + 2, &format!("{}{}", bytes[i + 1] as char, bytes[i] as char));
            if msime_engine::is_complete_pinyin_input(&swapped) {
                return true;
            }
        }
    }
    false
}

/// 上下文感知拼音纠错探测：
/// 直接调用统一纠错解码器（排序键索引上的带权编辑距离搜索），在词典词之间按
/// 「对数词频 − λ × 编辑代价」统一打分；长句末尾重复字母仍通过组字状态机验证整句读法。
pub fn probe_corrections(_variants: &str) -> Vec<String> {
    probe_corrections_impl("")
}

/// 诊断用：宿主纠错变体生成器当前启用的规则位（默认全开，与生产一致）。
fn host_correction_rules() -> u32 {
    let engine_mask = configured_autocorrect_mask();
    if engine_mask == 0 {
        return 0;
    }
    let mut rules = crate::correction::rules_from_engine_mask(engine_mask);
    if configured_fuzzy_rules() != 0 {
        rules |= crate::correction::RULE_FUZZY;
    }
    rules
}

/// 纠错入口（v0.9.151 起运行时不再依赖 Kotlin PinyinCorrection）。
/// v0.9.279：与离线 TFLite Seq2Seq 提示分数融合——模型把错拼转成规范拼音串后，
/// 在统一纠错索引上走 exact_lookup 取词，按「静态对数词频 + 模型融合先验」与
/// 编辑距离解码器后验分竞争，而不是简单拼接候选；模型不改变原生解码器结果时仍保留原生排序。
pub fn probe_auto_correction(model_hint: &str) -> Vec<String> {
    let rules = host_correction_rules();
    if rules == 0 {
        return Vec::new();
    }
    probe_corrections_impl(model_hint)
}

fn is_han_candidate(w: &str) -> bool {
    !w.is_empty() && w.chars().all(|c| ('\u{4e00}'..='\u{9fff}').contains(&c))
}

fn replay_letters(engine: &mut Engine, letters: &str) {
    engine.session.command(Command::Cancel);
    for b in letters.bytes() {
        engine.session.character(b, false);
    }
}

fn probe_corrections_impl(model_hint: &str) -> Vec<String> {
    ENGINE.with(|cell| {
        let mut borrow = cell.borrow_mut();
        let Some(engine) = borrow.as_mut() else {
            return Vec::new();
        };
        let snap = engine.session.display_snapshot();
        let preedit = snap.preedit.to_string();
        let original: String = preedit.chars().filter(|c| c.is_ascii_lowercase()).collect();
        if !correction_probe_allowed(&preedit, &original) {
            return Vec::new();
        }
        if preedit.contains('\'') && preedit.split('\'').all(|seg| seg.len() <= 1) {
            return Vec::new();
        }
        let rules = host_correction_rules();
        if rules == 0 {
            return Vec::new();
        }
        let original_top = snap.candidates.iter().find(|c| is_han_candidate(&c.word));
        let orig_score = original_top.map(|c| c.weight).unwrap_or(i64::MIN / 2);
        let orig_is_strong_dict = original_top.is_some_and(|c| {
            c.source == CandidateSource::Database && !c.sentence_association
        });
        let expected_len = if orig_is_strong_dict {
            original_top.map(|c| c.word.chars().count())
        } else {
            None
        };

        // 1) 统一词级噪声信道解码：直接搜索 `.qj` 键空间。
        let mut best_key = String::new();
        let mut best_score = i64::MIN / 2;
        let mut best_cost = 0u32;
        let mut best_words: Vec<String> = Vec::new();
        if let Some(index) = engine.correction_index.as_ref() {
            let decoded = index.decode(&preedit, rules, expected_len, 8);
            if !decoded.words.is_empty() {
                best_key = decoded.key;
                best_score = decoded.top_score;
                best_cost = decoded.top_cost;
                best_words = decoded.words;
            }
            // v0.9.282 双桶：原样输入键上的精确词库命中是精确桶；容错读法须超过精确桶
            // 一个校准余量才能翻盘，否则保留精确桶并把容错词留给现有分层机制处理。
            if !best_key.is_empty() && best_key != original {
                let exact = index.exact_lookup(&original, 8);
                if !exact.words.is_empty()
                    && !crate::correction::fault_tolerant_gate(
                        original.len(),
                        best_cost,
                        !msime_engine::is_complete_pinyin_input(&original),
                        true,
                        false,
                        exact.top_score,
                        best_score,
                    )
                {
                    best_key = original.clone();
                    best_score = exact.top_score;
                    best_cost = 0;
                    best_words = exact.words;
                } else if !exact.words.is_empty() {
                    let lead_margin = crate::correction::tolerant_bucket_lead_margin(
                        !msime_engine::is_complete_pinyin_input(&original),
                    );
                    if best_score < exact.top_score.saturating_add(lead_margin) {
                        let mut merged = exact.words;
                        for w in best_words {
                            if !merged.contains(&w) && !w.is_empty() {
                                merged.push(w);
                            }
                        }
                        merged.truncate(8);
                        best_key = original.clone();
                        best_score = exact.top_score;
                        best_cost = 0;
                        best_words = merged;
                    }
                }
            }
        }

        // 2) 长句末尾重复字母：删掉最后一个重复字母后是完整拼音，交给组字状态机验证整句。
        let mut collapsed_candidate: Option<String> = None;
        let bytes = original.as_bytes();
        if rules & crate::correction::RULE_DELETION != 0
            && bytes.len() >= 4
            && bytes[bytes.len() - 1] == bytes[bytes.len() - 2]
        {
            let candidate = &original[..original.len() - 1];
            if msime_engine::is_complete_pinyin_input(candidate) {
                replay_letters(engine, candidate);
                let probe = engine.session.display_snapshot();
                if let Some(top) = probe.candidates.iter().find(|c| is_han_candidate(&c.word)) {
                    let score = top.weight - 600 * 2500 / 1000;
                    if score > best_score {
                        best_score = score;
                        best_key = candidate.to_owned();
                        let mut ranked: Vec<&msime_engine::WordItem> = probe.candidates.iter().collect();
                        crate::host_policy::sort_probe_nonfuzzy_first(&mut ranked, |c| c.fuzzy);
                        best_words = ranked.into_iter()
                            .filter(|c| is_han_candidate(&c.word))
                            .take(8)
                            .map(|c| c.word.to_string())
                            .collect();
                        collapsed_candidate = Some(candidate.to_owned());
                        best_cost = 600;
                    }
                }
                // 恢复用户原组字
                replay_letters(engine, &original);
            }
        }

        // v0.9.279：Seq2Seq 融合。模型提示是规范拼音串，精确查词得到 (key, words, top_score)；
        // 融合先验 +250（约 e^0.25 倍词频容差）后与编辑距离解码器的后验分比较：
        // 模型胜出则前置其词表，否则把模型词表作为去重补充追加在原生词表之后（最多 8 条）。
        const MODEL_FUSION_BONUS: i64 = 250;
        let hint_trim = model_hint.trim();
        let hint_letters: String = hint_trim.chars().filter(|c| c.is_ascii_lowercase()).collect();
        if rules != 0 && hint_letters.len() >= 2 && hint_letters.len() <= 16 && hint_letters.len() == hint_trim.len() {
            let model_decoded = engine
                .correction_index
                .as_ref()
                .map(|index| index.exact_lookup(hint_letters.as_str(), 6))
                .unwrap_or_default();
            if !model_decoded.words.is_empty() {
                let model_score = model_decoded.top_score.saturating_add(MODEL_FUSION_BONUS);
                let native_empty = best_key.is_empty() || best_words.is_empty();
                if native_empty || model_score > best_score {
                    if !native_empty {
                        for w in std::mem::take(&mut best_words) {
                            if !model_decoded.words.contains(&w) && !w.is_empty() {
                                best_words.push(w);
                            }
                        }
                    }
                    let mut merged = model_decoded.words;
                    for w in best_words {
                        if !merged.contains(&w) && !w.is_empty() {
                            merged.push(w);
                        }
                    }
                    merged.truncate(8);
                    best_words = merged;
                    best_key = model_decoded.key;
                    best_score = model_score;
                    best_cost = if hint_letters == original { 0 } else { 1000 };
                } else {
                    for w in model_decoded.words {
                        if !best_words.contains(&w) && !w.is_empty() && best_words.len() < 8 {
                            best_words.push(w);
                        }
                    }
                }
            }
        }

        if best_key.is_empty() || best_words.is_empty() {
            return Vec::new();
        }
        let collapsed = collapsed_candidate.as_deref() == Some(best_key.as_str());
        let invalid_input = !msime_engine::is_complete_pinyin_input(&original);
        if !crate::correction::fault_tolerant_gate(
            original.len(),
            best_cost,
            invalid_input,
            orig_is_strong_dict,
            collapsed,
            orig_score,
            best_score,
        ) {
            return Vec::new();
        }
        let accept = orig_score <= i64::MIN / 4
            || best_score >= orig_score.saturating_add(1099)
            || (collapsed
                && (best_score >= orig_score.saturating_sub(693)
                    || best_score.saturating_mul(2) >= orig_score))
            || (invalid_input
                && !collapsed
                && best_score > 0
                && (!orig_is_strong_dict || best_score > orig_score));
        if !accept {
            return Vec::new();
        }
        let mut words: Vec<String> = Vec::new();
        for w in best_words {
            if !words.iter().any(|x| *x == w) {
                words.push(w);
            }
            if words.len() >= 8 { break; }
        }
        let mut out = Vec::with_capacity(words.len() + 1);
        out.push(best_key);
        out.extend(words);
        out
    })
}

/// reset()：丢弃当前组字（Command::Cancel 的语义与引擎注释一致：“丢弃组字”）。
/// 不动学习数据，也不重建会话。
pub fn reset() {
    ENGINE.with(|cell| {
        if let Some(engine) = cell.borrow_mut().as_mut() {
            engine.session.command(Command::Cancel);
            engine.last_rerank_key = None;
            engine.last_sentence_key = None;
            engine.expanded_initial = None;
            engine.snapshot_valid = false;
            engine.sentence_pending = false;
            engine.recent_commits.clear();
            engine.last_key_at = None;
            engine.rescore_started_at = None;
        }
    });
}

/// isComposing()：当前是否有正在组合的拼音（以显示快照的预编辑串非空为准）。
pub fn is_composing() -> bool {
    ENGINE.with(|cell| match cell.borrow().as_ref() {
        Some(engine) => !engine.session.display_snapshot().preedit.is_empty(),
        None => false,
    })
}

/// isPrediction()：当前候选栏是否处于「联想（下一词预测）」态。
///
/// 引擎的语义是：上屏后没有预编辑串，但快照里带着预测行并且 prediction=true。
/// 中文组字时 prediction 一定是 false，所以这个接口可以和 isComposing() 互补使用。
pub fn is_prediction() -> bool {
    ENGINE.with(|cell| match cell.borrow().as_ref() {
        Some(engine) => engine.session.display_snapshot().prediction,
        None => false,
    })
}

/// setContextPredictions(words)：同步本机上下文预测候选（LocalPredictor 输出），供 Rust CandidateRanker 排序。
pub fn set_context_predictions(words: Vec<String>) {
    let next: Vec<String> = words.into_iter().filter(|w| !w.is_empty()).collect();
    let changed = CONTEXT_PREDICTIONS.with(|cell| {
        let mut cur = cell.borrow_mut();
        if *cur == next {
            false
        } else {
            *cur = next;
            true
        }
    });
    if changed {
        ENGINE.with(|cell| {
            if let Some(engine) = cell.borrow_mut().as_mut() {
                engine.snapshot_valid = false;
                engine.sentence_pending = false;
            }
        });
    }
}

/// set_correction_words(preedit, words)：同步宿主异步探测到的纠错候选。
/// 仅在 preedit 与当前快照一致时生效；状态变化时作废当前展示快照以便重新合并并刷新候选。
pub fn set_correction_words(preedit: String, words: Vec<String>) {
    let next_words: Vec<String> = words.into_iter().filter(|w| !w.is_empty()).collect();
    let changed = CORRECTION_STATE.with(|cell| {
        let mut cur = cell.borrow_mut();
        if cur.0 == preedit && cur.1 == next_words {
            return false;
        }
        // 只有「有纠错词 → 空」或「空 → 有纠错词」或非空词表变化才影响快照；
        // 空结果只更新 preedit 归属，不触发额外的快照重算。
        let affects_snapshot = !cur.1.is_empty() || !next_words.is_empty();
        *cur = (preedit, next_words);
        affects_snapshot
    });
    if changed {
        ENGINE.with(|cell| {
            if let Some(engine) = cell.borrow_mut().as_mut() {
                engine.snapshot_valid = false;
                engine.sentence_pending = false;
            }
        });
    }
}

/// set_typed_history(entries)：全量同步已上屏记忆（每项 `key\u0001text`，坏行跳过）。
pub fn set_typed_history(entries: Vec<String>) {
    let mut next: HashMap<String, String> = HashMap::new();
    for entry in entries {
        let Some((key, text)) = entry.split_once('\u{1}') else {
            continue;
        };
        if key.is_empty() || text.is_empty() {
            continue;
        }
        let k = crate::typed_history::normalize_key(key).into_owned();
        next.insert(k, text.to_owned());
    }
    let changed = TYPED_HISTORY.with(|cell| {
        let mut cur = cell.borrow_mut();
        if *cur == next {
            false
        } else {
            *cur = next;
            true
        }
    });
    if changed {
        ENGINE.with(|cell| {
            if let Some(engine) = cell.borrow_mut().as_mut() {
                engine.snapshot_valid = false;
                engine.sentence_pending = false;
            }
        });
    }
}

/// remember_typed_history(preedit, text)：增量记录一次上屏（与 Kotlin TypedHistoryStore 同步）。
pub fn remember_typed_history(preedit: String, text: String) {
    if preedit.is_empty() || text.is_empty() {
        return;
    }
    let key = crate::typed_history::normalize_key(&preedit).into_owned();
    let changed = TYPED_HISTORY.with(|cell| {
        let mut cur = cell.borrow_mut();
        if cur.get(&key).map(String::as_str) == Some(text.as_str()) {
            false
        } else {
            cur.insert(key, text);
            true
        }
    });
    if changed {
        ENGINE.with(|cell| {
            if let Some(engine) = cell.borrow_mut().as_mut() {
                engine.snapshot_valid = false;
                engine.sentence_pending = false;
            }
        });
    }
}

/// set_typed_history_allowed(allowed)：私有输入或关闭学习时禁用已上屏记忆提升。
pub fn set_typed_history_allowed(allowed: bool) {
    let changed = TYPED_HISTORY_ALLOWED.with(|c| {
        let prev = c.get();
        if prev != allowed {
            c.set(allowed);
            true
        } else {
            false
        }
    });
    if changed {
        ENGINE.with(|cell| {
            if let Some(engine) = cell.borrow_mut().as_mut() {
                engine.snapshot_valid = false;
                engine.sentence_pending = false;
            }
        });
    }
}

/// setPredictionAllowed(allowed)：临时开关联想（英文模式关掉，切回中文再打开）。
pub fn set_prediction_allowed(allowed: bool) {
    ENGINE.with(|cell| {
        if let Some(engine) = cell.borrow_mut().as_mut() {
            engine.session.set_prediction_allowed(allowed);
            engine.snapshot_valid = false;
            engine.sentence_pending = false;
        }
    });
}

/// setLearningEnabled(enabled)：临时开关学习写入（敏感输入框静音，普通输入框恢复）。
/// 私有输入语义与青简一致：写入吞掉、读取照常、排序不变；只在当前会话切换写入标记，
/// 不重建会话、不清组字、不改变已学候选顺序。返回最终是否处于目标状态。
pub fn set_learning_enabled(enabled: bool) -> bool {
    LEARNING_ENABLED.with(|c| c.set(enabled));
    ENGINE.with(|cell| {
        let mut borrow = cell.borrow_mut();
        let Some(engine) = borrow.as_mut() else {
            // 引擎尚未 init：记下偏好，下次 init 应用
            return true;
        };
        engine.learning = enabled;
        if !enabled {
            engine.recent_commits.clear();
        }
        engine.session.set_learning_writes_enabled(enabled);
        // 排序无需重算：读取/排序路径不依赖本开关，只影响后续上屏是否写回学习。
        true
    })
}

/// setNeuralRerankEnabled(enabled)：开关本地神经整句重排（默认开启；需重建会话）。
/// 返回最终是否已处于目标状态；引擎尚未 init 时只记录偏好，下次 init 生效。
pub fn set_neural_rerank_enabled(enabled: bool) -> bool {
    let current = ENGINE.with(|cell| cell.borrow().as_ref().map(|_| NEURAL_ENABLED.with(|c| c.get())));
    let Some(_) = current else {
        NEURAL_ENABLED.with(|c| c.set(enabled));
        return true;
    };
    if NEURAL_ENABLED.with(|c| c.get()) == enabled {
        return true;
    }
    let taken = ENGINE.with(|cell| cell.borrow_mut().take());
    let Some(engine) = taken else {
        return false;
    };
    let dict_dir = engine.dict_dir.clone();
    drop(engine);
    NEURAL_ENABLED.with(|c| c.set(enabled));
    init(&dict_dir)
}

/// setFuzzyEnabled(enabled)：开关全拼模糊音（需重建会话，并沿用当前学习开关）。
/// set_autocorrect_enabled(enabled)：开关拼音自动纠错（引擎纠错选项 + Rust 纠错探测门控）。
/// 返回最终是否已处于目标状态；引擎尚未 init 时只记录偏好，下次 init 生效。
pub fn set_autocorrect_enabled(enabled: bool) -> bool {
    let has_engine = ENGINE.with(|cell| cell.borrow().is_some());
    AUTOCORRECT_ENABLED.with(|c| c.set(enabled));
    if !has_engine {
        return true;
    }
    let taken = ENGINE.with(|cell| cell.borrow_mut().take());
    let Some(engine) = taken else {
        return false;
    };
    let dict_dir = engine.dict_dir.clone();
    drop(engine);
    init(&dict_dir)
}

/// 返回最终是否已处于目标状态；引擎尚未 init 时只记录偏好，下次 init 生效。
pub fn set_fuzzy_enabled(enabled: bool) -> bool {
    let has_engine = ENGINE.with(|cell| cell.borrow().is_some());
    FUZZY_ENABLED.with(|c| c.set(enabled));
    if !has_engine {
        return true;
    }
    let taken = ENGINE.with(|cell| cell.borrow_mut().take());
    let Some(engine) = taken else {
        return false;
    };
    let dict_dir = engine.dict_dir.clone();
    drop(engine);
    init(&dict_dir)
}

/// setRescoringContext(context)：把最近上屏的文字交给引擎，作为整句联想（神经重排）的上下文。
/// 引擎只保留最后 64 个字符；未 init 时忽略。
pub fn set_rescoring_context(context: &str) {
    ENGINE.with(|cell| {
        if let Some(engine) = cell.borrow_mut().as_mut() {
            engine.session.set_rescoring_context(context);
            let all: Vec<char> = context.chars().collect();
            let tail: Vec<char> = all.iter().rev().take(8).copied().collect::<Vec<_>>().into_iter().rev().collect();
            engine.context = tail.into_iter().collect();
            let full: Vec<char> = all.iter().rev().take(64).copied().collect::<Vec<_>>().into_iter().rev().collect();
            engine.full_context = full.into_iter().collect();
            engine.last_sentence_key = None;
            // v0.9.279 跨句上下文：取最后一个句末标点之前的最近 12 个字符，作为下一句整句重排的前文。
            const SENTENCE_END: &[char] = &['。', '！', '？', '.', '!', '?', '；', ';', '\n'];
            let bp = all.iter().rposition(|c| SENTENCE_END.contains(c));
            let prev: String = match bp {
                Some(idx) => {
                    let start = idx.saturating_sub(12);
                    all[start..idx].iter().collect()
                }
                None => String::new(),
            };
            engine.prev_sentence = prev.trim().to_string();
            engine.snapshot_valid = false;
            engine.sentence_pending = false;
        }
    });
}

/// 读取最近一次重排层的耗时与 KV 复用统计（主机基准/回归用；不暴露输入内容）。
/// 返回 (prefix_us, score_us, prefix_reused_tokens, prefix_computed_tokens) 及重排次数。
pub fn rerank_metrics() -> (u64, u64, u64, u64, u64) {
    ENGINE.with(|cell| match cell.borrow().as_ref().and_then(|e| e.reranker.as_ref()) {
        Some(rr) => (
            rr.stats.last_prefix_us,
            rr.stats.last_score_us,
            rr.stats.prefix_reused_tokens,
            rr.stats.prefix_computed_tokens,
            rr.stats.reranked_snapshots,
        ),
        None => (0, 0, 0, 0, 0),
    })
}

/// v0.9.96 P1 诊断：返回神经重排真实调用计数与最近分数分布（不改变行为）。
/// (loaded, enabled, rerank_calls, scored_candidates, reranked_snapshots, margin_positive_events,
///  last_min_score, last_max_score, last_best_margin, max_best_margin)
pub fn rerank_diagnostics() -> (bool, bool, u64, u64, u64, u64, f32, f32, f32, f32) {
    ENGINE.with(|cell| {
        let borrow = cell.borrow();
        let enabled = borrow.as_ref().is_some_and(|e| e.reranker.is_some()) && NEURAL_ENABLED.with(|c| c.get());
        match borrow.as_ref().and_then(|e| e.reranker.as_ref()) {
            Some(rr) => (
                true,
                enabled,
                rr.stats.rerank_calls,
                rr.stats.scored_candidates,
                rr.stats.reranked_snapshots,
                rr.stats.margin_positive_events,
                rr.stats.last_min_score,
                rr.stats.last_max_score,
                rr.stats.last_best_margin,
                rr.stats.max_best_margin,
            ),
            None => (false, enabled, 0, 0, 0, 0, 0.0, 0.0, 0.0, 0.0),
        }
    })
}

/// resetLearning()：清空学习数据（个人词频、联想 ngram、已学习惯）并重建会话。
/// 先丢弃当前会话与租约（重置需要独占维护租约），重置后再按原词典目录重新 init。
pub fn reset_learning() -> bool {
    let taken = ENGINE.with(|cell| cell.borrow_mut().take());
    let Some(engine) = taken else {
        return false;
    };
    let dict_dir = engine.dict_dir.clone();
    let paths = engine.paths.clone();
    // 显式 drop 会话与共享租约，释放 sqlite 连接并交还租约
    drop(engine);
    let reset_ok = reset_learned_data_without_english(&paths).is_ok();
    let reinit_ok = init(&dict_dir);
    reset_ok && reinit_ok
}

/// pruneLearning()：学习库超过 20 万条或 20MB 时清理低价值旧记录，并重建会话。
/// 返回删除行数：0 表示未超限或无需清理，-1 表示清理后重建会话失败。
/// 只在引擎线程调用（引擎 thread_local 在调用线程，重建会话需与 init 同线程）。
pub fn prune_learning_store() -> i64 {
    let taken = ENGINE.with(|cell| cell.borrow_mut().take());
    let Some(engine) = taken else {
        return 0;
    };
    let dict_dir = engine.dict_dir.clone();
    let paths = engine.paths.clone();
    drop(engine);
    msime_engine::flush_personal_learning();
    msime_engine::close_cached_databases();
    let removed = prune_learning_db(&paths.user("msime_user.db")).unwrap_or(0);
    if !init(&dict_dir) {
        return -1;
    }
    removed
}

/// 内存压力回调：清空纯查询缓存（词库/整句/联想/模糊/句模型续算），不影响当前组字、
/// 学习数据与后续候选结果。只在引擎线程调用，避免跨线程触碰 thread_local 会话状态。
pub fn trim_memory_caches() {
    ENGINE.with(|cell| {
        if let Some(engine) = cell.borrow_mut().as_mut() {
            engine.session.reset_cache();
            if let Some(path) = engine.sentence_model_path.as_deref() {
                // 重建宿主句模型重排器以丢弃其前缀 KV / 候选续算缓存，权重仍是共享 Arc。
                engine.sentence_reranker = msime_engine::shared_sentence_model(Path::new(path))
                    .map(msime_engine::SentenceReranker::new);
            }
            engine.snapshot_valid = false;
            engine.last_sentence_key = None;
            engine.expanded_initial = None;
        }
    });
    if let Ok(mut cache) = sentence_score_cache().lock() {
        cache.results.clear();
    }
    if let Some(sender) = SENTENCE_SCORE_SENDER.get() {
        let _ = sender.try_send(SentenceScoreCommand::Clear);
    }
    msime_engine::clear_hot_fuzzy_caches();
    msime_engine::clear_prediction_prefetch_cache();
}

/// shutdown()：丢弃会话（会写下学习并归还连接）并停掉引擎的后台写线程。
/// 由 ImeService.onDestroy 调用；之后再次 init 可以重新开始。
pub fn shutdown() {
    let had_engine = ENGINE.with(|cell| cell.borrow_mut().take().is_some());
    SENTENCE_MODEL_LOADED.with(|c| c.set(false));
    LEARNING_ENABLED.with(|c| c.set(true));
    if had_engine {
        msime_engine::shutdown();
    }
    msime_engine::close_cached_databases();
    msime_engine::clear_hot_fuzzy_caches();
    msime_engine::clear_prediction_prefetch_cache();
    if let Ok(mut cache) = sentence_score_cache().lock() {
        cache.results.clear();
    }
    if let Some(sender) = SENTENCE_SCORE_SENDER.get() {
        let _ = sender.try_send(SentenceScoreCommand::Clear);
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn product_enabled_schemes_only_allows_quanpin() {
        let enabled = super::product_enabled_schemes();
        assert!(enabled.contains(SchemeType::Quanpin));
        assert!(!enabled.contains(SchemeType::Shuangpin));
        assert!(!enabled.contains(SchemeType::Wubi));
        assert!(!enabled.contains(SchemeType::JapaneseRomaji));
        assert!(!enabled.contains(SchemeType::Cantonese));
        assert!(enabled.reads_main_dictionary());
    }

    #[test]
    fn prediction_neural_combiner_respects_margin_and_keeps_sources_aligned() {
        let mut snap = UiSnapshot::default();
        snap.candidates = vec!["要求".to_owned(), "认为".to_owned(), "纪要".to_owned(), "记录".to_owned()];
        snap.sources = vec![CAND_SOURCE_PREDICTION; 4];
        // 小优势不翻转，保持原顺序稳定。
        assert!(!super::apply_prediction_neural_scores(&mut snap, 4, &[-1.0, -0.9, -2.0, -2.5], 0.35));
        assert_eq!(snap.candidates[0], "要求");
        // 明确优势按候选总分重排，sources 同步。
        snap.sources[2] = CAND_SOURCE_DYNAMIC;
        assert!(super::apply_prediction_neural_scores(&mut snap, 4, &[-3.0, -2.0, -0.5, -2.5], 0.35));
        assert_eq!(snap.candidates[0], "纪要");
        assert_eq!(snap.sources[0], CAND_SOURCE_DYNAMIC);
        assert_eq!(snap.candidates.len(), 4);
    }

    #[test]
    fn sentence_hybrid_combiner_protects_strong_static_and_promotes_clear_neural_win() {
        let mut snap = UiSnapshot::default();
        snap.candidates = vec!["甲".to_owned(), "乙".to_owned()];
        snap.sources = vec![CAND_SOURCE_EXACT, CAND_SOURCE_EXACT];
        let weights = vec![(word_hash_u64("甲"), 8000), (word_hash_u64("乙"), 1000)];
        // 乙的神经分只高 0.5，静态词频明显更强的甲不应被翻转。
        super::apply_sentence_scores(&mut snap, &[0, 1], 2, &[-3.0, -2.5], 0.2, &weights);
        assert_eq!(snap.candidates[0], "甲");
        // 乙的神经总分大幅领先（1 字候选差 4 nat 以上）时允许翻盘。
        let mut snap2 = UiSnapshot::default();
        snap2.candidates = vec!["甲".to_owned(), "乙".to_owned()];
        snap2.sources = vec![CAND_SOURCE_EXACT, CAND_SOURCE_EXACT];
        super::apply_sentence_scores(&mut snap2, &[0, 1], 2, &[-8.0, -1.0], 0.2, &weights);
        assert_eq!(snap2.candidates[0], "乙");
    }

    #[test]
    fn sentence_rerank_margins_are_calibrated_per_length() {
        assert_eq!(super::sentence_rerank_margin(1), 0.02);
        assert_eq!(super::sentence_rerank_margin(3), 0.02);
        assert_eq!(super::sentence_rerank_margin(6), 0.22);
        assert_eq!(super::sentence_rerank_margin(7), 0.20);
        assert_eq!(super::sentence_rerank_margin(24), 0.20);
    }

    #[test]
    fn pure_initial_long_inputs_skip_neural_rerank() {
        assert!(super::pure_initial_long_skip_rerank("h'h'x'x"));
        assert!(super::pure_initial_long_skip_rerank("n'h'b'j"));
        assert!(!super::pure_initial_long_skip_rerank("h'h'x"));
        assert!(!super::pure_initial_long_skip_rerank("ni'hao"));
        assert!(!super::pure_initial_long_skip_rerank("ni'h'b'j"));
        assert!(!super::pure_initial_long_skip_rerank(""));
    }
    use super::*;

    #[test]
    fn fuzzy_rules_cover_all_expected_pairs_and_switch_threads_preference() {
        let expected = fuzzy_rule::Z_ZH | fuzzy_rule::C_CH | fuzzy_rule::S_SH
            | fuzzy_rule::R_L | fuzzy_rule::AN_ANG | fuzzy_rule::EN_ENG
            | fuzzy_rule::IN_ING | fuzzy_rule::IAN_IANG | fuzzy_rule::UAN_UANG
            | fuzzy_rule::UN_ONG;
        assert_eq!(FUZZY_RULES, expected, "默认必须精确包含 10 组模糊音（v0.9.228 取消 n/l、v0.9.229 取消 f/h；仍含 r/l、un/ong，不含 k/g）");
        assert_eq!(FUZZY_RULES, fuzzy_rule::ALL & !fuzzy_rule::N_L & !fuzzy_rule::F_H);
        assert!(FUZZY_ENABLED.with(|c| c.get()));
        assert!(set_fuzzy_enabled(false));
        assert!(!FUZZY_ENABLED.with(|c| c.get()));
        assert!(set_fuzzy_enabled(true));
        assert!(FUZZY_ENABLED.with(|c| c.get()));
    }

    #[test]
    fn autocorrect_switch_threads_preference_and_gates_probe() {
        assert!(AUTOCORRECT_ENABLED.with(|c| c.get()));
        assert_eq!(host_correction_rules(), crate::correction::RULE_ALL);
        assert!(set_autocorrect_enabled(false));
        assert!(!AUTOCORRECT_ENABLED.with(|c| c.get()));
        assert_eq!(host_correction_rules(), 0);
        assert!(probe_auto_correction("").is_empty());
        assert!(set_autocorrect_enabled(true));
        assert!(AUTOCORRECT_ENABLED.with(|c| c.get()));
        assert_eq!(host_correction_rules(), crate::correction::RULE_ALL);
        // 模糊音关闭时宿主纠错变体也不应再扩写模糊形近串。
        assert!(set_fuzzy_enabled(false));
        assert_eq!(host_correction_rules(), crate::correction::RULE_ALL & !crate::correction::RULE_FUZZY);
        assert!(set_fuzzy_enabled(true));
        assert_eq!(host_correction_rules(), crate::correction::RULE_ALL);
    }

    #[test]
    fn pinyin_syllables_table_is_sorted_for_binary_search() {
        let mut sorted = PINYIN_SYLLABLES.to_vec();
        sorted.sort_unstable();
        assert_eq!(PINYIN_SYLLABLES, sorted.as_slice());
        assert!(PINYIN_SYLLABLES.binary_search(&"zhangsan").is_err());
        assert!(PINYIN_SYLLABLES.binary_search(&"zhang").is_ok());
        assert!(PINYIN_SYLLABLES.binary_search(&"shuang").is_ok());
    }

    #[test]
    fn fuzzy_whole_word_is_not_deferred_by_correction_only() {
        // 完整多音节输入：只有 CORRECTION 排在 FUZZY 前时，不得把模糊整词降级；
        // 只有 EXACT/COMPLETION 才是真正的强候选，才允许后置模糊。
        let mut correction_first = UiSnapshot {
            composing: true,
            prediction: false,
            preedit: "xing'qi'yi".to_owned(),
            candidates: vec!["辛弃疾".into(), "星期一".into()],
            sources: vec![CAND_SOURCE_CORRECTION, CAND_SOURCE_FUZZY],
            exact_dict_leader: false,
        };
        defer_fuzzy_when_exact(&mut correction_first, "xing'qi'yi");
        assert_eq!(correction_first.sources[1], CAND_SOURCE_FUZZY, "纠错候选不能后置模糊整词");

        let mut exact_first = UiSnapshot {
            composing: true,
            prediction: false,
            preedit: "xing'qi'yi".to_owned(),
            candidates: vec!["星期一".into(), "星期姨".into()],
            sources: vec![CAND_SOURCE_EXACT, CAND_SOURCE_FUZZY],
            exact_dict_leader: false,
        };
        defer_fuzzy_when_exact(&mut exact_first, "xing'qi'yi");
        assert_eq!(exact_first.sources[1], CAND_SOURCE_FUZZY_DEFERRED, "精确全拼仍优先于模糊");
    }

    #[test]
    fn snapshot_layer_reordering_is_stable_and_length_preserving() {
        let mut snap = UiSnapshot {
            composing: true,
            prediction: false,
            preedit: "ni'hao".to_owned(),
            candidates: vec!["纠错".into(), "精确A".into(), "模糊".into(), "简拼".into(), "精确B".into(), "联想".into()],
            sources: vec![CAND_SOURCE_CORRECTION, CAND_SOURCE_EXACT, CAND_SOURCE_FUZZY, CAND_SOURCE_JIANPIN, CAND_SOURCE_EXACT, CAND_SOURCE_PREDICTION],
            exact_dict_leader: false,
        };
        let n = snap.candidates.len();
        enforce_snapshot_layers(&mut snap);
        assert_eq!(snap.candidates.len(), n, "分层不得增删候选");
        assert_eq!(snap.sources.len(), n, "sources 与 candidates 必须等长");
        let layers: Vec<u8> = snap.sources.iter().map(|&s| candidate_layer(s)).collect();
        assert!(layers.windows(2).all(|w| w[0] <= w[1]), "硬分层桶号必须单调不减: {layers:?}");
        // 同桶内保持原相对顺序（精确A 在 精确B 前；纠错、模糊、联想各自唯一）
        let pos_a = snap.candidates.iter().position(|c| c == "精确A").unwrap();
        let pos_b = snap.candidates.iter().position(|c| c == "精确B").unwrap();
        assert!(pos_a < pos_b);
        assert_eq!(snap.candidates[0], "精确A");
        assert_eq!(snap.candidates[n - 1], "联想");
    }

    #[test]
    fn permutation_roundtrip_is_bijection_and_never_drops_items() {
        let original = ["a".to_owned(), "b".into(), "c".into(), "d".into(), "e".into()];
        let mut arr = original.clone();
        // 目标：原下标 0->2, 1->0, 2->1, 3->4, 4->3
        let dest = [2usize, 0, 1, 4, 3];
        apply_permutation(&mut arr, &dest);
        for (old_idx, new_idx) in dest.iter().enumerate() {
            assert_eq!(arr[*new_idx], original[old_idx], "原位搬移不得丢词/错位");
        }
        let mut sorted = arr.clone();
        sorted.sort();
        assert_eq!(sorted, original);
    }

}
#[cfg(test)]
mod diagnostic_stats_tests {
    use super::*;

    #[test]
    fn diagnostic_lines_include_cache_drop_and_stage_counters() {
        let lines = diagnostic_lines();
        assert!(lines.iter().any(|l| l == "usage_write_dropped=0" || l.starts_with("usage_write_dropped=")));
        assert!(lines.iter().any(|l| l.starts_with("snapshot_cache_hits=")));
        assert!(lines.iter().any(|l| l.starts_with("sentence_cache_dropped=")));
        assert!(lines.iter().any(|l| l.starts_with("sentence_model_loaded=")));
        assert!(lines.iter().any(|l| l.starts_with("vendor_decode_us=")));
        assert_eq!(lines.len(), 16 + 11);
        // 诊断文本只含计数键值，不包含任何输入内容字段
        assert!(lines.iter().all(|l| l.contains('=')));
    }
}
