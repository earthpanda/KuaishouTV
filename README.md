# 快手 TV

本项目仅供学习与技术交流。

基于 Android TV 的工程，沿用遥控器焦点、推荐网格和 PlaybackSDK 播放器。推荐读取快手游客视频。“我的”显示本机观看记录与收藏，并支持续播。已保存的视频地址可能随上游过期。

当前版本 **0.2.13**（versionCode 113），能力包括：推荐流、热门直播与直播分类、本机观看记录 / 收藏、设置页自更新，以及 GenTV 桌面内容面板。

## GenTV 桌面面板

在 GenTV 桌面提供一张「快手 TV」卡，内容为八项九宫格：继续观看（主卡）、推荐两条（封面）、观看记录、我的收藏、热门直播、直播分类、刷推荐。前三项用视频封面，其余入口用内置入口图标；无历史时主卡位置显示首条推荐。快照始终返回 `media_grid`，冷态由缓存与本地兜底补齐，不会返回带图的横排中间态。

## 自更新

应用内「检查更新」读取仓库最新 Release 的 `update.json`：

```json
{
  "schemaVersion": 1,
  "versionCode": 113,
  "versionName": "0.2.13",
  "apkUrl": "https://github.com/earthpanda/KuaishouTV/releases/download/v0.2.13/KuaishouTV-kuaishoutv_v0.2.13-release.apk",
  "size": 69751480,
  "sha256": "1b7fe40707762c4ce1b77c8e7d155f155a18e087c9983ac70b9c14678fcbef09"
}
```

字段结构与红果 TV 的 `update.json` 相同，由 `create_manifest.py` 从已签名 APK 生成，请勿改动字段名与层级。

## 架构支持

APK 同时包含 `arm64-v8a` 与 `armeabi-v7a`（64 位与 32 位），可用 `aapt dump badging <apk>` 的 `native-code` 核对。

## 构建

需要 JDK 17、Android SDK 37 和 35，以及 NDK 29.0.14206865。仓库包含构建所需的播放器 SDK。在项目目录执行构建。

```powershell
.\gradlew.bat --no-daemon '-Pkotlin.compiler.execution.strategy=in-process' :app:assembleDebug :app:testDebugUnitTest :app:assembleRelease
```

APK 位于 `app/build/outputs/apk`。

## 发布签名

设置 `KUAISHOUTV_KEYSTORE_PROPERTIES` 指向本项目的签名属性文件（`keystore.properties`，内含 `storeFile=release-signing.jks`、`keyAlias=androiddebugkey`），也可沿用 `DOUYINTV_KEYSTORE_PROPERTIES`，或在本机 `local.properties` 中设置 `releaseSigningProperties` 指向同一文件。相对密钥路径以签名属性文件目录为准。`keystore.properties` 与 `*.jks` 不进仓库，只放在本机 `02-keys` 目录。CI 生成未签名的 Release APK。

`debug` 与 `release` 共用同一个 `signingConfigs`（`shared`），团队所有项目使用同一把 key。

可用 `apksigner verify --print-certs` 核对 APK 证书。当前发布包的证书 SHA-256 为 `07d651dfa63af6685b515fd1ac8a048a0d80b39d67328bfa03ed9d9696e62fc7`。
