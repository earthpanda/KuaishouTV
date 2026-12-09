# 快手 TV

本项目仅供学习与技术交流。

快手 TV 是面向 Android TV 的视频应用，支持遥控器操作，使用网格展示推荐视频。推荐读取快手游客视频。“我的”显示本机观看记录，并支持续播。已保存的视频地址可能随上游过期。

快手扫码登录、账号同步、搜索、直播、作者页、评论及弹幕等待数据源接入。

## 构建

需要 JDK 17、Android SDK 37 和 35，以及 NDK 29.0.14206865。仓库包含构建所需的播放器 SDK。在项目目录执行构建。

```powershell
.\gradlew.bat --no-daemon '-Pkotlin.compiler.execution.strategy=in-process' :app:assembleDebug :app:testDebugUnitTest :app:assembleRelease
```

APK 位于 `app/build/outputs/apk`。

## 发布签名

将 `KUAISHOUTV_KEYSTORE_PROPERTIES` 指向本应用的签名属性文件，或在本机 `local.properties` 中通过 `releaseSigningProperties` 指定该文件。相对密钥路径以签名属性文件所在目录为准。CI 生成未签名的 Release APK。

发布前用 `apksigner verify --print-certs` 核对 APK 证书。覆盖升级包应沿用本应用已发布版本的签名。
