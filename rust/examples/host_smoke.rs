//! 桌面冒烟验证（仅开发机使用，不进入 APK）：
//! 在 Linux/macOS/Windows 上直接运行与 Android 完全相同的 engine.rs 代码，
//! 用来验证 msime-engine 的调用序和候选结果，不需要真机。
//!
//! 用法：
//!   cargo run --release --example host_smoke -- <解压后的数据目录> [要输入的拼音]
//! 数据目录即 msime-engine-data-quanpin-<版本> 解压出的目录（含 msime-pinyin.db 等文件）；
//! 拼音缺省为 "nihao"，可用于对比整句候选质量。

fn main() {
    let Some(dict_dir) = std::env::args().nth(1) else {
        eprintln!("用法: cargo run --release --example host_smoke -- <数据目录> [拼音]");
        std::process::exit(2);
    };
    let phrase = std::env::args().nth(2).unwrap_or_else(|| "nihao".to_owned());

    // 1) 初始化（首次会在数据目录的兄弟目录 msime/ 下复制词库，约 100 MB）
    let ok = milaniem::engine::init(&dict_dir);
    println!("init -> {ok}");
    assert!(ok, "init 失败");
    println!("is_composing(初始) = {}", milaniem::engine::is_composing());

    // 2) 逐键输入拼音，打印每步候选前 9 个
    for ch in phrase.chars() {
        let candidates = milaniem::engine::push_key(&ch.to_string());
        let head: Vec<&str> = candidates.iter().take(9).map(String::as_str).collect();
        println!("pushKey({ch}) -> {head:?} (共 {} 个)", candidates.len());
    }
    println!("is_composing(组字中) = {}", milaniem::engine::is_composing());

    // 3) 选第一个候选上屏
    let commit = milaniem::engine::select(0);
    println!("select(0) -> {commit:?}");
    println!("is_composing(上屏后) = {}", milaniem::engine::is_composing());
    // 阶段 11：上屏后应立刻进入「联想（下一词预测）」态：无 preedit、有候选、prediction=true
    println!("is_prediction(上屏后) = {}", milaniem::engine::is_prediction());
    let predicted: Vec<String> = milaniem::engine::candidates().into_iter().take(8).collect();
    println!("联想候选 = {predicted:?}");
    // 阶段 14s：点选联想词后应继续触发下一轮联想
    let pred_commit = milaniem::engine::select(0);
    let pred_next = milaniem::engine::candidates().into_iter().take(8).collect::<Vec<_>>();
    println!("联想词上屏={pred_commit:?} 续联想={} 下一轮={pred_next:?}",
        milaniem::engine::is_prediction());
    assert!(milaniem::engine::is_prediction() || pred_next.is_empty(), "选联想词后联想状态异常");
    // 回到空白状态，避免影响后续组字测试
    milaniem::engine::reset();

    // 3.5) 单字覆盖：`ji` 快照不少于 6 条、不超过 40 条，且常用单字「挤」必须可见
    //      （DB 内「挤」按词频排第 35，旧 30 上限会把它截掉）。
    for ch in "ji".chars() {
        milaniem::engine::push_key(&ch.to_string());
    }
    let ji_cands = milaniem::engine::candidates();
    println!("ji 候选 = {ji_cands:?} (共 {} 个)", ji_cands.len());
    assert!(ji_cands.len() >= 6, "ji 候选不足 6 个");
    assert!(ji_cands.len() <= 40, "ji 候选超过 40 上限");
    assert!(ji_cands.iter().any(|s| s == "挤"), "ji 快照缺少常用字「挤」");
    milaniem::engine::reset();

    // 4) 再输入一组，测试退格与 reset
    for ch in "zhongguo".chars() {
        milaniem::engine::push_key(&ch.to_string());
    }
    let after_bs = milaniem::engine::push_key("backspace");
    println!("backspace 后首选 = {:?}", after_bs.first());
    milaniem::engine::reset();
    println!("reset 后 is_composing = {}", milaniem::engine::is_composing());

    // 5) 个人词库 + 重置学习后短语表自动恢复（阶段 14i 验证）
    let keys = vec!["woshiceshi".to_owned()];
    let texts = vec!["我是测试短语".to_owned()];
    let set_ok = milaniem::engine::set_user_phrases(&keys, &texts);
    let reset_ok = milaniem::engine::reset_learning();
    let mut found_after_reset = String::new();
    for ch in "woshiceshi".chars() {
        milaniem::engine::push_key(&ch.to_string());
    }
    let after_reset = milaniem::engine::candidates();
    if let Some(pos) = after_reset.iter().position(|s| s == "我是测试短语") {
        found_after_reset = format!("pos={pos}");
    }
    milaniem::engine::reset();
    // 阶段 14r：声母简拼命中用户短语（woshiceshi → wscs）
    for ch in "wscs".chars() {
        milaniem::engine::push_key(&ch.to_string());
    }
    let jianpin_hit = milaniem::engine::candidates().iter().any(|s| s == "我是测试短语");
    milaniem::engine::reset();
    println!("setUserPhrases={set_ok} resetLearning={reset_ok} 短语恢复={found_after_reset:?} 简拼命中={jianpin_hit}");
    assert!(set_ok && reset_ok && !found_after_reset.is_empty(), "重置学习后短语表未恢复");
    assert!(jianpin_hit, "声母简拼未命中用户短语");
    // 单字候选删除应被引擎拒绝（unhandled）
    for ch in "ni".chars() {
        milaniem::engine::push_key(&ch.to_string());
    }
    let (removed, _) = milaniem::engine::remove_candidate_snapshot(0);
    println!("单字删除 handled={removed}");
    assert!(!removed, "单字候选不应被删除");
    milaniem::engine::reset();

    // 6) 敏感输入框学习开关：关闭/恢复都要重建会话并保留短语表
    let t_off = std::time::Instant::now();
    let off_ok = milaniem::engine::set_learning_enabled(false);
    let off_ms = t_off.elapsed().as_millis();
    for ch in "nihao".chars() {
        milaniem::engine::push_key(&ch.to_string());
    }
    let off_commit = milaniem::engine::select(0);
    milaniem::engine::reset();
    let t_on = std::time::Instant::now();
    let on_ok = milaniem::engine::set_learning_enabled(true);
    let on_ms = t_on.elapsed().as_millis();
    for ch in "woshiceshi".chars() {
        milaniem::engine::push_key(&ch.to_string());
    }
    let restored = milaniem::engine::candidates().iter().any(|s| s == "我是测试短语");
    milaniem::engine::reset();
    println!("学习开关 off={off_ok}({off_ms}ms) commit={off_commit:?} on={on_ok}({on_ms}ms) 短语保留={restored}");
    assert!(off_ok && on_ok && !off_commit.is_empty() && restored, "学习开关切换失败");

    // 6.5) 神经整句重排开关：关闭/恢复都要重建会话并保留短语表
    let t_n_off = std::time::Instant::now();
    let n_off = milaniem::engine::set_neural_rerank_enabled(false);
    let n_off_ms = t_n_off.elapsed().as_millis();
    for ch in "jintiantianqizhenhao".chars() {
        milaniem::engine::push_key(&ch.to_string());
    }
    let plain_first = milaniem::engine::candidates().first().cloned();
    milaniem::engine::reset();
    let t_n_on = std::time::Instant::now();
    let n_on = milaniem::engine::set_neural_rerank_enabled(true);
    let n_on_ms = t_n_on.elapsed().as_millis();
    for ch in "jintiantianqizhenhao".chars() {
        milaniem::engine::push_key(&ch.to_string());
    }
    let neural_first = milaniem::engine::candidates().first().cloned();
    milaniem::engine::reset();
    for ch in "woshiceshi".chars() {
        milaniem::engine::push_key(&ch.to_string());
    }
    let neural_phrase = milaniem::engine::candidates().iter().any(|s| s == "我是测试短语");
    milaniem::engine::reset();
    println!("神经重排 off={n_off}({n_off_ms}ms) first={plain_first:?} on={n_on}({n_on_ms}ms) first={neural_first:?} 短语保留={neural_phrase}");
    assert!(n_off && n_on && neural_phrase, "神经重排开关切换失败");

    // 7) 释放引擎
    milaniem::engine::shutdown();
    println!("shutdown 完成");
}