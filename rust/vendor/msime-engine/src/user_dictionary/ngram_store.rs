//! The persistent personal n-gram store (user-dictionary.md §10.4): one per journal path for the process. `record` applies to the in-memory model at once and queues the write; a background thread writes about 2 s after the first queued transition or at 64 queued, and decays the tables past `max_transitions`.
//!
//! Lock order is writer, then pending, then model (NSH:487). The model is rebuilt from disk only when `close_cached_journals` ran (the file at the path may be another journal now) or a caller invalidated it; the store's own writes never need a reload because the model already holds them.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, LazyLock, Mutex, MutexGuard, RwLock, RwLockReadGuard};
use std::time::Duration;

use crate::time::Instant;

use rusqlite::{params, Connection, OpenFlags};

use super::journal::{
    drop_stale_pinyin_upserts, ensure_schema, open_database, open_existing_read_only,
    prefer_write_ahead_log,
};
use crate::error::{EngineError, Result};
use crate::lattice::ngram::SENTENCE_START;
use crate::lattice::personal::{PersonalNgram, PersonalNgramOptions, PersonalTransition};

pub const FLUSH_DELAY_MS: u64 = 2_000;
pub const FLUSH_BATCH: usize = 64;
/// A journal that cannot be read is not read again sooner than this, so a lasting failure does not cost every keystroke a full read (NS:22).
const RELOAD_RETRY_PAUSE: Duration = Duration::from_secs(10);
/// Reported by `record` when an earlier background write failed; the caller maps it to its own diagnostic.
const WRITE_FAILED: &str = "Personal context could not be written to the journal";

/// 把两张表的计数各减半、丢掉会变成 0 的行（`count>0` 是 CHECK 约束）。衰减（`decay_locked`）和本地备份合并输入习惯后压回上限（`habits::merge_learning_habits`）共用。
pub(crate) const HALVE_SQL: &str = "DELETE FROM personal_bigram WHERE count<2;UPDATE personal_bigram SET count=count/2;DELETE FROM personal_trigram WHERE count<2;UPDATE personal_trigram SET count=count/2;";

/// Bumped by `release_all`: every store's model is stale until it reloads from the file now at its path.
static STORE_GENERATION: AtomicU64 = AtomicU64::new(0);

/// 注册表保留仍被会话或刷新线程使用的 store；下次打开 journal 时会回收只有注册表自身引用的旧路径。正在打开的这条路径例外：它的空闲 store 若在上一个会话放手时记下过日志（`note_settled`），且日志此后没被任何别的连接改过，就留着复用（见 [`reclaim_idle`]）。iOS 键盘每次收起都销毁会话，Android 每进一个输入框都重建会话，不留的话每次都要在建会话的线程上把两张表（上限 20 万条）整表重读一遍。
static STORES: LazyLock<Mutex<HashMap<PathBuf, Arc<PersonalNgramStore>>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

/// 丢掉只剩注册表自己引用的 store。`opening` 是正要打开的路径：它的空闲 store 若日志自上一个会话放手以来没变（[`PersonalNgramStore::unchanged_since_settled`]）就留下复用，省掉整表重读；变了（别的进程学了新词、重置或换了日志）或没有记录就和以前一样丢掉重建，新 store 从磁盘读。`None`（宿主清缓存）时连这条路径的空闲 store 也放掉。
fn reclaim_idle(stores: &mut HashMap<PathBuf, Arc<PersonalNgramStore>>, opening: Option<&Path>) {
    stores.retain(|path, store| {
        let in_use = Arc::strong_count(store) > 1;
        if opening != Some(path.as_path()) {
            return in_use;
        }
        if in_use {
            // A store a live session still uses is judged afresh when that session lets go.
            lock(&store.settled).take();
            return true;
        }
        store.unchanged_since_settled()
    });
}

/// 会话放手时的文件戳；实际模型来源保存在 Writer，不能把结束时的新版本当成旧模型的来源。
struct Settled {
    files: JournalFiles,
}

/// 模型实际加载前后未变的同连接版本。只读探测连接必须跨接手保留，不能随 Settled 的消费被关闭。
struct ModelOrigin {
    journal: FileStamp,
    data_version: i64,
    probe: Option<Connection>,
}

/// The journal and its `-wal` as `stat` shows them. Only `stat` is used, never an open: closing a descriptor of a database file drops every POSIX lock this process's SQLite connections hold on it.
#[derive(Debug, PartialEq, Eq)]
struct JournalFiles {
    journal: FileStamp,
    /// An empty `-wal` counts as none: a read-only connection on a WAL journal creates an empty one and leaves it behind, and the last writer to close deletes it, with the same content either way.
    wal: Option<FileStamp>,
}

/// Size, modification time and, on unix, the file's identity, which tells a replaced journal from the one a connection still reads.
#[derive(Debug, PartialEq, Eq)]
pub(super) struct FileStamp {
    len: u64,
    modified: std::time::SystemTime,
    #[cfg(unix)]
    device: u64,
    #[cfg(unix)]
    inode: u64,
}

impl FileStamp {
    pub(super) fn at(path: &Path) -> Option<Self> {
        Self::from(&std::fs::metadata(path).ok()?)
    }

    /// 自己的提交会改变大小和时间；来源只比文件身份。Windows 的打开连接不允许别的进程替换该文件。
    fn same_file(&self, other: &Self) -> bool {
        #[cfg(unix)]
        {
            self.device == other.device && self.inode == other.inode
        }
        #[cfg(not(unix))]
        {
            let _ = other;
            true
        }
    }

    fn from(metadata: &std::fs::Metadata) -> Option<Self> {
        #[cfg(unix)]
        use std::os::unix::fs::MetadataExt;
        Some(Self {
            len: metadata.len(),
            modified: metadata.modified().ok()?,
            #[cfg(unix)]
            device: metadata.dev(),
            #[cfg(unix)]
            inode: metadata.ino(),
        })
    }
}

impl JournalFiles {
    /// Any failure, a missing journal or a platform without a file system included, leaves the stamp unknown, and nothing is kept on an unknown stamp.
    fn of(journal: &Path) -> Option<Self> {
        let journal_stamp = FileStamp::from(&std::fs::metadata(journal).ok()?)?;
        let wal = match std::fs::metadata(wal_path(journal)) {
            Ok(metadata) if metadata.len() == 0 => None,
            Ok(metadata) => Some(FileStamp::from(&metadata)?),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => None,
            Err(_) => return None,
        };
        Some(Self {
            journal: journal_stamp,
            wal,
        })
    }
}

fn wal_path(journal: &Path) -> PathBuf {
    let mut wal = journal.as_os_str().to_owned();
    wal.push("-wal");
    PathBuf::from(wal)
}

fn data_version(connection: &Connection) -> rusqlite::Result<i64> {
    connection.query_row("PRAGMA data_version", [], |row| row.get(0))
}

/// WAL 的只读连接会长期持有共享内存锁，Windows 的连接阻止删除或替换；只保留实际回滚模式的来源。
fn read_only_can_idle(connection: &Connection) -> bool {
    !cfg!(windows)
        && connection
            .query_row("PRAGMA journal_mode", [], |row| {
                Ok(row
                    .get_ref(0)?
                    .as_str()
                    .is_ok_and(|mode| matches!(mode, "delete" | "truncate" | "persist")))
            })
            .unwrap_or(false)
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    // A panic in another thread while it held the lock leaves plain data behind, which is still what the store wrote last.
    mutex
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn or_start(word: &str) -> &str {
    if word.is_empty() {
        SENTENCE_START
    } else {
        word
    }
}

/// What only the writer touches: the store's own journal connection and the reload back-off.
#[derive(Default)]
struct Writer {
    connection: Option<Connection>,
    connection_file: Option<FileStamp>,
    retry_after: Option<Instant>,
    origin: Option<ModelOrigin>,
}

pub struct PersonalNgramStore {
    model: std::sync::RwLock<PersonalNgram>,
    path: PathBuf,
    writer: Mutex<Writer>,
    pending: Mutex<Vec<PersonalTransition>>,
    version: AtomicU64,
    invalidations: AtomicU64,
    loaded_generation: AtomicU64,
    loaded_invalidations: AtomicU64,
    write_failed: AtomicBool,
    probed: AtomicBool,
    /// The journal as its last session left it (`note_settled`); taken by the next `for_journal` of this path.
    settled: Mutex<Option<Settled>>,
    /// v0.9.98：联想 next_words 的内存缓存（previous → 排序后的 (word,count)）；只缓存已查询过的上下文，
    /// 命中时不碰 writer 锁/SQLite，避免后台 flush 持锁时把选词后的联想查询阻塞 2–3ms。
    next_cache: RwLock<HashMap<String, Vec<(String, u64)>>>,
    /// 独立的只读连接，专门用于首次加载某个 previous 的 next_words；不等待后台 writer/flush。
    next_reader: Mutex<Option<Connection>>,
}

/// `loaded_generation` before the first load, so a new store is stale and reads the file on first use.
const NEVER_LOADED: u64 = u64::MAX;

impl PersonalNgramStore {
    pub fn for_journal(user_db: &Path) -> Arc<PersonalNgramStore> {
        let mut stores = lock(&STORES);
        reclaim_idle(&mut stores, Some(user_db));
        Arc::clone(
            stores
                .entry(user_db.to_path_buf())
                .or_insert_with(|| Arc::new(PersonalNgramStore::new(user_db))),
        )
    }

    fn new(user_db: &Path) -> PersonalNgramStore {
        PersonalNgramStore {
            model: RwLock::new(PersonalNgram::new(PersonalNgramOptions::default())),
            path: user_db.to_path_buf(),
            writer: Mutex::new(Writer::default()),
            pending: Mutex::new(Vec::with_capacity(FLUSH_BATCH)),
            version: AtomicU64::new(0),
            invalidations: AtomicU64::new(0),
            loaded_generation: AtomicU64::new(NEVER_LOADED),
            loaded_invalidations: AtomicU64::new(0),
            write_failed: AtomicBool::new(false),
            probed: AtomicBool::new(false),
            settled: Mutex::new(None),
            next_cache: RwLock::new(HashMap::new()),
            next_reader: Mutex::new(None),
        }
    }

    pub fn journal_path(&self) -> &Path {
        &self.path
    }

    /// v0.9.98：引擎初始化时（非用户按键线程）预热写连接、个人 ngram 模型与 next_words 只读连接，
    /// 把首次上屏后的 SQLite 打开/重载/建 schema 开销移出选词热路径。
    pub fn prewarm(&self) {
        {
            let mut writer = lock(&self.writer);
            if !self.probed.load(Ordering::Acquire) {
                if self.open_connection(&mut writer).is_ok() {
                    self.probed.store(true, Ordering::Release);
                }
            }
            if self.stale() {
                self.reload_locked(&mut writer);
            }
        }
        let mut reader = lock(&self.next_reader);
        if reader.is_none() {
            *reader = open_existing_read_only(&self.path).ok().flatten();
        }
    }

    /// The store of a journal if one was ever opened; operations on a journal nobody learned into have nothing queued or held.
    fn existing(user_db: &Path) -> Option<Arc<PersonalNgramStore>> {
        lock(&STORES).get(user_db).cloned()
    }

    fn model_write(&self) -> std::sync::RwLockWriteGuard<'_, PersonalNgram> {
        self.model
            .write()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// A failure of an earlier background write is reported by the next `record`.
    pub fn record(&self, transitions: &[PersonalTransition]) -> Result<()> {
        if transitions.is_empty() {
            return Ok(());
        }
        if !self.probed.load(Ordering::Acquire) {
            // Once per store, so a journal that cannot be written is reported on the commit that first tries.
            let mut writer = lock(&self.writer);
            if !self.probed.load(Ordering::Acquire) {
                self.open_connection(&mut writer)?;
                self.probed.store(true, Ordering::Release);
            }
        }
        // 首次写连接使只读来源失效；先用新连接真正加载，再叠本次待写计数。
        self.refresh();
        let queued = {
            let mut pending = lock(&self.pending);
            {
                let mut model = self.model_write();
                for transition in transitions {
                    model.add(transition);
                }
            }
            pending.extend_from_slice(transitions);
            // v0.9.98：已缓存的 next_words 上下文同步递增，命中缓存时不再查 SQLite（未缓存的上下文首次仍走只读连接）。
            let mut cache = self.next_cache.write().unwrap_or_else(|poisoned| poisoned.into_inner());
            for transition in transitions {
                if transition.previous.is_empty() || transition.word.is_empty() || transition.times == 0 {
                    continue;
                }
                if let Some(rows) = cache.get_mut(&transition.previous) {
                    if let Some(row) = rows.iter_mut().find(|(word, _)| word == &transition.word) {
                        row.1 = row.1.saturating_add(u64::from(transition.times));
                    } else {
                        rows.push((transition.word.clone(), u64::from(transition.times)));
                    }
                    rows.sort_by(|left, right| right.1.cmp(&left.1).then_with(|| left.0.cmp(&right.0)));
                    rows.truncate(64);
                }
            }
            drop(cache);
            pending.len()
        };
        self.version.fetch_add(1, Ordering::AcqRel);
        let now = queued >= FLUSH_BATCH;
        let scheduled = schedule_flush(self, now);
        if self.write_failed.load(Ordering::Acquire) {
            return Err(EngineError::failed(WRITE_FAILED));
        }
        scheduled
    }

    /// The model, reloaded first when the journal was closed and reopened (`close_cached_journals`) or a caller invalidated it.
    pub fn model(&self) -> RwLockReadGuard<'_, PersonalNgram> {
        self.refresh();
        self.model
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// Advances whenever the model changes; cached personal-scored answers compare against it.
    pub fn version(&self) -> u64 {
        self.version.load(Ordering::Acquire)
    }

    /// 枚举真实词面供上屏后联想使用。v0.9.98：先查内存缓存；未命中时用独立只读连接查询并合并 pending，
    /// 不获取 writer 锁（避免后台 flush 持锁时阻塞选词/联想 2–3ms），查询结果写入缓存。
    pub fn next_words(&self, previous: &str, limit: usize) -> Vec<(String, u64)> {
        if previous.is_empty() || limit == 0 {
            return Vec::new();
        }
        let limit = limit.min(64);
        if let Some(hit) = self
            .next_cache
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .get(previous)
        {
            return hit.iter().take(limit).cloned().collect();
        }
        let mut counts = HashMap::<String, u64>::new();
        {
            let mut reader_guard = lock(&self.next_reader);
            if reader_guard.is_none() {
                *reader_guard = open_existing_read_only(&self.path).ok().flatten();
            }
            if let Some(connection) = reader_guard.as_ref() {
                if let Ok(mut statement) = connection.prepare_cached(
                    "SELECT word,count FROM personal_bigram WHERE previous=?1 AND count>0 ORDER BY count DESC,word LIMIT 64"
                ) {
                    if let Ok(rows) = statement.query_map(params![previous], |row| {
                        Ok((row.get::<_, String>(0)?, row.get::<_, i64>(1)?.max(0) as u64))
                    }) {
                        counts.extend(rows.flatten());
                    }
                }
            }
        }
        // 与 record 保持同一锁序（pending → next_cache）：把查询期间新入队的转移合并进去并落缓存。
        let pending = lock(&self.pending);
        for row in pending.iter().filter(|row| row.previous == previous) {
            if row.word.is_empty() || row.times == 0 {
                continue;
            }
            let count = counts.entry(row.word.clone()).or_default();
            *count = count.saturating_add(u64::from(row.times));
        }
        let mut result: Vec<(String, u64)> = counts
            .into_iter()
            .filter(|(word, count)| !word.is_empty() && *count > 0)
            .collect();
        result.sort_by(|left, right| right.1.cmp(&left.1).then_with(|| left.0.cmp(&right.0)));
        result.truncate(64);
        {
            let mut cache = self.next_cache.write().unwrap_or_else(|poisoned| poisoned.into_inner());
            cache.insert(previous.to_owned(), result.clone());
        }
        drop(pending);
        result.truncate(limit);
        result
    }

    fn clear_next_cache(&self) {
        self.next_cache
            .write()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .clear();
        *lock(&self.next_reader) = None;
    }

    pub fn flush(&self) -> Result<()> {
        let mut writer = lock(&self.writer);
        self.flush_locked(&mut writer)
    }

    /// Take the rows `delete_personal_ngram_word` removed out of the in-memory model without a reload (NS:319-342).
    pub fn forget_removed(&self, removed: &[PersonalTransition]) {
        if removed.is_empty() {
            return;
        }
        let _writer = lock(&self.writer);
        // A stale model is rebuilt from disk on its next access, which already lacks the rows.
        if self.stale() {
            return;
        }
        {
            let mut model = self.model_write();
            for row in removed {
                if row.earlier.is_empty() {
                    model.remove_pair(&row.previous, &row.word, row.times);
                } else {
                    model.remove_triple(&row.earlier, &row.previous, &row.word, row.times);
                }
            }
        }
        self.version.fetch_add(1, Ordering::AcqRel);
        self.clear_next_cache();
    }

    /// Mark this store's model stale without the process-wide generation bump `release_all` makes, so a test can stand in for another connection changing the tables.
    #[cfg(test)]
    pub(crate) fn invalidate_for_tests(&self) {
        self.invalidations.fetch_add(1, Ordering::AcqRel);
    }

    fn stale(&self) -> bool {
        self.loaded_generation.load(Ordering::Acquire) != STORE_GENERATION.load(Ordering::Acquire)
            || self.loaded_invalidations.load(Ordering::Acquire)
                != self.invalidations.load(Ordering::Acquire)
    }

    fn refresh(&self) {
        if !self.stale() {
            return;
        }
        let mut writer = lock(&self.writer);
        self.reload_locked(&mut writer);
    }

    /// NS:420-483. The fresh model is built outside the model lock so a keystroke reading the old counts is never blocked by the disk.
    fn reload_locked(&self, writer: &mut Writer) {
        let generation = STORE_GENERATION.load(Ordering::Acquire);
        let invalidations = self.invalidations.load(Ordering::Acquire);
        let loaded_generation = self.loaded_generation.load(Ordering::Acquire);
        if loaded_generation == generation
            && self.loaded_invalidations.load(Ordering::Acquire) == invalidations
        {
            return;
        }
        // A moved generation means the journal was closed, after which the file at this path may be another journal altogether. Counts loaded from the old one must not outlive a failed reload of the new one.
        let reopened = loaded_generation != generation;
        let now = Instant::now();
        if writer.retry_after.is_some_and(|after| now < after) {
            return;
        }
        let options = *self
            .model
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .options();
        let mut fresh = PersonalNgram::new(options);
        writer.origin = None;
        let loaded = match &writer.connection {
            Some(connection) => {
                self.load_model(connection, &mut fresh, writer.connection_file.as_ref())
            }
            // 只读不能创建日志；WAL 与 Windows 上不留只读连接，回滚模式才允许跨会话保留探测连接。
            None => {
                let source = FileStamp::at(&self.path);
                open_existing_read_only(&self.path).and_then(|connection| match connection {
                    Some(connection) => {
                        let origin = self.load_model(&connection, &mut fresh, source.as_ref())?;
                        Ok(if read_only_can_idle(&connection) {
                            origin.map(|mut origin| {
                                origin.probe = Some(connection);
                                origin
                            })
                        } else {
                            None
                        })
                    }
                    None => Ok(None),
                })
            }
        };
        if loaded.is_err() {
            // A busy, damaged or unreadable journal keeps the previous counts and stays stale, so a later access loads again.
            writer.retry_after = Some(now + RELOAD_RETRY_PAUSE);
            let empty = self
                .model
                .read()
                .unwrap_or_else(|poisoned| poisoned.into_inner())
                .is_empty();
            if reopened && !empty {
                let pending = lock(&self.pending);
                let mut queued = PersonalNgram::new(options);
                apply_pending(&pending, &mut queued);
                *self.model_write() = queued;
                drop(pending);
                self.version.fetch_add(1, Ordering::AcqRel);
            }
            return;
        }
        writer.retry_after = None;
        writer.origin = loaded.expect("加载错误已在上方处理");
        {
            let pending = lock(&self.pending);
            apply_pending(&pending, &mut fresh);
            *self.model_write() = fresh;
        }
        self.version.fetch_add(1, Ordering::AcqRel);
        self.loaded_generation.store(generation, Ordering::Release);
        self.loaded_invalidations
            .store(invalidations, Ordering::Release);
        self.clear_next_cache();
    }

    /// 完整读取前后用同一连接采样版本，外部提交发生在任意两次 SELECT 之间时不为模型建立可复用来源。
    fn load_model(
        &self,
        connection: &Connection,
        model: &mut PersonalNgram,
        source: Option<&FileStamp>,
    ) -> Result<Option<ModelOrigin>> {
        let before = data_version(connection).ok();
        load_from(connection, model)?;
        // load_from 返回后语句与游标已释放，不能在持读事务时取后版本而遮住并发提交。
        let after = data_version(connection).ok();
        let origin = before
            .filter(|version| Some(*version) == after)
            .zip(FileStamp::at(&self.path))
            .filter(|(_, journal)| source.is_some_and(|source| source.same_file(journal)))
            .map(|(data_version, journal)| ModelOrigin {
                journal,
                data_version,
                probe: None,
            });
        Ok(origin)
    }

    fn origin_matches(&self, writer: &Writer, files: &JournalFiles) -> bool {
        let Some(origin) = writer.origin.as_ref() else {
            return false;
        };
        let Some(connection) = origin.probe.as_ref().or(writer.connection.as_ref()) else {
            return false;
        };
        origin.journal.same_file(&files.journal)
            && (origin.probe.is_none() || read_only_can_idle(connection))
            && data_version(connection).is_ok_and(|version| version == origin.data_version)
    }

    /// 只有模型实际加载的来源版本仍未变化时才留存；持有 pending 到记录落定，避免另一个 record 在检查后入队。
    fn note_settled(&self) {
        let mut writer = lock(&self.writer);
        let pending = lock(&self.pending);
        let matches_disk =
            !self.stale() && pending.is_empty() && !self.write_failed.load(Ordering::Acquire);
        let empty = self
            .model
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .is_empty();
        let settled = if matches_disk && !empty {
            JournalFiles::of(&self.path)
                .filter(|files| self.origin_matches(&writer, files))
                .map(|files| Settled { files })
        } else {
            None
        };
        if settled.is_none() {
            writer.origin = None;
        }
        *lock(&self.settled) = settled;
    }

    /// 接手时再次校验文件戳和实际模型来源；消费记录不关闭只读来源，后续会话仍按同连接版本判断。
    fn unchanged_since_settled(&self) -> bool {
        let mut writer = lock(&self.writer);
        let Some(settled) = lock(&self.settled).take() else {
            return false;
        };
        let unchanged = JournalFiles::of(&self.path)
            .is_some_and(|files| files == settled.files && self.origin_matches(&writer, &files));
        if !unchanged {
            writer.origin = None;
        }
        unchanged
    }

    /// Whether a session recorded the journal as it let go of this store (`note_settled`).
    #[cfg(test)]
    pub(crate) fn settled_for_tests(&self) -> bool {
        lock(&self.settled).is_some()
    }

    fn open_connection<'a>(&self, writer: &'a mut Writer) -> Result<&'a Connection> {
        if writer.connection.is_none() {
            writer.origin = None;
            lock(&self.settled).take();
            let before = FileStamp::at(&self.path);
            // The reference ran `ensure_user_database` here, whose connection it opened and closed within the call for any journal but its default one (user_dictionary_journal.cpp:445-452). Going through this thread's journal cache instead would leave the flush thread holding the journal after `close_cached_journals`, so the store's own connection takes the schema pass: it creates the whole journal, not only these two tables.
            let connection = open_database(
                &self.path,
                OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_CREATE,
            )?;
            prefer_write_ahead_log(&connection);
            ensure_schema(&connection)?;
            drop_stale_pinyin_upserts(&connection);
            let after = FileStamp::at(&self.path);
            writer.connection_file =
                after.filter(|after| before.as_ref().is_none_or(|before| before.same_file(after)));
            writer.connection = Some(connection);
            // 新连接的 data_version 与旧只读连接无关；flush 中这里只失效，不能漏掉已从 pending 取出的批次。
            self.invalidations.fetch_add(1, Ordering::AcqRel);
        }
        Ok(writer
            .connection
            .as_ref()
            .expect("the connection was opened just above"))
    }

    fn flush_locked(&self, writer: &mut Writer) -> Result<()> {
        let batch = std::mem::take(&mut *lock(&self.pending));
        if batch.is_empty() {
            return Ok(());
        }
        let written = self
            .open_connection(writer)
            .and_then(|connection| write_transitions(connection, &batch));
        if let Err(error) = written {
            // Back in front of anything queued meanwhile, so the next write keeps the order they were recorded in.
            let mut pending = lock(&self.pending);
            let newer = std::mem::replace(&mut *pending, batch);
            pending.extend(newer);
            self.write_failed.store(true, Ordering::Release);
            return Err(error);
        }
        self.write_failed.store(false, Ordering::Release);
        let over_limit = {
            let model = self
                .model
                .read()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            model.entries() > model.options().max_transitions
        };
        if over_limit {
            self.decay_locked(writer);
        }
        Ok(())
    }

    /// NS:544-592: halve both tables until the entries fall to three quarters of the limit, so the next commits do not decay again at once. Most counts start at 2 (one explicit pick), and a single halving would remove none of them.
    fn decay_locked(&self, writer: &mut Writer) {
        let Some(connection) = writer.connection.as_ref() else {
            return;
        };
        let options = *self
            .model
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .options();
        let limit = options.max_transitions;
        let low_water = limit - limit / 4;
        let halved = (|| -> Result<()> {
            connection.execute_batch("BEGIN IMMEDIATE")?;
            loop {
                // Rows that would reach 0 are dropped first because count>0 is a CHECK.
                connection.execute_batch(HALVE_SQL)?;
                if count_entries(connection)? <= low_water {
                    break;
                }
            }
            connection.execute_batch("COMMIT")?;
            Ok(())
        })();
        if halved.is_err() {
            // Disk and memory still agree on the undecayed counts; the next record tries again. A failed ROLLBACK means the transaction is already gone.
            if !connection.is_autocommit() {
                let _ = connection.execute_batch("ROLLBACK");
            }
            return;
        }
        let mut fresh = PersonalNgram::new(options);
        writer.origin = None;
        let loaded = self.load_model(connection, &mut fresh, writer.connection_file.as_ref());
        let Ok(origin) = loaded else {
            // 衰减已经提交却无法读回，下次访问重载，不能猜内存计数。
            self.invalidations.fetch_add(1, Ordering::AcqRel);
            return;
        };
        writer.origin = origin;
        {
            let pending = lock(&self.pending);
            apply_pending(&pending, &mut fresh);
            *self.model_write() = fresh;
        }
        self.version.fetch_add(1, Ordering::AcqRel);
        self.clear_next_cache();
    }
}

fn apply_pending(pending: &[PersonalTransition], model: &mut PersonalNgram) {
    for transition in pending {
        model.add(transition);
    }
}

fn clamp_count(count: i64) -> u32 {
    u32::try_from(count.max(0)).unwrap_or(u32::MAX)
}

/// NS:396-418. A journal written before these tables existed simply has no personal data yet.
fn load_from(connection: &Connection, model: &mut PersonalNgram) -> Result<()> {
    let has_tables: i64 = connection.query_row(
        "SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('personal_bigram','personal_trigram')",
        [],
        |row| row.get(0),
    )?;
    if has_tables < 2 {
        return Ok(());
    }
    if count_entries(connection)? > model.options().max_transitions {
        return Err(EngineError::failed(
            "personal n-gram state exceeds its memory limit",
        ));
    }
    let mut pairs = connection.prepare("SELECT previous,word,count FROM personal_bigram")?;
    let mut rows = pairs.query([])?;
    while let Some(row) = rows.next()? {
        model.add_pair(
            &row.get::<_, String>(0)?,
            &row.get::<_, String>(1)?,
            clamp_count(row.get(2)?),
        );
    }
    let mut triples =
        connection.prepare("SELECT earlier,previous,word,count FROM personal_trigram")?;
    let mut rows = triples.query([])?;
    while let Some(row) = rows.next()? {
        model.add_triple(
            &row.get::<_, String>(0)?,
            &row.get::<_, String>(1)?,
            &row.get::<_, String>(2)?,
            clamp_count(row.get(3)?),
        );
    }
    Ok(())
}

fn count_entries(connection: &Connection) -> Result<usize> {
    let entries: i64 = connection.query_row(
        "SELECT (SELECT count(*) FROM personal_bigram)+(SELECT count(*) FROM personal_trigram)",
        [],
        |row| row.get(0),
    )?;
    Ok(usize::try_from(entries).unwrap_or(0))
}

/// NS:501-542: a bigram per transition, a trigram only when the previous word is not the chain start.
fn write_transitions(connection: &Connection, transitions: &[PersonalTransition]) -> Result<()> {
    connection.execute_batch("BEGIN IMMEDIATE")?;
    let written = (|| -> Result<()> {
        let mut pair = connection.prepare_cached(
            "INSERT INTO personal_bigram(previous,word,count) VALUES(?1,?2,?3) ON CONFLICT(previous,word) DO UPDATE SET count=count+excluded.count",
        )?;
        let mut triple = connection.prepare_cached(
            "INSERT INTO personal_trigram(earlier,previous,word,count) VALUES(?1,?2,?3,?4) ON CONFLICT(earlier,previous,word) DO UPDATE SET count=count+excluded.count",
        )?;
        for transition in transitions {
            if transition.word.is_empty() || transition.times == 0 {
                continue;
            }
            let previous = or_start(&transition.previous);
            pair.execute(params![previous, transition.word, transition.times])?;
            if previous == SENTENCE_START {
                continue;
            }
            triple.execute(params![
                or_start(&transition.earlier),
                previous,
                transition.word,
                transition.times
            ])?;
        }
        Ok(())
    })()
    .and_then(|()| connection.execute_batch("COMMIT").map_err(EngineError::from));
    if written.is_err() && !connection.is_autocommit() {
        // The batch goes back on the queue; a failed ROLLBACK means the transaction is already gone.
        let _ = connection.execute_batch("ROLLBACK");
    }
    written
}

/// The one thread that writes queued transitions, started by the first store that queues any and again after [`shutdown`] stopped it. Whoever needs the rows on disk at a given moment calls `flush_all`.
struct FlushWorker {
    state: Mutex<WorkerState>,
    wake: Condvar,
}

#[derive(Default)]
struct WorkerState {
    due: HashMap<PathBuf, (Arc<PersonalNgramStore>, Instant)>,
    /// The running thread; `None` before the first schedule, after a failed start and from the moment `shutdown` takes it to stop it.
    thread: Option<std::thread::JoinHandle<()>>,
    /// Set while `shutdown` runs: the thread writes everything scheduled, due or not, and ends, and no record starts another until `shutdown` is done.
    stopping: bool,
}

/// Held for the whole of `shutdown`. Without it a second caller that found no thread to join would clear `stopping` before the thread being stopped saw it; that thread would go back to waiting, and the first caller would wait for it to end forever.
static SHUTDOWN: Mutex<()> = Mutex::new(());

static FLUSH_WORKER: LazyLock<FlushWorker> = LazyLock::new(|| FlushWorker {
    state: Mutex::new(WorkerState::default()),
    wake: Condvar::new(),
});

impl FlushWorker {
    fn run(&self) {
        let mut state = lock(&self.state);
        loop {
            if state.stopping {
                let scheduled = std::mem::take(&mut state.due);
                drop(state);
                for (store, _) in scheduled.into_values() {
                    // A failure stays queued and flagged, for `shutdown`'s own flush and the next record.
                    let _ = store.flush();
                }
                return;
            }
            let Some((path, at)) = state
                .due
                .iter()
                .min_by_key(|(_, (_, at))| *at)
                .map(|(path, (_, at))| (path.clone(), *at))
            else {
                state = self
                    .wake
                    .wait(state)
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                continue;
            };
            let now = Instant::now();
            if now < at {
                state = self
                    .wake
                    .wait_timeout(state, at - now)
                    .unwrap_or_else(|poisoned| poisoned.into_inner())
                    .0;
                continue;
            }
            let Some((store, _)) = state.due.remove(&path) else {
                continue;
            };
            drop(state);
            // A failure stays queued and flagged; the next record reports it and schedules another try.
            let _ = store.flush();
            state = lock(&self.state);
        }
    }
}

/// Schedules the store's queue for the background thread, starting the thread if none runs. A thread that cannot be started is an error: the queue stays in the store, written by the next flush or by the thread a later record starts.
fn schedule_flush(store: &PersonalNgramStore, now: bool) -> Result<()> {
    let Some(shared) = PersonalNgramStore::existing(&store.path) else {
        return Ok(());
    };
    let due = Instant::now()
        + if now {
            Duration::ZERO
        } else {
            Duration::from_millis(FLUSH_DELAY_MS)
        };
    let worker: &'static FlushWorker = &FLUSH_WORKER;
    let mut state = lock(&worker.state);
    state
        .due
        .entry(store.path.clone())
        .and_modify(|(_, at)| *at = (*at).min(due))
        .or_insert((shared, due));
    // While `shutdown` stops the thread none is started: the entry waits here, `shutdown`'s own flush writes the queue, and the first record after it starts a thread again. Otherwise a thread that ended (it panicked) is replaced.
    if !state.stopping
        && state
            .thread
            .as_ref()
            .is_none_or(std::thread::JoinHandle::is_finished)
    {
        let thread = std::thread::Builder::new()
            .name("msime-personal-context".to_owned())
            .spawn(move || worker.run())?;
        state.thread = Some(thread);
    }
    worker.wake.notify_one();
    Ok(())
}

/// Writes every queued transition and stops the background writer, waiting for it to end. Sessions keep working afterwards: the next record starts the writer again. A host calls this before it unloads the engine or exits without dropping its sessions.
pub fn shutdown() {
    let _serial = lock(&SHUTDOWN);
    let worker: &FlushWorker = &FLUSH_WORKER;
    let thread = {
        let mut state = lock(&worker.state);
        state.stopping = true;
        worker.wake.notify_all();
        state.thread.take()
    };
    if let Some(thread) = thread {
        // A panic on the writer leaves its stores' queues in place for the flush below.
        let _ = thread.join();
    }
    {
        let mut state = lock(&worker.state);
        state.stopping = false;
        // Records made while the thread stopped left their entries without starting one; the flush below writes their queues.
        state.due.clear();
    }
    flush_all();
}

fn all_stores() -> Vec<Arc<PersonalNgramStore>> {
    lock(&STORES).values().cloned().collect()
}

/// Write every store's queue now. The golden harness calls this before reading the journal.
pub fn flush_all() {
    for store in all_stores() {
        // A failed write stays queued and is reported to the next record; nothing here can report it.
        let _ = store.flush();
    }
}

/// Write the queue of the journal's store, if it has one. Every edit of the personal tables through another connection runs this first, or the queued rows would be written back after it.
pub(crate) fn flush_journal(user_db: &Path) -> Result<()> {
    match PersonalNgramStore::existing(user_db) {
        Some(store) => store.flush(),
        None => Ok(()),
    }
}

/// 会话写完队列后尝试留下可复用模型；模型加载后发生过外部提交就不留，下个会话从磁盘重读。
pub(crate) fn note_settled(user_db: &Path) {
    if let Some(store) = PersonalNgramStore::existing(user_db) {
        store.note_settled();
    }
}

/// 日志的两张表被别的连接改过（本地备份合并输入习惯）之后调用：这个日志的 store 若还在，把它的模型标成过期，下次用到时从磁盘重读。没有 store 时什么也不做，下次打开时本来就会读盘。
pub(crate) fn invalidate_journal(user_db: &Path) {
    if let Some(store) = PersonalNgramStore::existing(user_db) {
        store.invalidations.fetch_add(1, Ordering::AcqRel);
        store.clear_next_cache();
    }
}

/// `forget_removed` on the journal's store, if it has one.
pub(crate) fn forget_journal_rows(user_db: &Path, removed: &[PersonalTransition]) {
    if let Some(store) = PersonalNgramStore::existing(user_db) {
        store.forget_removed(removed);
    }
}

/// 宿主的清缓存动作（`Session::reset_cache`、`msime_client_release_process_cache`）调用：放掉没有会话在用、只为下一个会话留着的 store，连同它的模型和日志连接。还在用的照常用。
pub fn release_idle() {
    reclaim_idle(&mut lock(&STORES), None);
}

/// Flush, drop what cannot be written, and close every store's connection.
pub fn release_all() {
    STORE_GENERATION.fetch_add(1, Ordering::AcqRel);
    for store in all_stores() {
        store.close_for_release();
    }
}

impl PersonalNgramStore {
    /// `release_all` for this store alone, without the generation bump that marks every model stale.
    fn close_for_release(&self) {
        let mut writer = lock(&self.writer);
        // The queue belongs to the journal being closed, which the caller may replace or delete next; what cannot be written now is dropped rather than written into whatever file takes its place. Transitions recorded while this runs are kept: they were recorded after the close.
        if self.flush_locked(&mut writer).is_err() {
            lock(&self.pending).clear();
            self.write_failed.store(false, Ordering::Release);
        }
        writer.connection = None;
        writer.connection_file = None;
        writer.origin = None;
        // 调用方随后可能替换文件，写连接与只读来源都必须关闭。
        lock(&self.settled).take();
    }
}

/// Delete every bigram and trigram mentioning `word` through a connection with the journal attached as `schema`, returning what was removed (NS:169-202). Bigram rows come back with an empty `earlier` and trigram rows with theirs, which is never empty on disk (the chain start is stored as `SENTENCE_START`); `forget_removed` takes the list as it is.
pub fn delete_personal_ngram_word(
    connection: &Connection,
    schema: &str,
    word: &str,
) -> Result<Vec<PersonalTransition>> {
    let mut removed = Vec::new();
    {
        let mut pairs = connection.prepare(&format!(
            "SELECT previous,word,count FROM {schema}.personal_bigram WHERE previous=?1 OR word=?1"
        ))?;
        let mut rows = pairs.query(params![word])?;
        while let Some(row) = rows.next()? {
            removed.push(PersonalTransition {
                earlier: String::new(),
                previous: row.get(0)?,
                word: row.get(1)?,
                times: clamp_count(row.get(2)?),
            });
        }
        let mut triples = connection.prepare(&format!(
            "SELECT earlier,previous,word,count FROM {schema}.personal_trigram WHERE earlier=?1 OR previous=?1 OR word=?1"
        ))?;
        let mut rows = triples.query(params![word])?;
        while let Some(row) = rows.next()? {
            removed.push(PersonalTransition {
                earlier: row.get(0)?,
                previous: row.get(1)?,
                word: row.get(2)?,
                times: clamp_count(row.get(3)?),
            });
        }
    }
    connection.execute(
        &format!("DELETE FROM {schema}.personal_bigram WHERE previous=?1 OR word=?1"),
        params![word],
    )?;
    connection.execute(
        &format!(
            "DELETE FROM {schema}.personal_trigram WHERE earlier=?1 OR previous=?1 OR word=?1"
        ),
        params![word],
    )?;
    Ok(removed)
}


