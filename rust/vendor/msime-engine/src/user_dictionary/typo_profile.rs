//! Typo learning and autocorrect suppression (user-dictionary.md §10.3, quanpin.md §7.8). The profile is a per-journal snapshot shared by the process and reloaded when the journal or its `-wal` file changes.

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, LazyLock, Mutex, RwLock, Weak};

use rusqlite::{params, params_from_iter, Connection, ToSql};

use super::journal::{open_existing_read_only, open_journal, UNSTORABLE_ENTRY};
use super::ngram_store::FileStamp;
use crate::error::{EngineError, Result};
use crate::pinyin::typos::syllable_typo_kind;
use crate::types::ShuangpinProfileKind;

/// Typo learning describes habits, not dictionary content, so a small bounded table is enough; the rows that matter are the ones seen often (J:728-732).
pub const MAX_TYPO_STATE_ROWS: usize = 2_048;
pub const MAX_TYPO_STATE_COUNT: i32 = 1_000;
pub const MAX_SUPPRESSED_INPUT_LENGTH: usize = 64;
/// The longest quanpin syllable (`zhuang`).
const MAX_SYLLABLE_LENGTH: usize = 6;

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PinyinTypoState {
    pub accepted: HashMap<String, HashMap<String, i32>>,
    pub suppressed: HashSet<String>,
    /// 双拼按两键码记的接受和拒绝次数（#10018），只有触屏的触点路径读写。
    pub shuangpin: HashMap<ShuangpinTypoKey, ShuangpinTypoCounts>,
    /// 用户按原样上屏、拒绝过触点纠错的双拼输入，按方案分开。
    pub shuangpin_suppressed: HashMap<ShuangpinProfileKind, HashSet<String>>,
}

/// 双拼的一条纠错：哪个内置方案下，把两键码 `typed` 当成 `intended`。键是小写字母或 `;`。不和全拼共用 `pinyin_typo_counts`：两键码会和全拼音节撞名（`ai`、`an`），`;` 也过不了全拼的校验。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct ShuangpinTypoKey {
    pub profile: ShuangpinProfileKind,
    pub typed: [u8; 2],
    pub intended: [u8; 2],
}

/// 一条双拼纠错被接受（选中纠错行）和被拒绝（纠错行坐首选、用户却选了别的行）的次数。
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct ShuangpinTypoCounts {
    pub accepted: i32,
    pub rejected: i32,
}

/// 双拼纠错计数的哪一列。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ShuangpinTypoOutcome {
    Accepted,
    Rejected,
}

impl ShuangpinTypoOutcome {
    fn column(self) -> &'static str {
        match self {
            Self::Accepted => "accepted",
            Self::Rejected => "rejected",
        }
    }
}

/// 只学内置方案：自定义方案的键位随时会改，按旧键位记下的键码对换了键位就是别的意思。
fn learnable_shuangpin_profile(profile: ShuangpinProfileKind) -> bool {
    profile != ShuangpinProfileKind::Custom
}

/// 双拼编码里的一个键：小写字母，或微软双拼的 `;`。
fn is_shuangpin_key(byte: u8) -> bool {
    byte.is_ascii_lowercase() || byte == b';'
}

fn shuangpin_code(text: &str) -> Option<[u8; 2]> {
    let code: [u8; 2] = text.as_bytes().try_into().ok()?;
    code.iter()
        .all(|&byte| is_shuangpin_key(byte))
        .then_some(code)
}

/// 触点纠错只会产出两种改法：换掉一个键，或两键对调。
fn is_shuangpin_one_edit(typed: [u8; 2], intended: [u8; 2]) -> bool {
    let changed = typed
        .iter()
        .zip(&intended)
        .filter(|(left, right)| left != right)
        .count();
    changed == 1 || (changed == 2 && typed == [intended[1], intended[0]])
}

/// 双拼抑制表能存的输入：带触点的输入串，小写字母和 `;`，不含 `'`。
pub fn is_storable_shuangpin_suppression(input: &str) -> bool {
    !input.is_empty()
        && input.len() <= MAX_SUPPRESSED_INPUT_LENGTH
        && input.bytes().all(is_shuangpin_key)
}

fn is_lowercase_letters(text: &str, max_length: usize) -> bool {
    !text.is_empty()
        && text.len() <= max_length
        && text.bytes().all(|byte| byte.is_ascii_lowercase())
}

/// Whether a folded input fits the suppression table (J:864-867); an input that does not is not a write failure to report on every Enter.
pub fn is_storable_autocorrect_suppression(input: &str) -> bool {
    is_lowercase_letters(input, MAX_SUPPRESSED_INPUT_LENGTH)
}

/// Deletes the least used rows, oldest first, until at most `MAX_TYPO_STATE_ROWS` remain. Rows matching `keep` (bound from `?2`) are the ones this transaction just wrote: a new row starts at the lowest count, so without the exclusion a full table would delete it in the same commit that created it (J:746-764).
fn trim_typo_table(
    connection: &Connection,
    table: &str,
    count_column: &str,
    keep: &str,
    keep_values: &[&str],
) -> Result<()> {
    let sql = format!(
        "DELETE FROM {table} WHERE rowid IN (SELECT rowid FROM {table} WHERE NOT ({keep}) ORDER BY {count_column} ASC, updated_at ASC, rowid ASC LIMIT max(0, (SELECT count(*) FROM {table}) - ?1))"
    );
    let limit = MAX_TYPO_STATE_ROWS as i64;
    let mut values: Vec<&dyn ToSql> = vec![&limit];
    values.extend(keep_values.iter().map(|value| value as &dyn ToSql));
    connection
        .prepare(&sql)?
        .execute(params_from_iter(values))?;
    Ok(())
}

/// Increment each accepted `(typed, intended)` pair; the whole batch is refused if any pair is not two different lowercase syllables of at most six letters (J:811-862).
pub fn record_pinyin_typos(user_db: &Path, pairs: &[(String, String)]) -> Result<()> {
    let valid = !pairs.is_empty()
        && pairs.iter().all(|(typed, intended)| {
            is_lowercase_letters(typed, MAX_SYLLABLE_LENGTH)
                && is_lowercase_letters(intended, MAX_SYLLABLE_LENGTH)
                && typed != intended
        });
    if !valid {
        return Err(EngineError::invalid(UNSTORABLE_ENTRY));
    }
    let journal = open_journal(user_db)?;
    journal.execute_batch("BEGIN IMMEDIATE")?;
    {
        let mut upsert = journal.prepare_cached(
            "INSERT INTO pinyin_typo_counts(typed,intended,accepted) VALUES(?1,?2,1) ON CONFLICT(typed,intended) DO UPDATE SET accepted=min(accepted+1,?3),updated_at=unixepoch()",
        )?;
        for (typed, intended) in pairs {
            upsert.execute(params![typed, intended, MAX_TYPO_STATE_COUNT])?;
        }
    }
    // A row-value IN list rather than chained ORs: every OR adds a level of expression depth, and SQLite rejects statements deeper than SQLITE_MAX_EXPR_DEPTH (1000 by default).
    let rows: Vec<String> = (0..pairs.len())
        .map(|index| format!("(?{},?{})", 2 * index + 2, 2 * index + 3))
        .collect();
    let keep = format!("(typed,intended) IN (VALUES {})", rows.join(","));
    let keep_values: Vec<&str> = pairs
        .iter()
        .flat_map(|(typed, intended)| [typed.as_str(), intended.as_str()])
        .collect();
    trim_typo_table(
        &journal,
        "pinyin_typo_counts",
        "accepted",
        &keep,
        &keep_values,
    )?;
    // Any `?` above leaves the transaction to the connection guard's rollback.
    journal.execute_batch("COMMIT")?;
    Ok(())
}

/// J:869-889.
pub fn record_autocorrect_suppression(user_db: &Path, input: &str) -> Result<()> {
    if !is_storable_autocorrect_suppression(input) {
        return Err(EngineError::invalid(UNSTORABLE_ENTRY));
    }
    let journal = open_journal(user_db)?;
    journal.execute_batch("BEGIN IMMEDIATE")?;
    journal
        .prepare_cached(
            "INSERT INTO pinyin_autocorrect_suppressions(input,commits) VALUES(?1,1) ON CONFLICT(input) DO UPDATE SET commits=min(commits+1,?2),updated_at=unixepoch()",
        )?
        .execute(params![input, MAX_TYPO_STATE_COUNT])?;
    trim_typo_table(
        &journal,
        "pinyin_autocorrect_suppressions",
        "commits",
        "input=?2",
        &[input],
    )?;
    journal.execute_batch("COMMIT")?;
    Ok(())
}

/// 每一对加一次 `outcome` 那一列；有一对不是内置方案下合法的一处改动（换一个键或两键对调）就整批拒绝，什么也不写。写完把表修剪到 `MAX_TYPO_STATE_ROWS` 行，先删接受加拒绝最少、最久没动的，这一批写的不删。
pub fn record_shuangpin_typos(
    user_db: &Path,
    profile: ShuangpinProfileKind,
    pairs: &[([u8; 2], [u8; 2])],
    outcome: ShuangpinTypoOutcome,
) -> Result<()> {
    let valid = learnable_shuangpin_profile(profile)
        && !pairs.is_empty()
        && pairs.iter().all(|(typed, intended)| {
            typed
                .iter()
                .chain(intended)
                .all(|&byte| is_shuangpin_key(byte))
                && is_shuangpin_one_edit(*typed, *intended)
        });
    if !valid {
        return Err(EngineError::invalid(UNSTORABLE_ENTRY));
    }
    let codes: Vec<(String, String)> = pairs
        .iter()
        .map(|(typed, intended)| {
            (
                String::from_utf8_lossy(typed).into_owned(),
                String::from_utf8_lossy(intended).into_owned(),
            )
        })
        .collect();
    let column = outcome.column();
    let journal = open_journal(user_db)?;
    journal.execute_batch("BEGIN IMMEDIATE")?;
    {
        let mut upsert = journal.prepare_cached(&format!(
            "INSERT INTO shuangpin_typo_counts(profile,typed,intended,{column}) VALUES(?1,?2,?3,1) ON CONFLICT(profile,typed,intended) DO UPDATE SET {column}=min({column}+1,?4),updated_at=unixepoch()"
        ))?;
        for (typed, intended) in &codes {
            upsert.execute(params![
                profile.name(),
                typed,
                intended,
                MAX_TYPO_STATE_COUNT
            ])?;
        }
    }
    let rows: Vec<String> = (0..codes.len())
        .map(|index| format!("(?2,?{},?{})", 2 * index + 3, 2 * index + 4))
        .collect();
    let keep = format!("(profile,typed,intended) IN (VALUES {})", rows.join(","));
    let mut keep_values: Vec<&str> = vec![profile.name()];
    keep_values.extend(
        codes
            .iter()
            .flat_map(|(typed, intended)| [typed.as_str(), intended.as_str()]),
    );
    trim_typo_table(
        &journal,
        "shuangpin_typo_counts",
        "accepted+rejected",
        &keep,
        &keep_values,
    )?;
    journal.execute_batch("COMMIT")?;
    Ok(())
}

/// 记一次「这串双拼输入有触点纠错可选，用户却按原样上屏」。
pub fn record_shuangpin_suppression(
    user_db: &Path,
    profile: ShuangpinProfileKind,
    input: &str,
) -> Result<()> {
    if !learnable_shuangpin_profile(profile) || !is_storable_shuangpin_suppression(input) {
        return Err(EngineError::invalid(UNSTORABLE_ENTRY));
    }
    let journal = open_journal(user_db)?;
    journal.execute_batch("BEGIN IMMEDIATE")?;
    journal
        .prepare_cached(
            "INSERT INTO shuangpin_autocorrect_suppressions(profile,input,commits) VALUES(?1,?2,1) ON CONFLICT(profile,input) DO UPDATE SET commits=min(commits+1,?3),updated_at=unixepoch()",
        )?
        .execute(params![profile.name(), input, MAX_TYPO_STATE_COUNT])?;
    trim_typo_table(
        &journal,
        "shuangpin_autocorrect_suppressions",
        "commits",
        "profile=?2 AND input=?3",
        &[profile.name(), input],
    )?;
    journal.execute_batch("COMMIT")?;
    Ok(())
}

fn table_exists(connection: &Connection, table: &str) -> Result<bool> {
    Ok(connection
        .prepare_cached("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?1")?
        .exists(params![table])?)
}

/// 一次读日志的结果。
#[derive(Debug, PartialEq, Eq)]
pub struct TypoStateLoad {
    pub state: PinyinTypoState,
    /// 双拼两张表读出来了没有。没读出来（超过行数上限、行的类型不对）时 `state` 的双拼部分为空，全拼部分照样是日志里的内容，由档案决定保留原来的双拼状态。
    pub shuangpin_loaded: bool,
}

/// Read-only; a missing journal or table is an empty state (J:767-809). 全拼两张表读不出来时整次读取失败，和加双拼表之前一样；双拼两张表读不出来不连累全拼，见 [`TypoStateLoad::shuangpin_loaded`]。
pub fn load_pinyin_typo_state(user_db: &Path) -> Result<TypoStateLoad> {
    let mut state = PinyinTypoState::default();
    let Some(connection) = open_existing_read_only(user_db)? else {
        return Ok(TypoStateLoad {
            state,
            shuangpin_loaded: true,
        });
    };
    if table_exists(&connection, "pinyin_typo_counts")? {
        let count: i64 = connection.query_row(
            "SELECT count(*) FROM pinyin_typo_counts WHERE accepted > 0 AND accepted <= ?1 AND length(CAST(typed AS BLOB)) BETWEEN 1 AND ?2 AND length(CAST(intended AS BLOB)) BETWEEN 1 AND ?2",
            params![MAX_TYPO_STATE_COUNT, MAX_SYLLABLE_LENGTH as i64],
            |row| row.get(0),
        )?;
        if count > MAX_TYPO_STATE_ROWS as i64 {
            return Err(EngineError::failed(
                "pinyin typo state exceeds its memory limit",
            ));
        }
        let mut statement = connection
            .prepare("SELECT typed,intended,accepted FROM pinyin_typo_counts WHERE accepted > 0 AND accepted <= ?1 AND length(CAST(typed AS BLOB)) BETWEEN 1 AND ?2 AND length(CAST(intended AS BLOB)) BETWEEN 1 AND ?2")?;
        let rows = statement.query_map(
            params![MAX_TYPO_STATE_COUNT, MAX_SYLLABLE_LENGTH as i64],
            |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, i32>(2)?,
                ))
            },
        )?;
        for row in rows {
            let (typed, intended, accepted) = row?;
            if is_lowercase_letters(&typed, MAX_SYLLABLE_LENGTH)
                && is_lowercase_letters(&intended, MAX_SYLLABLE_LENGTH)
                && typed != intended
            {
                state
                    .accepted
                    .entry(typed)
                    .or_default()
                    .insert(intended, accepted);
            }
        }
    }
    if table_exists(&connection, "pinyin_autocorrect_suppressions")? {
        let count: i64 = connection.query_row(
            "SELECT count(*) FROM pinyin_autocorrect_suppressions WHERE commits >= 1 AND length(CAST(input AS BLOB)) BETWEEN 1 AND ?1",
            params![MAX_SUPPRESSED_INPUT_LENGTH as i64],
            |row| row.get(0),
        )?;
        if count > MAX_TYPO_STATE_ROWS as i64 {
            return Err(EngineError::failed(
                "pinyin suppression state exceeds its memory limit",
            ));
        }
        let mut statement =
            connection.prepare("SELECT input FROM pinyin_autocorrect_suppressions WHERE commits >= 1 AND length(CAST(input AS BLOB)) BETWEEN 1 AND ?1")?;
        let rows = statement.query_map(params![MAX_SUPPRESSED_INPUT_LENGTH as i64], |row| {
            row.get::<_, String>(0)
        })?;
        for row in rows {
            let input = row?;
            if is_lowercase_letters(&input, MAX_SUPPRESSED_INPUT_LENGTH) {
                state.suppressed.insert(input);
            }
        }
    }
    // 双拼先读进一份空状态，读到一半失败时不留下半截的双拼数据。
    let mut shuangpin = PinyinTypoState::default();
    let shuangpin_loaded = load_shuangpin_typo_state(&connection, &mut shuangpin).is_ok();
    if shuangpin_loaded {
        state.shuangpin = shuangpin.shuangpin;
        state.shuangpin_suppressed = shuangpin.shuangpin_suppressed;
    }
    Ok(TypoStateLoad {
        state,
        shuangpin_loaded,
    })
}

/// 两张双拼表读进 `state`；没有这两张表的旧日志读作空。行数超过上限或有一行类型不对时返回错误，只作废双拼这一部分。
fn load_shuangpin_typo_state(connection: &Connection, state: &mut PinyinTypoState) -> Result<()> {
    const COUNTS_FILTER: &str = "FROM shuangpin_typo_counts WHERE accepted BETWEEN 0 AND ?1 AND rejected BETWEEN 0 AND ?1 AND accepted+rejected > 0 AND length(CAST(typed AS BLOB))=2 AND length(CAST(intended AS BLOB))=2";
    if table_exists(connection, "shuangpin_typo_counts")? {
        let count: i64 = connection.query_row(
            &format!("SELECT count(*) {COUNTS_FILTER}"),
            params![MAX_TYPO_STATE_COUNT],
            |row| row.get(0),
        )?;
        if count > MAX_TYPO_STATE_ROWS as i64 {
            return Err(EngineError::failed(
                "shuangpin typo state exceeds its memory limit",
            ));
        }
        let mut statement = connection.prepare(&format!(
            "SELECT profile,typed,intended,accepted,rejected {COUNTS_FILTER}"
        ))?;
        let rows = statement.query_map(params![MAX_TYPO_STATE_COUNT], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, i32>(3)?,
                row.get::<_, i32>(4)?,
            ))
        })?;
        for row in rows {
            let (profile, typed, intended, accepted, rejected) = row?;
            let key = ShuangpinProfileKind::from_name(&profile)
                .filter(|profile| learnable_shuangpin_profile(*profile))
                .zip(shuangpin_code(&typed).zip(shuangpin_code(&intended)))
                .filter(|(_, (typed, intended))| is_shuangpin_one_edit(*typed, *intended));
            if let Some((profile, (typed, intended))) = key {
                state.shuangpin.insert(
                    ShuangpinTypoKey {
                        profile,
                        typed,
                        intended,
                    },
                    ShuangpinTypoCounts { accepted, rejected },
                );
            }
        }
    }
    if table_exists(connection, "shuangpin_autocorrect_suppressions")? {
        const FILTER: &str = "FROM shuangpin_autocorrect_suppressions WHERE commits >= 1 AND length(CAST(input AS BLOB)) BETWEEN 1 AND ?1";
        let count: i64 = connection.query_row(
            &format!("SELECT count(*) {FILTER}"),
            params![MAX_SUPPRESSED_INPUT_LENGTH as i64],
            |row| row.get(0),
        )?;
        if count > MAX_TYPO_STATE_ROWS as i64 {
            return Err(EngineError::failed(
                "shuangpin suppression state exceeds its memory limit",
            ));
        }
        let mut statement = connection.prepare(&format!("SELECT profile,input {FILTER}"))?;
        let rows = statement.query_map(params![MAX_SUPPRESSED_INPUT_LENGTH as i64], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
        })?;
        for row in rows {
            let (profile, input) = row?;
            let profile = ShuangpinProfileKind::from_name(&profile)
                .filter(|profile| learnable_shuangpin_profile(*profile));
            if let Some(profile) = profile.filter(|_| is_storable_shuangpin_suppression(&input)) {
                state
                    .shuangpin_suppressed
                    .entry(profile)
                    .or_default()
                    .insert(input);
            }
        }
    }
    Ok(())
}

/// 主日志和 WAL 的缓存戳；在 Unix 上，同大小、同修改时间的替换仍有不同 inode。
type JournalStamp = (Option<FileStamp>, Option<FileStamp>);

/// Profiles are shared weakly: one per journal while any engine holds it (TP:22-51).
static PROFILES: LazyLock<Mutex<HashMap<PathBuf, Weak<PersonalTypoProfile>>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

pub struct PersonalTypoProfile {
    state: std::sync::RwLock<PinyinTypoState>,
    path: PathBuf,
    wal: PathBuf,
    /// Serialises loads and writes; holds the stamp of the files the state was last loaded from, `None` before the first successful load.
    loaded: Mutex<Option<JournalStamp>>,
    /// 热路径节流：最近一次核对文件戳的时间；同进程写入直接更新 state，不依赖这次轮询。
    last_stamp_check: Mutex<std::time::Instant>,
    generation: AtomicU64,
}

impl PersonalTypoProfile {
    /// One profile per journal path for the process.
    pub fn shared(user_db: &Path) -> Arc<PersonalTypoProfile> {
        let profile = {
            let mut profiles = PROFILES
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            if let Some(profile) = profiles.get(user_db).and_then(Weak::upgrade) {
                return profile;
            }
            let mut wal = user_db.as_os_str().to_owned();
            wal.push("-wal");
            let profile = Arc::new(PersonalTypoProfile {
                state: RwLock::new(PinyinTypoState::default()),
                path: user_db.to_path_buf(),
                wal: PathBuf::from(wal),
                loaded: Mutex::new(None),
                last_stamp_check: Mutex::new(std::time::Instant::now()),
                generation: AtomicU64::new(0),
            });
            profiles.retain(|_, weak| weak.strong_count() > 0);
            profiles.insert(user_db.to_path_buf(), Arc::downgrade(&profile));
            profile
        };
        // A new profile loads here, while the session is being created, rather than on its first keystroke.
        profile.refresh_if_changed();
        profile
    }

    fn stamp(&self) -> JournalStamp {
        (FileStamp::at(&self.path), FileStamp::at(&self.wal))
    }

    fn replace(&self, state: PinyinTypoState) {
        *self
            .state
            .write()
            .unwrap_or_else(|poisoned| poisoned.into_inner()) = state;
        self.generation.fetch_add(1, Ordering::AcqRel);
    }

    /// Adopt a freshly loaded state; the generation only moves when the contents did.
    fn adopt(&self, state: PinyinTypoState) {
        let unchanged = *self
            .state
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            == state;
        if !unchanged {
            self.replace(state);
        }
    }

    /// v0.9.105：按键热路径版本，最多每 250ms 核对一次文件戳，避免每键两次 stat；
    /// 公开的 refresh_if_changed 仍保持即时核对语义（测试/显式刷新）。同进程写入更新共享 state，不受节流影响。
    pub fn refresh_if_changed_throttled(&self) {
        const RECHECK: std::time::Duration = std::time::Duration::from_millis(250);
        let now = std::time::Instant::now();
        {
            let mut last = self
                .last_stamp_check
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            if now.duration_since(*last) < RECHECK {
                return;
            }
            *last = now;
        }
        self.refresh_if_changed();
    }

    /// 当前是否持有任何纠错抑制项；空表时调用方不必构造抑制键字符串。
    pub fn has_suppressions(&self) -> bool {
        !self
            .state
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .suppressed
            .is_empty()
    }

    /// 日志或 WAL 的缓存戳变化时重读；只有实际纠错内容变化才推进代次。
    pub fn refresh_if_changed(&self) {
        let mut loaded = self
            .loaded
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let stamp = self.stamp();
        if loaded.as_ref() == Some(&stamp) {
            return;
        }
        // A journal that exists but cannot be read keeps the held state; the unchanged stamp retries on the next query (TP:115-116).
        let Ok(load) = load_pinyin_typo_state(&self.path) else {
            return;
        };
        if load.shuangpin_loaded {
            *loaded = Some(stamp);
            self.adopt(load.state);
        } else {
            // 只有双拼两张表读不出来：全拼照样跟上日志，双拼保留原来的状态；不记下这次的文件戳，下次查询再试双拼。
            let state = self.with_held_shuangpin(load.state, |_| {});
            self.adopt(state);
        }
    }

    /// 日志里新读出的全拼部分，配上档案原来持有的双拼部分，再套上 `patch`。全拼部分在 `patch` 之后才换上，所以全拼的写入不会在读回的计数上再加一次。
    fn with_held_shuangpin(
        &self,
        fresh: PinyinTypoState,
        patch: impl FnOnce(&mut PinyinTypoState),
    ) -> PinyinTypoState {
        let mut state = self
            .state
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .clone();
        patch(&mut state);
        state.accepted = fresh.accepted;
        state.suppressed = fresh.suppressed;
        state
    }

    pub fn generation(&self) -> u64 {
        self.generation.load(Ordering::Acquire)
    }

    pub fn accepted(&self, typed: &str, intended: &str) -> i32 {
        let state = self
            .state
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        state
            .accepted
            .get(typed)
            .and_then(|by_intended| by_intended.get(intended))
            .copied()
            .unwrap_or(0)
    }

    pub fn suppressed(&self, input_key: &str) -> bool {
        let state = self
            .state
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        !state.suppressed.is_empty() && state.suppressed.contains(input_key)
    }

    /// After this profile's own write: read the journal back, or when that fails apply the write to the held state so the session sees it at once (TP:78-91).
    fn reload_after_write(
        &self,
        loaded: &mut Option<JournalStamp>,
        patch: impl FnOnce(&mut PinyinTypoState),
    ) {
        let stamp = self.stamp();
        match load_pinyin_typo_state(&self.path) {
            Ok(load) if load.shuangpin_loaded => {
                *loaded = Some(stamp);
                self.adopt(load.state);
            }
            // 双拼两张表读不出来：全拼用读回的，双拼在原来的状态上补上这次写入。
            Ok(load) => {
                let state = self.with_held_shuangpin(load.state, patch);
                self.replace(state);
            }
            Err(_) => {
                let mut state = self
                    .state
                    .read()
                    .unwrap_or_else(|poisoned| poisoned.into_inner())
                    .clone();
                patch(&mut state);
                self.replace(state);
            }
        }
    }

    /// Write and reload. Every pair must be a known one-edit typo (TP:132-151).
    pub fn record_accepted(&self, pairs: &[(String, String)]) -> Result<()> {
        if pairs
            .iter()
            .any(|(typed, intended)| syllable_typo_kind(typed, intended).is_none())
        {
            return Err(EngineError::invalid(UNSTORABLE_ENTRY));
        }
        let mut loaded = self
            .loaded
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        record_pinyin_typos(&self.path, pairs)?;
        self.reload_after_write(&mut loaded, |state| {
            for pair in pairs {
                let count = state
                    .accepted
                    .entry(pair.0.clone())
                    .or_default()
                    .entry(pair.1.clone())
                    .or_insert(0);
                *count = (*count + 1).min(MAX_TYPO_STATE_COUNT);
            }
        });
        Ok(())
    }

    pub fn record_suppression(&self, input_key: &str) -> Result<()> {
        let mut loaded = self
            .loaded
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        record_autocorrect_suppression(&self.path, input_key)?;
        self.reload_after_write(&mut loaded, |state| {
            state.suppressed.insert(input_key.to_owned());
        });
        Ok(())
    }

    /// 有没有任何双拼纠错计数：没有时计价不必逐个变体去查。
    pub fn has_shuangpin_counts(&self) -> bool {
        !self
            .state
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .shuangpin
            .is_empty()
    }

    /// 双拼方案 `profile` 下把 `typed` 当成 `intended` 的接受和拒绝次数；没记过时都是 0。不分配。
    pub fn shuangpin_counts(
        &self,
        profile: ShuangpinProfileKind,
        typed: [u8; 2],
        intended: [u8; 2],
    ) -> ShuangpinTypoCounts {
        let state = self
            .state
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if state.shuangpin.is_empty() {
            return ShuangpinTypoCounts::default();
        }
        state
            .shuangpin
            .get(&ShuangpinTypoKey {
                profile,
                typed,
                intended,
            })
            .copied()
            .unwrap_or_default()
    }

    /// 这串双拼输入在方案 `profile` 下是否被用户拒绝过触点纠错。
    pub fn shuangpin_suppressed(&self, profile: ShuangpinProfileKind, input: &str) -> bool {
        let state = self
            .state
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        state
            .shuangpin_suppressed
            .get(&profile)
            .is_some_and(|inputs| inputs.contains(input))
    }

    /// 写一批双拼纠错的接受或拒绝并重读，规则见 [`record_shuangpin_typos`]。
    pub fn record_shuangpin(
        &self,
        profile: ShuangpinProfileKind,
        pairs: &[([u8; 2], [u8; 2])],
        outcome: ShuangpinTypoOutcome,
    ) -> Result<()> {
        let mut loaded = self
            .loaded
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        record_shuangpin_typos(&self.path, profile, pairs, outcome)?;
        self.reload_after_write(&mut loaded, |state| {
            for &(typed, intended) in pairs {
                let counts = state
                    .shuangpin
                    .entry(ShuangpinTypoKey {
                        profile,
                        typed,
                        intended,
                    })
                    .or_default();
                let count = match outcome {
                    ShuangpinTypoOutcome::Accepted => &mut counts.accepted,
                    ShuangpinTypoOutcome::Rejected => &mut counts.rejected,
                };
                *count = (*count + 1).min(MAX_TYPO_STATE_COUNT);
            }
        });
        Ok(())
    }

    /// 记下双拼输入 `input` 被拒绝了触点纠错并重读。
    pub fn record_shuangpin_suppression(
        &self,
        profile: ShuangpinProfileKind,
        input: &str,
    ) -> Result<()> {
        let mut loaded = self
            .loaded
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        record_shuangpin_suppression(&self.path, profile, input)?;
        self.reload_after_write(&mut loaded, |state| {
            state
                .shuangpin_suppressed
                .entry(profile)
                .or_default()
                .insert(input.to_owned());
        });
        Ok(())
    }
}


