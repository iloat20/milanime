use msime_engine::format::MAXIMUM_NUMBERED_SYLLABLES;
use msime_engine::test_support::{pinyin_index, DictRow, PrefixIndex};

fn values(rows: &[DictRow]) -> Vec<&str> {
    rows.iter().map(|row| row.value.as_str()).collect()
}

#[test]
fn key_prefix_in_syllables_filters_cross_syllable_rows() {
    let directory = tempfile::tempdir().unwrap();
    let rows = [
        ("tbl_2_w", "wai'bu", "外部", 10),
        ("tbl_2_w", "wai'bao", "外包", 9),
        ("tbl_4_w", "wai'bu'gong'si", "外包公司", 100),
        ("tbl_4_w", "wai'bu'huan'jing", "外部环境", 90),
        ("tbl_2_w", "wai'jing", "外经", 20),
        ("tbl_1_w", "wai", "外", 50),
    ];
    let path = pinyin_index(directory.path(), &rows);
    let index = PrefixIndex::load(&path).unwrap();

    let found = index.key_prefix_in_syllables("wai'b", 2, 10);
    assert_eq!(values(&found), ["外部", "外包"]);
    assert_eq!(
        found.iter().map(|row| row.weight).collect::<Vec<_>>(),
        [10, 9]
    );
    assert!(found.iter().all(|row| row.key.matches('\'').count() == 1));
}

#[test]
fn key_prefix_in_syllables_overflow_bucket_matches_eight_or_more() {
    let directory = tempfile::tempdir().unwrap();
    let prefix = "a'a'a'a'a'a'a";
    let rows = [
        ("tbl_7_a", prefix, "七", 10),
        ("tbl_8_a", "a'a'a'a'a'a'a'a", "八", 30),
        ("tbl_9_a", "a'a'a'a'a'a'a'a'a", "九", 20),
    ];
    let path = pinyin_index(directory.path(), &rows);
    let index = PrefixIndex::load(&path).unwrap();

    let seven = index.key_prefix_in_syllables(prefix, MAXIMUM_NUMBERED_SYLLABLES, 10);
    assert_eq!(values(&seven), ["七"]);
    let overflow = index.key_prefix_in_syllables(prefix, MAXIMUM_NUMBERED_SYLLABLES + 1, 10);
    assert_eq!(values(&overflow), ["八", "九"]);
    assert!(overflow.iter().all(|row| row.key.matches('\'').count() + 1 >= 8));
}

#[test]
fn key_prefix_in_syllables_returns_top_k_from_dense_prefix() {
    let directory = tempfile::tempdir().unwrap();
    let rows: Vec<(String, String, i64)> = (0..200)
        .map(|index| {
            let weight = if index == 7 {
                1_000
            } else if index == 3 {
                1_000
            } else if index == 150 {
                900
            } else if index == 20 {
                800
            } else if index == 100 {
                700
            } else {
                (index % 50) as i64
            };
            (format!("wai'a{index:03}"), format!("词{index}"), weight)
        })
        .collect();
    let borrowed: Vec<_> = rows
        .iter()
        .map(|(key, value, weight)| ("tbl_2_w", key.as_str(), value.as_str(), *weight))
        .collect();
    let path = pinyin_index(directory.path(), &borrowed);
    let index = PrefixIndex::load(&path).unwrap();

    let top = index.key_prefix_in_syllables("wai'a", 2, 5);
    assert_eq!(values(&top), ["词3", "词7", "词150", "词20", "词100"]);
    assert_eq!(
        top.iter().map(|row| row.weight).collect::<Vec<_>>(),
        [1_000, 1_000, 900, 800, 700]
    );
    assert!(index.key_prefix_in_syllables("wai'a", 2, 0).is_empty());
}

#[test]
fn legacy_prefix_apis_stay_unchanged() {
    let directory = tempfile::tempdir().unwrap();
    let rows = [
        ("tbl_2_w", "wai'bu", "外部", 10),
        ("tbl_2_w", "wai'bao", "外包", 9),
        ("tbl_4_w", "wai'bu'gong'si", "外包公司", 100),
        ("tbl_4_w", "wai'bu'huan'jing", "外部环境", 90),
        ("tbl_2_w", "wai'jing", "外经", 20),
        ("tbl_1_w", "wai", "外", 50),
    ];
    let path = pinyin_index(directory.path(), &rows);
    let index = PrefixIndex::load(&path).unwrap();

    let prefix = index.key_prefix("wai'", 100);
    assert!(prefix.iter().any(|row| row.value == "外包公司"));
    assert!(prefix.iter().any(|row| row.value == "外部环境"));
    let initials = index.initial_prefix("wai", 100);
    assert_eq!(values(&initials), ["外"]);
    assert!(initials.iter().all(|row| !row.key.contains('\'')));
}