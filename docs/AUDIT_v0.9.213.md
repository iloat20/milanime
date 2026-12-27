# v0.9.213 恢复最早发布签名记录

范围：仅将 release 签名切回 v0.9.123–v0.9.209 沿用的既有证书并重新打包，代码、词库资产与 `libmilanime.so` 均未改动。

## 一、证书变更

- 采用既有证书 `signing/milanime-release-legacy-androiddbg.keystore`（别名 `androiddebugkey`，SHA256withRSA）。
- 证书 DN：`C=US, O=Android, CN=Android Debug`。
- 证书 SHA-256：`e9:9c:a0:24:87:cf:d3:43:7d:40:4d:6b:91:ba:2c:da:21:b4:b0:a7:b6:b8:64:5a:d6:2e:f2:50:a1:cc:3b:a7`。
- v0.9.212 的证书（`eaf7778b...45b0`）归档至 `signing/archive/milanime-release-v2-20261227.keystore`；v0.9.210/211 的中间证书归档在 `signing/archive/milanime-release-v1-20261227.keystore`。
- `versionCode 254` / `versionName 0.9.213`。

## 二、兼容性

- 本版可覆盖安装 **v0.9.209 及更早版本**（同一证书）。
- 若设备已安装 **v0.9.210 / v0.9.211**（中间证书 `bf1c8050...5dd9d9`），与该证书签名不匹配，仍需先卸载一次再安装本版。

## 三、验证与产物

- APK Signature Scheme v2 + v3 通过，签名证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`。
- `verify-rust-lib.sh` 通过；隐私体检 9 项通过。
- Release APK（`com.milanime` 0.9.213 / versionCode 254）：42,196,625 B，SHA-256 `1942a24289d8536d24ed992e97f7b2340ff8186fadd32c358b14133533579fa8`。
- 原生库沿用 `libmilanime.so`：8,539,184 B，SHA-256 `b2d45b95fd227f461a6c374bdb57c4eacd59482b3fe36365980fa31d746b9f16`。
