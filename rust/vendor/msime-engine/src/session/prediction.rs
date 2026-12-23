//! 上屏后的空闲候选；没有预编辑，不参与普通组字的自动提交。

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{self, Sender};
use std::sync::{Arc, Mutex, OnceLock};

use crate::dictionary::nextword::NextWordIndex;
use crate::dictionary::pinyin::PinyinDatabase;
use crate::dictionary::PinyinIndex;
use crate::dictionary::DictRow;
use crate::lattice::offensive::is_offensive;
use crate::text::is_all_han;
use crate::types::{CandidateSource, WordItem};
use crate::user_dictionary::ngram_store::PersonalNgramStore;

const LIMIT: usize = 48;
const PREFETCH_CACHE_LIMIT: usize = 96;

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

#[derive(Default)]
struct Predicted {
    rows: Vec<WordItem>,
    seeds: Vec<(String, String)>,
}

struct PendingPrediction {
    key: PredKey,
    word: String,
    pinyin: String,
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
        let predicted = Arc::new(assemble(&job.word, &job.pinyin, personal_rows, dict_rows));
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

fn push_row(rows: &mut Vec<WordItem>, seeds: &mut Vec<(String, String)>, word: &str, pinyin: &str, weight: i64, seed_word: String, seed_pinyin: String) {
    if rows.len() == LIMIT || rows.iter().any(|row| row.word == word) {
        return;
    }
    // 联想是用户什么都没打时给的词，粗俗词不给，见 `lattice::offensive`。词库联想给的是词的后半截（上屏 巨 联想 乳），所以连同上屏的部分（`seed_word`）一起查。
    if is_offensive(word) || is_offensive(&seed_word) {
        return;
    }
    let mut row = WordItem::new("", word, weight, CandidateSource::Generated, pinyin);
    row.sentence_words.push(word.to_owned());
    rows.push(row);
    seeds.push((seed_word, seed_pinyin));
}

fn assemble(word: &str, pinyin: &str, personal_rows: Vec<(String, u64)>, dict_rows: Vec<DictRow>) -> Predicted {
    let mut out = Predicted::default();
    for (next, count) in personal_rows {
        if !is_all_han(&next) {
            continue;
        }
        if next.chars().count() == 1 && count < 2 {
            continue;
        }
        push_row(
            &mut out.rows,
            &mut out.seeds,
            &next,
            "",
            count.min(i64::MAX as u64) as i64,
            next.clone(),
            String::new(),
        );
    }
    if pinyin.is_empty() {
        return out;
    }
    for row in dict_rows {
        let seed_word = format!("{word}{}", row.value);
        let seed_pinyin = format!("{pinyin}'{}", row.key);
        push_row(&mut out.rows, &mut out.seeds, &row.value, &row.key, row.weight, seed_word, seed_pinyin);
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
    assemble(word, pinyin, personal_rows, dict_rows)
        .rows
        .into_iter()
        .map(|row| row.word.to_string())
        .collect()
}

pub(super) struct Prediction {
    pub enabled: bool,
    allowed: bool,
    pub rows: Vec<WordItem>,
    seeds: Vec<(String, String)>,
    path: PathBuf,
    database: Option<PinyinDatabase>,
    pending: Option<PendingPrediction>,
}

impl Prediction {
    pub fn new(enabled: bool, path: PathBuf) -> Self {
        Self {
            enabled,
            allowed: true,
            rows: Vec::new(),
            seeds: Vec::new(),
            path,
            database: None,
            pending: None,
        }
    }

    pub fn clear(&mut self) {
        self.rows.clear();
        self.seeds.clear();
        // 任何输入状态变更/清空都会取消尚未回填的异步联想，避免把旧预测填进新的组字态。
        self.pending = None;
    }

    pub fn set_allowed(&mut self, allowed: bool) {
        self.allowed = allowed;
        if !allowed {
            self.clear();
            self.pending = None;
        }
    }

    pub fn selected(&self, index: usize) -> Option<(WordItem, String, String)> {
        let row = self.rows.get(index)?.clone();
        let (word, pinyin) = self.seeds.get(index)?.clone();
        Some((row, word, pinyin))
    }

    fn fill(&mut self, predicted: &Predicted) {
        self.rows.clear();
        self.seeds.clear();
        self.rows.extend(predicted.rows.iter().cloned());
        self.seeds.extend(predicted.seeds.iter().cloned());
    }

    fn cache_lookup(&self, key: &PredKey) -> Option<Arc<Predicted>> {
        prefetch_state()
            .cache
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .get(key)
            .cloned()
    }

    /// 同步联想（缺省语义，vendor 单测与回滚路径：`MILANIME_NO_ASYNC_PREDICTION=1`）。
    pub fn show(
        &mut self,
        word: &str,
        pinyin: &str,
        previous: &str,
        personal: Option<&PersonalNgramStore>,
    ) {
        self.clear();
        self.pending = None;
        if !self.enabled || !self.allowed || !is_all_han(word) {
            return;
        }
        let personal_rows = personal.map(|store| store.next_words(previous, LIMIT)).unwrap_or_default();
        if pinyin.is_empty() {
            let predicted = assemble(word, pinyin, personal_rows, Vec::new());
            self.fill(&predicted);
            return;
        }
        let database = self
            .database
            .get_or_insert_with(|| PinyinDatabase::open(&self.path));
        let dict_rows = database.query_next_words(word, pinyin, LIMIT);
        let predicted = assemble(word, pinyin, personal_rows, dict_rows);
        self.fill(&predicted);
    }

    /// v0.9.98 异步联想：选词瞬间只查内存缓存/入队后台预取，绝不在选词热路径查 SQLite；
    /// 后台完成后由 `poll_async` 在后续 snapshot 刷新时无阻塞回填，不改变上屏结果与排序规则。
    pub fn show_async(
        &mut self,
        word: &str,
        pinyin: &str,
        previous: &str,
        personal: Option<Arc<PersonalNgramStore>>,
    ) {
        self.clear();
        self.pending = None;
        if !self.enabled || !self.allowed || !is_all_han(word) {
            return;
        }
        let key = PredKey::new(&self.path, word, pinyin, previous, personal.as_deref());
        if let Some(hit) = self.cache_lookup(&key) {
            self.fill(&hit);
            return;
        }
        let job = PrefetchJob {
            key: key.clone(),
            word: word.to_owned(),
            pinyin: pinyin.to_owned(),
            personal: personal.clone(),
        };
        if !enqueue(job) {
            self.show(word, pinyin, previous, personal.as_deref());
            return;
        }
        self.pending = Some(PendingPrediction {
            key,
            word: word.to_owned(),
            pinyin: pinyin.to_owned(),
            personal,
        });
    }

    /// 后台预取完成后，把结果无阻塞地回填进当前联想行（下次 snapshot 即可见）。
    pub fn poll_async(&mut self) {
        if self.rows.len() > 0 {
            return;
        }
        let Some(pending) = self.pending.as_ref() else {
            return;
        };
        if let Some(hit) = self.cache_lookup(&pending.key) {
            self.fill(&hit);
            self.pending = None;
            return;
        }
        // 缓存可能因容量控制被清掉：确保该键仍在预取队列中。
        let _ = enqueue(PrefetchJob {
            key: pending.key.clone(),
            word: pending.word.clone(),
            pinyin: pending.pinyin.clone(),
            personal: pending.personal.clone(),
        });
    }

    #[cfg(test)]
    pub fn prefetch_done_count() -> u64 {
        PREFETCH_DONE.load(Ordering::Relaxed)
    }
}

