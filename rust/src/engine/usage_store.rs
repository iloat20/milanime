//! 累计选择次数学习与异步有界持久化。
//!
//! 热路径只读写内存 `usage_cache`，磁盘写回交给单后台线程批量合并事务；
//! 队列容量固定，满时非阻塞丢弃并计数，避免极端负载下阻塞按键/选词线程。

use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use rusqlite::Connection;

use super::*;

/// 异步写队列容量上限（约 1000 次选择的缓冲；后台每 250ms 或 128 条即落盘）
const USAGE_WRITE_QUEUE_CAPACITY: usize = 1024;
/// 队列满导致的丢弃次数（仅观测，不暴露输入内容）
static USAGE_WRITE_DROPPED: AtomicU64 = AtomicU64::new(0);

/// 读取累计次数异步写队列因满丢弃的次数（诊断用，不含输入内容）。
pub(super) fn usage_write_dropped() -> u64 {
    USAGE_WRITE_DROPPED.load(Ordering::Relaxed)
}
/// 累计次数内存缓存的硬上限：避免长期使用后上下文×词条无限增长常驻堆。
/// 超限时按次数淘汰冷门条目（DB 保留原始记录，重启只载入高次数子集）。
pub(super) const USAGE_CACHE_MAX_ENTRIES: usize = 16_384;
pub(super) const USAGE_CACHE_MAX_CONTEXTS: usize = 1_024;

/// 一次上屏学习记录，用于「退格删光重打」撤销。
pub(super) struct RecentCommit {
    pub(super) context: String,
    pub(super) word: String,
    /// 尚未被退格删掉的字符数；删到 0 表示刚上屏的文字已整段删除，等待重打撤销。
    pub(super) remaining_chars: usize,
}

/// 用户学习缓存条目：累计次数 + 最近一次选择时间（Unix 秒）。
/// 排序时按半衰期计算有效次数，原始计数仍用于展示/持久化。
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(super) struct UsageEntry {
    pub(super) count: u32,
    pub(super) updated_at: i64,
}

/// 用户偏好半衰期：30 天未再选择的词，有效次数减半；用于防止一次偶发选择长期固化。
pub(super) const USAGE_HALF_LIFE_SECS: f64 = 30.0 * 86_400.0;

/// 计算截至 `now_secs` 的有效选择次数。兼容旧库 `updated_at=0`：视为刚更新，不做衰减。
pub(super) fn effective_usage_count(entry: &UsageEntry, now_secs: i64) -> f64 {
    if entry.count == 0 {
        return 0.0;
    }
    if entry.updated_at <= 0 || now_secs <= entry.updated_at {
        return entry.count as f64;
    }
    let age = (now_secs - entry.updated_at) as f64;
    (entry.count as f64) * 0.5f64.powf(age / USAGE_HALF_LIFE_SECS)
}

#[inline]
fn unix_now_secs() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

/// 供上下文重排器读取当前时刻的用户有效次数。
pub(super) fn effective_usage_count_now(entry: &UsageEntry) -> f64 {
    effective_usage_count(entry, unix_now_secs())
}

/// v0.9.101 累计频率学习：把预编辑串规范化为“编码/上下文”键。
/// `ni'hao` 与 `nihao` 归一到同一上下文；空串（联想态/非拼音态）返回空，不参与累计排序。
/// 常见纯小写编码零分配借用；仅含大写/撇号等才分配归一化串。
pub(super) fn normalize_usage_context(preedit: &str) -> Cow<'_, str> {
    if preedit.bytes().all(|b| b.is_ascii_lowercase()) {
        Cow::Borrowed(preedit)
    } else {
        Cow::Owned(
            preedit
                .bytes()
                .filter(|b| b.is_ascii_lowercase())
                .map(char::from)
                .collect(),
        )
    }
}

/// 异步累计次数写消息：只传小字符串/整数，主线程选择路径不触碰 SQLite 磁盘事务。
enum UsageWrite {
    Upsert {
        context: String,
        word: String,
        count: u32,
        updated_at: i64,
    },
    Shutdown,
}

/// 后台批量写线程：每批合并事务提交（HPFS 单次 commit 约 5–15ms，同步写会拖慢选词），
/// 空闲 250ms（用户停顿）或积压 128 条才落盘，避免连续输入期间与按键抢 I/O；
/// 连接用 WAL 日志 + synchronous=FULL，保证已提交批落盘（与下方 PRAGMA 实现一致）；
/// Drop/shutdown 时发送 Shutdown 并 join，保证重启/重置测试读到最新计数。
pub(super) struct UsageWriter {
    tx: Option<std::sync::mpsc::SyncSender<UsageWrite>>,
    handle: Option<std::thread::JoinHandle<()>>,
}

impl UsageWriter {
    pub(super) fn spawn(path: PathBuf) -> Option<Self> {
        let (tx, rx) = std::sync::mpsc::sync_channel::<UsageWrite>(USAGE_WRITE_QUEUE_CAPACITY);
        let handle = std::thread::Builder::new()
            .name("milanime-usage-writer".to_owned())
            .spawn(move || usage_writer_loop(path, rx))
            .ok()?;
        Some(Self {
            tx: Some(tx),
            handle: Some(handle),
        })
    }

    /// 热路径只做非阻塞有界入队；队列满时丢弃并计入观测计数，绝不阻塞选词线程。
    fn send(&self, msg: UsageWrite) {
        if let Some(tx) = self.tx.as_ref() {
            if let Err(std::sync::mpsc::TrySendError::Full(_)) = tx.try_send(msg) {
                USAGE_WRITE_DROPPED.fetch_add(1, Ordering::Relaxed);
            }
        }
    }
}

impl Drop for UsageWriter {
    fn drop(&mut self) {
        if let Some(tx) = self.tx.take() {
            // Shutdown 必须送达：队列满时等待后台写线程腾出槽位，而不是 try_send 丢弃。
            let _ = tx.send(UsageWrite::Shutdown);
        }
        if let Some(handle) = self.handle.take() {
            let _ = handle.join();
        }
    }
}

fn flush_usage_batch(
    conn: &mut Connection,
    pending: &mut HashMap<(String, String), (u32, i64)>,
) {
    if pending.is_empty() {
        return;
    }
    let Ok(tx) = conn.transaction() else {
        return;
    };
    {
        let Ok(mut upsert) = tx.prepare_cached(
            "INSERT INTO candidate_usage_counts(context, word, use_count, updated_at)\n\
             VALUES (?1, ?2, ?3, ?4)\n\
             ON CONFLICT(context, word) DO UPDATE SET\n\
                 use_count = excluded.use_count,\n\
                 updated_at = excluded.updated_at",
        ) else {
            return;
        };
        let Ok(mut delete) = tx.prepare_cached(
            "DELETE FROM candidate_usage_counts WHERE context = ?1 AND word = ?2",
        ) else {
            return;
        };
        for ((context, word), (count, updated_at)) in pending.iter() {
            if *count == 0 {
                // 退格撤销把计数减到 0：删行，重启后不再影响排序。
                let _ = delete.execute(rusqlite::params![context, word]);
            } else {
                let _ = upsert.execute(rusqlite::params![context, word, *count as i64, *updated_at]);
            }
        }
    }
    if tx.commit().is_ok() {
        pending.clear();
    }
}

fn usage_writer_loop(
    path: PathBuf,
    rx: std::sync::mpsc::Receiver<UsageWrite>,
) {
    let Ok(mut conn) = Connection::open(path) else {
        // 打不开库也要把通道耗尽到 Shutdown，避免 sender 阻塞/泄漏。
        while let Ok(msg) = rx.recv() {
            if matches!(msg, UsageWrite::Shutdown) {
                break;
            }
        }
        return;
    };
    let _ = conn.busy_timeout(Duration::from_millis(1500));
    // 学习写回使用 WAL + FULL：单次事务要么完整落盘要么保持旧值，进程被杀不丢已提交批；
    // 写线程独立于按键线程，耐久性不增加选词路径延迟。
    let _ = conn.execute_batch("PRAGMA journal_mode = WAL; PRAGMA synchronous = FULL;");
    let mut ready = ensure_usage_table(&conn);
    let mut pending: HashMap<(String, String), (u32, i64)> = HashMap::new();
    loop {
        match rx.recv_timeout(Duration::from_millis(250)) {
            Ok(UsageWrite::Upsert {
                context,
                word,
                count,
                updated_at,
            }) => {
                pending.insert((context, word), (count, updated_at));
                let mut shutdown = false;
                while let Ok(msg) = rx.try_recv() {
                    match msg {
                        UsageWrite::Upsert {
                            context,
                            word,
                            count,
                            updated_at,
                        } => {
                            pending.insert((context, word), (count, updated_at));
                        }
                        UsageWrite::Shutdown => {
                            shutdown = true;
                            break;
                        }
                    }
                }
                if pending.len() >= 128 || shutdown {
                    if !ready {
                        ready = ensure_usage_table(&conn);
                    }
                    if ready {
                        flush_usage_batch(&mut conn, &mut pending);
                    } else if shutdown {
                        pending.clear();
                    }
                }
                if shutdown {
                    break;
                }
            }
            Ok(UsageWrite::Shutdown) => {
                if !ready {
                    ready = ensure_usage_table(&conn);
                }
                if ready {
                    flush_usage_batch(&mut conn, &mut pending);
                }
                break;
            }
            Err(std::sync::mpsc::RecvTimeoutError::Timeout) => {
                if !pending.is_empty() {
                    if !ready {
                        ready = ensure_usage_table(&conn);
                    }
                    if ready {
                        flush_usage_batch(&mut conn, &mut pending);
                    }
                }
            }
            Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => {
                if !ready {
                    ready = ensure_usage_table(&conn);
                }
                if ready {
                    flush_usage_batch(&mut conn, &mut pending);
                }
                break;
            }
        }
    }
}

/// 异步写线程首次启动时建累计次数表（IF NOT EXISTS）。
fn ensure_usage_table(conn: &Connection) -> bool {
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS candidate_usage_counts (\n\
             context TEXT NOT NULL,\n\
             word TEXT NOT NULL,\n\
             use_count INTEGER NOT NULL DEFAULT 0,\n\
             updated_at INTEGER NOT NULL DEFAULT 0,\n\
             PRIMARY KEY (context, word)\n\
         );\n\
         CREATE INDEX IF NOT EXISTS idx_candidate_usage_counts_context\n\
             ON candidate_usage_counts(context);",
    )
    .is_ok()
        && ensure_usage_index(conn)
}

/// v0.9.231：启动载入按 `use_count DESC, updated_at DESC LIMIT N` 取热集；
/// 该部分索引让旧库/新库都不必在启动期全表扫描排序（水杉 0.11.0 #12600 同原则）。
fn ensure_usage_index(conn: &Connection) -> bool {
    conn.execute_batch(
        "CREATE INDEX IF NOT EXISTS idx_candidate_usage_counts_use\n\
             ON candidate_usage_counts(use_count DESC, updated_at DESC)\n\
             WHERE use_count > 0;",
    )
    .is_ok()
}

/// 初始化时一次性把累计次数表载入内存（仅此刻开 SQLite；之后按键/选词/排序均零 SQLite 访问）。
/// 表不存在（新库/重置后）返回空缓存；载入的 map 同时作为 `usage_any_learned` 判定。
pub(super) fn load_usage_cache(path: &Path) -> (HashMap<String, HashMap<String, UsageEntry>>, bool) {
    load_usage_cache_limited(path, USAGE_CACHE_MAX_ENTRIES, USAGE_CACHE_MAX_CONTEXTS)
}

fn load_usage_cache_limited(
    path: &Path,
    max_entries: usize,
    max_contexts: usize,
) -> (HashMap<String, HashMap<String, UsageEntry>>, bool) {
    let mut cache: HashMap<String, HashMap<String, UsageEntry>> = HashMap::new();
    let Ok(conn) = Connection::open(path) else {
        return (cache, false);
    };
    let _ = conn.busy_timeout(Duration::from_millis(300));
    // 旧版本库只有 context 索引：首次升级启动时补建 use_count 部分索引（之后 IF NOT EXISTS 仅查 schema）。
    let _ = ensure_usage_index(&conn);
    // 按次数从高到低载入，内存只保留高频子集；表本身不需要为了启动常驻全量。
    let Ok(mut stmt) = conn.prepare(
        "SELECT context, word, use_count, updated_at FROM candidate_usage_counts \
         WHERE use_count > 0 ORDER BY use_count DESC, updated_at DESC LIMIT ?1",
    ) else {
        return (cache, false);
    };
    let Ok(mut rows) = stmt.query(rusqlite::params![max_entries as i64]) else {
        return (cache, false);
    };
    let mut entries = 0usize;
    while let Ok(Some(row)) = rows.next() {
        let context: String = row.get(0).unwrap_or_default();
        let word: String = row.get(1).unwrap_or_default();
        let count: i64 = row.get(2).unwrap_or(0);
        let updated_at: i64 = row.get(3).unwrap_or(0);
        if context.is_empty() || word.is_empty() || count <= 0 {
            continue;
        }
        let known_context = cache.contains_key(&context);
        if !known_context && cache.len() >= max_contexts {
            continue;
        }
        let map = cache.entry(context).or_default();
        if map.contains_key(&word) {
            continue;
        }
        map.insert(
            word,
            UsageEntry {
                count: count.min(u32::MAX as i64) as u32,
                updated_at,
            },
        );
        entries += 1;
        if entries >= max_entries {
            break;
        }
    }
    let any = !cache.is_empty();
    (cache, any)
}

/// 把内存中的累计次数持久化到后台写线程（count=0 表示删除该行，用于撤销上次学习）。
fn persist_usage_count(engine: &mut Engine, context: &str, word: &str, count: u32) {
    if engine.usage_writer.is_none() {
        engine.usage_writer = UsageWriter::spawn(engine.usage_db_path.clone());
    }
    let updated_at = unix_now_secs();
    if let Some(writer) = engine.usage_writer.as_ref() {
        writer.send(UsageWrite::Upsert {
            context: context.to_owned(),
            word: word.to_owned(),
            count,
            updated_at,
        });
    }
}

/// 超过硬上限时淘汰冷门条目：先收敛上下文数量，再按次数升序淘汰约 10% 词条。
/// 返回淘汰后的总词条数；只在超过上限的罕见时刻调用，不在按键热路径做 O(n) 扫描。
pub(super) fn trim_usage_cache(
    cache: &mut HashMap<String, HashMap<String, UsageEntry>>,
    max_entries: usize,
    max_contexts: usize,
) -> usize {
    if cache.len() > max_contexts {
        let mut context_totals: Vec<(u64, String)> = cache
            .iter()
            .map(|(ctx, words)| {
                (
                    words.values().map(|e| e.count as u64).sum(),
                    ctx.clone(),
                )
            })
            .collect();
        context_totals.sort_unstable_by(|a, b| a.0.cmp(&b.0).then_with(|| a.1.cmp(&b.1)));
        let mut target_contexts = (max_contexts * 9 / 10).max(1);
        if target_contexts >= cache.len() {
            target_contexts = max_contexts;
        }
        let remove = cache.len().saturating_sub(target_contexts);
        for (_, ctx) in context_totals.into_iter().take(remove) {
            cache.remove(&ctx);
        }
    }
    let mut total: usize = cache.values().map(HashMap::len).sum();
    if total <= max_entries {
        return total;
    }
    let target = (max_entries * 9 / 10).max(1);
    let mut all: Vec<(u32, String, String)> = Vec::with_capacity(total);
    for (ctx, words) in cache.iter() {
        for (word, entry) in words.iter() {
            all.push((entry.count, ctx.clone(), word.clone()));
        }
    }
    all.sort_unstable_by(|a, b| a.0.cmp(&b.0).then_with(|| a.1.cmp(&b.1)).then_with(|| a.2.cmp(&b.2)));
    let remove = total.saturating_sub(target);
    for (_, ctx, word) in all.into_iter().take(remove) {
        if let Some(words) = cache.get_mut(&ctx) {
            if words.remove(&word).is_some() {
                total -= 1;
            }
            if words.is_empty() {
                cache.remove(&ctx);
            }
        }
    }
    total
}

/// 记录一次候选选择：累计次数 +1（内存立即生效）并异步批量写库，不阻塞选词主线程。
fn record_candidate_usage(engine: &mut Engine, context: &str, word: &str) {
    if !engine.learning || context.is_empty() || word.is_empty() {
        return;
    }
    let known_context = engine.usage_cache.contains_key(context);
    let map = engine.usage_cache.entry(context.to_owned()).or_default();
    let entry = map.entry(word.to_owned()).or_insert_with(UsageEntry::default);
    if entry.count == 0 {
        engine.usage_cache_entries += 1;
    }
    entry.count = entry.count.saturating_add(1);
    entry.updated_at = unix_now_secs();
    let count = entry.count;
    engine.usage_any_learned = true;
    if engine.usage_cache_entries > USAGE_CACHE_MAX_ENTRIES
        || (!known_context && engine.usage_cache.len() > USAGE_CACHE_MAX_CONTEXTS)
    {
        engine.usage_cache_entries = trim_usage_cache(
            &mut engine.usage_cache,
            USAGE_CACHE_MAX_ENTRIES,
            USAGE_CACHE_MAX_CONTEXTS,
        );
    }
    persist_usage_count(engine, context, word, count);
}

/// 撤销一次已记录的学习：计数减 1，减到 0 时从内存和磁盘删除。
fn undo_candidate_usage(engine: &mut Engine, context: &str, word: &str) -> bool {
    let new_count = {
        let Some(map) = engine.usage_cache.get_mut(context) else {
            return false;
        };
        let Some(entry) = map.get_mut(word) else {
            return false;
        };
        let previous = entry.count;
        if previous <= 1 {
            map.remove(word);
            engine.usage_cache_entries = engine.usage_cache_entries.saturating_sub(1);
            if map.is_empty() {
                engine.usage_cache.remove(context);
            }
            0
        } else {
            entry.count = previous - 1;
            entry.updated_at = unix_now_secs();
            entry.count
        }
    };
    persist_usage_count(engine, context, word, new_count);
    true
}

/// 上屏学习 + 退格删光重打撤销：
/// - 正常上屏：累计次数 +1，并记下「上下文 / 词 / 剩余字符数」；
/// - 退格把刚上屏的词整段删光后，重打同一上下文若换词，先撤销上一次累计次数再记新词；
/// - 若重打同一上下文仍是同一个词，不重复计数，保持一次学习；
/// - 私有输入（learning=false）完全不写，但已有学习读取与排序不受影响。
pub(super) fn learn_selected_candidate(engine: &mut Engine, context: &str, word: &str) {
    if !engine.learning || context.is_empty() || word.is_empty() {
        return;
    }
    let mut record_new = true;
    if let Some(last) = engine.recent_commits.pop_back() {
        if last.remaining_chars == 0 && last.context == context {
            if last.word == word {
                record_new = false;
            } else {
                let _ = undo_candidate_usage(engine, &last.context, &last.word);
            }
        }
    }
    if record_new {
        record_candidate_usage(engine, context, word);
    }
    engine.recent_commits.push_back(RecentCommit {
        context: context.to_owned(),
        word: word.to_owned(),
        remaining_chars: word.chars().count().max(1),
    });
    while engine.recent_commits.len() > 4 {
        engine.recent_commits.pop_front();
    }
}

/// noteBackspace()：通知引擎输入框里刚上屏的文字被退格删掉了一个字符。
/// 只影响「删光重打撤销」状态机，不直接改学习数据；组字中的退格由引擎自行处理，不走这里。
pub fn note_backspace() {
    ENGINE.with(|cell| {
        let mut borrow = cell.borrow_mut();
        let Some(engine) = borrow.as_mut() else {
            return;
        };
        if !engine.learning {
            return;
        }
        if let Some(last) = engine.recent_commits.back_mut() {
            if last.remaining_chars > 0 {
                last.remaining_chars -= 1;
            }
        }
    });
}

/// 测试/诊断用：读取某上下文下某词的累计选择次数（内存缓存，不访问磁盘）。
pub fn learned_usage_count(context: &str, word: &str) -> u32 {
    let normalized = normalize_usage_context(context);
    ENGINE.with(|cell| {
        cell.borrow()
            .as_ref()
            .and_then(|engine| engine.usage_cache.get(normalized.as_ref()))
            .and_then(|map| map.get(word).map(|e| e.count))
            .unwrap_or(0)
    })
}

/// 累计频率排序：静态定点对数先验 `weight / 1000` + 贝叶斯用户证据。
/// 有效次数按 30 天半衰期衰减；用户证据只影响同硬分层内的相对顺序，
/// 不跨精确/补全/纠错层。
pub(super) fn apply_usage_order(engine: &mut Engine) {
    let Engine {
        snapshot_buf,
        usage_any_learned,
        usage_cache,
        snapshot_weights,
        ..
    } = engine;
    apply_usage_order_to(
        snapshot_buf,
        *usage_any_learned,
        usage_cache,
        snapshot_weights,
    );
}

/// 可独立调用的累计频率排序（finalize 中在已上屏记忆提升后再次调用，防止最近一次选择
/// 盖过累计多次使用的偏好）。
pub(super) fn apply_usage_order_to(
    snap: &mut UiSnapshot,
    usage_any_learned: bool,
    usage_cache: &HashMap<String, HashMap<String, UsageEntry>>,
    snapshot_weights: &[(u64, i64)],
) {
    if !usage_any_learned {
        return;
    }
    let n = snap.candidates.len();
    // 正常输出受 MAX_CANDIDATES=40 约束；typed_history 可额外补 1 个 DYNAMIC 合成词，
    // 这里留出余量，避免 finalize 后二次排序越界。
    const USAGE_ORDER_BUF: usize = 64;
    if n < 2 || n > USAGE_ORDER_BUF || snap.prediction {
        return;
    }
    let context = normalize_usage_context(&snap.preedit);
    let context_key = context.as_ref();
    if context_key.is_empty() {
        return;
    }
    let Some(counts) = usage_cache.get(context_key) else {
        return;
    };
    if counts.is_empty() {
        return;
    }
    let mut order = [0usize; USAGE_ORDER_BUF];
    let mut used = [false; USAGE_ORDER_BUF];
    let mut weights = [0i64; USAGE_ORDER_BUF];
    let mut static_scores = [0.0f64; USAGE_ORDER_BUF];
    let mut user_scores = [0.0f64; USAGE_ORDER_BUF];
    let mut total_prior = 0.0f64;
    let mut any_used = false;
    let now = unix_now_secs();
    for i in 0..n {
        order[i] = i;
        let word = snap.candidates[i].as_str();
        let weight = lookup_snapshot_weight(snapshot_weights, word);
        weights[i] = weight;
        total_prior += crate::candidate_ranker::static_prior_mass(weight);
        if let Some(entry) = counts.get(word) {
            let eff = effective_usage_count(entry, now);
            if eff > 0.0 {
                used[i] = true;
                any_used = true;
            }
            static_scores[i] = crate::candidate_ranker::static_log_score(weight);
            // 先记下有效次数，待总先验质量算完后再归一化并计算贝叶斯证据增益。
            user_scores[i] = eff;
        } else {
            static_scores[i] = crate::candidate_ranker::static_log_score(weight);
            user_scores[i] = 0.0;
        }
    }
    if !any_used || total_prior <= 0.0 {
        return;
    }
    for i in 0..n {
        let prior = (crate::candidate_ranker::static_prior_mass(weights[i]) / total_prior)
            .clamp(1e-12, 1.0 - 1e-12);
        let eff = user_scores[i];
        user_scores[i] = crate::candidate_ranker::usage_rank_score(weights[i], prior, eff);
    }
    let sources = &snap.sources;
    // 冒泡上浮：只移动使用过的候选，且仅当同层内其融合分严格高于前序候选。
    for i in 1..n {
        let mut j = i;
        while j > 0 {
            let left = order[j - 1];
            let right = order[j];
            if !used[right] {
                break;
            }
            if candidate_layer(sources.get(left).copied().unwrap_or(CAND_SOURCE_EXACT))
                != candidate_layer(sources.get(right).copied().unwrap_or(CAND_SOURCE_EXACT))
            {
                break;
            }
            let left_score = if used[left] { user_scores[left] } else { static_scores[left] };
            if user_scores[right] > left_score + 1e-9 {
                order.swap(j - 1, j);
                j -= 1;
            } else {
                break;
            }
        }
    }
    let mut dest = [0usize; USAGE_ORDER_BUF];
    for (new_pos, &old_idx) in order[..n].iter().enumerate() {
        dest[old_idx] = new_pos;
    }
    if (0..n).all(|i| dest[i] == i) {
        return;
    }
    apply_permutation(&mut snap.candidates[..n], &dest[..n]);
    apply_permutation(&mut snap.sources[..n], &dest[..n]);
}

/// 按 `dest[旧下标] = 新下标` 原地重排（不分配，`String` 通过 `mem::take/swap` 搬移保持原有堆缓冲）。
pub(super) fn apply_permutation<T: Default>(arr: &mut [T], dest: &[usize]) {
    let n = dest.len();
    let mut visited = [false; CANDIDATE_POOL_LIMIT];
    for start in 0..n {
        if dest[start] == start || visited[start] {
            continue;
        }
        let mut pos = start;
        let mut carry = std::mem::take(&mut arr[pos]);
        loop {
            visited[pos] = true;
            let next = dest[pos];
            std::mem::swap(&mut carry, &mut arr[next]);
            pos = next;
            if pos == start {
                break;
            }
        }
    }
}



#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn usage_writer_queue_is_bounded_and_flushes() {
        assert!(USAGE_WRITE_QUEUE_CAPACITY > 0 && USAGE_WRITE_QUEUE_CAPACITY <= 4096);
        let path = std::env::temp_dir().join(format!("milanime-usage-{}.db", std::process::id()));
        let _ = std::fs::remove_file(&path);
        {
            let conn = Connection::open(&path).unwrap();
            assert!(ensure_usage_table(&conn));
        }
        {
            let writer = UsageWriter::spawn(path.clone()).expect("writer spawn");
            writer.send(UsageWrite::Upsert {
                context: "nihao".to_owned(),
                word: "你好".to_owned(),
                count: 3,
                updated_at: 1,
            });
            writer.send(UsageWrite::Upsert {
                context: "nihao".to_owned(),
                word: "拟好".to_owned(),
                count: 1,
                updated_at: 2,
            });
            // drop 时发送 Shutdown 并 join，批量落盘
        }
        let conn = Connection::open(&path).unwrap();
        let count: i64 = conn
            .query_row(
                "SELECT use_count FROM candidate_usage_counts WHERE context='nihao' AND word='你好'",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(count, 3);
        drop(conn);
        for suffix in ["", "-wal", "-shm"] {
            let _ = std::fs::remove_file(format!("{}{}", path.to_string_lossy(), suffix));
        }
    }

    #[test]
    fn usage_cache_trim_keeps_highest_counts_and_bounds_entries_contexts() {
        let mut cache: HashMap<String, HashMap<String, UsageEntry>> = HashMap::new();
        for c in 0..10 {
            let mut words = HashMap::new();
            for w in 0..5 {
                words.insert(
                    format!("w{c}-{w}"),
                    UsageEntry {
                        count: (c * 5 + w + 1) as u32,
                        updated_at: 1,
                    },
                );
            }
            cache.insert(format!("ctx{c}"), words);
        }
        let kept = trim_usage_cache(&mut cache, 24, 4);
        assert!(kept <= 24, "entries bounded: {kept}");
        assert!(cache.len() <= 4, "contexts bounded: {}", cache.len());
        // 最高频词条必须保留，且不存在空上下文。
        assert!(cache.get("ctx9").is_some_and(|m| m.contains_key("w9-4")));
        assert!(cache.values().all(|m| !m.is_empty()));
        assert_eq!(cache.values().map(HashMap::len).sum::<usize>(), kept);
    }

    #[test]
    fn usage_cache_load_is_limited_to_highest_counts() {
        let path = std::env::temp_dir().join(format!("milanime-usage-load-{}.db", std::process::id()));
        let _ = std::fs::remove_file(&path);
        {
            let conn = Connection::open(&path).unwrap();
            assert!(ensure_usage_table(&conn));
            for c in 0..4 {
                for w in 0..5 {
                    conn.execute(
                        "INSERT INTO candidate_usage_counts(context, word, use_count, updated_at) VALUES (?1, ?2, ?3, ?4)",
                        rusqlite::params![format!("ctx{c}"), format!("w{w}"), (c * 5 + w + 1) as i64, 1i64],
                    ).unwrap();
                }
            }
        }
        let (cache, any) = load_usage_cache_limited(&path, 6, 2);
        assert!(any);
        let total: usize = cache.values().map(HashMap::len).sum();
        assert!(total <= 6, "loaded entries bounded: {total}");
        assert!(cache.len() <= 2, "loaded contexts bounded: {}", cache.len());
        assert!(cache.contains_key("ctx3"), "highest-count context retained");
        assert!(cache["ctx3"].values().all(|e| e.count >= 16));
        for suffix in ["", "-wal", "-shm"] {
            let _ = std::fs::remove_file(format!("{}{}", path.to_string_lossy(), suffix));
        }
    }

    #[test]
    fn usage_cache_load_migrates_old_table_to_use_count_index() {
        let path = std::env::temp_dir().join(format!("milanime-usage-index-{}.db", std::process::id()));
        let _ = std::fs::remove_file(&path);
        {
            // 模拟 v0.9.230 旧库：只有 context 索引，没有 use_count 部分索引。
            let conn = Connection::open(&path).unwrap();
            conn.execute_batch(
                "CREATE TABLE candidate_usage_counts (\n\
                     context TEXT NOT NULL, word TEXT NOT NULL,\n\
                     use_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL DEFAULT 0,\n\
                     PRIMARY KEY (context, word));\n\
                 CREATE INDEX idx_candidate_usage_counts_context ON candidate_usage_counts(context);",
            ).unwrap();
            for i in 1..=20i64 {
                conn.execute(
                    "INSERT INTO candidate_usage_counts(context, word, use_count, updated_at) VALUES (?1, ?2, ?3, ?4)",
                    rusqlite::params![format!("ctx{}", i % 4), format!("w{i}"), i * 10, i],
                ).unwrap();
            }
        }
        let (cache, any) = load_usage_cache_limited(&path, 5, 4);
        assert!(any);
        assert_eq!(cache.values().map(HashMap::len).sum::<usize>(), 5, "只载入最高次数热集");
        let conn = Connection::open(&path).unwrap();
        let has_index: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name='idx_candidate_usage_counts_use'",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(has_index, 1, "旧库启动载入时必须自动补建 use_count 索引");
        drop(conn);
        for suffix in ["", "-wal", "-shm"] {
            let _ = std::fs::remove_file(format!("{}{}", path.to_string_lossy(), suffix));
        }
    }

    #[test]
    fn effective_usage_count_halves_every_thirty_days_and_keeps_legacy_rows() {
        let base = 1_000_000i64;
        let entry = UsageEntry { count: 4, updated_at: base };
        assert!((effective_usage_count(&entry, base) - 4.0).abs() < 1e-9);
        assert!((effective_usage_count(&entry, base + 30 * 86_400) - 2.0).abs() < 1e-9);
        assert!((effective_usage_count(&entry, base + 60 * 86_400) - 1.0).abs() < 1e-9);
        // 旧版本没有写入 updated_at 时按刚更新处理，避免升级后历史学习瞬间失效。
        let legacy = UsageEntry { count: 3, updated_at: 0 };
        assert!((effective_usage_count(&legacy, base + 365 * 86_400) - 3.0).abs() < 1e-9);
        // 时钟回拨不得放大有效次数。
        assert!((effective_usage_count(&entry, base - 100) - 4.0).abs() < 1e-9);
    }
}
