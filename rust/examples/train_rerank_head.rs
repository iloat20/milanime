//! 离线训练因果重排层的 log Z 回归头：用引擎现有候选首位作弱监督，
//! 让重排层默认保持引擎排序，只有置信差超过阈值时才改序。
//! 用法：cargo run --release --example train_rerank_head -- <dict_dir> <model_in> <model_out>

use std::fs;
use std::io::Write;

const D: usize = 32;

fn dot(a: &[f32; D], b: &[f32; D]) -> f32 {
    let mut s = 0f32;
    for i in 0..D {
        s += a[i] * b[i];
    }
    s
}

fn seed_keys(dict_dir: &str) -> Vec<String> {
    // 常见拼音词组；不需要读取输入内容，纯离线词表采样
    let base = [
        "nihao", "zhongguo", "shijie", "woshi", "women", "tamen", "pengyou", "xiexie",
        "zaijian", "jintian", "mingtian", "gongzuo", "xuexi", "shouji", "diannao", "yinhang",
        "gongsi", "laoban", "tongxue", "haode", "meiyou", "keyi", "zenme", "weishenme",
        "shenme", "shihou", "difang", "beijing", "shanghai", "guangzhou", "shenzhen",
        "chongqing", "hangzhou", "chengdu", "wuhan", "nanjing", "suzhou", "qingdao", "dalian",
        "zhongwen", "pinyin", "shurufa", "jianpan", "liuliang", "wendang", "tupian", "shipin",
        "yinyue", "youxi", "dianying", "xinwen", "tianqi", "shijian", "riqi", "xingqi",
        "gongzi", "shouru", "jiage", "gouwu", "dingdan", "kuaidi", "yiyuan", "yisheng",
        "jiankang", "yundong", "lvyou", "jiudian", "huoche", "ditie", "gongjiao", "daolu",
        "anquan", "jingcha", "bangzhu", "fuwu", "kehu", "fankui", "jianyi", "jihua",
        "mubiao", "renwu", "xiangmu", "baogao", "huiyi", "fangan", "guanli", "yunying",
        "xiaoshou", "caiwu", "hetong", "zhuce", "denglu", "mima", "zhanghao", "shezhi",
        "banben", "xitong", "yingyong", "ruanjian", "yingjian", "wangluo", "shujuku",
        "shuju", "fenxi", "baobiao", "shangchuan", "xiazai", "anzhuang", "shanchu",
    ];
    let mut out: Vec<String> = base.iter().map(|s| s.to_string()).collect();
    // 从词典高频 key 再补一批（只读词表，不涉及用户数据）
    let db_path = std::path::Path::new(dict_dir).join("msime-pinyin.db");
    if let Ok(conn) = rusqlite::Connection::open(&db_path) {
        for tbl in ["tbl_1_n", "tbl_1_z", "tbl_1_s", "tbl_1_w", "tbl_1_j"] {
            let sql = format!(
                "select key, max(weight) as w from {tbl} where length(key) between 3 and 8 group by key order by w desc limit 15"
            );
            if let Ok(mut stmt) = conn.prepare(&sql) {
                if let Ok(rows) = stmt.query_map([], |r| r.get::<_, String>(0)) {
                    for k in rows.flatten() {
                        if k.chars().all(|c| c.is_ascii_lowercase()) {
                            out.push(k);
                        }
                    }
                }
            }
        }
    }
    out.sort();
    out.dedup();
    out
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dict_dir = args.get(1).map(String::as_str).unwrap_or("/tmp/miniime-bench/files/dict");
    let model_in = args.get(2).map(String::as_str).unwrap_or("msime-rerank.bin");
    let model_out = args.get(3).map(String::as_str).unwrap_or("msime-rerank-trained.bin");

    let mut model_bytes = fs::read(model_in).expect("read model");
    let head_off = 8 + 5 * 4 + 4 * 4 + 64 * 32 + 1 * 4 * 32 * 32;
    let bias_off = head_off + 32;
    assert!(model_bytes.len() >= bias_off + 4);

    if !miniime::engine::init(dict_dir) {
        eprintln!("engine init failed");
        std::process::exit(1);
    }
    let keys = seed_keys(dict_dir);
    let mut reranker = miniime::rerank::Reranker::load(std::path::Path::new(model_in)).expect("load reranker");

    let mut w = [0f32; D];
    let mut b = 0f32;
    let mut pairs: Vec<([f32; D], [f32; D])> = Vec::new();
    for key in &keys {
        miniime::engine::reset();
        let mut last: Vec<String> = Vec::new();
        for ch in key.chars() {
            last = miniime::engine::push_key(&ch.to_string());
        }
        if last.len() < 2 {
            miniime::engine::reset();
            continue;
        }
        let top = &last[0];
        if let Some(pos) = reranker.hidden_feature(key, "", top) {
            for cand in last.iter().skip(1).take(4) {
                if let Some(neg) = reranker.hidden_feature(key, "", cand) {
                    pairs.push((pos, neg));
                }
            }
        }
        miniime::engine::reset();
    }
    eprintln!("training pairs={} keys={}", pairs.len(), keys.len());
    let lr = 0.08f32;
    let margin = 0.35f32;
    for epoch in 0..30 {
        let mut changed = 0usize;
        for (pos, neg) in &pairs {
            let diff = dot(&w, pos) + b - (dot(&w, neg) + b);
            if diff < margin {
                for i in 0..D {
                    w[i] += lr * (pos[i] - neg[i]);
                }
                b += lr * margin;
                changed += 1;
            }
        }
        if epoch % 5 == 0 {
            eprintln!("epoch={epoch} changed={changed}");
        }
    }
    // 统计训练集 top1 保持率
    let mut ok = 0usize;
    for (pos, neg) in &pairs {
        if dot(&w, pos) > dot(&w, neg) {
            ok += 1;
        }
    }
    eprintln!("train pair accuracy={}/{}", ok, pairs.len());

    let max_abs = w.iter().fold(1e-6f32, |m, v| m.max(v.abs()));
    let scale_head = max_abs / 127.0;
    for i in 0..D {
        let q = (w[i] / scale_head).round().clamp(-127.0, 127.0) as i8;
        model_bytes[head_off + i] = q as u8;
    }
    model_bytes[bias_off..bias_off + 4].copy_from_slice(&b.to_le_bytes());
    model_bytes[40..44].copy_from_slice(&scale_head.to_le_bytes());
    let mut f = fs::File::create(model_out).expect("create out");
    f.write_all(&model_bytes).expect("write out");
    println!("wrote {model_out} scale_head={scale_head} bias={b}");
    miniime::engine::shutdown();
}
