use std::collections::BTreeMap;
use std::path::{Path, PathBuf};

use msime_engine::test_support::{
    canonical_syllable, pinyin_index, PinyinIndex, PrefixIndex, QjIndex, QjPattern,
};

fn real_dict_dir() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("..")
        .join("app/src/main/assets/dict")
}

fn push_u16(out: &mut Vec<u8>, value: usize) {
    out.extend_from_slice(&(u16::try_from(value).unwrap()).to_le_bytes());
}

fn push_u32(out: &mut Vec<u8>, value: usize) {
    out.extend_from_slice(&(u32::try_from(value).unwrap()).to_le_bytes());
}

/// 写出与 `tools/build_qj_index.py` 相同布局的最小 `.qj` Dictionary v1。
fn write_qj(directory: &Path, rows: &[(&str, &str, &str, i64)]) -> PathBuf {
    #[derive(Default)]
    struct KeyGroup {
        slots: Vec<(String, i64)>,
    }
    let mut grouped: BTreeMap<String, KeyGroup> = BTreeMap::new();
    for (_, key, value, weight) in rows {
        grouped
            .entry(key.replace('\'', " "))
            .or_default()
            .slots
            .push(((*value).to_owned(), *weight));
    }
    let mut text = Vec::new();
    let mut keys = Vec::new();
    let mut indx = Vec::new();
    let mut slot = Vec::new();
    let mut first_slot = 0usize;
    for (key, mut group) in grouped {
        group.slots.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
        let key_start = keys.len();
        keys.extend_from_slice(key.as_bytes());
        for (value, weight) in &group.slots {
            let text_start = text.len();
            text.extend_from_slice(value.as_bytes());
            push_u32(&mut slot, text_start);
            push_u32(&mut slot, *weight as usize);
            push_u16(&mut slot, value.len());
            push_u16(&mut slot, 0);
        }
        push_u32(&mut indx, key_start);
        push_u32(&mut indx, first_slot);
        push_u32(&mut indx, group.slots.len());
        push_u16(&mut indx, key.len());
        push_u16(&mut indx, 0);
        first_slot += group.slots.len();
    }
    let meta = format!(
        "name = \"fixture\"\nlicense = \"test\"\nentries = {first_slot}\nweight_encoding = \"log1p_milli_v1\"\nweight_scale = \"1000\"\n"
    );
    let sections: [([u8; 4], &[u8]); 5] = [
        (*b"META", meta.as_bytes()),
        (*b"TEXT", &text),
        (*b"KEYS", &keys),
        (*b"INDX", &indx),
        (*b"SLOT", &slot),
    ];
    let mut table = Vec::new();
    let mut body = Vec::new();
    let mut offset = 32 + sections.len() * 24;
    for (tag, payload) in sections {
        while offset % 8 != 0 {
            body.push(0);
            offset += 1;
        }
        table.extend_from_slice(&tag);
        table.extend_from_slice(&0u32.to_le_bytes());
        table.extend_from_slice(&(offset as u64).to_le_bytes());
        table.extend_from_slice(&(payload.len() as u64).to_le_bytes());
        body.extend_from_slice(payload);
        offset += payload.len();
    }
    let mut bytes = Vec::new();
    bytes.extend_from_slice(b"QINGJIAN");
    bytes.extend_from_slice(&1u16.to_le_bytes());
    bytes.extend_from_slice(&1u16.to_le_bytes());
    bytes.extend_from_slice(&(sections.len() as u32).to_le_bytes());
    let mut reserved = [0u8; 16];
    reserved[0] = 0x01; // log1p_milli_v1
    bytes.extend_from_slice(&reserved);
    bytes.extend_from_slice(&table);
    bytes.extend_from_slice(&body);
    let path = directory.join("msime-pinyin.qj");
    std::fs::write(&path, bytes).unwrap();
    path
}

fn fixture_rows() -> Vec<(&'static str, &'static str, &'static str, i64)> {
    vec![
        ("tbl_1_z", "zi", "字", 50),
        ("tbl_1_z", "zi", "自", 40),
        ("tbl_1_z", "zhi", "只", 45),
        ("tbl_1_s", "shi", "是", 80),
        ("tbl_1_s", "si", "四", 65),
        ("tbl_1_n", "ni", "你", 90),
        ("tbl_2_n", "ni'hao", "你好", 70),
        ("tbl_2_n", "ni'hao", "拟好", 10),
        ("tbl_2_z", "zi'hao", "字号", 30),
        ("tbl_2_z", "zhi'hao", "只好", 60),
        ("tbl_3_z", "zhi'hao'ma", "只好吗", 5),
        ("tbl_2_w", "wo'men", "我们", 100),
    ]
}

#[test]
fn qj_matches_idxm_on_synthetic_fixture_and_falls_back_to_idxm() {
    let directory = tempfile::tempdir().unwrap();
    let rows = fixture_rows();
    let idx_path = pinyin_index(directory.path(), &rows);
    write_qj(directory.path(), &rows);
    let idx = PrefixIndex::load(&idx_path).expect("load IDXM fixture");
    let qj = QjIndex::load(&directory.path().join("msime-pinyin.qj")).expect("load .qj fixture");

    for key in ["zhong'guo", "ni'hao", "shi", "si", "zi", "zhi", "wo'men"] {
        assert_eq!(qj.exact(key), idx.exact(key), "exact mismatch for {key}");
        assert_eq!(qj.find_weight(key, "不存在的词"), idx.find_weight(key, "不存在的词"));
    }
    for key in ["ni'hao", "zi'hao", "zhi'hao"] {
        let value = idx.exact(key).first().map(|row| row.value.clone()).unwrap();
        assert_eq!(qj.find_weight(key, &value), idx.find_weight(key, &value));
    }
    for code in ["zg", "zh", "nh", "wm", "s", "n", "zi"] {
        assert_eq!(qj.jp_exact(code), idx.jp_exact(code), "jp mismatch for {code}");
    }
    for (prefix, syllables, limit) in [
        ("ni'h", 2, 20),
        ("zhi'h", 2, 20),
        ("zhi'hao'", 3, 10),
        ("no'", 1, 10),
        ("ni'hao'", 12, 10),
    ] {
        assert_eq!(
            qj.key_prefix_in_syllables(prefix, syllables, limit),
            idx.key_prefix_in_syllables(prefix, syllables, limit),
            "syllable prefix mismatch for {prefix}/{syllables}"
        );
    }
    for (prefix, limit) in [("n", 20), ("z", 20), ("zh", 20), ("s", 20)] {
        assert_eq!(
            qj.initial_prefix(prefix, limit),
            idx.initial_prefix(prefix, limit),
            "initial prefix mismatch for {prefix}"
        );
    }
    for (prefix, limit) in [("ni'h", 20), ("zhi", 20), ("wo", 20)] {
        assert_eq!(
            qj.key_prefix(prefix, limit),
            idx.key_prefix(prefix, limit),
            "key prefix mismatch for {prefix}"
        );
    }
    assert!(qj.contains_single_char("你"));
    assert!(qj.contains_single_char("字"));
    assert!(!qj.contains_single_char("好"));
    assert!(!qj.contains_single_char(""));
    assert!(!qj.contains_single_char("不存在"));
    assert_eq!(qj.contains_single_char("字"), idx.contains_single_char("字"));

    // PinyinIndex::load 优先 .qj；只有 IDXM 的目录回退旧后端。
    match PinyinIndex::load(&directory.path().join("msime-pinyin.db")).expect("preferred backend") {
        PinyinIndex::Qj(_) => {}
        PinyinIndex::Idxm(_) => panic!("同目录有 .qj 时必须优先加载青简后端"),
    }
    std::fs::remove_file(directory.path().join("msime-pinyin.qj")).unwrap();
    match PinyinIndex::load(&directory.path().join("msime-pinyin.db")).expect("fallback backend") {
        PinyinIndex::Idxm(_) => {}
        PinyinIndex::Qj(_) => panic!("缺 .qj 时应回退 IDXM"),
    }
    assert!(PinyinIndex::load(&std::env::temp_dir().join("milanime-no-such-dict-xyz.db")).is_none());
}

#[test]
fn qj_pattern_alt_supports_fuzzy_multi_spelling_parallel_lookup() {
    let directory = tempfile::tempdir().unwrap();
    let rows = fixture_rows();
    write_qj(directory.path(), &rows);
    let qj = QjIndex::load(&directory.path().join("msime-pinyin.qj")).expect("load .qj fixture");

    // 平舌/翘舌模糊：同一位置给 zi / zhi 两种完整写法，两路并行收窄。
    let positions = vec![
        vec![QjPattern::complete("zi"), QjPattern::complete("zhi")],
        vec![QjPattern::complete("hao")],
    ];
    let got = qj.lookup_pattern_alt(&positions, true);
    let got_simple: Vec<(&str, u32, &str)> = got
        .iter()
        .map(|m| (m.pinyin, m.frequency, m.text))
        .collect();
    assert_eq!(
        got_simple,
        vec![("zi hao", 30, "字号"), ("zhi hao", 60, "只好")]
    );
    // 非 exact_only 会带出以该完整键开头的更长词组，并标记 exact=false。
    let longer = qj.lookup_pattern_alt(&positions, false);
    assert!(longer.iter().any(|m| m.pinyin == "zhi hao ma" && !m.exact));
    assert!(longer.iter().any(|m| m.pinyin == "zhi hao" && m.exact));

    // 简拼/未打完音节的前缀模式：只匹配到音节前缀，不跨音节乱配。
    let prefix_positions = vec![
        vec![QjPattern::prefix("z")],
        vec![QjPattern::prefix("h")],
    ];
    let matches = qj.lookup_pattern_alt(&prefix_positions, true);
    let mut got_jp: Vec<(&str, &str)> = matches.iter().map(|m| (m.pinyin, m.text)).collect();
    got_jp.sort();
    assert_eq!(
        got_jp,
        vec![("zhi hao", "只好"), ("zi hao", "字号")]
    );

    // 多写法完整路径（模糊音笛卡尔积）走一次并行查询；非笛卡尔积回退旧路径。
    let paths = vec![
        vec!["zi".to_owned(), "hao".to_owned()],
        vec!["zhi".to_owned(), "hao".to_owned()],
    ];
    let rows = qj.lookup_exact_paths(&paths, 10).expect("cartesian paths use parallel lookup");
    let got_paths: Vec<(&str, &str)> = rows.iter().map(|r| (r.key.as_str(), r.value.as_str())).collect();
    assert_eq!(got_paths, vec![("zhi'hao", "只好"), ("zi'hao", "字号")]);

    let sparse = vec![
        vec!["zi".to_owned(), "hao".to_owned()],
        vec!["zhi".to_owned(), "hao".to_owned()],
        vec!["zhi".to_owned(), "ma".to_owned()],
    ];
    let sparse_rows = qj.lookup_exact_paths(&sparse, 10).expect("sparse paths use linear exact lookup");
    let sparse_keys: Vec<(&str, &str)> = sparse_rows
        .iter()
        .map(|r| (r.key.as_str(), r.value.as_str()))
        .collect();
    assert!(sparse_keys.contains(&("zi'hao", "字号")));
    assert!(sparse_keys.contains(&("zhi'hao", "只好")));
    assert!(sparse_keys.contains(&("zhi'ma", "芝麻")) || sparse_rows.len() >= 2);
    let normalize_needed = vec![vec!["lue".to_owned()]];
    assert!(qj.lookup_exact_paths(&normalize_needed, 10).is_none());
}

#[test]
fn real_qj_asset_loads_and_serves_core_queries() {
    let dir = real_dict_dir();
    let qj = QjIndex::load(&dir.join("msime-pinyin.qj")).expect("load shipped .qj asset");
    // 不硬编码具体计数：随包资产由 scripts/update_upstream_lexicon.py 与清单校验门禁守护，
    // 这里只守住真实词库的规模下界与结构不变量，避免每次换词库都手工改测试。
    assert!(qj.key_count() > 300_000, "keys={}", qj.key_count());
    assert!(qj.slot_count() > 400_000, "slots={}", qj.slot_count());
    assert!(qj.slot_count() >= qj.key_count());

    let zh = qj.exact("zhong'guo");
    assert!(!zh.is_empty());
    assert!(zh.iter().any(|row| row.value == "中国"));
    assert_eq!(zh, qj.exact("zhong'guo"), "查询必须可复现");

    let nh = qj.exact("ni'hao");
    assert!(!nh.is_empty());
    assert!(nh.iter().any(|row| row.value == "你好"));

    let jp = qj.jp_exact("zg");
    assert!(jp.iter().any(|row| row.value == "中国"));
    let prefix = qj.key_prefix_in_syllables("zhong'g", 2, 20);
    assert!(!prefix.is_empty());
    assert!(prefix.iter().all(|row| row.key.matches('\'').count() == 1 && row.key.starts_with("zhong'g")));
    let initials = qj.initial_prefix("n", 40);
    assert!(!initials.is_empty());
    assert!(initials.iter().all(|row| !row.key.contains('\'')));
    assert_eq!(qj.precomputed_jp_len(), Some(qj.key_count()), "随包 .qj 应带离线 JPIX 简拼排序段");
    assert_eq!(qj.precomputed_norm_len(), Some(qj.key_count()), "随包 .qj 应带离线 NSIX 归一排序段");
    assert!(qj.contains_single_char("你"));
    assert!(qj.contains_single_char("好"));
    assert!(!qj.contains_single_char(""));
    assert!(!qj.contains_single_char("你好"));
    assert!(qj.find_weight("ni'hao", "你好").is_some());

    // 发布资产由 PinyinIndex 优先选中青简后端。
    match PinyinIndex::load(&dir.join("msime-pinyin.db")).expect("load shipped backend") {
        PinyinIndex::Qj(_) => {}
        PinyinIndex::Idxm(_) => panic!("发布资产应加载 .qj 后端"),
    }

    // 模糊并行查询在真实词库上也命中。
    let matches = qj.lookup_pattern_alt(
        &[
            vec![QjPattern::complete("zi"), QjPattern::complete("zhi")],
            vec![QjPattern::complete("hao")],
        ],
        true,
    );
    assert!(!matches.is_empty());
    let mut spellings: Vec<&str> = matches.iter().map(|m| m.pinyin).collect();
    spellings.sort();
    spellings.dedup();
    assert_eq!(spellings, vec!["zhi hao", "zi hao"]);
}

#[test]
fn canonical_syllable_matches_qingjian_keyboard_normalization() {
    for (input, expected) in [
        ("lue", "lve"),
        ("nue", "nve"),
        ("jv", "ju"),
        ("qv", "qu"),
        ("xv", "xu"),
        ("yv", "yu"),
        ("jve", "jue"),
        ("qvan", "quan"),
        ("xvn", "xun"),
        ("yvan", "yuan"),
        ("zhong", "zhong"),
    ] {
        assert_eq!(canonical_syllable(input), expected);
    }
}