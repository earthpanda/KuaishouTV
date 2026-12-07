# Android 集成

本轮 HTTP/HTTPS MP4 直链入口、明文/TLS 策略、源取消与实际结果统一见 [网络播放](network-playback.md)；调速事件跨普通 seek 的修复见 [调速](rate-changes.md#调速事件与-reset-time-flush2026-11-09)。下方 11-09 Maven 接入结果保留当时版本，不作为新版验证结论。

## 音频输出设备切换（2026-11-11，进行中）

用户说明测试时正在切换耳机与手机，并确认播放应服从既有播放意图及音频焦点：该播放时继续，用户暂停或失焦时保持暂停。专项中 Android 报告输出设备切换并断开 AAudio，SDK 自有 `playbackaaudiosink` 将 -899 作为终止性错误，控制线程随之清理整条管线；旧 AAR 也有设备切换后同类失败，属于既有输出设备切换恢复缺口。首次失败是否由同一切换触发尚未查实，日志没有设备名称，不能将设备 ID 直接映射成耳机或扬声器。

基线 SDK `547d1f6`、App `7f733b8`、模板 `f23c2b2`。允许在 SDK 音频输出层恢复已经断开的设备流；必须保留视频/解码/数据源及原有音频焦点和播放意图，不通过重载、seek、强行播放或修改 App 状态掩盖问题。旧音频设备缓冲和计数重置涉及播放时钟、录制的实际音频时间、变速/切轨、暂停/flush 及停止/释放。恢复失败和反复切换需有界，不得丢失真实错误；离页/停止不得启动新的播放。按用户要求以专项为主，覆盖播放中、暂停中切换及中断/失败与相关受影响旧路径；真实耳机切换与软件注入分开记录，未经验证不得宣称全面无缝。

候选实现由现有音频写入线程在 AAudio 断开后重建设备默认流，不选择输出设备，不改音频焦点；暂停时等实际继续播放才重建，连续无输出进展的重建有上限。模拟断开专项 `build/verification/audio-route/20261111-153208-2d505cdd/` 的播放、暂停、倍速、网络、停止、连续断开和其他错误步骤完成，但整轮 **FAIL**：成品在重建后持续静音。随后同一 AAR 的录制定向重跑 `20261111-153736-0dc0739c` 通过，表明现象并非每次出现，不能覆盖原失败。

诊断候选 `20261111-154208-e216e1ee` 再次录制静音，时间记录显示新流位置反复为零时录制已依靠时钟插值提交帧，之后设备实际位置推进时录制时间已落后约 313ms，超过录制编码的 200ms 等待窗口；诊断本身会增加开销，早一次静音是否具有完全相同的逐帧因果尚未独立证实。该问题涉及本轮新增的设备重建暴露了 SDK 自有录制映射对启动停滞的兼容/验证缺口；没有修改 Android 系统或 GStreamer 上游。现将录制消费限定为设备报告已到达的帧，普通播放时钟插值保持原状；最终 debug AAR 已重新编译成功，但用户要求先不验证，因此本修正尚未重跑录制或设备切换测试，也未验收真实耳机/扬声器切换。此前 release AAR 早于本次最终修改，不能当作当前产物。

2026-11-12 用户配合执行一次真实设备切换：使用 debug AAR SHA-256 `1bbb7272b77020760310fbf0d76f677cb9eb7851d3289c7fb6e4405ce8494cb3` 的独立测试进程，在 V2244A / Android 14 播放本地合成音视频，Android 日志显示输出设备 3→5847 并断开原流，随后新默认流重建成功；测试观察到重建后读取 5760 帧 PCM、播放位置和视频帧继续推进，约一秒后测试正常结束并释放。设备位置策略测试亦通过。证据在 `build/verification/audio-route/20261112-104809-65d2a741/`；之前 `20261112-104619-7bfaf33f/` 因监听期未观察到断开而 FAIL，不能推断是否曾切换或是否透明切换。实际设备名称和方向不能仅凭设备 ID 判断；这次只验证单次播放中恢复，未验证物理听感、暂停中真实切换、长期播放或上段录制修正。原上段关于设备切换尚未验证的状态以本段实际结果更新，录制与其他待验收项不变。

随后用户配合反复切换，`build/verification/audio-route/20261112-105028-a518ba91/` 在约 90 秒播放期间观察到 5 次真实设备断开，每次重建成功，重建后播放位置、视频帧和新流 PCM 消费继续，测试正常释放并通过。系统断开日志到 SDK 报告重建成功分别约为 102、64、46、142、92ms；这只衡量日志边界，不代表实际扬声器出声延迟，也不推断设备 ID 对应名称。未测暂停中切换和录制修正。

2026-11-12 后续定向检查：`build/verification/audio-route/20261112-110224-c53e7607/` 中用户在暂停期间切至耳机，确认暂停位置为 614ms 且未提前重建，随后测试进程明确请求播放，检测到新流已消费 PCM、位置与视频继续，最终 PASS；系统日志仅在恢复请求后记录断开，不能据此断言断开发生的确切时刻。录制时用户切换的 `20261112-110504-e46dee23/` 出现 OUTPUT_FAILED 并提前结束，未产生可解码 MP4；系统日志采集文件为空，故无法查实音频错误代码、断开与切换之间的时序，也无法确定问题是原有缺口还是新回归。`20261112-110802-7942eb86/` 的真实录制复测未检测到断开，整项 FAIL，测试期没有观测到音频输出错误；不能把未检测到断开当作通过。独立进程模拟断开的三次录制 `20261112-110724-72b4d251`、`20261112-111017-4b9ab615`、`20261112-111052-63e0d8c9` 均通过独立成品分析，切换前后偏差约 22–40ms，但不替代真实录制切换回归。新增测试进程专用直接日志采集用于后续查因，不修改系统日志配置；本次没有修改或重新构建生产 SDK。

真实录制切换复测 `build/verification/audio-route/20261112-111501-ddc2e824/`：用户实际切换后 SDK 成功重建音频流，录制正常结束并独立解码，30.674 秒成品切换前后均有可测音频，切换后 3 个音画标记偏差约 39.6–40.8ms，原 120ms 断言通过；用户反馈没有明显听到提示音。测试播放器音量设为 10%，切换后仅播放约 3 秒，可能影响听感，但具体原因未确认，录制 PCM 不证明物理扬声器发声。随后将测试播放器音量设为 50%、切换后观察延至 12 秒，`20261112-111700-22d036ef/` 的等待期未观察到音频流断开，整项 FAIL；未确认用户是否实际操作，不能将其作为切换回归结果。首次 OUTPUT_FAILED 的原因仍未查实，不能用这次通过消除原失败。

再次真实录制切换 `build/verification/audio-route/20261112-112016-4b82be11/`：用户反馈切换后听到了声音；SDK 进程日志显示音频重建成功，录制正常结束，独立解码 25.312 秒成品，切换后 12 个音画标记偏差约 36.2–40.1ms，原 120ms 断言通过。切换后观察约 12 秒，范围仍限于本次设备及场景；先前 OUTPUT_FAILED 的根因仍未查实。

## Maven 独立接入与描述符兼容修复（2026-11-09）

改前 SDK `8878b0d`，发布 AAR SHA256 `114ac3bf28a71681f1a188d635485e3fc2bf30694df131b06cef160b54f9b7df`。独立 sample 的文件选择测试使用另一 UID 的测试 Provider，通过真实 Activity result 授予 content Uri 读取权；该 fd 的 `pread` 成功，而 `/proc/self/fd` 再次 open 明确 EACCES。生产 filesrc 同样失败。证据 `build/maven-sample-provider-diagnostic-instrumentation-6.log`：调用进程 UID 10428，文件 UID 10429；本 App 私有文件的直接读取/重新打开均成功。这证明持有可读 fd 不代表拥有重新按路径打开的权限，不将 EGL 警告或 Maven 打包归为根因。首次旧日志的具体来源未被记录，不将它冒充已确认的同一 Provider。

历史 `21cc7f4` 为修复循环引入普通 fd→proc 路径/filesrc 分流，此实现沿用至本轮；以前测试的可直接访问文件未覆盖跨 UID 授权。因此是既有 native 输入适配与验证缺口，本轮新增 Demo 将其暴露，非独立 Maven 打包回归。修复边界在 SDK 自有 C++ 输入源：直接从已授权 fd 按 offset 读取，保留 demux pull 调度；不将普通文件退回有已知续段问题的 fdsrc，不解析 Uri 为外部路径，不修改 GStreamer 上游或 Android 权限。会话仍复制 fd 并在管线 NULL 后关闭，管道沿用流式 fdsrc。

受影响旧行为是所有本地普通 fd 输入、暂停/定位/逐帧/拖动、倍速与两种循环及停止/切源/释放；已用公开 Maven Demo 的 debug/R8 release 和既有真实 native 回归核对。原源错误被同步状态失败汇总为 OUTPUT_FAILED 的诊断分类缺口另行保留，不把它当成本次读权限原因。

### 本轮实际验证

SDK 在上述基线的工作区修改上执行 `:android:assembleDebug :android:assembleRelease :android:publishReleasePublicationToLocalSdkRepository :android:testDebugUnitTest` 成功，日志 `build/maven-sample-fd-fix-sdk-build.log`。JVM 测试任务为 UP-TO-DATE，未记为本轮重新执行。新版发布 AAR SHA-256 为 `d2c2bca8f0aa27d4cd1cb9bd0d9cd1bb53ca55b4616075e57db727731f331236`；对旧发布只有 `libplayback_native.so` 改变，Java/Kotlin、GStreamer 聚合库和资源字节未变，见 `build/verification/maven-fd-fix-production-comparison.json`。

执行 `python -X utf8 tools/run_sdk_sample_test.py --sdk C:/Users/yelin/AppData/Local/Android/Sdk --device 10.192.34.183:37041`，最终隔离运行 `20261109-165700-e99b5b84` 为 PASS，证据在 `build/verification/sdk-distribution/20261109-165700-e99b5b84/result.json`：

- 独立复制工程的 debug、R8/资源压缩 release 及对应测试 APK 均构建成功；实际解析 AAR 与发布内容一致，POM 的协程传递依赖可用。两个业务变体内三份 so 和 177 份 assets 均与交付 AAR 逐字节一致；空独占仓库的反例按预期解析失败，未从缓存或源码旁路取得 SDK。设备回拉安装包摘要与本地一致。
- Android 14 / V2244A 两个变体各九项控件回放通过：真实 Surface/硬件视频解码、暂停/下一帧/精确定位、2× 整段及 A–B 各跨两次边界、动态录制/取消、自然 EOF 后显式重载重播、停止重载、真实前后台停止且不自动续播、最终释放。跨 UID Provider 的 pread 成功/reopen EACCES 对照仍成立，实际播放通过。
- 独立 FFmpeg 成品分析分别通过：debug 8.966433 秒、release 8.941589 秒，各 349 帧，PTS 严格递增；原色→灰度→原色和有声→静音→恢复的稳定窗口符合原断言。成品、截图、`recording-analysis.json` 和设备日志按变体保存；已查看 release 页面截图，视频及文字控制可见。

共享输入修复后另执行既有 `loops`、`sdk-scrub`、`sdk-steps`、`sdk-audio`、`sdk-subtitles` 五组真机回归，均 exit=0，原断言和阈值保留；结果在 `build/verification/maven-fd-regression/20261109-163616/results.json`。输入层沿用会话 fd 到 NULL 后关闭，回归新增调用方 offset=73 在播放释放后仍为 73 的断言；没有通过移动调用方文件位置模拟随机读取。受测 debug native SHA-256 为 `651dfb7d327c3851301c73b45dbdc8239991b8d0d6eab540e4d9098480ed5c49`。JustSoSo debug APK 已构建但未安装，三份 so 与当前 debug AAR 一致，见使用工程 `build/verification/maven-sdk-final-app-artifacts.json`。两个示例 APK 和 JustSoSo APK 的 ELF LOAD/ZIP 16 KiB 对齐均通过，见 `build/verification/maven-sdk-final-alignment.json`。

测试工具与示例修正另行区分：旧启动等待没有可靠避开设备后台启动限制，确切 OEM 策略未查实，现由 host 在就绪后启动；循环关闭确认不能替代 flushing seek 后输出恢复；前后台必须等实际 onStop，不能用固定 sleep 证明；sample 在自然 EOF 后必须显式 reload，不能直接 play 已清空会话。FFmpeg 原始 RGB 与 stderr 已分开，并保留 VFR 时间基，避免诊断文本混入像素分析。早期失败目录/日志保留，没有删除旧断言、放宽时限或把测试代码修正算作内核修复。

仍有未关闭的诊断观察：最终 debug 日志在暂停定位后首次 2× 时记录两次 `gst_segment_position_from_running_time_full: assertion 'segment->format == format' failed`；release 同场景日志未见。功能回放均通过，但尚未完成旧版同输入对照，不能确定来源或认定本轮新输入造成。静态候选为 GstBaseSink 即时倍率同步时 segment 格式未就绪，仅属推断，未据此修改上游同步实现。系统 DocumentsUI 的实际列表选取、物理屏幕/扬声器、多机型及历史未查实问题仍单独验收；本轮交付结论限于上述产物与场景，不宣称日志无异常或播放器零回归。完整 GStreamer/Cerbero 源码重编继续按用户决定暂缓。

SDK 源码仓库为 https://gitee.com/lin-dream/playback-sdk。克隆后已包含 `third_party/gstreamer` 和 `third_party/cerbero` 的普通源码文件；`prepare_upstream.py --sources` 仅检查它们，不再下载上游仓库。Android 预编译开发输入仍需按根 README 准备。当前默认构建使用官方静态核心，除下文直接编译的 pitch、GstBaseSink、input-selector、qtdemux、souphttpsrc 和 Android MediaCodec 音视频解码适配外，修改 `third_party` 后需单独重编内核并选择新产物，不能将 Gradle 的 SDK 源码模式误认为上游内核已全量源码编译。维护方式见 [上游源码管理](upstream-sources.md)。

Gradle 源码模式，在宿主 settings.gradle.kts 显式配置：

```kotlin
includeBuild("../PlaybackSDK") {
    dependencySubstitution {
        substitute(module("com.ai.media:playback-android")).using(project(":android"))
    }
}
```

引用 `implementation("com.ai.media:playback-android:0.1.0")`；宿主如确需通过 support 暴露 SDK 类型，用 api 并登记耦合。技术演练可用 debugApi，release 不包含该依赖。正式产物模式改用 SDK 发布目录或已发布的 Maven 仓库，不依赖源码 checkout。

独立产物消费的实际工程为 [sample](../sample/README.md)。先显式发布至 SDK `build/repository`，示例用 `playbackMavenRepository` 选择文件仓库，并将 PlaybackSDK 坐标限定到该仓库；其余依赖从正常依赖仓库解析。它有独立 settings/Wrapper，能够复制到其他目录构建，不采用 composite、`flatDir`、业务类或手工拼接 coroutine jar。远程 Maven 后续提供真实地址即可更换仓库配置；当前没有对外 Maven 服务或发布凭据。

本轮交付验证基线 SDK `8878b0d`，先保留原发布产物；发现本文首节的 fd 兼容缺口后扩大 native 输入修复范围，公共 API 与旧播放契约继续保持。新增示例、公开 API 消费回放、打包摘要核对与文档。验证 debug 与开启 R8/资源压缩的 release，对隔离消费工程实际解析的 AAR、APK 内原生库及证书/许可作字节对照，模拟 SDK 产物缺失须明确失败。设备只安装独立 Demo，使用真实 Surface/AAudio，通过控件事件回放基础控制、循环/灰度/截图/动态录制与取消释放；实际测试 Picker/Provider 的 Android Uri 授权与系统 DocumentsUI 列表交互、物理输出、多机型分别记录。具体本轮结果另见首节，不沿用旧专项通过结论。

```kotlin
val player = AndroidPlayer.create(applicationContext)
player.setSurface(surfaceHolder.surface) // Main，Surface 有效时
// fd 由调用者在 IO 打开；load 在返回前复制描述符。
player.load(fd, PlaybackOptions(decoderMode = DecoderMode.HARDWARE_ONLY, videoEffect = VideoEffect.GRAYSCALE))
fd.close()
player.setVideoEffect(VideoEffect.NONE) // Main，下一视频帧恢复原色，不重载。
// 按 lifecycle 收集 player.state；原生只发快照，像素处理在 C++。
player.pause()
player.stop()
player.setSurface(null)
player.close()
player.awaitReleased() // suspend，确认实际退出；不要阻塞 UI join。
```

真实完整调用位置为 JustSoSo 的 debug MediaPlaybackActivity / MediaPlaybackViewModel。没有填充假视频地址，也不替使用方申请广泛存储权限或默认播放。

视频显示/效果默认标准为硬解优先 → GPU 纹理 → Shader → 渲染，详见 [GPU 视频处理](gpu-video-processing.md)。GRAYSCALE 已替换 CPU 逐像素滤镜。上例严格要求硬解 GLMemory 输出，失败会报错；AUTO 可选择软件解码器，GPU 处理本身不等于硬解。load 选择初始效果，setVideoEffect 通过已准备的 Shader 参数在下一帧生效，不重载、不 seek、不重建解码器或音频；暂停保留当前帧直到产生下一帧。命令可因状态/邮箱被拒绝，快照 videoEffect 为原生确认参数；异步错误仍在 failure 报告。debug 另用 PlaybackVideo 核对 decoder_output/filter_caps/shader_ready/effect_changed；处理计数只统计启用灰度的绘制，不是实际显示计数。

## 本地基础控制

```kotlin
player.setVolume(0.35) // Linear gain, independent of Android system media volume.
player.setMuted(true)
player.setMuted(false) // Keeps 0.35, rather than restoring 1.0.
player.seekTo(12_345, com.ai.playback.SeekMode.ACCURATE)
val format = player.state.value.mediaInfo
```

上述命令仍需检查 `CommandResult`，Accepted 表示入队；音量/静音实际确认在 `state.volume/muted`，异步失败在 `failure`。音量 0–1，拒绝 NaN/无穷和越界，不实现超额放大；播放实例的设置跨 stop/load 保留，close 后不自动持久化。正常媒体使用 playbin 的 volume/mute，测试源使用单个 volume 节点，复用已有输出线程。

`SeekMode.FAST` 是默认值，使用 FLUSH | KEY_UNIT，可能落在目标之前的关键帧；`ACCURATE` 使用 FLUSH | ACCURATE，解码并丢弃到指定时间，成本与 GOP/格式相关。两者均可能重新缓冲，保持当前播放/暂停意图与已确认速度；这与保留视频管线、仅清理旧音频 PCM 的倍速路径不同。`PlaybackOptions.startPositionMs` 和 Surface 恢复使用精确模式，恢复失败明确报告，不自动无限重试。

`MediaInfo` 来自当前已选流的 caps/tags，包含编码标签、尺寸、帧率、像素宽高比、旋转、音频采样率/声道及发现的轨道数量；不代表所有轨道均可播放。未发现的字段为 null，VFR/未知帧率不伪造；音频字段描述进入输出转换前的协商格式，不等于设备最终 PCM 格式。`displayAspectRatio` 结合像素比例与旋转；视频 sink 自动采用旋转 tag。当前不包含镜像方向、HDR 色调映射或轨道切换 API。媒体信息复用既有 500ms 控制定时器，仅在变化时发回，不增加探帧、像素读回、额外线程或逐帧日志。

全屏、适应/裁剪和 Insets 由宿主 View 拥有；改变窗口不能重新 load 文件或另建时钟。JustSoSo 验证页保留同一个 SurfaceView，以统一缩放与父容器裁剪实现填满；必须在目标 Android 设备核对 Surface 裁剪、纵横比例和旋转效果。SDK 不保存业务历史，也不强制横屏或后台播放。

需要减少首次进入播放器时的初始化等待，可在用户浏览内容时从协程调用 `AndroidPlayer.initializeRuntime(applicationContext)`。它复用 `create` 原有的进程级初始化和互斥锁，在 IO 线程加载原生库并初始化 GStreamer；不创建播放器、不打开媒体或网络、不申请音频焦点，也不主动分配视频解码器。重复或并发调用复用一次成功初始化，失败可由宿主记录并稍后重试。初始化仍消耗 CPU、内存及本地资源，并非零影响；该新增 API 尚待本轮设备验证。

## 音画同步诊断

整段与 A–B 区间的 API、生命周期和原生验证见 [循环播放](interval-loop.md)。它不依赖教学视频；页面可用现有本地文件启用整段或标记 A/B，SDK 以 `state.loop` 确认。定位退出 A–B、保留整段循环。循环续段的 segment/first_buffer 日志每路至多十秒一组，flush 后首段保留，不会因短区间逐轮刷屏。

debug AAR 的自有 native 层通过 `PlaybackSync` tag 输出诊断。沿用现有 500ms 控制定时器，正常 PLAYING 每十秒最多输出一条合并快照，暂停不周期输出；进入 PLAYING 后允许下一次 tick 输出新快照。QoS 仅在收到新增消息时汇报，在暂停/释放边界补报尚未输出的增量，不重复历史统计。load、状态、seek/倍速、缓冲边界和释放事件仍独立记录。只在音视频 sink 的输入 pad 记录时间戳和计数，不复制/修改 buffer，不逐帧写日志，不创建额外工作线程。release 的 observer 方法为空，不安装 pad probes。

### 切源诊断增量（2026-12-02，待构建和设备验证）

针对灯塔 TV 切换视频时的等待，debug 源码新增进程内递增的 `trace_id`，关联一次 load 的状态、首个 sink 输入 buffer、缓冲及释放；`since_load_ms` 使用单调时钟。`PlaybackSwitch` 的 `surface_begin/end` 记录是否有旧/新窗口、是否选择保留暂停管线、是否使用会话缓存、此前是否准备及播放意图，以及同步处理耗时。`play_command`、`stop_command` 是 native 消费到命令的时间点，不等于屏幕出帧或完成释放。日志不包含媒体地址、请求头或账户数据；首个 sink 输入和 PLAYING 均不能证明物理屏幕已显示首帧。

新增日志仅限 `PLAYBACK_DIAGNOSTICS` 调试构建及其既有诊断路径，不改变生产切源、重绑、缓冲和回收策略。灯塔 TV 原 AAR SHA-256 为 `9d27523df62099a387c96899fc3262cb64d0ef283ac651c469ff8be2a1d037d9`，其 ARM64/ARMv7 native 库均不包含 `PlaybackSync` 诊断字符串；与本工程原有 2026-11-26 debug/release AAR 的 classes 和 ARM64 native 哈希均不同，源码版本尚未确认。诊断版 `:android:assembleDebug --no-daemon --offline` 构建成功，AAR SHA-256 为 `0846c3fc2ff749e62b42b7fbbfdb468aded566809c52865ecd61fae42ed4d9bc`。宿主通过临时构建配置使用诊断 AAR，未覆盖原有 AAR；实际 APK 中 ARM64/ARMv7 的四个 native 库与诊断 AAR 一致，APK SHA-256 为 `01c9edd82da14c0dd84871c1b012f0c9da82f469635369aba2a6dbef397dae6c`。按用户要求本轮暂不运行单测；原生构建变更的设备播放和旧路径回归仍待验证。

首次构建诊断版 ARMv7 时，`playback_eventqueue_patch` 的头文件路径被硬编码为 ARM64，编译器因错误的 GLib 整数宽度报告移位和截断警告。`Android.mk` 已改为使用按目标 ABI 选择的 `GSTREAMER_ROOT`，ARM64 仍指向原路径；ARMv7 输入路径得到纠正。现有灯塔 AAR 的构建来源不明，不能把此构建缺陷直接认定为已安装版本的运行时根因。该原生构建变更影响 debug/release 的对应组件，设备行为和旧路径回归尚待验证。

本轮 ARMv7 `event_queue.o.d` 已确认使用 `armv7` 的 GLib 头文件和 `glibconfig.h`，两 ABI 的诊断 AAR 编译成功。诊断 APK 于 2026-12-02 安装到当贝电视 `armeabi-v7a`，设备上 APK 的 SHA-256 与上述构建一致；安装后设备进入屏保，尚无本轮播放或切换数据。其他功能回归和单测按用户要求后续再执行。

用户随后在当贝电视以同一诊断 SDK 测试单播放器切源：截取的 8 次进入 PLAYING 用时 1.55–2.75 秒，另有一次约 8.19 秒；这些不是物理屏幕首帧时间。一次请求的上游响应在发出播放命令后约 7.3 秒到达。此前一次旧管线未在业务层等待期间确认释放，之后新实例出现 `OUTPUT_FAILED`、EGL 上下文无效；两者是否具有因果关系仍待对照。用户要求将当前 SDK 作为灯塔 TV 后续依赖：正式 AAR 构建成功，SHA-256 `363e46f7e2bb47b4159b7f84887fb3be964f74a4ff5776101cf0e0a6eeca3ea4`；宿主 debug/release 分别接入当前源码构建的 debug/release AAR。正式包不包含上述 debug 诊断标记；正式 AAR 的设备回归仍待执行。

单播放器的通用候选包括在同一输出和播放器上直接提交新来源，以及通用、受限容量的可复用媒体首段预取；现有 `loadNetworkWithSessionCache` 的缓存仅属于当前来源会话，stop/load/close 时清理，不能当作多视频共享预取缓存。这些均为待验证方案，需覆盖真实片源、服务端 Range/重定向、快速连按、取消、失败和释放；路线排序、选择前后视频及界面过渡由业务层负责。

连接手机后，先用 `adb shell pidof -s com.ai.justsoso` 取得当前应用 PID，再代入下面的 `12345`。应用重启后需重新取 PID。日常查看当前进程 INFO 以上日志，可排除系统 Codec2 的逐帧 Verbose/Debug 输出，同时保留其他 tag 的警告/错误：

```powershell
adb logcat --pid=12345 -v threadtime '*:I'
```

集中收集播放诊断时，在播放前开始，播放结束后 Ctrl+C：

```powershell
adb logcat --pid=12345 -v threadtime PlaybackSync:I PlaybackSwitch:I PlaybackAudio:I PlaybackVideo:I '*:W' > playback-sync.log
```

这些参数只过滤查看/保存结果，不修改设备全局日志设置，不屏蔽其他组件的 WARN/ERROR。深度排查时另保留同一进程的未过滤原始日志，不能把过滤后的安静当作异常已解决。

| 字段 | 含义与解释限制 |
|---|---|
| `generation`、`event` | 区分不同来源；load、管线状态、seek 接受/拒绝、clock_lost、eos、pipeline_end 标记用于分段分析 |
| `event=buffering` 的 `buffering_pct`、`messages` | 保留开始/完成边界，中间每秒最多一次；messages 为本条合并的缓冲消息数，百分比未伪造 |
| `event=pipeline_released` 的 `elapsed_ms`、`null_result` | 实际请求 NULL 并释放管线引用后的时长和 GStreamer 返回值，不把 pipeline_end 开始标记当作已释放 |
| `PlaybackAudio` tag 的 `prepared`、`closed` | 记录 AAudio 实际协商的 rate/channels、设备缓冲和关闭结果/耗时；不等于实际发声时刻 |
| `rate_instant_request/accepted/rejected` | 内核即时倍速命令与接受/拒绝；不改变位置、不清视频，音频局部清理见倍速契约；接受不等于已在屏幕/扬声器呈现 |
| `event=segment/first_buffer` | 每次 segment 的 start/time/base/rate/applied_rate 和首个输入 PTS；用于核对倍速/seek 边界，不逐帧记录、不等于物理呈现 |
| `clock_running_ms` | pipeline clock 减 base time；不是媒体文件中的原始 PTS，暂停/重新选钟时结合状态读取 |
| `media_position_ms`、`rate`、`buffering_pct` | 当前位置、速率和缓冲百分比；seek/倍速前后的样本不可当作正常漂移直接比较 |
| `instant_rate_notice/first_input_after_rate` | 两路是否收到即时倍率事件，以及后续首个入口 buffer 的等待时间；不能当作实际显示/发声延迟 |
| `event=sample` 的 `video_pts_ms/audio_pts_ms`、`video_running_ms/audio_running_ms` | 同一条快照中的两路 sink 最新输入 PTS，以及普通 segment 的 running-time；对应的 `video_instant_override/audio_instant_override=1` 时 probe 不持有内部同步 anchor，running_ms 输出 -1，避免用旧 segment 误判同步 |
| `event=sample` 的 `video_*/audio_*`：`attached`、`segment`、`age_ms`、`buffers` | 分别为 probe 是否附着、segment 事件编号、距离最近输入样本的时间和本管线累计 buffer 数；flush 后清除旧时间样本，未附着/尚无样本与已有数据分开判断。取代旧的两条 `event=input` 日志 |
| `event=qos` 的 `scope`、`jitter_ms` | 分开标记 video_sink、audio_sink 和 upstream_or_other；QoS 的 jitter 来自该消息源，正值通常表示错过目标时刻，不能当作两路音画偏差 |
| QoS `messages`、`new_messages`、`age_ms`、`processed`、`dropped`、`stats_format` | 本管线累计消息数、本次新增消息数、报告年龄和最近报告的处理/丢弃统计及其 GStreamer 格式；无新增消息不输出。不同来源/格式的统计不可相加，未发 QoS 不等于没有异常 |

日志明确标记 `boundary=sink_input_not_presentation`：视频在这里尚未完成等待/显示，音频可能进入设备缓冲；两路最新入口样本也不保证是同一呈现时刻。因此不输出伪精确的 `av_delta` 或自动“同步通过”。这些日志可定位持续供帧不足、迟到/丢帧、缓冲和 seek 后异常等同步风险；片源原有偏移、屏幕扫描输出、扬声器/蓝牙延迟仍需有已知闪光/蜂鸣时间点的同步片源和实际观看/录制校验。

建议使用同一片源，先正常 1× 连续播放，再单独测试暂停/继续、seek、0.5/1.5/2×，每次记录实际解码器与是否开启灰度。debug 日志无文件名、路径、URL、像素或音频内容，不自动保存或上传；收集后由测试者保管。

倍速回退来自旧 FLUSH|KEY_UNIT；精确 seek 虽避免关键帧回退，仍会清空缓冲。本轮以 INSTANT_RATE_CHANGE 替换倍速 seek，start/stop NONE，由 GstPipeline 协调输出；未准备或不支持时明确拒绝，不回退到 seek。替换仅处理 SEGMENT 的 scaletempo，使用 SoundTouch pitch 只补偿输出音高，普通 seek 保留 segment.rate，避免音频重复变速。按最新需求，调速时在音频串行边界丢弃旧算法/ringbuffer/设备 PCM，保留最新映射、共同播放时钟及原 PTS，不清视频；丢弃区间可暂时无声，不提前播放后续音频来填空。接受回调不能作为清理已完成、严格下一帧或物理音画同步证明。实现、原生 PCM 与设备验收方法见[倍速切换](rate-changes.md)。

音频输出为源码内 `playbackaaudiosink`，通过 Android 26+ AAudio 写入 PCM；GStreamer 仍负责音频时钟、解码、速率转换及 SoundTouch 节点。写入及状态等待有界；当前候选在设备断开后尝试有界重建，其他输出错误及重建失败仍上报并停止，无 OpenSL 自动回退，候选验证状态见本页首节。请同时采集 `PlaybackSync`、`PlaybackAudio` 和实际进程的系统 ERROR/WARN，核对自然 EOS、暂停/恢复、seek/倍速、切源和退出；不要只过滤自有 tag 后声称系统错误已消失。

实现注意：AAudio 启动阶段要先喂 PCM，不能等待 STARTED 再写首帧。零写入表示暂时没有容量，按 20ms 分片、约 250ms 总截止检查中断；设备断开按本页首节有界恢复，其他实际错误不重试。时钟的 delay 查询只读取独立快照，利用设备单调时间戳估算已消费帧并限制在已提交帧内，不等待 PCM 写锁。普通暂停中断本段写入的行为遵循 GstAudioSink 的 ringbuffer 合同，不承诺逐采样无损的暂停或物理音画同步验收。

2026-11-02 已重新构建 debug/release AAR 和本地 Maven publication，24 个插件/5 个 JNI 输入核对通过，arm64 ELF 16 KiB 对齐、175 份上游许可/证书、debug/release 诊断分离通过，最终产物与源码校验见 `build/verification/aaudio-fix-artifacts.json`。JVM 9 项状态测试为 UP-TO-DATE，未把它们当作 AAudio native 测试。JustSoSo 在 Android 14 / V2244A 上完成三个连续有声 EOS 和最终 APK 一个 EOS，视频 sink 输入约 59.9 buffers/s，管线释放 139–160ms，无原 OpenSL 锁超时或新 AAudio 错误；暂停/恢复、0.5×/1×/2×、seek、切源、停止和退出已回归。完整设备原始证据位于使用工程 `build/verification/device-playback/aaudio-fix-analysis.md`。厂商 Codec/GL/videobalance 警告仍有保留，其他设备与物理音画同步未验收；首轮失败的启动/写锁实现未计入合格回归。

## 非 flushing 循环的局部源码构建

网络阶段另从 `mp4_demuxer.c`、`http_source.c` 编译仓库 `qtdemux.c`、`gstsouphttpsrc.c`，分别派生 isomp4 与 soup 归档并只替换同名对象；原封装/导出、soup 辅助对象及 libsoup 库不替换。读取超时、零重试、取消与 HTTP push 时间段的根因和结果见 [网络播放](network-playback.md)。Windows NDK 输出显式使用正斜杠依赖目标，包含的上游源码变化可触发增量重编，debug/release 分目录。

`android/src/main/cpp/pitch_element.cpp` 直接编译仓库内 `third_party/gstreamer/subprojects/gst-plugins-bad/ext/soundtouch/gstpitch.cc`，使用独立 GstPlaybackPitch 类型及符号，链接同版开发包已有的 libSoundTouch.a；无需新增依赖或重编全部 GStreamer。该局部修改处理 SEGMENT_DONE 尾部排空、新 SEGMENT 时间戳重置，以及恒等速率下整数时间戳保真。官方预编译 pitch 工厂仍存在，但 SDK 不实例化它。除本节列明的局部构建入口外，其余上游源码的修改仍需完整内核重编；保留原许可和上游基线，不将此局部构建表述为全量源码内核。

普通文件 fd 经 input_uri.cpp 的 playbackfdsrc 从已授权副本直接 pread，保留 demux pull 调度与调用方文件位置，不通过 proc 路径重新打开。Provider 授权描述符与路径权限的缺口及本轮验证见本文首节；非普通 fd 仍为 fdsrc，不伪造可 seek 能力。循环真实输出验收见 interval-loop.md 和使用工程的设备记录。

循环中改变倍速还涉及 GstBaseSink 的跨段时长换算：仓库内 gstbasesink.c 以 elapsed / multiplier 计算真实时长。Android.mk 从源码构建 base_sink.c，由 tools/derive_gstbase.py 在派生的 libgstbase-playback.a 中替换 gstbasesink.c.o，再将该派生库链接到唯一的 libgstreamer_android.so。官方开发包不被修改，不注入第二个 BaseSink 类型、不访问预编译对象私有布局。上游升级时归档成员清单或链接格式不匹配将直接失败，不能悄悄链接回未修复的原库。

音轨/循环修复还由 `amc_audio_decoder.c` 编译仓库中的 `gstamcaudiodec.c`，以同一工具的 `--member gstamcaudiodec.c.o` 生成 `libgstandroidmedia-playback.a`，只替换该对象后链接同一聚合 so。未选中轨的 NOT_LINKED 保持可恢复，并等待真正的内部排空 EOS；BaseSink 用 `segment.base` 处理切轨重发时间段，避免对前进的 position 重复变速换算。实际修改在上游 C 源码和构建接入，完整 GStreamer/Cerbero 重编仍未执行。

以下两段及随后七组结果记录切轨主动清旧数据之前的历史基线；当前实现与验证见后文“切轨延迟与输出边界”。

MediaCodec PCM 测试的输出等待按请求速率折算队列媒体时长，并计入实测最大在途音频块、测试 sink 的 100ms 缓冲和轮询周期，按管线音频时钟检查；墙钟另有两倍预算的有界 watchdog。静音测试输出的相对 sleep 会让其音频时钟受调度开销影响，保留既有捕获节奏，不能直接与墙钟混用。原固定 3 秒误把 queue 的 max-size-time 当成整条输出链路截止；旧失败证据、选择器自己的 3 秒墙钟截止及原 PCM 音调/静音间隙断言保留。该等待只用于确定何时采集新音轨稳态；不是 SDK 承诺即时发声，1× 下仍可能听到约 3 秒旧队列尾部。

2026-11-04 在 V2244A / Android 14 上执行完整 `--headless --amc-audio-only` 回放 76.68 秒通过：每轨实际为 `amcauddec-c2androidaacdecoder`，默认/选择 PCM 为约 440/873Hz，A–B/整段、2×→1×、单/双轨自然 EOS 和释放通过。最终 1× 切回轨道的输出等待为 3156ms 墙钟 / 3020ms 音频时钟，默认 PCM 随后恢复；A–B 稳态窗口仍测得 66ms 短静音，不承诺切轨无缝。证据 `build/amc-audio-final-complete.log` 与 `build/amc-audio-final-complete-inputs.json` 包含前后 Awake、三份实际生产 so/测试 DEX/夹具的手机与本地 SHA 校验。它是生产音频 bin 的静音 PCM 验证，视频为软件/fakesink，不代替生产 JNI/GPU、业务页面或扬声器验收；其余旧流程回归单独记录。

随后以同一三份生产 so、测试 so/DEX 串行执行七组旧回归全部通过：FFmpeg 音轨、生产 JNI/硬解/GPU 音轨、软件/GPU 拖动、软件/GPU 逐帧，以及完整循环/倍速/静音/定位/EOS。证据为 `build/prepared-{audio,sdk-audio,scrub,sdk-scrub,steps,sdk-steps,loops}.log`，每组包含输入 SHA 和前后 Awake；既有音轨版本日志保留在 `build/audio-tracks-before-dropout/`。最终 GStreamer so SHA-256 为 `6dc00f1c76b415ae602c14c9e225f6132ca68680ef8dec9678cb0a0c3ed7decf`，与 debug AAR/接入 APK 一致。release AAR/Maven 仅构建及静态核对，未单独设备回放；本轮仍测得约 108–116ms 切速短静音，不把本机回归扩展为扬声器/多机型/长时间验收。
## 暂停后下一帧

可定位的非实时视频暂停并准备好输出后调用 `stepForward()`；主线程同步返回 Accepted 仅表示入队，观察 `state.frameStep` 的 COMPLETE/END_OF_MEDIA 才是该操作的内核结果。`framePositionNs` 是实际视频样本映射后的媒体时间（纳秒）。操作期间拒绝另一次步进、播放/定位/倍速/循环重配，停止、切源和释放可取消。普通/全屏使用同一状态，不重建 Surface。按实际输出帧推进，保持暂停且不发声，支持循环跨界；无循环到末尾保留最后画面，播放从头重播。实现、静态及原生验证边界见 [frame-stepping](frame-stepping.md)。

## 拖动主画面预览

触摸按下调用 `beginScrub()`，移动调用 `scrubTo(ms)`，松手调用 `endScrub(ms)`，ACTION_CANCEL 调用 `cancelScrub()`。所有 API 在主线程使用；只更新滑块不能代替 SDK 定位。SDK 在已有控制线程合并目标并限频，App 不再创建 seek 定时器。普通/全屏共用一个会话和 Surface；隐藏正在拖动的 SeekBar 前取消其手势，宿主停止仍调用 stop。

准备好且可定位、时长已知的视频才可开始。`state.scrub` 携带操作 ID、DRAGGING/SETTLING/COMPLETE、最新目标及实际帧媒体时间；Accepted 是入队，最终 COMPLETE 才确认准确定位后的 preroll。拖动静音暂停，松手恢复原播放意图；显式暂停/失焦或取消保持暂停。开始时退出 A–B、保留整段循环与速度；拖动中不允许播放、普通定位、倍速、逐帧或重配循环，停止/切源/释放仍可执行。算法、截止、关键帧限制与验证入口见 [video-scrubbing](video-scrubbing.md)。


## 音轨发现与切换

`state.audioTracks` 返回当前来源的音轨（generation、index、title、language、codec）；使用该列表中的对象调用 `selectAudioTrack(track)`。候选与生效值分开：Accepted 仅为入队，pendingAudioTrack 表示等待，selectedAudioTrackIndex 是 playbin combiner 确认的实际选择。未知标签保留空值。列表最多 64 轨，字段截取到 256 个 Unicode 字符，通过有界 Base64/UTF-8 传递，中文及补充平面字符不会经 JNI modified UTF-8 丢失。

`audio_tracks.h/.cpp` 独立维护查询与选择，Session 复用既有控制线程，播放时每 20ms 检查一次、3 秒截止、不重复设置；暂停时停止高频检查并保留等待，播放后再确认。上游 input-selector 的 pending_active_sinkpad 由流线程异步提交，不能在 g_object_set 后立即读回就判断失败。确认同时等待选择器和新轨输出边界，但不证明扬声器此刻已物理发声。播放/暂停均支持，保留静音、音量、倍速和循环；选择由 playbin/selector 处理；切换后丢弃输出队列的旧轨数据，在串行的新 STREAM_START 处发送音频局部 FLUSH_START/FLUSH_STOP(reset_time=false)，清理转换器、SoundTouch 和输出 ringbuffer/AAudio，保留即时倍速映射。视频不重新 load、全局 seek 或重建 Surface/解码器。未提供语言自动偏好、无缝音轨拼接或业务持久化。

切换等待期间拒绝定位/逐帧/倍速/循环重配，允许播放/暂停；硬解暂停时可延后至播放确认，不能自动播放或伪报完成；拖动/逐帧时拒绝切轨，暂停/失焦/停止/切源/释放仍可用。来源代次与操作 ID 拒绝迟到回调，解除 Surface 或失败时取消等待。原生失败返回 AUDIO_TRACK_UNAVAILABLE，输出/解码异常沿用当前管线失败路径，无自动重试。

验证入口：tools/run_native_rate_test.py 的 --headless --audio-only（真实 playbin、FFmpeg 音频解码和静音 PCM 捕获，检查 440/880Hz 音轨及 2×/A–B），--headless --amc-audio-only（保持音频默认解码优先级，强制核对实际工厂为 MediaCodec AAC，通过 stream-id 对应音轨/解码器，检查实际 PCM 与选中轨稳态错误增量），--headless --sdk-audio-only（生产 JNI、硬解/GPU、中文标签及来源隔离，不逐轨采集 PCM）。这些模式共用有界测试目录，顺序执行；AMC PCM 模式的视频仍是软件解码/fakesink，不代替生产 GPU/AAudio 或扬声器验证。观察器保留原始错误，不能以屏蔽 not-linked 或仅有选择确认代替声音证据。测试线程、像素回读和 PCM 捕获只存在测试源集。设备未通过时不能将 JVM/构建结果标为已验收，具体结果见使用工程采用记录。

### 切轨延迟与输出边界

`audio_cutover.h/.cpp` 是音频输出的切换状态机：IDLE → WAIT_STREAM → WAIT_BUFFER → IDLE；OOB 切轨请求只修改原子阶段，旧缓冲从既有输出线程丢弃，新流事件在同一串行线程清理音频输出，再等其 STREAM_START/CAPS/SEGMENT 通过。没有控制线程与 writer 并发 flush，也不向 decoder/multiqueue 传播 FLUSHING。真实 seek/停止按原所有者清理，失败截止解除丢弃状态；选择结果锁存到 COMPLETE/FAILED，避免重复 poll 把失败误认完成。音量、静音和播放意图不改，暂停不强迫输出。

playbin 的现有 `audio-stream-combiner` 扩展使用 input-selector 新增的 `active-segment-clock-cache` 模式。预读仍按活跃输入推进，避免备用轨等待播放时钟阻塞解封装准备下一循环区间；所有轨道的缓存按实际播放时钟回收，选中备用轨时一次性消费缓存快照。每轨缓存限制为 64 buffers / 4MiB，缺失或重复时间戳也不能无限增长；暂停期间冻结按时间淘汰，恢复后使用管线更新的 base_time。原有 active-segment/clock 模式的选择契约保留，SDK 读回新枚举确认构建接入，不能静默退回旧内核。

上游 `gstinputselector.c/.h` 处理向上游传播的 INSTANT_RATE_SYNC_TIME，使用管线给出的 actual/upstream running-time 锚点转换缓存回收时间；仅新增模式使用该换算，原 active-segment/clock 模式的等待与回收逻辑保持。reset_time=true 的真实 flush 及 READY 重置映射，保持原始 SEGMENT 供下游统一换速，没有第二套媒体时钟。该对象通过 `input_selector.c` 及 Android.mk 的派生 coreelements 静态库进入唯一 GStreamer so；完整上游重编未执行。

只缩小 playsink aqueue 至 16 buffers / 320ms，解封装等其余队列保留原 3 秒 / 16MiB 有界预算。切轨主动丢弃旧 PCM；新流的串行输出边界清除算法与设备待播数据。先前 pure-clock 候选虽能快速切轨，却阻塞循环预读并引入静音；3 秒 aqueue 候选又被旧的序列化 SEGMENT_DONE 拖住新流事件。这些是本轮候选方案回归，未作为旧稳定版本缺陷或最终交付保留。

缓存回放覆盖备用轨在 wait_running_time 等待中被激活的路径：唤醒后先回放缓存，再送解码头；缓存同时保存 segment seqnum，只有真实换段时才重发 SEGMENT，避免每块 PCM 重置 SoundTouch。播放时钟和即时倍速锚点仍由原管线统一维护。

音频局部 flush 携带 `playback-audio-cutover=true`。源码 BaseSink 仅为该标记保留已有异步状态、延迟协商与 start_time，在 PREROLL_LOCK 下保留 need_preroll/have_preroll 的既有决定，由真实暂停/恢复继续维护，不能从尚未提交的公开 GST_STATE 重算；普通 seek/生命周期 flush 仍走原逻辑。该处理避免清设备数据却误触全管线重新 preroll；不将未知延迟强制改为已协商。GstPitch 在转发 GAP 前先排出 SoundTouch 尾音，避免 AudioBaseSink 等到 B 才让尾音通过；GAP 后的下一块 PCM 重新按 PTS 锚定。这两处均通过已有局部源码构建进入实际产物，未修改系统 MediaCodec 或驱动。

80ms 媒体队列在 2× 只提供 40ms 实际预读，覆盖不了本机约 100ms 的异步解码换段与处理器准备；现保留 320ms 媒体预读（2× 为 160ms），切轨输出门仍丢弃旧数据。selector 在新增模式下按有效 SEGMENT 裁剪 GAP，保留序号与其他事件字段，不让终点外事件占据队列。原 active-segment/clock 模式不采用该裁剪扩展。

PCM 时间戳进一步证实异步 MediaCodec 的尾部 GAP 可在最后约 150ms 媒体 PCM 送完前进入输出；仅排空 SoundTouch 仍会让设备等待 B，阻塞尚未送完的解码帧。SDK 输出边界因此最多暂存一个尾部 GAP 区间，在 SEGMENT_DONE/EOS（或下一真实 SEGMENT）前先交给原转换/算法链；根据之后到达的 PCM 末尾裁掉已被覆盖的 GAP；完全覆盖则不再下传，真正缺失的尾部仍保留。真正的 flush 和新 STREAM_START 清除暂存事件。没有新增线程、设备重启、虚构静音填充或无界事件队列。独立原生检查验证剩余 PCM → GAP → SEGMENT_DONE、完全/部分覆盖裁剪及真实 flush 取消。

暂停恢复的旧路径还暴露本轮局部 flush 候选引入的竞争：BaseSink change_state 已放行 preroll，但 GstElement 公开状态尚为 PAUSED；flush-stop 据此重置 need_preroll=true，却没有新的异步状态转换唤醒。新增确定性测试调用真实 BaseSink 状态回调，固定在该提交窗口，改前稳定失败（build/cutover-preroll-window-before.log，need_preroll=1/playing_async=0）。最终方案在局部 flush-start 保留原准备标志，不从公开状态重建；普通 flush 继续执行原异步 preroll，测试同时保护该旧行为。

回到 1× 后再切轨还会重发同一上游 SEGMENT；按旧时间原点重建映射可能需要负 base，原实现将其累计补偿清零，音频被排到未来。现比较上游段（忽略 position）；同一段只更新 position，完整保留已调整映射与锚点，真正换段才按 base 计算。新增确定性检查覆盖 2×→0.5×/1×/2×、重复 position 与下一段连续性。使用此前稳定 APK 提取的 GStreamer（SHA `6dc00f1c76b415ae602c14c9e225f6132ca68680ef8dec9678cb0a0c3ed7decf`）运行同组检查可复现失败，证据 `build/cutover-prior-stable-repeat-anchor.log` 和对应 inputs.json；归类为此前修复的能力/验证缺口，本轮更快切轨暴露，不能仅凭出现时间认定由新缓存模式引入。

新增设备 PCM 检查要求请求后 500ms 内获得连续 100ms 的正确 440/880Hz 新轨音频，覆盖 0.5×/1×/2× 与暂停恢复，且视频不 flush、时钟/时基保持；原音调、非零比例、最大静音和循环断言不放宽。缓存按计数/字节有界、暂停不因墙钟淘汰以及停止释放另有原生检查。

本轮候选失败保留：`build/cutover-gap-drain-failure.log`、`cutover-gap-clip-failure.log`、`cutover-prefetch-first-failure.log`、`cutover-repeat-anchor-gap-failure.log`、`cutover-gap-order-failure.log`、`cutover-tail-order-first-failure.log`、`cutover-tail-covered-gap-failure.log`。它们分别记录未正确处理尾部 GAP、单靠裁剪或预读预算仍不足、重复段丢失累计补偿等问题。最终同源完整回放及七组旧回归见文末；保留这些候选失败，不以局部或历史结果替代本轮验收。

本轮 SDK 34/App 138/model 95 项 JVM 实际执行通过，最终装配可以复用结果；JVM 不覆盖本轮 native 事件顺序/时钟行为。设备回归必须前后 Awake 且输入与 APK/AAR 同源；熄屏时不启动计时测试。业务 APK 由用户自行安装，实际听感、物理音画同步与多机型兼容须单独验收。

### 切轨与即时倍速事件的并发（2026-11-05）

触发条件：双音轨 MKV 首次整段循环后立即 2×，随后切换音轨。改前完整基线可通过，但独立重复第 3 次失败，最早错误是 `aqueue: Failed to push event`，Matroska 随后汇总下游 FLOW_ERROR；不能据此认定片源损坏。原始失败及本轮重复保存在 `build/subtitles-apk-amc-20261105.log`、`build/verification/stability-amc-20261105/whole-baseline-3.log`。

`audio_cutover_test.cpp` 固定真正的音频输出局部 FLUSH_START 窗口，从另一个测试线程经真实 queue 发送 INSTANT_RATE_CHANGE。改前同样出现转换器返回 FLUSHING → queue 事件失败，`accepted=0/delivered=0`，证据 `build/stability-cutover-control-before-20261105.log`。这是可控窗口的因果证据；原先自然失败日志没有记录具体事件类型，不将二者冒充同一条逐事件抓取。历史源码确认 d27a356 增加了输出局部清理，却仅保证与 PCM 串行，遗漏非串行倍速事件；属于 SDK 扩展引入的并发/验证缺口，未实测该提交之前的完整旧版本。

实际修复在 SDK C++ `audio_cutover.cpp`：单会话音频输出边界用同一递归互斥量保护整个倍速事件转发与局部 FLUSH_START/STOP 对。事件真实交给下游，保留其返回值；没有吞掉错误、定时重试、重载或额外 seek。PCM/preroll 不持有此锁，真实 seek/停止的 flush 不等待此锁，保持暂停调速与取消路径。沿用既有线程/时钟/切轨状态机，不增加 API、依赖或 GStreamer 上游改动。

新增检查还要求真实暂停 preroll 时，倍速事件能在恢复播放前送达 sink；断言事件真实送达，允许 GStreamer 合法的 sticky 重发。最初夹具漏发新流 CAPS、且 10ms PCM 不足以通过 SoundTouch 启动延迟，分别失败于未协商/无 preroll；仅补齐测试输入为新流 CAPS 和 1 秒 PCM，原截止不变，失败记录保留在 `stability-cutover-control-after{,-caps}-20261105.log`，不归类为产品故障。诊断 tracer 仅存在测试 so，按 `--event-trace` 启用，只记录下游控制事件失败返回，不增加生产日志。`--headless --amc-audio-only --amc-whole-only` 可聚焦原整段场景，不能替代完整 AMC 与生产 JNI/GPU 回归。

最终设备 V2244A / Android 14 / arm64，`10.192.34.183:37627`：可控窗口、暂停调速及完整整段专项通过（`build/stability-cutover-control-after-preroll-20261105.log`），同场景随后连续 8 次通过（`build/verification/stability-amc-20261105/whole-fixed-summary.json`）。完整 AMC、软件 PCM 音轨、生产 JNI/GPU 音轨、GPU 拖动、GPU 逐帧、整段/A–B 循环/倍速和内嵌/外挂字幕共 7 组回归全部通过；命令 `python -X utf8 build/stability_regressions_20261105.py 10.192.34.183:37627` 复用已准备测试，日志 `build/stability-regression-20261105-{amc,audio,sdk-audio,sdk-scrub,sdk-steps,loops,sdk-subtitles}.log`，前后 Awake，库/DEX/片源 SHA 核对一致。原 PCM/次数/超时/画面断言未改；字幕捕获 1253 张 GPU 画面，独立帧时序/40 句密集字幕仍按原窗口判定。旧循环/倍速回归的一个 PCM 窗口最大静音约 98ms，不宣称所有场景无缝，扬声器听感与多设备仍待人工验收。

debug/release AAR、本地 Maven 及接入 debug APK 构建成功；本轮 native so SHA `a7a96fd935cdd9fd68146b3f4dee523f58ba94e443c9f0915a460fcdcaf3d29a`，debug GStreamer so 仍为 `743f9f1c7bbdbe3421fd5f8a4f806b4763a892c6fe50381ed6a04431df8e1c6d`。最终 APK/AAR/测试库一致，release/本地发布一致，签名与 debug ELF 16KiB 检查通过；源码摘要、版本/库哈希在 `build/verification/stability-amc-20261105/artifacts.json`。静态 source/input 检查通过；本轮无 Kotlin/JNI 协议修改，未重复不受影响的 JVM 测试。业务 APK 由用户自装，本轮未提交/推送或修改系统日志/持久电源设置；不以此单机结果关闭其他机型与物理音画同步的验收边界。

随后实际操作 JustSoSo 页面，确认安装包三份播放库与上述候选一致；整段回环后 2×/切轨完成 4 次，A–B 多轮、暂停保持/恢复、定位、停止/切源和自然结束重播的交互可用。但数字播放捕获发现另一个未关闭问题：反复调速时约 2.60s 静音，内核同期记录音频 `first_input_after_rate elapsed_ms=2640` 及 `AudioBaseSink` 约 +2.611s 的时间戳不连续；关闭视频采集、重新打开片源后，2→1→0.5→1 两轮仍录到约 0.37–0.39s 静音并伴随约 +0.38–0.41s 重同步警告。因此上述七组原生回归通过不代表调速声音连续性已通过。完整业务 UI 操作、9120 张采集画面未检出黑帧的范围及边界记在 JustSoSo `docs/feature/mediaplayback/test-media-playback.md`，证据在其 `build/verification/ui-player-20261105/`。新问题的完整因果链、引入版本及应修改的内核/扩展层级仍待查；本次并发修复提交保留该已知失败，不宣称播放器整体无缝或验收完成。

### 循环排空后的额外等待

原始用途已由 `gstamcaudiodec.c` 的 dequeue 调用前注释确认：部分 codec 在 flushing 时不会自行结束 dequeue，使用最多 100ms 的等待避免 shutdown 死锁。100000 的单位是微秒，这是等待上限而非固定 sleep；正常数据就绪可提前返回。本次保留该超时与运行中中断检查，只在内部 EOS 已确认排空后暂停输出 task，再由已有 flush/重新配置重启；不以缩短超时换取频繁轮询。当前本地 Git 仅有上游源码导入记录，未追溯到最初修复提交/机型，不能将注释用途描述为已复现原 shutdown 故障。

用户接受当前约 80ms 的短过渡，但要求继续查因；未因此放宽既有 PCM 断言。`build/cutover-covered-gap-still-failure.log` 保留 2× 跨循环 80ms 静音/88.22% 非零失败，同生产库加诊断的 `cutover-boundary-input-trace.log` 虽通过，仍不能覆盖间歇失败。下一段请求只耗时约 0.8–1.5ms，解码输入到新段输出却约 114–147ms；`gstamcaudiodec.c` 收到内部排空 EOS 后通知输入线程，但输出 task 又进入一次 100ms 的空 dequeue，下一段 flush 等待其 src stream lock，减少了算法准备余量。

这是既有 Android 音频解码源码的等待策略缺口，低延迟切轨/循环组合将其暴露；没有证据把全部 80ms 都归因于设备调度或 SDK 新缓存。`cutover-drain-task-before.log` / `cutover-drain-task-before-inputs.json` 在相同新测试下确认排空后 task 仍 STARTED，改前失败。现只在真实内部 drain 完成分支，先暂停当前输出 task，再清 draining/broadcast；既有 flush/重新配置继续负责重启，避免通知后暂停覆盖了已启动的新任务。保留原 100ms 运行中超时，不忙轮询、不新增线程，也不修改系统 MediaCodec。实现通过已有 `amc_audio_decoder.c`/派生静态归档进入唯一 GStreamer so，属于上游内核 C 源码层修正。

首轮改后完整 AMC 通过，循环新段输出等待降至约 6–31ms，该切轨跨循环 PCM 窗口最长静音 10ms；证据 `cutover-drain-task-after.log` 与对应 inputs.json。后续同源复跑及七组旧回归结果以最终记录为准，不将单次通过扩展为物理扬声器无缝。


旧 JNI/GPU 音轨回归首轮另在切轨前失败于中文名称断言，证据 `build/cutover-drain-sdk-audio-first-failure.log`。测试专用 `NativeStepSession.java` 的回调先向 events 队列 offer，再向 audioCatalogs/scrubEvents 发布关联 payload；等待线程可能在 payload 发布前已从 await 返回。这是测试夹具原有的跨线程发布顺序遗漏，实际修改仅在测试层将 payload 放在完成事件之前，利用队列的 happens-before，未改生产元数据、不加 sleep、不延长截止，也未删除/放宽中文断言。修正后同库 JNI/GPU 音轨先连续两轮通过（`build/audio-cutover-fixture-publish-repeat.log`），随后全套回放使用重建后的同一 DEX。


随后的完整同库回放保留 `build/cutover-drain-task-final-failure.log` / inputs.json：所有 PCM/切轨/自然 EOS 通过，末项整段循环计数失败，固定观察窗口结束时只有一次 EOF，不能据前两次成功覆盖它。快速切轨减少了操作等待，静态分析指向窗口先于第二次 EOF；测试现保持原 2–5 次断言，增加实际第二次 EOF 的有界观察，最多一个完整 1× 媒体时长加原自然 EOS 场景的 2s 调度余量。它检查真实边界而不靠任意 sleep；重点回放随后观测窗口末尾 count=1、position=15130ms、duration=16021ms，实际第二次 EOF 到达后原断言通过；最终完整回放再次通过，确认原观察窗口早于边界。重建后的测试 so/DEX 首次推送后设备曾自动息屏，当时 runner 在启动前拒绝计时；`build/cutover-boundary-observation-run.log` 当前保存恢复亮屏后的成功重点回放，不将它作为此前拒测的日志。没有修改电源/系统日志设置或代安装 App。

当前最终生产 GStreamer so SHA-256 为 `978152f02346f5cf646172e8c9b222ef0c4859997c6a2bf66dc18b117d469b6c`，native so 为 `be5101c09786bced0faa231bb332d68e58d85f3fc5988a3ba2669684f13779f9`。debug/release AAR、本地 Maven 与接入 APK 已重建并核对三份生产 so 同源、签名/16KiB；恢复亮屏后，最终完整 AMC 82.88 秒及七组旧 native/JNI 回归全部通过（build/amc-audio-cutover-final.log、对应 inputs.json、build/prepared-{audio,sdk-audio,scrub,sdk-scrub,steps,sdk-steps,loops}.log），各组前后 Awake、设备/本地输入 SHA 一致，native_acceptance=PASS。最终循环换段 decoder 输入到输出约 8–21ms，切轨约 132–191ms（包含连续 100ms 新轨 PCM 确认），暂停恢复约 142–199ms；原 PCM、音高、次数与视频/时钟断言保持。旧循环/倍速回归仍有约 108ms 过渡静音，不承诺全场景无缝。历史单次/两次通过不替代该最终全套；本轮实际执行的 SDK 34/App 138/model 95 JVM 结果为较早同轮检查，最终装配复用。新版 APK 由用户自装；用户反馈当前手机切轨够快并授权三仓提交，未获 push 指令，不推送或代安装。用户安装包 SHA 未核对，反馈不代替最新候选全场景人工验收；媒体/物理扬声器/业务页面及多机型仍有独立验收边界。


## 内嵌文本字幕

先读[字幕契约与验证](embedded-subtitles.md)。使用 `state.subtitleTracks` 中的 `SubtitleTrack` 调用 `selectSubtitleTrack(track)`，传 `null` 关闭。Accepted 是入队，`pendingSubtitleTrack` 等待 native 确认，实际值为 `selectedSubtitleTrackIndex`。将 `state.subtitleCue?.text.orEmpty()` 作为纯文本显示在同一视频区域；不要解释为 HTML，不另加 Java 定时器，不用进度条的 500ms 快照计算字幕结束。

默认关闭；关闭只停止文字输出，保留文本分支消费，不重新 load、seek 或重建音视频。实际流选择须同时核对 combiner 与输出 STREAM_START；暂停可能等到恢复播放，不主动播放。字幕选择期间拒绝定位/倍速/循环重配/步进/开始拖动；播放/暂停和停止/切源/释放保留。原生每 20ms 在已有 GLib 线程检查当前画面 PTS，无新主时钟或视频像素读回；字幕变化才回调，同源 21 类事件合并到一个主线程派发任务。


### 附加外部 SRT

IO 读取 `SrtSubtitle.read(input, title)`，调用者用 use 关闭输入流；先捕获来源 generation，回 Main 后确认宿主仍有效，再 `player.addSubtitle(document, generation)`。成功后在现有 subtitleTracks 中出现 `external=true` 的项并自动选中，渲染与关闭复用上述接口。读取失败不更改原字幕；离页/停止/切源取消并丢弃迟到结果。示例调用与容量/格式限制见[字幕说明](embedded-subtitles.md#外挂-srt2026-11-05)。本 API 不持久化文件或字幕，不为了导入而重载/seek 视频。

## 本地兼容与资源稳定性验证（2026-11-05）

`tools/run_local_playback_test.py` 使用指定 AAR/APK 的原始三份 arm64 库，只编译独立 shell ART 验证器，不安装业务 App、不输出扬声器声音。示例：`python -X utf8 tools/run_local_playback_test.py --sdk <Android-SDK> --device <ADB-serial> --artifact <debug-APK>`；`--prepare-only` 只准备输入，`--section matrix/errors/resources` 可独立定位失败，默认 `all` 必须完整结束才算专项通过。每次的输入 SHA、片源 ffprobe 事实、测试源码摘要、设备状态及原始结果保留在 `build/verification/local-playback/<run-id>/`，失败不覆盖；以实际结果区分测试入口错误、设备中断与生产缺陷。

技术片源覆盖 MP4/MKV、H.264/HEVC 的 AUTO/HARDWARE_ONLY/SOFTWARE_ONLY、有声/无声、60fps、VFR/B 帧、旋转元数据及 10 分钟文件中段/尾段定位。验证协商后的真实解码器、格式信息、GPU 非黑输出和精确 preroll，而非仅检查 load 被接收。低分辨率文件保留为硬解限制样本；另用已知可硬解的尺寸验证长文件，不能换掉失败样本来制造通过。

资源用例先预热三种模式，再执行 24 轮 create/load/seek/play/rate/直接切源/stop/release。本轮源 fd 和播放器控制线程须在 2 秒内归零；总 fd/线程相对于预热基线分别最多 +4，native heap +16MiB、RSS +64MiB，逐轮保留实际值，不按结果扩容。ImageReader 像素回读及 /proc 采样仅在测试源集；这些是有限样本/单进程检查，不是长期泄漏检测器或多机型验收。

首轮 `be8a4ce` 产物发现既有 SDK 原生错误处理缺口：V2244A 拒绝 128×96 H.264 的硬解配置后，decodebin 只暴露音频并进入 PAUSED，原实现没有接收 missing-plugin 的视频消息。修复位于 SDK `playback_native.cpp`，在准备完成且无可用视频时报告 UNSUPPORTED_MEDIA 并按原失败路径释放；保留 AUTO 的可用软解回退、合法纯音频及另一条可用视频轨，不修改系统/上游解码器。无效纯文本被 decodebin 识别为 WRONG_TYPE，原映射误分到 DECODE_FAILED，本轮归入 UNSUPPORTED_MEDIA；实际解码失败的类别保持。对应错误、恢复、阻塞输入与旧 JNI 回归结果须以本轮记录为准，构建成功不能替代它们。

资源首轮在预热后每轮增加约一个 gldisplay-event，fd 超出 +4 预算，等待后仍不回收。测试专用引用日志证实 playbin 与视频 GL 节点已销毁，但每个 PlaybackAAudioSink 最终仍留一份引用；有音频时该节点还持有传播的 GL display context。`audio_rate_filter.cpp` 在给非浮动 sink 设置父 bin 前额外 `gst_object_ref`，而 `gst_object_set_parent` 本身已经取得父所有者引用，调用方和 bin 释放后仍残留该额外引用。历史 `4409fa7` 引入此封装，`be8a4ce` 原库已复现，属于先前 SDK 输出封装的所有权/验证遗漏，不是系统解码或本轮兼容检查引入。修复只移除多余 ref，保持调用方和 bin 的两个合法所有者；测试用真实最终销毁通知和原预算 24 轮回放核对，不手动多 unref、不共享 GL display 掩盖增长。上游 GStreamer、系统与 Kotlin/UI 未改。

需要定位时可用 `--resource-trace-library <libinstant_rate_test.so>`，仅向独立测试进程加载由 `run_native_rate_test.py --build-only` 编出的引用观察器，日志随本轮拉回；不改设备日志属性，不进入生产库。正常验收不启用引用追踪，以减少测量干扰。

最终 debug native SHA256 `8c870bbc7193bbcbc53256437c93c07858204a185cb7bdc0617c0eb13e373aae`；V2244A / Android 14 的完整 `all` 在 `build/verification/local-playback/20261105-195918-4f6e301e/` 通过（66.87 秒、15 组格式、异常/重开与原预算 24 轮）。资源基线 fd123/线程34，24 轮范围 fd103–126/线程33–37，native 最大增量 0.299MiB、RSS 6.469MiB，每轮来源 fd/控制线程为零；未出现改前每轮保留 GL display 的增长。完整专项受测 AAR 三库已和最终 App APK 逐字节核对，不将它误写为安装业务包后的测试。

`build/local-compat-lifetime-amc-regression-20261105.log`（run_id `5c84039006234d75a86d528051328e4b`）的 MediaCodec AAC/实际 PCM、控制竞争与新增最终销毁断言通过；`build/verification/local-compat-final-20261105/` 保存产物/16KiB/签名核对及音轨/拖动/逐帧/内嵌+外挂字幕四组生产 JNI/GPU 旧回归，全部通过。SDK debug/release AAR、本地发布和 App debug 已构建，未改 GStreamer 库。首次失败目录保留在同级 local-playback 下，分类与前后对照见使用工程 Spec。本轮没有重复不受影响的 JVM 用例；单设备短回放不代表多机型、物理同步、长期耐久或所有输入格式已验收。

用户要求提交时另授权用 Demo 补测。已安装并启动独立 `com.ai.playback.ratetest/.NativeRateTestActivity`，Demo 三份生产库与上述受测版本一致，设备已安装 APK SHA256 与本地测试 APK 一致（`245a05a82f986291ce83792a1cddaf0a87c0369b1f295eb39863b73c9f23d808`）。run_id `20261105-201541-306a8bc0` 在 170.25 秒后返回 PASS：真实区间/整段循环、循环中倍速与静音、定位、自然 EOS、PCM 音调恢复和释放通过，证据 `build/verification/demo-visible-20261105/`。这是 Activity 宿主、静音 PCM 捕获和软件视频 fakesink，Demo 不展示视频；界面树采集未得到临时 XML，不作为 UI/物理输出通过证据。测试后停止独立 Demo 进程，无播放任务遗留；未安装 JustSoSo 业务包。
