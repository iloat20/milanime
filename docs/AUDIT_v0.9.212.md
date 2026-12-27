# v0.9.212 更换发布签名记录

范围：仅更换 release 签名证书并重新打包，代码、词库资产与 `libmilanime.so` 均未改动。

## 一、变更内容

- 备份旧发布证书与配置到 `signing/archive/`（`milanime-release-v1-20261227.keystore`、`keystore-v1-20261227.properties`），未删除旧密钥。
- 生成新发布密钥 `signing/milanime-release.keystore`（PKCS#12，RSA 4096，SHA384withRSA，别名 `milanime`，有效期 10000 天，主题 `CN=milanime, OU=Android Input Method, O=milanime, C=CN`）。
- 更新本机 `keystore.properties` 指向新证书；新密码不写入仓库。
- `versionCode 253` / `versionName 0.9.212`。

## 二、证书指纹

- 新证书 SHA-256：`ea:f7:77:8b:d1:61:2a:76:98:8f:a6:3f:91:7a:32:c3:44:11:fb:2f:d4:95:e9:a0:02:76:7a:57:ac:4e:45:b0`
- 旧证书 SHA-256（仅历史记录）：`bf:1c:80:50:ba:b3:c7:6f:13:04:9c:cd:59:1e:fe:17:45:fe:90:11:82:dc:8d:79:89:99:56:ca:cc:5d:d9:d9`

## 三、兼容性提示

**新旧证书不同，Android 不允许覆盖升级。** 已安装 v0.9.210 / v0.9.211（旧证书）的设备需先卸载旧版，再安装 v0.9.212；卸载会清除系统为该应用保存的设置与学习数据。

## 四、验证

- `bash scripts/check-release-signing.sh`：通过（输出新证书指纹）。
- `apksigner verify --verbose --print-certs`：APK Signature Scheme v2 + v3 通过，签名证书指纹与 keystore 一致。
- `bash scripts/check-privacy.sh`：9 项通过。

## 五、产物

- Release APK（`com.milanime` 0.9.212 / versionCode 253）：42,200,717 B，SHA-256 `2b3f969062409d1be253bec98292af9a552bbd520f9a1204201e514bafa453d1`。
- 原生库沿用 `libmilanime.so`：8,539,184 B，SHA-256 `b2d45b95fd227f461a6c374bdb57c4eacd59482b3fe36365980fa31d746b9f16`。
