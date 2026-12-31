//! Read-only connections for the local mode queries. The reference opened a fresh connection per query for every generation path (local_database.cpp:14-97), which costs a file open per keystroke; this keeps one per path instead, for as long as a session uses the directory holding it. When the last `LocalDatabaseLease` on a directory goes, its connections close, so as in the reference nothing holds a generation's `msime-pinyin.db` once the sessions are gone: a reset or snapshot restore that replaces the file then (Windows cannot rename it while open) is read by the next session, not the old inode. `close_cached_local_databases` drops every connection before directories are replaced in-process.
//!
//! At most one connection is kept per file name, as the reference did for the shipped dictionaries (local_database.cpp:75-80): opening the next generation's `msime-pinyin.db` releases the previous one, so a long-running host never holds a deleted generation open and a test process that creates hundreds of temporary directories never accumulates descriptors. Callers hold an `Arc`, so an evicted connection stays valid until its last in-flight query ends.

use std::collections::HashMap;
use std::ffi::OsString;
use std::path::{Path, PathBuf};
use std::sync::{Arc, LazyLock, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use rusqlite::{Connection, OpenFlags};

const BUSY_TIMEOUT: Duration = Duration::from_millis(1_000);

struct CachedConnection {
    path: PathBuf,
    connection: Arc<Mutex<Connection>>,
}

/// Keyed by file name; the entry remembers which full path it belongs to.
static CACHE: LazyLock<Mutex<HashMap<OsString, CachedConnection>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

/// How many live sessions use each directory; `LocalDatabaseLease` keeps it.
static USERS: LazyLock<Mutex<HashMap<PathBuf, usize>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

/// Held by a session for the directories its local-mode queries read. Dropping the last lease on a directory closes the cached connections of the files in it; callers already holding one keep it until their query ends.
pub(crate) struct LocalDatabaseLease {
    directories: Vec<PathBuf>,
}

impl LocalDatabaseLease {
    pub(crate) fn new(directories: impl IntoIterator<Item = PathBuf>) -> Self {
        let directories: Vec<PathBuf> = directories.into_iter().collect();
        let mut users = lock(&USERS);
        for directory in &directories {
            *users.entry(directory.clone()).or_default() += 1;
        }
        Self { directories }
    }
}

impl Drop for LocalDatabaseLease {
    fn drop(&mut self) {
        let mut users = lock(&USERS);
        let mut released = Vec::new();
        for directory in &self.directories {
            if let Some(count) = users.get_mut(directory) {
                *count -= 1;
                if *count == 0 {
                    users.remove(directory);
                    released.push(directory);
                }
            }
        }
        if released.is_empty() {
            return;
        }
        // Lock order: USERS, then CACHE; `open_local_database` takes only CACHE.
        lock(&CACHE).retain(|_, cached| {
            !cached
                .path
                .parent()
                .is_some_and(|parent| released.iter().any(|directory| *directory == parent))
        });
    }
}

/// READONLY, busy timeout 1000 ms. `None` when the file cannot be opened.
pub fn open_local_database(path: &Path) -> Option<Arc<Mutex<Connection>>> {
    let name = path.file_name()?.to_os_string();
    let mut cache = lock(&CACHE);
    if let Some(cached) = cache.get(&name) {
        if cached.path == path {
            return Some(Arc::clone(&cached.connection));
        }
    }
    // A missing or unreadable file is an answer, not an error: the queries turn it into their "unavailable" diagnostic (local_database.cpp:20-28).
    let connection = open_read_only(path).ok()?;
    // 比引擎新的词库格式（`format::check_format_version`）同样按读不了处理；按键路径上没有报告别的错误的出口，建会话和准备代次时已经报过。读不出 schema 的文件照旧交给查询，出它们原有的「查询失败」诊断。
    if let Err(crate::error::EngineError::Failed(_)) =
        crate::format::check_format_version(&connection, path.file_name()?.to_str()?)
    {
        return None;
    }
    let connection = Arc::new(Mutex::new(connection));
    cache.insert(
        name,
        CachedConnection {
            path: path.to_path_buf(),
            connection: Arc::clone(&connection),
        },
    );
    Some(connection)
}

pub fn close_cached_local_databases() {
    lock(&CACHE).clear();
}

/// Never creates the file: a missing dictionary must stay missing (test_jianpin_input_session.cpp:172-176). The connection's own mutex is redundant under the `Mutex` wrapper, so SQLite's is not requested.
pub(crate) fn open_read_only(path: &Path) -> rusqlite::Result<Connection> {
    let path = crate::paths::sqlite_read_only_path_no_follow(path)
        .map_err(|error| rusqlite::Error::ToSqlConversionFailure(Box::new(error)))?;
    let connection = Connection::open_with_flags(
        &path,
        OpenFlags::SQLITE_OPEN_READ_ONLY
            | OpenFlags::SQLITE_OPEN_NOFOLLOW
            | OpenFlags::SQLITE_OPEN_NO_MUTEX,
    )?;
    connection.busy_timeout(BUSY_TIMEOUT)?;
    // v0.9.247：只读辅助库同样压到 256 KiB 页缓存，避免每个缓存连接各占 2 MiB。
    let _ = connection.pragma_update(None, "cache_size", -256);
    Ok(connection)
}

/// A panic while a query held the lock leaves nothing half-written: the connection is read-only and statements reset on drop, so the poisoned value is still usable.
pub(crate) fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}


