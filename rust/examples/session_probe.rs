use msime_engine::{
    Command, DictionaryAccess, FrequencyAdjustmentMode, FrequencyAdjustmentOptions,
    FuzzyPinyinOptions, RuntimePaths, Session, SessionOptions, prepare_runtime_paths_without_english,
    request_autocorrect_mask,
};
use std::path::Path;
fn main() {
    let dict = std::env::args().nth(1).unwrap();
    let resources = Path::new(&dict);
    let base = resources.parent().unwrap();
    let work = base.join("msime_probe");
    let user = work.join("user");
    let cache = work.join("cache");
    let paths: RuntimePaths =
        prepare_runtime_paths_without_english(resources, &user, &cache, "dict-v2_4_3-probe").unwrap();
    let _access = DictionaryAccess::try_session(&paths.user_data, &paths.dictionaries).unwrap();
    let mut options = SessionOptions::new(paths.clone());
    options.learning = true;
    options.fuzzy_pinyin = FuzzyPinyinOptions { rules: msime_engine::fuzzy_rule::ALL };
    options.autocorrect_types = request_autocorrect_mask(true, true);
    options.personal_context = true;
    options.frequency = FrequencyAdjustmentOptions {
        mode: FrequencyAdjustmentMode::Disabled,
        trigger_count: 1,
        linear_step: 1,
    };
    options.mixed_candidates = true;
    options.english.mixed_candidates = false;
    options.quick_phrase_candidates = true;
    options.first_page_rows = 4;
    options.sentence_alternatives = true;
    options.sentence_association.neural_keyboard = false;
    options.next_word_prediction = true;
    let mut session = Session::new(options).unwrap();
    for input in std::env::args().skip(2) {
        session.command(Command::Cancel);
        for ch in input.chars().filter(|c| *c != '\'') {
            session.character(ch as u8, false);
        }
        let snap = session.display_snapshot();
        println!("[{input}] preedit={} cands={:?}", snap.preedit, snap.candidates.iter().take(25).map(|c| (c.word.as_str(), c.weight, c.pinyin.as_str())).collect::<Vec<_>>());
    }
}
