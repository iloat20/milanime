//! v0.9.191 回归：精确纠错规则位、上下文同音词只重排不增候选、v11/搜狗/短语新词首选。
use std::path::{Path, PathBuf};

fn setup_dict(tag: &str) -> (PathBuf, PathBuf) {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/dict");
    let work = std::env::temp_dir().join(format!("milanime-v191-{}-{}", tag, std::process::id()));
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

fn type_keys(text: &str) -> milanime::engine::UiSnapshot {
    let mut snap = milanime::engine::UiSnapshot::default();
    for ch in text.chars().filter(|c| *c != '\'') {
        snap = milanime::engine::push_key_snapshot(&ch.to_string());
    }
    snap
}

#[test]
fn request_mask_respects_exact_types_and_legacy_fallback() {
    use msime_engine::{QueryRequest, autocorrect_type, request_autocorrect_mask_for};
    // 旧请求未带精确位：保留「任一主项开启即附带漏打/多打」兼容语义。
    let mut req = QueryRequest::default();
    assert_eq!(request_autocorrect_mask_for(&req), 0);
    req.enable_quanpin_autocorrect_transposition = true;
    assert_eq!(
        request_autocorrect_mask_for(&req),
        autocorrect_type::TRANSPOSITION | autocorrect_type::MISSING_OR_EXTRA
    );
    // v0.9.191：宿主写入精确位后，关闭漏打/多打不得再被自动附带。
    req.quanpin_autocorrect_types = Some(autocorrect_type::TRANSPOSITION | autocorrect_type::NEIGHBOR);
    assert_eq!(request_autocorrect_mask_for(&req), autocorrect_type::TRANSPOSITION | autocorrect_type::NEIGHBOR);
    req.quanpin_autocorrect_types = Some(0);
    assert_eq!(request_autocorrect_mask_for(&req), 0);
}

#[test]
fn context_promotes_without_new_candidates_and_v191_words_are_first() {
    let (work, dict) = setup_dict("ctx");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");

    // 上下文同音词：国家的 → 栋梁；空上下文仍为基线首选 动量；只重排既有候选池，不新增/丢失候选。
    milanime::engine::reset();
    milanime::engine::set_rescoring_context("国家的");
    let ctx = type_keys("dongliang");
    assert_eq!(ctx.candidates.first().map(String::as_str), Some("栋梁"), "上下文应把既有候选 栋梁 提首: {:?}", ctx.candidates.iter().take(5).collect::<Vec<_>>());
    assert!(ctx.candidates.iter().any(|w| w == "动量"), "上下文不得丢弃原首选 动量");

    milanime::engine::reset();
    milanime::engine::set_rescoring_context("");
    let base = type_keys("dongliang");
    assert_eq!(base.candidates.first().map(String::as_str), Some("动量"), "无上下文应保持基线 动量: {:?}", base.candidates.iter().take(5).collect::<Vec<_>>());
    let mut a = base.candidates.clone();
    let mut b = ctx.candidates.clone();
    a.sort();
    b.sort();
    assert_eq!(a, b, "上下文层只应调整顺序，候选集合必须完全一致");

    // v11 / 搜狗 v3 / 短语补齐后，新词或校准词应居首。
    for (keys, expected) in [
        ("wanzhengliebiao", "完整列表"),
        ("yewuzhongtai", "业务中台"),
        ("shijianzongxian", "事件总线"),
        ("xiaoguanzi", "小馆子"),
        ("jinzhanchengche", "进站乘车"),
        ("yuantiaofangsong", "远眺放松"),
        ("yuantiao", "远眺"),
        ("hundungongcheng", "混沌工程"),
        ("niushangjiaohuai", "扭伤脚踝"),
    ] {
        milanime::engine::reset();
        milanime::engine::set_rescoring_context("");
        let snap = type_keys(keys);
        assert_eq!(snap.candidates.first().map(String::as_str), Some(expected), "{keys} 首选应为 {expected}: {:?}", snap.candidates.iter().take(5).collect::<Vec<_>>());
    }

    milanime::engine::reset();
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}

#[test]
fn single_char_context_table_promotes_high_confidence_bigrams() {
    let (work, dict) = setup_dict("ctx1char");
    assert!(milanime::engine::init(dict.to_str().unwrap()), "engine init failed");
    // v0.9.195：v14 单字前词表只在高置信（count>=2 且 >=2x 其他候选）时进入 NWX1；
    // 这些「虚词/单字结尾 + 同音词」原先一级无命中，只能依赖二级字符模型而选错。
    for (ctx, keys, expected) in [
        ("而反对方案的报导则很少", "tiji", "提及"),
        ("所站及第一阶段的篱仔内站", "yanchang", "延长"),
        ("指几部存在于希腊文七十士", "yiben", "译本"),
        ("首席测试工程师兼", "zhuren", "主任"),
        ("都会区是盐湖城的", "yibu", "一部"),
    ] {
        milanime::engine::reset();
        milanime::engine::set_rescoring_context(ctx);
        let snap = type_keys(keys);
        assert_eq!(snap.candidates.first().map(String::as_str), Some(expected), "{ctx} + {keys} 首选应为 {expected}: {:?}", snap.candidates.iter().take(5).collect::<Vec<_>>());
    }
    // 单字前词表仍只重排既有候选池，不新增或丢弃候选。
    milanime::engine::reset();
    milanime::engine::set_rescoring_context("首席测试工程师兼");
    let ctx = type_keys("zhuren");
    milanime::engine::reset();
    milanime::engine::set_rescoring_context("");
    let base = type_keys("zhuren");
    let mut a = base.candidates.clone();
    let mut b = ctx.candidates.clone();
    a.sort();
    b.sort();
    assert_eq!(a, b, "单字上下文重排只能置换顺序，候选集合必须一致");
    milanime::engine::reset();
    milanime::engine::shutdown();
    let _ = std::fs::remove_dir_all(work);
}
