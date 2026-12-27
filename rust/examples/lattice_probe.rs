use std::path::Path;
use msime_engine::{
    Command, DictionaryAccess, FuzzyPinyinOptions, Session, SessionOptions,
    fuzzy_rule, prepare_runtime_paths_without_english, request_autocorrect_mask,
};
const F: u32 = fuzzy_rule::Z_ZH|fuzzy_rule::C_CH|fuzzy_rule::S_SH|fuzzy_rule::N_L|fuzzy_rule::F_H|fuzzy_rule::R_L|fuzzy_rule::AN_ANG|fuzzy_rule::EN_ENG|fuzzy_rule::IN_ING|fuzzy_rule::IAN_IANG|fuzzy_rule::UAN_UANG|fuzzy_rule::UN_ONG;
fn main() {
 let args: Vec<String> = std::env::args().collect();
 let dir = &args[1];
 let work=std::env::temp_dir().join("milanime_lat");
 let _=std::fs::remove_dir_all(&work);
 let paths=prepare_runtime_paths_without_english(Path::new(dir),&work.join("u"),&work.join("c"),"lat").unwrap();
 let _a=DictionaryAccess::try_session(&paths.user_data,&paths.dictionaries).unwrap().unwrap();
 let mut o=SessionOptions::new(paths); o.learning=true; o.fuzzy_pinyin=FuzzyPinyinOptions{rules:F}; o.autocorrect_types=request_autocorrect_mask(true,true); o.personal_context=true; o.quick_phrase_candidates=true; o.next_word_prediction=true;
 let mut s=Session::new(o).unwrap();
 for p in &args[2..] {
  s.command(Command::Cancel);
  for b in p.bytes() { s.character(b,false); }
  let snap=s.display_snapshot();
  println!("[{p}] preedit={} count={}", snap.preedit, snap.candidates.len());
  for (i,c) in snap.candidates.iter().take(12).enumerate() {
   println!(" {i:2} w={:<8} src={:?} sent={} pinyin={} canon={} corr={} fuzzy={} word={}", c.weight, c.source, c.sentence_association, c.pinyin, c.canonical_pinyin, c.corrected_from, c.fuzzy, c.word);
  }
 }
}
