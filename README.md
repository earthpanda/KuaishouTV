# 快手 TV

本项目仅供学习与技术交流。

基于 LanternTV 的 Android TV 工程，沿用遥控器焦点、推荐网格和 PlaybackSDK 播放器。推荐读取快手游客视频。“我的”显示本机观看记录，并支持续播。已保存的视频地址可能随上游过期。

快手扫码登录、账号同步、搜索、直播、作者页、评论及弹幕等待数据源接入。

## 构建

需要 JDK 17、Android SDK 37 和 35、NDK 29.0.14206865 以及 Python 3。工程默认使用相邻目录 `../PlaybackSDK` 的 [PlaybackSDK 源码](https://gitee.com/lin-dream/playback-sdk)。可用 `-PplaybackSdkDir=<路径>` 指定其他检出目录。

首次构建前，在 PlaybackSDK 目录准备 GStreamer 依赖。

```powershell
python -X utf8 tools/prepare_upstream.py --android --abi arm64 --abi armv7
```

在快手 TV 目录执行构建。

```powershell
.\gradlew.bat --no-daemon '-Pkotlin.compiler.execution.strategy=in-process' :app:assembleDebug :app:testDebugUnitTest :app:assembleRelease
```

APK 位于 `app/build/outputs/apk`。GitHub Actions 优先检出 PlaybackSDK 远端 `master`，并在运行摘要记录实际提交。GitHub runner 无法连接 Gitee 时，使用本仓库 `playback-sdk` 分支保存的已发布源码快照，快照提交标题中记录了上游 SHA。

## 发布签名

设置 `KUAISHOUTV_KEYSTORE_PROPERTIES` 指向 LanternTV 使用的签名属性文件，也可沿用 `DOUYINTV_KEYSTORE_PROPERTIES`，或在本机 `local.properties` 中设置 `releaseSigningProperties` 指向同一文件。相对密钥路径以签名属性文件目录为准。CI 生成未签名的 Release APK。

可用 `apksigner verify --print-certs` 核对 APK 证书。LanternTV 0.3.13 发布包的证书 SHA-256 为 `5bdc5b65c2f5261bfd30e3bbb50f238be2dbda77140152681988ec3945648aad`。
