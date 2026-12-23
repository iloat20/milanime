//! 学习库容量控制：超过 20 万条或 20MB 时按低价值优先淘汰，保留用户手动词条与删除墓碑。


use std::path::Path;
use std::time::Duration;

use rusqlite::{Connection, TransactionBehavior};

/// 学习库容量上限（P1 D8）：总行数与磁盘占用双阈值，超过后在键盘隐藏时低优先级清理。
pub(crate) const LEARNING_MAX_RECORDS: i64 = 200_000;
pub(crate) const LEARNING_MAX_BYTES: u64 = 20 * 1024 * 1024;

/// 清理顺序：先删低价值、可再学习的记录，用户手动词条与置顶词条始终保留。
const LEARNING_EVICTION: &[(&str, &str)] = &[
    ("candidate_usage_counts", "ORDER BY use_count ASC, updated_at ASC"),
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
pub(crate) fn prune_learning_db(path: &Path) -> rusqlite::Result<i64> {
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


#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn prune_learning_db_enforces_cap_and_keeps_user_words() {
        let path = std::env::temp_dir().join(format!("milanime-prune-{}.db", std::process::id()));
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
}
