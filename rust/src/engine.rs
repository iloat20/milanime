//! msime-engine 适配层：把引擎的 Session 生命周期包装成 MiniIME 需要的 5 个操作。
//!
//! 文件系统约定（全部由 Kotlin 传入的 dict_dir 推导，均为绝对路径）：
//! - resources = dict_dir                         （Kotlin 侧为 filesDir/dict，阶段 5 负责解压到这里）
//! - user_data = dict_dir 的父目录/msime/user      （学习日志、工作词库）
//! - cache     = dict_dir 的父目录/msime/cache     （引擎缓存）
//!
//! 注意：msime-engine 的 Session 不保证 Send，而输入法对 native 的调用都在主线程，
//! 所以这里用 thread_local + RefCell 保存单例，不使用跨线程的 Mutex。

use std::cell::{Cell, RefCell};
use std::path::Path;
use std::time::Duration;

use rusqlite::{Connection, TransactionBehavior};

use crate::rerank::Reranker;
use msime_engine::{
    Command, DictionaryAccess, FrequencyAdjustmentMode, FrequencyAdjustmentOptions,
    FuzzyPinyinOptions, QuickPhraseEntry, RuntimePaths, Session, SessionOptions, fuzzy_rule,
    prepare_runtime_paths, request_autocorrect_mask, reset_learned_data,
};

/// 词典数据版本号，同时作为 msime 的“代次 id”（只允许 [0-9A-Za-z_-]，长度 1..=128）。
/// 换了词典数据文件后必须改这里，引擎才会重建工作词库副本。
pub const DICT_CONTENT_ID: &str = "dict-v2_0_45";

/// 单次 pushKey 最多返回的候选数（候选栏折叠时显示前几个，展开后最多显示 30 个）
const MAX_CANDIDATES: usize = 30;

/// 全拼模糊音规则（msime-engine 的 fuzzy_rule 位掩码，值由引擎定义、不可自造）：
/// zh/z、ch/c、sh/s、n/l、an/ang、en/eng、in/ing、ian/iang、uan/uang。
/// 参考 Rime/Trime 等开源输入法默认的「常见模糊音」组合；f/h、r/l 误伤较多，默认不开。
const FUZZY_RULES: u32 = fuzzy_rule::Z_ZH
    | fuzzy_rule::C_CH
    | fuzzy_rule::S_SH
    | fuzzy_rule::N_L
    | fuzzy_rule::AN_ANG
    | fuzzy_rule::EN_ENG
    | fuzzy_rule::IN_ING
    | fuzzy_rule::IAN_IANG
    | fuzzy_rule::UAN_UANG;

/// 全拼音节表（无声调，用于把用户短语的「完整拼音编码」推导出声母简拼，例如 woshiceshi → wscs）。
/// 贪心最长匹配：zhangsan → zhang+san → zs；xian 会按单音节 xian → x（不虚构额外切分）。
const PINYIN_SYLLABLES: &[&str] = &[
    "a", "ai", "an", "ang", "ao", "ba", "bai", "ban", "bang", "bao", "bei", "ben", "beng", "bi",
    "bian", "biao", "bie", "bin", "bing", "bo", "bu", "ca", "cai", "can", "cang", "cao", "ce",
    "cen", "ceng", "cha", "chai", "chan", "chang", "chao", "che", "chen", "cheng", "chi", "chong",
    "chou", "chu", "chua", "chuai", "chuan", "chuang", "chui", "chun", "chuo", "ci", "cong", "cou",
    "cu", "cuan", "cui", "cun", "cuo", "da", "dai", "dan", "dang", "dao", "de", "dei", "den",
    "deng", "di", "dia", "dian", "diao", "die", "ding", "diu", "dong", "dou", "du", "duan", "dui",
    "dun", "duo", "e", "ei", "en", "eng", "er", "fa", "fan", "fang", "fei", "fen", "feng", "fo",
    "fou", "fu", "ga", "gai", "gan", "gang", "gao", "ge", "gei", "gen", "geng", "gong", "gou",
    "gu", "gua", "guai", "guan", "guang", "gui", "gun", "guo", "ha", "hai", "han", "hang", "hao",
    "he", "hei", "hen", "heng", "hong", "hou", "hu", "hua", "huai", "huan", "huang", "hui", "hun",
    "huo", "ji", "jia", "jian", "jiang", "jiao", "jie", "jin", "jing", "jiong", "jiu", "ju", "juan",
    "jue", "jun", "ka", "kai", "kan", "kang", "kao", "ke", "ken", "keng", "kong", "kou", "ku", "kua",
    "kuai", "kuan", "kuang", "kui", "kun", "kuo", "la", "lai", "lan", "lang", "lao", "le", "lei",
    "leng", "li", "lia", "lian", "liang", "liao", "lie", "lin", "ling", "liu", "lo", "long", "lou",
    "lu", "luan", "lun", "luo", "lv", "lve", "ma", "mai", "man", "mang", "mao", "me", "mei", "men",
    "meng", "mi", "mian", "miao", "mie", "min", "ming", "miu", "mo", "mou", "mu", "na", "nai", "nan",
    "nang", "nao", "ne", "nei", "nen", "neng", "ni", "nian", "niang", "niao", "nie", "nin", "ning",
    "niu", "nong", "nou", "nu", "nuan", "nun", "nuo", "nv", "nve", "o", "ou", "pa", "pai", "pan",
    "pang", "pao", "pei", "pen", "peng", "pi", "pian", "piao", "pie", "pin", "ping", "po", "pou",
    "pu", "qi", "qia", "qian", "qiang", "qiao", "qie", "qin", "qing", "qiong", "qiu", "qu", "quan",
    "que", "qun", "ran", "rang", "rao", "re", "ren", "reng", "ri", "rong", "rou", "ru", "ruan",
    "rui", "run", "ruo", "sa", "sai", "san", "sang", "sao", "se", "sen", "seng", "sha", "shai",
    "shan", "shang", "shao", "she", "shei", "shen", "sheng", "shi", "shou", "shu", "shua", "shuai",
    "shuan", "shuang", "shui", "shun", "shuo", "si", "song", "sou", "su", "suan", "sui", "sun", "suo",
    "ta", "tai", "tan", "tang", "tao", "te", "teng", "ti", "tian", "tiao", "tie", "ting", "tong",
    "tou", "tu", "tuan", "tui", "tun", "tuo", "wa", "wai", "wan", "wang", "wei", "wen", "weng", "wo",
    "wu", "xi", "xia", "xian", "xiang", "xiao", "xie", "xin", "xing", "xiong", "xiu", "xu", "xuan",
    "xue", "xun", "ya", "yan", "yang", "yao", "ye", "yi", "yin", "ying", "yo", "yong", "you", "yu",
    "yuan", "yue", "yun", "za", "zai", "zan", "zang", "zao", "ze", "zei", "zen", "zeng", "zha",
    "zhai", "zhan", "zhang", "zhao", "zhe", "zhei", "zhen", "zheng", "zhi", "zhong", "zhou", "zhu",
    "zhua", "zhuai", "zhuan", "zhuang", "zhui", "zhun", "zhuo", "zi", "zong", "zou", "zu", "zuan",
    "zui", "zun", "zuo",
];

/// 把完整拼音编码推导为声母简拼；无法完整切分或结果不足 2 个字母时返回 None（宁缺勿错）。
fn initials_of_key(key: &str) -> Option<String> {
    let bytes = key.as_bytes();
    let mut i = 0usize;
    let mut out = String::with_capacity(bytes.len());
    while i < bytes.len() {
        let mut matched = 0usize;
        let max_len = (bytes.len() - i).min(6);
        for len in (1..=max_len).rev() {
            let seg = &key[i..i + len];
            if PINYIN_SYLLABLES.binary_search(&seg).is_ok() {
                matched = len;
                break;
            }
        }
        if matched == 0 {
            return None;
        }
        out.push(bytes[i] as char);
        i += matched;
    }
    if (2..=32).contains(&out.len()) {
        Some(out)
    } else {
        None
    }
}

/// 把宿主短语表展开成引擎可用的快捷短语条目：完整编码 + 推导出的声母简拼编码（同编码同文本去重）。
fn build_phrase_entries(pairs: &[(String, String)]) -> Vec<QuickPhraseEntry> {
    let mut out = Vec::with_capacity(pairs.len() * 2);
    let mut seen = std::collections::HashSet::with_capacity(pairs.len() * 2);
    for (key, text) in pairs {
        if seen.insert((key.clone(), text.clone())) {
            out.push(QuickPhraseEntry { key: key.clone(), text: text.clone() });
        }
    }
    for (key, text) in pairs {
        if let Some(jp) = initials_of_key(key) {
            if jp != *key && seen.insert((jp.clone(), text.clone())) {
                out.push(QuickPhraseEntry { key: jp, text: text.clone() });
            }
        }
    }
    out
}

/// 一个已初始化的引擎实例：持有词典租约 + 组字会话
struct Engine {
    /// init 时传入的词典目录，用于判断重复 init 是否同一份数据
    dict_dir: String,
    /// 运行时路径（学习日志/工作词库位置），“重置学习数据”时要重新传回引擎
    paths: RuntimePaths,
    /// 会话期间持有共享租约（与“重置学习”等维护操作互斥）；必须比 session 后释放
    _access: DictionaryAccess,
    session: Session,
    /// 最近一次写入的宿主短语表：重置学习会重建会话，这里保留一份以便自动恢复
    phrases: Vec<(String, String)>,
    /// 当前会话是否允许学习（敏感输入框会临时关闭，需重建会话）
    learning: bool,
    /// 离线因果 Transformer 重排层（权重缺失时 None，完全回退引擎原排序）
    reranker: Option<Reranker>,
    /// 最近上屏上下文（最多 8 个字符），供重排层前缀 KV 使用
    context: String,
}

thread_local! {
    /// 当前线程的引擎单例；None 表示尚未 init 或已 shutdown
    static ENGINE: RefCell<Option<Engine>> = const { RefCell::new(None) };
    /// init 重建会话时使用的学习开关（默认开启；敏感输入框切换时临时改 false）
    static LEARNING_ENABLED: Cell<bool> = const { Cell::new(true) };
    /// 是否启用本地神经整句重排（4M int8 模型，离线运行；设置页可关闭）
    static NEURAL_ENABLED: Cell<bool> = const { Cell::new(true) };
}

/// prepare(dict_dir)：只在后台准备运行目录/代次副本（不创建 Session、不占用 thread_local 引擎）。
/// 可由后台线程调用；完成后再在主线程 init 会命中已就绪代次快速路径，避免主线程复制大词库。
pub fn prepare(dict_dir: &str) -> bool {
    let resources = Path::new(dict_dir);
    let Some(base) = resources.parent() else {
        return false;
    };
    let work = base.join("msime");
    let user_data = work.join("user");
    let cache = work.join("cache");
    prepare_runtime_paths(resources, &user_data, &cache, DICT_CONTENT_ID).is_ok()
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

    let resources = Path::new(dict_dir);
    // dict_dir 约定为 <filesDir>/dict，父目录即应用私有目录
    let Some(base) = resources.parent() else {
        return false;
    };
    let work = base.join("msime");
    let user_data = work.join("user");
    let cache = work.join("cache");

    // 第一步：校验路径、建好 user_data/cache，并准备词库“代次”目录（首次会复制词库并回放学习日志）
    let Ok(paths) = prepare_runtime_paths(resources, &user_data, &cache, DICT_CONTENT_ID) else {
        return false;
    };

    // 第二步：拿共享租约，防止维护操作同时改词库
    let Ok(Some(access)) = DictionaryAccess::try_session(&paths.user_data, &paths.dictionaries)
    else {
        return false;
    };

    // 第三步：建会话。SessionOptions::new 的引擎库默认值就是：全拼、小鹤双拼、学习开；
    // 这里在默认值之上打开全拼模糊音、个人语境与用户自建词条并入候选，其余保持引擎默认
    let learning = LEARNING_ENABLED.with(|c| c.get());
    let mut options = SessionOptions::new(paths.clone());
    // 学习开关：普通输入框开（个人词频/联想 ngram），密码等敏感输入框临时关
    options.learning = learning;
    options.fuzzy_pinyin = FuzzyPinyinOptions { rules: FUZZY_RULES };
    // 自动纠错（拼音打字容错）：开启「相邻键误触 + 字母颠倒」，并自动附带漏打/多打字母纠错
    // （引擎的 request_autocorrect_mask：开启任一主项即同时启用 MISSING_OR_EXTRA；
    // 三个及以上完整音节输入时还会给出整句纠错候选；用户按原样上屏时引擎会记住不再纠正该串）
    options.autocorrect_types = request_autocorrect_mask(true, true);
    // 个人语境：上屏后把上下文交给引擎，配合个人 ngram 提高下一词联想命中率
    options.personal_context = true;
    // 个人词频调频：用户点选非首选候选后把它钉到该拼音的首位（Pin，触发次数 1），
    // 下次输入同一编码直接出用户选过的词；可在设置「重置学习数据」里清空。
    options.frequency = FrequencyAdjustmentOptions {
        mode: FrequencyAdjustmentMode::Pin,
        trigger_count: 1,
        linear_step: 1,
    };
    // 中英混输：中文组字时把英文词并入候选（如 meeting / wifi / PDF），不要求先切英文模式。
    options.mixed_candidates = true;
    options.english.mixed_candidates = true;
    // 中文混输的英文词至少 3 个字母才召回：避免 ni/de/le/shi 等短拼音被 night/shipping 等英文词挤到第 2 位；
    // 完整拼音输入时 Kotlin CandidateFilter 还会把纯英文候选稳定移到末尾（meeting/wifi 等非拼音仍保留混输）。
    options.english.minimum_prefix = 3;
    options.english.first_page_count = 1;
    // 个人词库：用户在设置里添加的「编码 → 词语/短语」按完整编码并入候选。
    // 首页行数设为 4：短语默认落在第 4 个候选位置，4 槽 / 5 槽候选栏都能直接看到（引擎默认 6 会排到第 6 位被挡住）。
    options.quick_phrase_candidates = true;
    options.first_page_rows = 4;
    // 整句神经重排：使用随包打包的 chinese-ime-lm 4M int8 本地模型（sentence-model.safetensors），
    // 只在引擎组出多条整句读法时按上下文重排，模型缺失/损坏时引擎自动回退 n-gram 排序。
    options.sentence_association.neural_keyboard = NEURAL_ENABLED.with(|c| c.get());
    // 自动造词边界（P1 D11）：只学习用户明确点选的词与搭配；回车原样上屏的临时英文/拼不成音节的
    // 字母串不自动写入英文词库，避免误触/输入中间态污染个人词库。
    options.learn_typed_spellings_on_enter = false;
    // 阶段 11：打开引擎自带的下一词预测（联想）。
    // 上屏后引擎用个人 ngram 召回最多 8 行，快照的 prediction=true、preedit 为空；
    // 选预测行仍然走 Session::select(index)，上屏后还会继续给出下一轮联想。
    options.next_word_prediction = true;
    let Ok(session) = Session::new(options) else {
        return false;
    };

    ENGINE.with(|cell| {
        // 先丢弃旧会话（会写下学习并归还连接），再放入新会话
        let reranker = Reranker::load(&resources.join("msime-rerank.bin"));
        *cell.borrow_mut() = Some(Engine {
            dict_dir: dict_dir.to_owned(),
            paths,
            _access: access,
            session,
            phrases: Vec::new(),
            learning,
            reranker,
            context: String::new(),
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
    match key {
        "backspace" => {
            engine.session.command(Command::Backspace);
        }
        " " => {}
        _ => {
            // 只接受单个小写 ASCII 字母
            let mut chars = key.chars();
            if let (Some(c), None) = (chars.next(), chars.next()) {
                if c.is_ascii_lowercase() {
                    engine.session.character(c as u8, false);
                }
            }
        }
    }
}

/// 一次展示快照打包的结果：候选栏刷新所需的全部信息，只走一次 display_snapshot()
#[derive(Default)]
pub struct UiSnapshot {
    pub composing: bool,
    pub prediction: bool,
    pub preedit: String,
    pub candidates: Vec<String>,
}

fn snapshot_of(engine: &Engine) -> UiSnapshot {
    let snap = engine.session.display_snapshot();
    let pre = snap.preedit.to_string();
    let composing = !pre.is_empty();
    // 去重并过滤空串（保留引擎原顺序，最多 MAX_CANDIDATES 条）；候选最多 30 条，O(n²) 比较开销可忽略
    let mut candidates: Vec<String> = Vec::with_capacity(snap.candidates.len().min(MAX_CANDIDATES));
    for item in snap.candidates.iter() {
        if candidates.len() >= MAX_CANDIDATES {
            break;
        }
        let word = item.word.as_str();
        if word.is_empty() || candidates.iter().any(|existing| existing == word) {
            continue;
        }
        candidates.push(word.to_owned());
    }
    UiSnapshot {
        composing,
        prediction: snap.prediction,
        preedit: if composing { pre } else { String::new() },
        candidates,
    }
}

/// 把重排层的候选池 log Z 精排应用到快照（权重缺失或未启用时原样返回）。
fn rerank_snapshot(engine: &mut Engine, snap: &mut UiSnapshot) {
    if snap.candidates.len() < 2 {
        return;
    }
    let pre = snap.preedit.clone();
    let pred = snap.prediction;
    let Engine { reranker, context, .. } = engine;
    if let Some(rr) = reranker.as_mut() {
        rr.rerank(&pre, pred, context, &mut snap.candidates);
    }
}

/// pushKeySnapshot(key)：推入按键并一次性返回组成状态 + 预编辑串 + 是否联想 + 候选列表。
/// 替代原来 pushKey + isComposing + preedit + candidates 的 4 次 JNI 往返与 4 次 display_snapshot。
pub fn push_key_snapshot(key: &str) -> UiSnapshot {
    ENGINE.with(|cell| {
        let mut borrow = cell.borrow_mut();
        let Some(engine) = borrow.as_mut() else {
            return UiSnapshot::default();
        };
        apply_key(engine, key);
        let mut snap = snapshot_of(engine);
        rerank_snapshot(engine, &mut snap);
        snap
    })
}

/// 滑行输入批量推入小写字母并只取一次展示快照：避免每字母都做一次完整 display_snapshot。
pub fn push_sequence_snapshot(keys: &str) -> UiSnapshot {
    ENGINE.with(|cell| {
        let mut borrow = cell.borrow_mut();
        let Some(engine) = borrow.as_mut() else {
            return UiSnapshot::default();
        };
        for b in keys.bytes() {
            if b.is_ascii_lowercase() {
                engine.session.character(b, false);
            }
        }
        let mut snap = snapshot_of(engine);
        rerank_snapshot(engine, &mut snap);
        snap
    })
}

/// snapshot()：只读当前展示快照（select / reset 之后刷新候选栏用）
pub fn snapshot() -> UiSnapshot {
    ENGINE.with(|cell| match cell.borrow_mut().as_mut() {
        Some(engine) => {
            let mut snap = snapshot_of(engine);
            rerank_snapshot(engine, &mut snap);
            snap
        }
        None => UiSnapshot::default(),
    })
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

/// preedit()：阶段 6 补充接口，返回当前正在组字的拼音串（例如 "nihao"）；无组字时为空串。
pub fn preedit() -> String {
    ENGINE.with(|cell| match cell.borrow().as_ref() {
        Some(engine) => engine.session.display_snapshot().preedit.to_string(),
        None => String::new(),
    })
}

/// select(index)：选中第 index 个候选，返回要上屏的文本；没有上屏内容时返回空串。
pub fn select(index: usize) -> String {
    ENGINE.with(|cell| {
        let mut borrow = cell.borrow_mut();
        let Some(engine) = borrow.as_mut() else {
            return String::new();
        };
        engine.session.select(index).commit.unwrap_or_default()
    })
}

/// select_snapshot(index)：选中候选并同时返回上屏文本 + 选后快照，避免 Kotlin 侧再发一次 snapshot JNI。
pub fn select_snapshot(index: usize) -> (String, UiSnapshot) {
    ENGINE.with(|cell| {
        let mut borrow = cell.borrow_mut();
        let Some(engine) = borrow.as_mut() else {
            return (String::new(), UiSnapshot::default());
        };
        let text = engine.session.select(index).commit.unwrap_or_default();
        let mut snap = snapshot_of(engine);
        rerank_snapshot(engine, &mut snap);
        (text, snap)
    })
}

/// removeCandidateSnapshot(index)：从个人词库删除该候选并返回最新快照（单字/联想词引擎可能不处理）。
pub fn remove_candidate_snapshot(index: usize) -> (bool, UiSnapshot) {
    ENGINE.with(|cell| {
        let mut borrow = cell.borrow_mut();
        let Some(engine) = borrow.as_mut() else {
            return (false, UiSnapshot::default());
        };
        let handled = engine.session.remove(index).handled;
        let mut snap = snapshot_of(engine);
        rerank_snapshot(engine, &mut snap);
        (handled, snap)
    })
}

/// 上下文感知拼音纠错探测（供 Kotlin PinyinCorrection 调用）：
/// 当前输入是引擎自身无法纠正的非法拼音时，Kotlin 生成若干候选纠错串（含触点预解码偏好），
/// 这里在当前会话里临时试算每个纠错串：取各候选串的首选词频权重最高者，返回其前几条候选，
/// 最后恢复用户原本的组字（Cancel 后重放原字母），不改学习数据、不 commit。
/// 返回值第一项为胜出的纠错串，随后是该纠错串的候选词；没有可用纠错时返回空。
pub fn probe_corrections(variants: &str) -> Vec<String> {
    ENGINE.with(|cell| {
        let mut borrow = cell.borrow_mut();
        let Some(engine) = borrow.as_mut() else {
            return Vec::new();
        };
        let snap = engine.session.display_snapshot();
        // 注意：引擎可能把低质量结果也标成 corrected_from（如 nihkao → 您靠，weight 很低），
        // 所以这里不因存在 corrected_from 就放弃，而是对所有纠错串按首选权重重新择优。
        let preedit = snap.preedit.to_string();
        let original: String = preedit.chars().filter(|c| c.is_ascii_lowercase()).collect();
        if original.len() < 3 || original.len() > 24 {
            return Vec::new();
        }
        // 声母简拼（每段只有一个字母，如 w's'y'w）不是错拼，不做纠错探测
        if preedit.contains('\'') && preedit.split('\'').all(|seg| seg.len() <= 1) {
            return Vec::new();
        }
        // 期望词长（汉字数）：取当前组字候选里第一个纯汉字词的长度（如 nihkao 的「您靠」=2），
        // 用于排除删字后变短的错误变体（如 hao 的「好」字频权重很高，但只有 1 字，不应压过「你好」）。
        let is_han_word = |w: &str| !w.is_empty() && w.chars().all(|c| ('\u{4e00}'..='\u{9fff}').contains(&c));
        let expected_len = snap
            .candidates
            .iter()
            .find(|c| is_han_word(&c.word))
            .map(|c| c.word.chars().count())
            .unwrap_or_else(|| preedit.split('\'').filter(|seg| !seg.is_empty()).count());
        let orig_score = snap
            .candidates
            .iter()
            .find(|c| is_han_word(&c.word) && c.word.chars().count() == expected_len)
            .map(|c| c.weight)
            .unwrap_or(i64::MIN);
        let mut best_variant = String::new();
        let mut best_words: Vec<String> = Vec::new();
        let mut best_score = i64::MIN;
        for variant in variants.split_whitespace().take(8) {
            if variant.len() < 2 || variant.len() > 24 || variant == original {
                continue;
            }
            if !variant.bytes().all(|b| b.is_ascii_lowercase()) {
                continue;
            }
            engine.session.command(Command::Cancel);
            for b in variant.bytes() {
                engine.session.character(b, false);
            }
            let probe = engine.session.display_snapshot();
            let Some(top) = probe
                .candidates
                .iter()
                .find(|c| is_han_word(&c.word) && c.word.chars().count() == expected_len)
            else {
                continue;
            };
            let score = top.weight;
            if score > best_score {
                best_score = score;
                best_variant = variant.to_owned();
                best_words = probe
                    .candidates
                    .iter()
                    .filter(|c| !c.word.is_empty())
                    .take(6)
                    .map(|c| c.word.to_string())
                    .collect();
            }
        }
        // 恢复原组字状态：先 Cancel 再按原字母重放，保证引擎里的候选下标仍然对应用户当前组字
        engine.session.command(Command::Cancel);
        for b in original.bytes() {
            engine.session.character(b, false);
        }
        // 只有探测结果明显优于引擎当前首选（词频权重更高）才接管，避免把引擎已有的好纠错改坏
        if best_words.is_empty() || best_score <= orig_score {
            return Vec::new();
        }
        let mut out = Vec::with_capacity(best_words.len() + 1);
        out.push(best_variant);
        out.extend(best_words);
        out
    })
}

/// reset()：丢弃当前组字（Command::Cancel 的语义与引擎注释一致：“丢弃组字”）。
/// 不动学习数据，也不重建会话。
pub fn reset() {
    ENGINE.with(|cell| {
        if let Some(engine) = cell.borrow_mut().as_mut() {
            engine.session.command(Command::Cancel);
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

/// setPredictionAllowed(allowed)：临时开关联想（英文模式关掉，切回中文再打开）。
pub fn set_prediction_allowed(allowed: bool) {
    ENGINE.with(|cell| {
        if let Some(engine) = cell.borrow_mut().as_mut() {
            engine.session.set_prediction_allowed(allowed);
        }
    });
}

/// setLearningEnabled(enabled)：临时开关学习（敏感输入框关闭，普通输入框恢复）。
/// 引擎的 learning 只在建会话时读取，所以开关变化时重建会话，并自动恢复自定义短语表。
/// 返回最终是否已处于目标状态。
pub fn set_learning_enabled(enabled: bool) -> bool {
    let current = ENGINE.with(|cell| cell.borrow().as_ref().map(|e| e.learning));
    let Some(current) = current else {
        // 引擎尚未 init：记下偏好，下次 init 生效
        LEARNING_ENABLED.with(|c| c.set(enabled));
        return true;
    };
    if current == enabled {
        return true;
    }
    let taken = ENGINE.with(|cell| cell.borrow_mut().take());
    let Some(mut engine) = taken else {
        return false;
    };
    let dict_dir = engine.dict_dir.clone();
    let phrases = std::mem::take(&mut engine.phrases);
    // 先 drop 会话与租约，再按新开关重建
    drop(engine);
    LEARNING_ENABLED.with(|c| c.set(enabled));
    let ok = init(&dict_dir);
    if ok {
        restore_phrases(&phrases);
        ENGINE.with(|cell| {
            if let Some(engine) = cell.borrow_mut().as_mut() {
                engine.phrases = phrases;
            }
        });
    }
    ok
}

/// setNeuralRerankEnabled(enabled)：开关本地神经整句重排（需重建会话，保留个人短语表）。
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
    let Some(mut engine) = taken else {
        return false;
    };
    let dict_dir = engine.dict_dir.clone();
    let phrases = std::mem::take(&mut engine.phrases);
    drop(engine);
    NEURAL_ENABLED.with(|c| c.set(enabled));
    let ok = init(&dict_dir);
    if ok {
        restore_phrases(&phrases);
        ENGINE.with(|cell| {
            if let Some(engine) = cell.borrow_mut().as_mut() {
                engine.phrases = phrases;
            }
        });
    }
    ok
}

/// setRescoringContext(context)：把最近上屏的文字交给引擎，作为整句联想（神经重排）的上下文。
/// 引擎只保留最后 64 个字符；未 init 时忽略。
pub fn set_rescoring_context(context: &str) {
    ENGINE.with(|cell| {
        if let Some(engine) = cell.borrow_mut().as_mut() {
            engine.session.set_rescoring_context(context);
            let tail: Vec<char> = context.chars().rev().take(8).collect();
            engine.context = tail.into_iter().rev().collect();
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

/// setUserPhrases(keys, texts)：把「拼音编码 → 词语/短语」写入引擎的宿主短语表。
/// 只接受 1..=32 个小写 ASCII 字母的编码与非空文本，其余条目由引擎自行过滤。
pub fn set_user_phrases(keys: &[String], texts: &[String]) -> bool {
    let mut pairs = Vec::with_capacity(keys.len().min(texts.len()));
    for (key, text) in keys.iter().zip(texts.iter()) {
        let k = key.trim();
        let t = text.trim();
        if k.is_empty() || t.is_empty() {
            continue;
        }
        if k.len() > 32 || !k.bytes().all(|b| b.is_ascii_lowercase()) {
            continue;
        }
        pairs.push((k.to_owned(), t.to_owned()));
    }
    // 完整编码外再生成声母简拼条目，输入简拼也能命中用户短语
    let entries = build_phrase_entries(&pairs);
    ENGINE.with(|cell| match cell.borrow_mut().as_mut() {
        Some(engine) => {
            engine.phrases = pairs;
            engine.session.set_quick_phrase_table(&entries);
            true
        }
        None => false,
    })
}

/// 把保存下来的宿主短语表重新写入当前会话（重置学习重建会话后调用）
fn restore_phrases(pairs: &[(String, String)]) {
    if pairs.is_empty() {
        return;
    }
    let entries = build_phrase_entries(pairs);
    ENGINE.with(|cell| {
        if let Some(engine) = cell.borrow_mut().as_mut() {
            engine.session.set_quick_phrase_table(&entries);
        }
    });
}

/// resetLearning()：清空学习数据（个人词频、联想 ngram、已学习惯）并重建会话。
/// 先丢弃当前会话与租约（重置需要独占维护租约），重置后再按原词典目录重新 init。
pub fn reset_learning() -> bool {
    let taken = ENGINE.with(|cell| cell.borrow_mut().take());
    let Some(mut engine) = taken else {
        return false;
    };
    let dict_dir = engine.dict_dir.clone();
    let paths = engine.paths.clone();
    // 自定义词库不随学习数据重置：先取出短语表，重建会话后自动写回
    let phrases = std::mem::take(&mut engine.phrases);
    // 显式 drop 会话与共享租约，释放 sqlite 连接并交还租约
    drop(engine);
    let reset_ok = reset_learned_data(&paths).is_ok();
    let reinit_ok = init(&dict_dir);
    if reinit_ok {
        restore_phrases(&phrases);
        ENGINE.with(|cell| {
            if let Some(engine) = cell.borrow_mut().as_mut() {
                engine.phrases = phrases;
            }
        });
    }
    reset_ok && reinit_ok
}

/// 学习库容量上限（P1 D8）：总行数与磁盘占用双阈值，超过后在键盘隐藏时低优先级清理。
const LEARNING_MAX_RECORDS: i64 = 200_000;
const LEARNING_MAX_BYTES: u64 = 20 * 1024 * 1024;

/// 清理顺序：先删低价值、可再学习的记录，用户手动词条与置顶词条始终保留。
/// `LEARNED_ONLY` 前缀表示只清理引擎自动学习的 upsert，不碰 `user_inserted=1` 与删除墓碑。
const LEARNING_EVICTION: &[(&str, &str)] = &[
    ("candidate_selection_state", "ORDER BY selection_count ASC, rowid ASC"),
    ("pick_transitions", "ORDER BY updated_at ASC, count ASC"),
    ("personal_trigram", "ORDER BY count ASC"),
    ("personal_bigram", "ORDER BY count ASC"),
    ("pinyin_typo_counts", "ORDER BY updated_at ASC, accepted ASC"),
    ("shuangpin_typo_counts", "ORDER BY updated_at ASC, accepted ASC"),
    ("pinyin_autocorrect_suppressions", "ORDER BY updated_at ASC"),
    ("shuangpin_autocorrect_suppressions", "ORDER BY updated_at ASC"),
    ("fixed_candidate_positions", "ORDER BY rowid ASC"),
    ("user_dictionary_operations", "LEARNED_ONLY ORDER BY weight ASC, updated_at ASC"),
];

fn learning_db_bytes(path: &Path) -> u64 {
    let mut total = 0u64;
    for suffix in ["", "-wal", "-shm"] {
        let mut name = path.as_os_str().to_os_string();
        name.push(suffix);
        total += std::fs::metadata(std::path::PathBuf::from(name))
            .map(|m| m.len())
            .unwrap_or(0);
    }
    total
}

fn table_exists(conn: &Connection, table: &str) -> bool {
    conn.query_row(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?1",
        [table],
        |_row| Ok(0i64),
    )
    .is_ok()
}

fn table_rows(conn: &Connection, table: &str) -> i64 {
    conn.query_row(&format!("SELECT COUNT(*) FROM {table}"), [], |r| r.get(0))
        .unwrap_or(0)
}

fn delete_oldest(conn: &Connection, table: &str, order: &str, limit: i64) -> rusqlite::Result<usize> {
    let sql = if let Some(rest) = order.strip_prefix("LEARNED_ONLY ") {
        format!(
            "DELETE FROM user_dictionary_operations WHERE rowid IN (SELECT rowid FROM user_dictionary_operations WHERE operation='upsert' AND user_inserted=0 {rest} LIMIT ?1)"
        )
    } else {
        match table {
            "personal_bigram" => format!(
                "DELETE FROM personal_bigram WHERE (previous, word) IN (SELECT previous, word FROM personal_bigram {order} LIMIT ?1)"
            ),
            "personal_trigram" => format!(
                "DELETE FROM personal_trigram WHERE (earlier, previous, word) IN (SELECT earlier, previous, word FROM personal_trigram {order} LIMIT ?1)"
            ),
            _ => format!(
                "DELETE FROM {table} WHERE rowid IN (SELECT rowid FROM {table} {order} LIMIT ?1)"
            ),
        }
    };
    conn.execute(&sql, [limit])
}

/// 按 20 万条 / 20MB 上限淘汰最旧、最低频的学习记录；返回删除的行数（未超限返回 0）。
fn prune_learning_db(path: &Path) -> rusqlite::Result<i64> {
    if !path.is_file() {
        return Ok(0);
    }
    let mut conn = Connection::open(path)?;
    let _ = conn.busy_timeout(Duration::from_secs(5));
    let mut present: Vec<(&str, &str)> = Vec::new();
    let mut total_rows = 0i64;
    for &(table, order) in LEARNING_EVICTION {
        if table_exists(&conn, table) {
            present.push((table, order));
            total_rows += table_rows(&conn, table);
        }
    }
    if total_rows <= LEARNING_MAX_RECORDS && learning_db_bytes(path) <= LEARNING_MAX_BYTES {
        return Ok(0);
    }

    let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let mut rows = total_rows;
    let mut removed = 0i64;
    while rows > LEARNING_MAX_RECORDS {
        let excess = rows - LEARNING_MAX_RECORDS;
        let mut any = false;
        for &(table, order) in &present {
            // 每轮每表最多删 5000 行，避免一次长事务长时间占住学习库
            let limit = excess.min(5_000);
            if limit <= 0 {
                break;
            }
            let n = delete_oldest(&tx, table, order, limit)? as i64;
            if n > 0 {
                rows -= n;
                removed += n;
                any = true;
                if rows <= LEARNING_MAX_RECORDS {
                    break;
                }
            }
        }
        if !any {
            break;
        }
    }
    tx.commit()?;
    // 条数未超但文件偏大（删除后的空洞/WAL）时，做一次 checkpoint + VACUUM 回收空间
    if learning_db_bytes(path) > LEARNING_MAX_BYTES {
        let _ = conn.execute_batch("PRAGMA wal_checkpoint(TRUNCATE)");
        let _ = conn.execute_batch("VACUUM");
    }
    Ok(removed)
}

/// pruneLearning()：学习库超过 20 万条或 20MB 时清理低价值旧记录，并重建会话。
/// 返回删除行数：0 表示未超限或无需清理，-1 表示清理后重建会话失败。
/// 只在主线程、键盘隐藏时调用（引擎 thread_local 在调用线程，重建会话需与 init 同线程）。
pub fn prune_learning_store() -> i64 {
    let taken = ENGINE.with(|cell| cell.borrow_mut().take());
    let Some(mut engine) = taken else {
        return 0;
    };
    let dict_dir = engine.dict_dir.clone();
    let paths = engine.paths.clone();
    let phrases = std::mem::take(&mut engine.phrases);
    drop(engine);
    msime_engine::flush_personal_learning();
    msime_engine::close_cached_databases();
    let removed = prune_learning_db(&paths.user("msime_user.db")).unwrap_or(0);
    if !init(&dict_dir) {
        return -1;
    }
    restore_phrases(&phrases);
    ENGINE.with(|cell| {
        if let Some(engine) = cell.borrow_mut().as_mut() {
            engine.phrases = phrases;
        }
    });
    removed
}

/// shutdown()：丢弃会话（会写下学习并归还连接）并停掉引擎的后台写线程。
/// 由 ImeService.onDestroy 调用；之后再次 init 可以重新开始。
pub fn shutdown() {
    let had_engine = ENGINE.with(|cell| cell.borrow_mut().take().is_some());
    LEARNING_ENABLED.with(|c| c.set(true));
    if had_engine {
        msime_engine::shutdown();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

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
    fn initials_of_key_derives_valid_abbreviations() {
        assert_eq!(initials_of_key("woshiceshi").as_deref(), Some("wscs"));
        assert_eq!(initials_of_key("zhangsan").as_deref(), Some("zs"));
        // xian 按单音节 xian 切分，简拼只有 1 个字母，不生成
        assert_eq!(initials_of_key("xian"), None);
        // 单个声母/无法完整切分的编码不生成简拼，宁缺勿错
        assert_eq!(initials_of_key("a"), None);
        assert_eq!(initials_of_key("woshixyz"), None);
        assert_eq!(initials_of_key(""), None);
    }

    #[test]
    fn prune_learning_db_enforces_cap_and_keeps_user_words() {
        let path = std::env::temp_dir().join(format!("miniime-prune-{}.db", std::process::id()));
        let _ = std::fs::remove_file(&path);
        {
            let conn = Connection::open(&path).unwrap();
            conn.execute_batch(
                "CREATE TABLE personal_bigram(previous TEXT NOT NULL,word TEXT NOT NULL,count INTEGER NOT NULL,PRIMARY KEY(previous,word)) WITHOUT ROWID;
                 CREATE TABLE candidate_selection_state(context_key TEXT NOT NULL,entry_key TEXT NOT NULL,value TEXT NOT NULL,selection_count INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(context_key,entry_key,value));
                 CREATE TABLE user_dictionary_operations(dictionary TEXT NOT NULL,key TEXT NOT NULL,value TEXT NOT NULL,operation TEXT NOT NULL,weight INTEGER NOT NULL DEFAULT 0,display TEXT NOT NULL DEFAULT '',user_inserted INTEGER NOT NULL DEFAULT 0,updated_at INTEGER NOT NULL DEFAULT(unixepoch()),PRIMARY KEY(dictionary,key,value));
                 WITH RECURSIVE seq(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM seq WHERE x<150000)
                   INSERT INTO personal_bigram(previous,word,count) SELECT 'p'||x,'w'||x,x FROM seq;
                 WITH RECURSIVE seq(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM seq WHERE x<50010)
                   INSERT INTO candidate_selection_state(context_key,entry_key,value,selection_count) SELECT 'c'||x,'k'||x,'v'||x,x FROM seq;
                 INSERT INTO user_dictionary_operations(dictionary,key,value,operation,weight,user_inserted) VALUES('pinyin','wo','我的','upsert',1,1);
                 INSERT INTO user_dictionary_operations(dictionary,key,value,operation,weight,user_inserted) VALUES('pinyin','ta','他','delete',0,0);
                 INSERT INTO user_dictionary_operations(dictionary,key,value,operation,weight,user_inserted) VALUES('pinyin','xue','学习','upsert',5,0);",
            )
            .unwrap();
        }
        let removed = prune_learning_db(&path).unwrap();
        assert!(removed > 0, "expected rows evicted");
        let conn = Connection::open(&path).unwrap();
        let total: i64 = ["personal_bigram", "candidate_selection_state", "user_dictionary_operations"]
            .iter()
            .map(|t| table_rows(&conn, t))
            .sum();
        assert!(total <= LEARNING_MAX_RECORDS, "total rows after prune={total}");
        let user_word: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM user_dictionary_operations WHERE key='wo' AND user_inserted=1",
                [],
                |r| r.get(0),
            )
            .unwrap();
        let tombstone: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM user_dictionary_operations WHERE key='ta' AND operation='delete'",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(user_word, 1, "user-inserted word must be kept");
        assert_eq!(tombstone, 1, "delete tombstone must be kept");
        drop(conn);
        for suffix in ["", "-wal", "-shm"] {
            let _ = std::fs::remove_file(format!("{}{}", path.to_string_lossy(), suffix));
        }
    }

    #[test]
    fn build_phrase_entries_expands_and_deduplicates() {
        let pairs = vec![
            ("woshiceshi".to_string(), "我是测试短语".to_string()),
            ("woshiceshi".to_string(), "我是测试短语".to_string()),
            ("zhangsan".to_string(), "张三".to_string()),
        ];
        let entries = build_phrase_entries(&pairs);
        let has = |key: &str, text: &str| {
            entries.iter().any(|e| e.key == key && e.text == text)
        };
        assert!(has("woshiceshi", "我是测试短语"));
        assert!(has("wscs", "我是测试短语"));
        assert!(has("zhangsan", "张三"));
        assert!(has("zs", "张三"));
        // 同一编码多条短语时去重后不重复展开；去重只针对 (key, text)
        assert_eq!(
            entries.iter().filter(|e| e.key == "woshiceshi" && e.text == "我是测试短语").count(),
            1
        );
        let second = vec![
            ("woshiceshi".to_string(), "我是测试短语".to_string()),
            ("woshiceshi".to_string(), "我是测试短语".to_string()),
        ];
        let entries2 = build_phrase_entries(&second);
        assert_eq!(entries2.len(), 2);
    }
}