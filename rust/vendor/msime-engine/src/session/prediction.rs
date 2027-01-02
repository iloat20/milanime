//! 上屏后的空闲候选；没有预编辑，不参与普通组字的自动提交。

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{self, Sender};
use std::sync::{Arc, Mutex, OnceLock};

use crate::dictionary::nextword::NextWordIndex;
use crate::dictionary::pinyin::PinyinDatabase;
use crate::dictionary::{DictRow, PinyinIndex};
use crate::lattice::offensive::OffensiveWords;
use crate::ordering::{apply_order, prediction_order, CandidateScorer};
use crate::text::is_all_han;
use crate::types::{CandidateSource, SharedString, WordItem};
use crate::user_dictionary::ngram_store::PersonalNgramStore;

const LIMIT: usize = 48;
const PREFETCH_CACHE_LIMIT: usize = 64;

/// 打开候选池（[`Prediction::set_pool`]）时词库续写多取到几条，模型排过之后仍只给 [`LIMIT`] 条。与 `PinyinDatabase::query_next_words` 每张表的上限相同。
pub(super) const POOL: usize = 32;

/// 联想预取缓存键：词库路径 + 个人日志路径 + (上屏词, 读音, 个人上下文前词)。
#[derive(Clone, PartialEq, Eq, Hash)]
struct PredKey {
    db: PathBuf,
    personal: PathBuf,
    word: String,
    pinyin: String,
    previous: String,
}

impl PredKey {
    fn new(db: &Path, word: &str, pinyin: &str, previous: &str, personal: Option<&PersonalNgramStore>) -> Self {
        Self {
            db: db.to_path_buf(),
            personal: personal.map_or_else(PathBuf::new, |store| store.journal_path().to_path_buf()),
            word: word.to_owned(),
            pinyin: pinyin.to_owned(),
            previous: previous.to_owned(),
        }
    }
}

#[derive(Clone)]
pub(super) enum Reading {
    None,
    Pinyin(SharedString),
    /// 语言词库使用自己的音节键与未转换的词面。
    Language {
        key: SharedString,
        word: SharedString,
    },
}

#[derive(Default)]
struct Predicted {
    rows: Vec<WordItem>,
    seeds: Vec<(String, Reading)>,
    personal: usize,
}

struct PendingPrediction {
    key: PredKey,
    word: String,
    pinyin: String,
    committed: String,
    previous: String,
    personal: Option<Arc<PersonalNgramStore>>,
}

struct PrefetchJob {
    key: PredKey,
    word: String,
    pinyin: String,
    personal: Option<Arc<PersonalNgramStore>>,
}

struct PrefetchState {
    cache: Mutex<HashMap<PredKey, Arc<Predicted>>>,
    inflight: Mutex<HashSet<PredKey>>,
    tx: Mutex<Sender<PrefetchJob>>,
}

static PREFETCH: OnceLock<PrefetchState> = OnceLock::new();
static PREFETCH_DONE: AtomicU64 = AtomicU64::new(0);

fn prefetch_state() -> &'static PrefetchState {
    PREFETCH.get_or_init(|| {
        let (tx, rx) = mpsc::channel::<PrefetchJob>();
        let _ = std::thread::Builder::new()
            .name("msime-prediction-prefetch".to_owned())
            .spawn(move || prefetch_worker(rx));
        PrefetchState {
            cache: Mutex::new(HashMap::new()),
            inflight: Mutex::new(HashSet::new()),
            tx: Mutex::new(tx),
        }
    })
}

struct PrefetchDictionary {
    connection: Option<rusqlite::Connection>,
    index: Option<PinyinIndex>,
    next_word_index: Option<NextWordIndex>,
}

fn prefetch_worker(rx: mpsc::Receiver<PrefetchJob>) {
    let mut dictionaries: HashMap<PathBuf, PrefetchDictionary> = HashMap::new();
    while let Ok(job) = rx.recv() {
        let personal_rows = job
            .personal
            .as_ref()
            .map(|store| store.next_words(&job.key.previous, LIMIT))
            .unwrap_or_default();
        let dict_rows = if job.pinyin.is_empty() || !is_all_han(&job.word) {
            Vec::new()
        } else {
            let dictionary = dictionaries.entry(job.key.db.clone()).or_insert_with(|| {
                let index = PinyinIndex::load(&job.key.db);
                let next_word_index = NextWordIndex::load(
                    &job.key.db.with_file_name(crate::assets::NEXT_WORD_INDEX),
                );
                let connection = if index.is_some() {
                    None
                } else {
                    PinyinDatabase::open_read_only_connection(&job.key.db)
                };
                PrefetchDictionary { connection, index, next_word_index }
            });
            if let Some(index) = dictionary.index.as_ref() {
                PinyinDatabase::query_next_words_with_index(
                    index,
                    dictionary.next_word_index.as_ref(),
                    &job.word,
                    &job.pinyin,
                    LIMIT,
                )
            } else if let Some(connection) = dictionary.connection.as_ref() {
                PinyinDatabase::query_next_words_readonly(
                    connection,
                    dictionary.next_word_index.as_ref(),
                    &job.word,
                    &job.pinyin,
                    LIMIT,
                )
            } else {
                Vec::new()
            }
        };
        let predicted = Arc::new(assemble_pinyin_prediction(
            &job.word,
            &job.pinyin,
            personal_rows,
            dict_rows,
        ));
        let state = prefetch_state();
        {
            let mut cache = state.cache.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
            if cache.len() >= PREFETCH_CACHE_LIMIT && !cache.contains_key(&job.key) {
                // 简单容量控制：丢最早插入的一半（pending 的键在 poll 中会重新入队）。
                let drop_keys: Vec<PredKey> = cache.keys().take(PREFETCH_CACHE_LIMIT / 2).cloned().collect();
                for key in drop_keys {
                    cache.remove(&key);
                }
            }
            cache.insert(job.key.clone(), predicted);
            PREFETCH_DONE.fetch_add(1, Ordering::Relaxed);
        }
        state
            .inflight
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .remove(&job.key);
    }
}

/// 清空联想预取缓存（不打断在途查询，结果仍受容量上限约束）。
pub(crate) fn clear_prefetch_cache() {
    let state = prefetch_state();
    state
        .cache
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .clear();
}

fn enqueue(job: PrefetchJob) -> bool {
    let state = prefetch_state();
    {
        let mut inflight = state.inflight.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        if !inflight.insert(job.key.clone()) {
            return true;
        }
    }
    let sent = state
        .tx
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .send(job);
    if sent.is_err() {
        state.inflight.lock().unwrap_or_else(|poisoned| poisoned.into_inner()).clear();
    }
    sent.is_ok()
}

fn push_predicted(
    out: &mut Predicted,
    offensive: &OffensiveWords,
    word: &str,
    pinyin: &str,
    weight: i64,
    seed_word: String,
    seed_reading: Reading,
) {
    if out.rows.len() == LIMIT || out.rows.iter().any(|row| row.word == word) {
        return;
    }
    if offensive.is_offensive(word) || offensive.is_offensive(&seed_word) {
        return;
    }
    let mut row = WordItem::new("", word, weight, CandidateSource::Generated, pinyin);
    row.sentence_words.push(word.to_owned());
    out.rows.push(row);
    out.seeds.push((seed_word, seed_reading));
}

fn assemble_pinyin_prediction(
    word: &str,
    pinyin: &str,
    personal_rows: Vec<(String, u64)>,
    dict_rows: Vec<DictRow>,
) -> Predicted {
    let offensive = OffensiveWords::default();
    let mut out = Predicted::default();
    for (next, count) in personal_rows {
        if !is_all_han(&next) {
            continue;
        }
        if next.chars().count() == 1 && count < 2 {
            continue;
        }
        push_predicted(
            &mut out,
            &offensive,
            &next,
            "",
            count.min(i64::MAX as u64) as i64,
            next.clone(),
            Reading::None,
        );
    }
    out.personal = out.rows.len();
    if pinyin.is_empty() {
        return out;
    }
    for row in dict_rows {
        let seed_word = format!("{word}{}", row.value);
        let seed_reading = Reading::Pinyin(format!("{pinyin}'{}", row.key).into());
        push_predicted(
            &mut out,
            &offensive,
            &row.value,
            &row.key,
            row.weight,
            seed_word,
            seed_reading,
        );
    }
    out
}

#[cfg(any(test, feature = "test-support"))]
pub(super) fn assemble_words_for_test(
    word: &str,
    pinyin: &str,
    personal_rows: Vec<(String, u64)>,
    dict_rows: Vec<DictRow>,
) -> Vec<String> {
    assemble_pinyin_prediction(word, pinyin, personal_rows, dict_rows)
        .rows
        .into_iter()
        .map(|row| row.word.to_string())
        .collect()
}

pub(super) struct Prediction {
    pub enabled: bool,
    /// 仅联想一次时，选中联想行就结束，下一次普通上屏仍会产生联想。
    pub once: bool,
    allowed: bool,
    /// 宿主挂了候选打分器：词库续写多取到 [`POOL`] 条，等 [`Self::order`] 按模型排过再截到 [`LIMIT`]。
    pool: bool,
    pub rows: Vec<WordItem>,
    seeds: Vec<(String, Reading)>,
    /// `rows` 开头有几行是个人习惯（`PersonalNgramStore::next_words`），其余是词库续写。
    personal: usize,
    /// 候选池里排在 `rows` 之外的词库续写，连同各自的种子；只在打开候选池时有。
    spare: Vec<(WordItem, (String, Reading))>,
    /// 这次上屏的文字，等 [`Self::order`] 拿它接在上文后面打分；排过一次、或者没有可排的就是 `None`，所以每次上屏只打一次分。
    pending: Option<String>,
    path: PathBuf,
    database: Option<PinyinDatabase>,
    /// 联想不给的粗俗词：词库打开时从它的 `sentence_excluded` 表读，没有就是内嵌表，见 `lattice::offensive`。
    offensive: OffensiveWords,
    /// v0.9.98：后台异步联想尚未回填的请求。
    pending_async: Option<PendingPrediction>,
}

impl Prediction {
    pub fn new(enabled: bool, path: PathBuf) -> Self {
        Self {
            enabled,
            allowed: true,
            once: false,
            pool: false,
            rows: Vec::new(),
            seeds: Vec::new(),
            personal: 0,
            spare: Vec::new(),
            pending: None,
            path,
            database: None,
            offensive: OffensiveWords::default(),
            pending_async: None,
        }
    }

    pub fn clear(&mut self) {
        self.rows.clear();
        self.seeds.clear();
        self.personal = 0;
        self.spare.clear();
        self.pending = None;
        // 任何输入状态变更/清空都会取消尚未回填的异步联想，避免把旧预测填进新的组字态。
        self.pending_async = None;
    }

    pub fn set_allowed(&mut self, allowed: bool) {
        self.allowed = allowed;
        if !allowed {
            self.clear();
        }
    }

    /// 只影响之后的联想；关掉时正在显示的行留着（它们已经是按词频的前 [`LIMIT`] 条），只是不再等模型排序。
    pub fn set_pool(&mut self, enabled: bool) {
        self.pool = enabled;
        if !enabled {
            self.spare.clear();
            self.pending = None;
        }
    }

    pub fn pool_enabled(&self) -> bool {
        self.pool
    }

    pub fn selected(&self, index: usize) -> Option<(WordItem, String, Reading)> {
        let row = self.rows.get(index)?.clone();
        let (word, reading) = self.seeds.get(index)?.clone();
        Some((row, word, reading))
    }

    /// `word` 与 `reading` 是查词库续写用的种子（连续选联想时是上一次的种子接上选中的行），`committed` 是这一次真正上屏的文字，打分时接在上文后面。
    pub fn show(
        &mut self,
        word: &str,
        reading: &Reading,
        committed: &str,
        previous: &str,
        personal: Option<&PersonalNgramStore>,
        word_continuations: impl FnOnce(usize) -> Vec<(String, i64, Reading)>,
    ) {
        self.clear();
        if !self.enabled || !self.allowed || !is_all_han(word) {
            return;
        }
        // 词库在第一次联想时才打开，个人习惯行也要按词库的粗俗词表过滤，所以先打开它。
        if self.database.is_none() {
            let database = PinyinDatabase::open(&self.path);
            self.offensive = database.offensive_words();
            self.database = Some(database);
        }
        if let Some(personal) = personal {
            for (next, count) in personal.next_words(previous, LIMIT) {
                if !is_all_han(&next) || (next.chars().count() == 1 && count < 2) {
                    continue;
                }
                self.push(
                    &next,
                    "",
                    count.min(i64::MAX as u64) as i64,
                    next.clone(),
                    Reading::None,
                );
            }
        }
        self.personal = self.rows.len();
        let limit = if self.pool { POOL } else { LIMIT };
        if let (Reading::Pinyin(pinyin), Some(database)) = (reading, &self.database) {
            let rows = database.query_next_words(word, pinyin, limit);
            for row in rows {
                let seed_word = format!("{word}{}", row.value);
                let seed_reading = Reading::Pinyin(format!("{pinyin}'{}", row.key).into());
                self.push(&row.value, &row.key, row.weight, seed_word, seed_reading);
            }
        } else {
            for (suffix, weight, seed_reading) in word_continuations(limit) {
                if is_all_han(&suffix) {
                    self.push(&suffix, "", weight, format!("{word}{suffix}"), seed_reading);
                }
            }
        }
        if self.pool
            && self.personal < LIMIT
            && self.rows.len() - self.personal + self.spare.len() >= 2
        {
            self.pending = Some(committed.to_owned());
        }
    }

    fn fill(&mut self, predicted: &Predicted) {
        self.rows.clear();
        self.seeds.clear();
        self.personal = 0;
        let mut kept_personal = 0usize;
        for (index, (row, seed)) in predicted
            .rows
            .iter()
            .zip(predicted.seeds.iter())
            .enumerate()
        {
            if self.offensive.is_offensive(&row.word) || self.offensive.is_offensive(&seed.0) {
                continue;
            }
            self.rows.push(row.clone());
            self.seeds.push(seed.clone());
            if index < predicted.personal {
                kept_personal += 1;
            }
        }
        self.personal = kept_personal;
    }

    fn cache_lookup(&self, key: &PredKey) -> Option<Arc<Predicted>> {
        prefetch_state()
            .cache
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .get(key)
            .cloned()
    }

    /// v0.9.98 异步联想：选词瞬间只查内存缓存/入队后台预取，绝不在选词热路径查 SQLite。
    /// 返回 true 表示已接管（命中缓存或已入队），false 时调用方回退到同步 [Self::show]。
    pub fn show_async(
        &mut self,
        word: &str,
        reading: &Reading,
        committed: &str,
        previous: &str,
        personal: Option<Arc<PersonalNgramStore>>,
    ) -> bool {
        self.clear();
        if !self.enabled || !self.allowed || !is_all_han(word) {
            return true;
        }
        let Reading::Pinyin(pinyin) = reading else {
            return false;
        };
        let key = PredKey::new(&self.path, word, pinyin.as_ref(), previous, personal.as_deref());
        if let Some(hit) = self.cache_lookup(&key) {
            self.fill(&hit);
            return true;
        }
        let job = PrefetchJob {
            key: key.clone(),
            word: word.to_owned(),
            pinyin: pinyin.to_string(),
            personal: personal.clone(),
        };
        if !enqueue(job) {
            return false;
        }
        self.pending_async = Some(PendingPrediction {
            key,
            word: word.to_owned(),
            pinyin: pinyin.to_string(),
            committed: committed.to_owned(),
            previous: previous.to_owned(),
            personal,
        });
        true
    }

    /// 后台预取完成后，把结果无阻塞地回填进当前联想行（下次 snapshot 即可见）。
    pub fn poll_async(&mut self) -> bool {
        if !self.rows.is_empty() {
            return false;
        }
        let Some(pending) = self.pending_async.take() else {
            return false;
        };
        if let Some(hit) = self.cache_lookup(&pending.key) {
            self.fill(&hit);
            if self.pool && !pending.committed.is_empty() {
                self.pending = Some(pending.committed.clone());
            }
            return true;
        }
        // 缓存可能因容量控制被清掉：确保该键仍在预取队列中。
        let _ = enqueue(PrefetchJob {
            key: pending.key.clone(),
            word: pending.word.clone(),
            pinyin: pending.pinyin.clone(),
            personal: pending.personal.clone(),
        });
        let _ = (&pending.previous, &pending.committed);
        self.pending_async = Some(pending);
        false
    }

    #[cfg(test)]
    pub fn prefetch_done_count() -> u64 {
        PREFETCH_DONE.load(Ordering::Relaxed)
    }

    /// 按模型给这次上屏后的词库续写排序（规则见 [`prediction_order`]），个人习惯行原样留在前面；`before` 是这次上屏之前的文字。排过一次就不再排。返回显示的行变了没有。
    pub fn order(&mut self, scorer: &mut dyn CandidateScorer, before: &str) -> bool {
        let Some(committed) = self.pending.take() else {
            return false;
        };
        let mut dictionary: Vec<_> = self
            .rows
            .drain(self.personal..)
            .zip(self.seeds.drain(self.personal..))
            .chain(self.spare.drain(..))
            .collect();
        let shown_before: Vec<_> = dictionary
            .iter()
            .take(LIMIT - self.personal)
            .map(|(row, _)| row.word.clone())
            .collect();
        let texts: Vec<&str> = dictionary
            .iter()
            .map(|(row, _)| row.word.as_str())
            .collect();
        let context = format!("{before}{committed}");
        let order = prediction_order(scorer, &context, &texts);
        if let Some(order) = &order {
            apply_order(&mut dictionary, order);
        }
        dictionary.truncate(LIMIT - self.personal);
        let changed = dictionary
            .iter()
            .map(|(row, _)| row.word.as_str())
            .ne(shown_before.iter().map(|word| word.as_str()));
        for (row, seed) in dictionary {
            self.rows.push(row);
            self.seeds.push(seed);
        }
        changed
    }

    fn push(
        &mut self,
        word: &str,
        pinyin: &str,
        weight: i64,
        seed_word: String,
        seed_reading: Reading,
    ) {
        let full = self.rows.len() == LIMIT;
        // 个人习惯行在前、最多 `LIMIT` 条，所以放不下的只会是词库续写；打开候选池时留给模型排序。
        if (full && !self.pool)
            || self.rows.iter().any(|row| row.word == word)
            || self.spare.iter().any(|(row, _)| row.word == word)
        {
            return;
        }
        // 联想是用户什么都没打时给的词，粗俗词不给，见 `lattice::offensive`。词库联想给的是词的后半截（上屏 巨 联想 乳），所以连同上屏的部分（`seed_word`）一起查。
        if self.offensive.is_offensive(word) || self.offensive.is_offensive(&seed_word) {
            return;
        }
        let mut row = WordItem::new("", word, weight, CandidateSource::Generated, pinyin);
        row.sentence_words.push(word.to_owned());
        if full {
            self.spare.push((row, (seed_word, seed_reading)));
            return;
        }
        self.rows.push(row);
        self.seeds.push((seed_word, seed_reading));
    }
}
