use msime_engine::test_support::lead_literal_mixed_abbreviation_words;
use msime_engine::{CandidateSource, WordItem};

fn words(rows: &[WordItem]) -> Vec<&str> {
    rows.iter().map(|item| item.word.as_str()).collect()
}

fn item(pinyin: &str, word: &str, weight: i64, canonical: &str) -> WordItem {
    WordItem::new(
        pinyin,
        word,
        weight,
        CandidateSource::Database,
        canonical,
    )
}

#[test]
fn mixed_literal_phrase_leads_and_keeps_original_lead_second() {
    let mut rows = vec![
        item("leng'men", "冷门", 900, "leng'men"),
        item("leng'mian", "冷面", 800, "leng'mian"),
        item("ren'm'b", "人民币", 700, "ren'min'bi"),
        item("ren'm'b", "人民报", 600, "ren'min'bao"),
        item("ren'bu'zhu", "忍不住", 500, "ren'bu'zhu"),
    ];

    lead_literal_mixed_abbreviation_words(&mut rows, "renmb", 3);
    assert_eq!(
        words(&rows),
        ["人民币", "冷门", "人民报", "冷面", "忍不住"]
    );
}

#[test]
fn mixed_literal_guard_is_idempotent_and_skips_other_shapes() {
    let mut rows = vec![
        item("leng'men", "冷门", 900, "leng'men"),
        item("leng'mian", "冷面", 800, "leng'mian"),
        item("ren'm'b", "人民币", 700, "ren'min'bi"),
        item("ren'm'b", "人民报", 600, "ren'min'bao"),
    ];
    lead_literal_mixed_abbreviation_words(&mut rows, "renmb", 3);
    let once = words(&rows).into_iter().map(str::to_owned).collect::<Vec<_>>();
    lead_literal_mixed_abbreviation_words(&mut rows, "renmb", 3);
    assert_eq!(words(&rows), once.iter().map(String::as_str).collect::<Vec<_>>());
    assert_eq!(once, ["人民币", "冷门", "人民报", "冷面"]);

    // 全辅音输入不归本 helper 处理。
    let mut consonants = vec![
        item("w'j'b", "无", 900, "wu"),
        item("w'j'b", "外交部", 500, "wai'jiao'bu"),
    ];
    let original = words(&consonants).into_iter().map(str::to_owned).collect::<Vec<_>>();
    lead_literal_mixed_abbreviation_words(&mut consonants, "wjb", 3);
    assert_eq!(words(&consonants), original);

    // 首位已经是字面词时不移动。
    let mut already_leading = vec![
        item("ren'm'b", "人民币", 700, "ren'min'bi"),
        item("leng'men", "冷门", 900, "leng'men"),
    ];
    lead_literal_mixed_abbreviation_words(&mut already_leading, "renmb", 3);
    assert_eq!(words(&already_leading), ["人民币", "冷门"]);

    // 整句联想行、非纯汉字、字数不符、读音折叠不匹配、单段输入均不移动。
    let cases: Vec<(Vec<WordItem>, &str, usize)> = vec![
        {
            let mut sentence = item("ren'm'b", "人民币", 700, "ren'min'bi");
            sentence.sentence_association = true;
            (
                vec![item("leng'men", "冷门", 900, "leng'men"), sentence],
                "renmb",
                3,
            )
        },
        (
            vec![
                item("leng'men", "冷门", 900, "leng'men"),
                item("ren'm'b", "RMB", 700, "ren'min'bi"),
            ],
            "renmb",
            3,
        ),
        (
            vec![
                item("leng'men", "冷门", 900, "leng'men"),
                item("ren'm'b", "人民", 700, "ren'min'bi"),
            ],
            "renmb",
            3,
        ),
        (
            vec![
                item("leng'men", "冷门", 900, "leng'men"),
                item("ren'min'bi", "人民币", 700, "ren'min'bi"),
            ],
            "renmb",
            3,
        ),
        (
            vec![
                item("leng'men", "冷门", 900, "leng'men"),
                item("ren", "人", 700, "ren"),
            ],
            "ren",
            1,
        ),
        (
            vec![
                item("leng'men", "冷门", 900, "leng'men"),
                item("leng'mian", "冷面", 800, "leng'mian"),
            ],
            "renmb",
            3,
        ),
    ];
    for (mut case, raw, segment_count) in cases {
        let before = words(&case).into_iter().map(str::to_owned).collect::<Vec<_>>();
        lead_literal_mixed_abbreviation_words(&mut case, raw, segment_count);
        assert_eq!(words(&case), before, "raw={raw}, segments={segment_count}");
    }
}

#[test]
fn mixed_literal_guard_skips_fuzzy_rows_whose_display_reading_matches_raw() {
    let mut fuzzy = item("nih'kao", "厉害", 800, "li'hai");
    fuzzy.fuzzy = true;
    let mut rows = vec![item("ni'hao", "你好", 900, "ni'hao"), fuzzy];

    lead_literal_mixed_abbreviation_words(&mut rows, "nihkao", 2);
    assert_eq!(words(&rows), ["你好", "厉害"]);
}
