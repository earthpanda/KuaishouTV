# 独立 Maven 播放示例

这是独立 Android 工程，可直接在 Android Studio 打开或复制到其他目录。使用 Maven 坐标 `com.ai.media:playback-android:0.1.1`。需要 JDK 17、Android SDK 35、Android 26+ arm64 设备，与 SDK 使用相同的 AGP 8.13.2、Kotlin 2.3.10 和 Gradle 8.13。

## 先使用本地文件 Maven

在 SDK 根目录准备好现有开发输入后，显式发布：

```powershell
.\gradlew.bat :android:publishReleasePublicationToLocalSdkRepository
```

仓库是 SDK 的 `build/repository`，其中包含 AAR、POM、Gradle 元数据、sources 与摘要文件。没有写入全局 `mavenLocal()`，也不是 `flatDir` 引用单个 AAR。SDK 当前仍采用官方静态库加明确的局部源码编译；此发布不代表整个 GStreamer 从源码重编。

进入本目录构建：

```powershell
.\gradlew.bat :app:assembleDebug :app:assembleRelease :app:verifySdkDistribution
```

默认仓库路径为 `../build/repository`。复制示例或改用其他真实仓库时显式传入路径/URL，例如：

```powershell
.\gradlew.bat -PplaybackMavenRepository=D:/sdk-delivery/repository -PplaybackSdkVersion=0.1.0 :app:assembleDebug
```

`playbackMavenRepository` 只控制 PlaybackSDK 坐标的独占仓库。Google/Maven Central 用于构建工具及传递依赖；本地仓库不等于所有依赖离线可用。迁移到已配置的远程 Maven 时更换仓库 URL；源码 Git 地址不能用作 Maven 地址，不在示例中保存凭据。产物缺失直接失败，不回退源码工程。

release 启用 R8/资源压缩，并采用 SDK 随 AAR 交付的 consumer rules；没有用保留整个 SDK 或关闭压缩来简化验证。示例两个变体均用本机 debug 签名，方便安装对照，不是用于生产发布的签名方案。`verifySdkDistribution` 报告解析到的真实 Maven 模块/AAR 与传递依赖，不把成功编译等同于运行通过。

## 使用与生命周期

安装 `app/build/outputs/apk/debug/app-debug.apk`，桌面入口为“Playback SDK 示例”。选择本地视频后可播放/暂停、停止、精确定位、0.5/1/2 倍速、整段和标记 A/B 循环、GPU 灰度、静音、暂停下一帧、PNG 截图及实际输出录制。

也可输入 HTTP/HTTPS MP4 直链，点“播放网络视频”。网络与本地复用同一个播放器和控制，状态显示缓冲百分比，准备期间仍可暂停/停止；不是输入视频网站页面。HTTP 默认只为 `127.0.0.1`/`localhost` 放行，供显式 `adb reverse` 验证；使用其他 HTTP 域名时由宿主修改自己的域名配置，不能全局打开明文。HTTPS 使用 SDK 交付 CA，不自动导入 Android 自定义信任；3xx 不自动跳转，需提供最终直链。详细范围及可控网络测试入口见 [网络播放](../docs/network-playback.md)。

示例页面的网络入口使用普通 `loadNetwork`，不展示多段缓存；独立测试源集中的 `SessionCacheChecks` 使用正式 `loadNetworkWithSessionCache` 和 `sessionCacheRanges` 验证接入。宿主需要自行实现多段进度条，接口契约与限制见[会话缓存接入](../docs/network-playback.md#会话缓存接入)。

选择文件使用系统 `ACTION_OPEN_DOCUMENT`，不申请广泛存储权限；IO 打开描述符，公开 `load` 返回后关闭调用方 fd。自然播放结束后 SDK 已释放管线；再次点播放由示例显式重新 load 当前 Uri，不直接向空会话发 play。Surface 由 Activity 绑定/解绑；离页停止且不自动恢复，最终 `close/awaitReleased`，不把 SDK 会话移到后台服务。窗口仅在当前可见页面保持亮屏，不修改系统电源/日志配置。

PNG 和完成的 MP4 在本应用外部专属目录的 `captures`、`recordings` 中；取消或失败清理未完成输出。它们不是相册发布示例，宿主应按自己的保存/权限策略处理交付文件。录制使用 640×360 固定画布，保留当前播放的效果/速度/静音；示例未提供字幕选择/录制文字叠层、裁剪及产品化 UI。SDK 已有相关能力不等于本示例覆盖所有功能。

## 自动交付验证

在 SDK 根目录显式执行，测试所需技术片源由 FFmpeg 生成，无需业务视频。需要 FFmpeg/ffprobe；设备验证的独立成品分析还需 numpy。

```powershell
# 只复制 Maven/示例和生成技术片源，不执行 Gradle 或访问设备。
python -X utf8 tools/run_sdk_sample_test.py --sdk C:/Users/your-name/AppData/Local/Android/Sdk --prepare-only
# 构建、依赖解析、打包检查和缺失仓库反例；不安装。
python -X utf8 tools/run_sdk_sample_test.py --sdk C:/Users/your-name/AppData/Local/Android/Sdk --build-only
# 仅在明确授权的设备安装两个独立 Demo 变体和测试 APK，运行真实 Surface 回放。
python -X utf8 tools/run_sdk_sample_test.py --sdk C:/Users/your-name/AppData/Local/Android/Sdk --device YOUR_ADB_SERIAL
```

工具将示例与实际 Maven publication 复制到本次隔离目录后构建，核对解析到的 AAR、三份原生库与证书/许可资源；检查 release 的 R8 产物，再以空仓库验证缺失 SDK 会失败。Gradle Wrapper 和普通三方依赖可复用缓存，但 SDK 不能由源码替换或从另一个仓库悄悄取得。

设备回放通过控件事件测试真实硬解 Surface、暂停/下一帧/定位、2× 整段和 A–B 循环、GPU 原色/灰度、公开 PNG 读取、动态录制/取消、停止重载、前后台及最终释放。宿主收到测试就绪状态后，从 adb 启动示例，避免依赖设备的后台启动策略；操作及日志有截止，失败后停止本示例。

选文件请求仅重定向到测试 APK 的选取 Activity，由 Android 真实交付 result 和 content Uri 读取授权。Provider 以独立 UID 提供其私有的生成视频；直接 pread 成功、proc 路径 reopen 被拒的诊断形成权限对照，播放仍只调用公开 load。测试 Provider 仅在测试 APK 中，开放的只有这一份生成片源，不能访问任意路径或用户文件。这个测试不代替系统 DocumentsUI 的实际列表/选取交互。测试 APK 不引用 SDK 内部类或业务工程，不另写 JNI stub。PixelCopy 和独立 FFmpeg 解码核对实际画面/文件，不能证明物理屏幕/扬声器同步或多机型兼容。

输入摘要、解析依赖、APK/原生库/资源对照、构建和设备日志、截图、录制成品及独立分析在 SDK `build/verification/sdk-distribution/<run-id>/`。先查看该次 `result.json`：`PREPARED_ONLY`、`BUILD_AND_PACKAGING_PASS_DEVICE_NOT_RUN`、`PASS` 与 `FAIL` 分开，失败目录不覆盖。不需要为示例接入重复整轮 30 分钟专项；若更改生产交付规则或内核，则按实际影响追加原有回归。

2026-11-09 已在 Android 14 / V2244A 完成隔离运行 `20261109-165700-e99b5b84`：debug 与 R8 release 各九项控件回放、Maven/打包检查及录制成品独立分析 PASS。实际已测 APK 为该次目录 `consumer/app/build/outputs/apk/` 下的 `debug/app-debug.apk` 和 `release/app-release.apk`；设备当前安装的是 release 示例。跨 UID fd 修复、五组旧功能回归及未关闭的诊断边界统一见 [Android 集成](../docs/android-integration.md#maven-独立接入与描述符兼容修复2026-11-09)。
