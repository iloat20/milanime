//! v0.9.233：全拼 26 键引擎三层离线能力回归——词格整句、octagram 搭配、神经重排资产。
//!
//! 不新增功能，只锁住当前已交付的链路在真实资产下可加载、可产出预期结果：
//! - 词格：长句返回首选与替代读法，短输入不被整句变体挤掉；
//! - octagram：`.gram` 资产可读，真实搭配得分高于未命中惩罚；
//! - 神经重排：4.5 MiB `sentence-model.safetensors` 可加载，int8 候选重排权重文件仍在；
//! - 粗口过滤：内嵌 `sentence_excluded` 备用词表在词格整句路径生效（不把粗口拼进首选）。
use std::path::{Path, PathBuf};

fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-engine-mod-{}-{}", tag, std::process::id()));
    let _ = std::fs::remove_dir_all(&work);
    let dict = work.join("dict");
    std::fs::create_dir_all(&dict).unwrap();
    for entry in std::fs::read_dir(&src).unwrap() {
        let entry = entry.unwrap();
        if !entry.file_type().unwrap().is_file() {
            continue;
        }
        let name = entry.file_name().to_string_lossy().to_string();
        if name.ends_with(".db")
            || name.ends_with(".qj")
            || name.ends_with(".bin")
            || name.ends_with(".safetensors")
            || name.ends_with(".gram")
        {
            std::fs::copy(entry.path(), dict.join(&name)).unwrap();
        }
    }
    (work, dict)
}

fn type_snapshot(text: &str) -> milanime::engine::UiSnapshot {
    milanime::engine::reset();
    let mut snap = milanime::engine::UiSnapshot::default();
    for ch in text.chars().filter(|c| *c != '\'') {
        snap = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    snap
}

#[test]
fn quanzpin_engine_assets_are_loadable_and_active() {
    let (work, dict) = setup_dict("assets");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // octagram：真实中文搭配应命中并高于 non_collocation_penalty（默认 -6.0）
    let gram_path = dict.join("qwen14b-zh-hans.gram");
    assert!(gram_path.is_file(), "缺少 .gram 资产: {gram_path:?}");
    let gram = msime_engine::octagram::GramDb::load(&gram_path).expect("octagram .gram 应可 mmap 加载");
    let cfg = msime_engine::octagram::GramConfig::default();
    let hit = gram.query("今天", "天气", false, &cfg);
    let miss = gram.query("哦哦", "龘龘", false, &cfg);
    assert!(hit > cfg.non_collocation_penalty, "今天/天气 应有搭配命中: {hit}");
    assert_eq!(miss, cfg.non_collocation_penalty, "生僻搭配应回退 non_collocation_penalty: {miss}");

    // 神经整句重排模型：真实 safetensors 可加载；int8 候选重排权重文件存在且非空
    let model_path = dict.join("sentence-model.safetensors");
    assert!(model_path.is_file(), "缺少 sentence-model.safetensors: {model_path:?}");
    assert!(
        msime_engine::shared_sentence_model(&model_path).is_some(),
        "sentence-model.safetensors 应能成功解析"
    );
    let rerank_path = dict.join("msime-rerank.bin");
    assert!(rerank_path.metadata().map(|m| m.len()).unwrap_or(0) > 0, "缺少 msime-rerank.bin");

    // 词格：长句首选 + 替代读法，短输入保持短词优先
    let long = type_snapshot("bangzhuwanchengyijianhaoshi");
    assert!(long.candidates.iter().take(8).any(|w| w == "帮助完成一件好事"),
        "长句首选缺失，Top8={:?}", long.candidates.iter().take(8).collect::<Vec<_>>());
    assert!(long.candidates.len() >= 2, "长句应保留替代读法: {:?}", long.candidates);
    let short = type_snapshot("pengyo");
    assert!(short.candidates.iter().take(5).any(|w| w == "朋友"),
        "短输入不应被整句变体挤出: {:?}", short.candidates.iter().take(5).collect::<Vec<_>>());

    // 粗口词表：内嵌后备表在词库没有 sentence_excluded 表时也能生效，并保留豁免写法
    let offensive = msime_engine::OffensiveWords::default();
    assert!(offensive.is_embedded());
    assert!(offensive.is_offensive("傻逼"));
    assert!(!offensive.is_offensive("水乳交融"));

    milanime::engine::reset();
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}