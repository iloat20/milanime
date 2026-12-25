use milanime::engine;
fn type_keys(s: &str) -> engine::UiSnapshot {
    let mut snap = engine::UiSnapshot::default();
    for ch in s.chars().filter(|c| *c != '\'') {
        snap = engine::push_key_snapshot(&ch.to_string());
    }
    snap
}
fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict = &args[1];
    assert!(engine::init(dict), "init failed");
    for spec in args.iter().skip(2) {
        let (prefix, probe) = spec.split_once(':').unwrap();
        engine::reset();
        let s = type_keys(prefix);
        let first = s.candidates.first().cloned().unwrap_or_default();
        let (committed, _) = if !first.is_empty() { engine::select_snapshot(0) } else { (String::new(), engine::UiSnapshot::default()) };
        let snap = type_keys(probe);
        let top: Vec<String> = snap.candidates.iter().take(5).cloned().collect();
        println!("{prefix}:{first}->{committed} | {probe} => {:?}", top);
    }
    engine::shutdown();
}
