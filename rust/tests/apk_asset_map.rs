// v0.9.265（P1-3）：APK 内未压缩资产按偏移切片直接 mmap 的回归测试。
// 独立测试进程，避免全局 OnceLock 资产表影响其它集成测试。

#[test]
fn apk_asset_slice_maps_offset_and_length() {
    let root = std::env::temp_dir().join(format!("milanime-apk-map-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&root);
    std::fs::create_dir_all(&root).unwrap();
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
    let real = root.join("real.bin");
    std::fs::write(&real, b"local-file").unwrap();
    let local = msime_engine::map_asset_or_file(&real).expect("local file maps");
    assert_eq!(&local[..], b"local-file");
    let _ = std::fs::remove_dir_all(&root);
}
