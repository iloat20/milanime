// v0.9.266（P1-3 硬化）：APK 内未压缩资产按偏移切片直接 mmap 的回归测试。
// 独立测试进程，覆盖偏移/长度、本地文件优先、重复登记替换与损坏清单拒绝。

use std::path::PathBuf;
use std::sync::Mutex;

// APK 资产表是进程级全局状态，两个用例都会 register 覆盖它；串行执行避免并行线程互相清表。
static ASSET_MAP_LOCK: Mutex<()> = Mutex::new(());

fn setup_root(tag: &str) -> PathBuf {
    let root = std::env::temp_dir().join(format!("milanime-apk-map-{tag}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&root);
    std::fs::create_dir_all(&root).unwrap();
    root
}

#[test]
fn apk_asset_slice_maps_offset_and_length() {
    let _guard = ASSET_MAP_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let root = setup_root("slice");
    let apk = root.join("base.apk");
    let payload: Vec<u8> = (0..4096u32).map(|i| (i % 251) as u8).collect();
    std::fs::write(&apk, &payload).unwrap();
    let manifest = root.join("apk_assets.tsv");
    std::fs::write(
        &manifest,
        format!("vendor-slice-test.bin\t{}\t512\t2048\n", apk.display()),
    )
    .unwrap();
    msime_engine::register_apk_asset_map(&manifest);
    assert!(msime_engine::apk_asset_backed("vendor-slice-test.bin"));
    let absent = root.join("generation").join("vendor-slice-test.bin");
    let mapped = msime_engine::map_asset_or_file(&absent).expect("apk slice must map");
    assert_eq!(&mapped[..], &payload[512..512 + 2048]);
    // 有同名普通文件时仍优先读文件，不被 APK 资产表覆盖。
    let real = root.join("vendor-slice-test.bin");
    std::fs::write(&real, b"local-file").unwrap();
    let local = msime_engine::map_asset_or_file(&real).expect("local file maps");
    assert_eq!(&local[..], b"local-file");
    let _ = std::fs::remove_dir_all(&root);
}

#[test]
fn manifest_can_be_reregistered_and_rejects_bad_entries() {
    let _guard = ASSET_MAP_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let root = setup_root("reregister");
    let apk = root.join("base.apk");
    let payload: Vec<u8> = (0..8192u32).map(|i| (i % 239) as u8).collect();
    std::fs::write(&apk, &payload).unwrap();
    let manifest = root.join("apk_assets.tsv");
    // 第一份表：name-a -> [100, 200)
    std::fs::write(
        &manifest,
        format!("name-a.bin\t{}\t100\t200\n", apk.display()),
    )
    .unwrap();
    msime_engine::register_apk_asset_map(&manifest);
    assert!(msime_engine::apk_asset_backed("name-a.bin"));
    let absent = root.join("name-a.bin");
    let first = msime_engine::map_asset_or_file(&absent).unwrap();
    assert_eq!(&first[..], &payload[100..300]);

    // 第二份表替换第一份：name-a 偏移改为 1000，同时夹带越界/相对路径/字段缺失/零长度坏条目。
    std::fs::write(
        &manifest,
        format!(
            "name-a.bin\t{}\t1000\t256\n\
             oob.bin\t{}\t8000\t512\n\
             relative.bin\tbase.apk\t0\t16\n\
             zero.bin\t{}\t0\t0\n\
             missing-field\t{}\t0\n",
            apk.display(),
            apk.display(),
            apk.display(),
            apk.display()
        ),
    )
    .unwrap();
    msime_engine::register_apk_asset_map(&manifest);
    assert!(msime_engine::apk_asset_backed("name-a.bin"));
    let second = msime_engine::map_asset_or_file(&absent).unwrap();
    assert_eq!(&second[..], &payload[1000..1256]);
    // 坏条目全部被忽略：不能映射，也不能登记为 APK 资产。
    for bad in ["oob.bin", "relative.bin", "zero.bin", "missing-field"] {
        assert!(!msime_engine::apk_asset_backed(bad));
        assert!(msime_engine::map_asset_or_file(&root.join(bad)).is_none());
    }
    // 再次登记缺失清单应把旧表清空（而不是永久保留第一份目录的映射）。
    msime_engine::register_apk_asset_map(&root.join("does-not-exist.tsv"));
    assert!(!msime_engine::apk_asset_backed("name-a.bin"));
    assert!(msime_engine::map_asset_or_file(&absent).is_none());
    let _ = std::fs::remove_dir_all(&root);
}
