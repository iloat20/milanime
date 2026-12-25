fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict = &args[1];
    if !milanime::engine::init(dict) { eprintln!("init failed"); return; }
    milanime::engine::reset();
    for input in &args[2..] {
        milanime::engine::reset();
        let mut snap = milanime::engine::UiSnapshot::default();
        for ch in input.chars() { snap = milanime::engine::push_key_snapshot(&ch.to_string()); }
        let arr = milanime::engine::probe_auto_correction("");
        println!("{input}: preedit={} snap={:?} probe={:?}", snap.preedit, &snap.candidates[..snap.candidates.len().min(5)], arr);
    }
    milanime::engine::shutdown();
}
