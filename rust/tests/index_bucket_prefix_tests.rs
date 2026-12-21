use msime_engine::test_support::{
    pinyin_db, pinyin_index, PinyinRow, TestPinyinDatabase,
};

fn segments(parts: &[&str]) -> Vec<String> {
    parts.iter().map(|part| (*part).to_owned()).collect()
}

fn open_both(
    rows: &[PinyinRow<'_>],
) -> (
    tempfile::TempDir,
    tempfile::TempDir,
    TestPinyinDatabase,
    TestPinyinDatabase,
) {
    let sql_dir = tempfile::tempdir().unwrap();
    let sql_path = pinyin_db(sql_dir.path(), rows);
    let sql = TestPinyinDatabase::open(&sql_path);

    let idx_dir = tempfile::tempdir().unwrap();
    let idx_path = pinyin_db(idx_dir.path(), rows);
    pinyin_index(idx_dir.path(), rows);
    let idx = TestPinyinDatabase::open(&idx_path);
    (sql_dir, idx_dir, sql, idx)
}

#[test]
fn waib_prefix_matches_sqlite_and_excludes_longer_phrases() {
    let rows = [
        ("tbl_2_w", "wai'bu", "外部", 50),
        ("tbl_2_w", "wai'bao", "外包", 40),
        ("tbl_2_w", "wai'jing", "外经", 30),
        ("tbl_4_w", "wai'bu'gong'si", "外包公司", 900),
        ("tbl_4_w", "wai'bu'huan'jing", "外部环境", 890),
    ];
    let (_sql_dir, _idx_dir, sql, idx) = open_both(&rows);
    let input = segments(&["wai", "b"]);

    let sql_rows = sql.query_single_cut_keyed(&input, 10);
    let idx_rows = idx.query_single_cut_keyed(&input, 10);

    assert_eq!(idx_rows, sql_rows);
    assert_eq!(
        idx_rows
            .iter()
            .map(|row| row.value.as_str())
            .collect::<Vec<_>>(),
        ["外部", "外包"]
    );
    assert!(idx_rows.iter().all(|row| row.value.chars().count() == 2));
    assert!(!idx_rows
        .iter()
        .any(|row| row.value == "外包公司" || row.value == "外部环境"));
    assert!(idx_rows.windows(2).all(|pair| pair[0].weight >= pair[1].weight));
}

#[test]
fn waijb_literal_word_matches_sqlite_reference() {
    let rows = [
        ("tbl_2_w", "wai'bu", "外部", 50),
        ("tbl_3_w", "wai'j'b", "外交部", 45),
    ];
    let (_sql_dir, _idx_dir, sql, idx) = open_both(&rows);
    let input = segments(&["wai", "j", "b"]);

    let sql_rows = sql.query_single_cut_keyed(&input, 2);
    let idx_rows = idx.query_single_cut_keyed(&input, 2);

    assert_eq!(idx_rows, sql_rows);
    assert!(idx_rows.iter().any(|row| row.value == "外交部"));
}

#[test]
fn dual_backend_longer_phrases_and_flat_exact_stay_consistent() {
    let rows = [
        ("tbl_2_p", "ping'guo", "苹果", 10),
        ("tbl_3_p", "ping'guo'ji", "苹果机", 9),
        ("tbl_4_p", "ping'guo'ji'qi", "苹果机气", 8),
        ("tbl_5_p", "ping'guo'ji'qi'ta", "苹果机气他", 100),
    ];
    let (_sql_dir, _idx_dir, sql, idx) = open_both(&rows);
    let input = segments(&["ping", "guo"]);

    let sql_longer = sql.query_longer_phrases(&input, 2, 10);
    let idx_longer = idx.query_longer_phrases(&input, 2, 10);
    assert_eq!(idx_longer, sql_longer);
    assert_eq!(
        idx_longer
            .iter()
            .map(|row| row.value.as_str())
            .collect::<Vec<_>>(),
        ["苹果机", "苹果机气"]
    );

    let segmentations = vec![input];
    let sql_flat = sql.query_exact_segmentations_keyed_flat(&segmentations, 10);
    let idx_flat = idx.query_exact_segmentations_keyed_flat(&segmentations, 10);
    assert_eq!(idx_flat, sql_flat);
}

#[test]
fn index_mixed_filter_sorts_all_matches_by_weight_before_limit() {
    let rows = [
        ("tbl_2_n", "na'hao", "拿好", 100),
        ("tbl_2_n", "ne'hao", "哪好", 200),
        ("tbl_2_n", "ni'hao", "你好", 900),
        ("tbl_2_n", "nu'hao", "怒好", 800),
        ("tbl_2_n", "na'hai", "拿还", 999),
    ];
    let (_sql_dir, _idx_dir, sql, idx) = open_both(&rows);
    let input = segments(&["n", "hao"]);

    let sql_rows = sql.query_single_cut_keyed(&input, 2);
    let idx_rows = idx.query_single_cut_keyed(&input, 2);
    assert_eq!(idx_rows, sql_rows);
    assert_eq!(
        idx_rows
            .iter()
            .map(|row| (row.value.as_str(), row.weight))
            .collect::<Vec<_>>(),
        [("你好", 900), ("怒好", 800)]
    );

    let top_one = idx.query_single_cut_keyed(&input, 1);
    assert_eq!(
        top_one
            .iter()
            .map(|row| row.value.as_str())
            .collect::<Vec<_>>(),
        ["你好"]
    );

    let all_rows = idx.query_single_cut_keyed(&input, 10);
    assert_eq!(
        all_rows
            .iter()
            .map(|row| row.value.as_str())
            .collect::<Vec<_>>(),
        ["你好", "怒好", "哪好", "拿好"]
    );
    assert!(!all_rows.iter().any(|row| row.value == "拿还"));
    assert_eq!(all_rows, sql.query_single_cut_keyed(&input, 10));
}

#[test]
fn dual_backend_range_prefix_tie_break_matches_at_limit_boundary() {
    let rows = [
        ("tbl_1_f", "fa", "筏", 100),
        ("tbl_1_f", "fa", "發", 100),
    ];
    let (_sql_dir, _idx_dir, sql, idx) = open_both(&rows);
    let input = segments(&["f"]);

    let sql_rows = sql.query_single_cut_keyed(&input, 1);
    let idx_rows = idx.query_single_cut_keyed(&input, 1);

    assert_eq!(sql_rows.len(), 1);
    assert_eq!(idx_rows, sql_rows);
    assert_eq!(idx_rows[0].value, "發");
}
#[test]
fn dual_backend_jianpin_tie_break_matches_at_limit_boundary() {
    let rows = [
        ("tbl_2_z", "zhi'xing", "执刑", 221),
        ("tbl_2_z", "zhi'xin", "志新", 221),
    ];
    let (_sql_dir, _idx_dir, sql, idx) = open_both(&rows);

    let sql_rows = sql.query_jianpin_code_sorted("zx", 1);
    let idx_rows = idx.query_jianpin_code_sorted("zx", 1);

    assert_eq!(sql_rows.len(), 1);
    assert_eq!(idx_rows, sql_rows);
    assert_eq!(idx_rows[0].value, "志新");
}
