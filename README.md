# PlaybackSDK — Android 原生播放与帧处理

独立 Android Library，`com.ai.media:playback-android:0.1.0`。基于 GStreamer 1.28.8，GStreamer/Cerbero 源码与自己的 JNI、C++ GstGLFilter、Kotlin API 在同一个 Git 仓库管理；不依赖 JustSoSo 或 AndroidProjectPrototype。已构建 AAR/APK，并完成 Android 14 单设备的本地播放、基础控制和释放回归；其他设备、滤镜负载与物理音画同步尚未完整验收。当前以官方静态开发库为基础，局部编译仓库中明确选定的上游源码；上游全量重编尚未验证。维护从 [AGENTS.md](AGENTS.md) 进入，通用最高准则包括每次修复的根因、来源、修改层级和回归证据。

2026-11-05 按用户确认采用 [Codex/Ponytail 按需技能接入](docs/codex-ponytail.md)，工具边界在 AGENTS 独立维护。只提供显式审查技能，完整插件停用，不改变播放内核、Android 依赖及既有验证/提交授权；安装配置与新会话调用分开核对。

## 当前能力

新增实际播放输出录制接口 `AndroidPlayer.startRecording` / `PlaybackRecording`，用于按真实播放时间保存中途效果、倍速及声音变化，支持宿主字幕/裁剪合成，保留原独立离线区间导出。单设备的实际录制、独立成品像素/PCM/时序检查及宿主相册写入已通过；代码、旧路径回归、未关闭的逐帧偶发错误及业务/多机型验收边界见[输出录制](docs/output-recording.md)。

11-09 录制专项的 30 分钟既定场景通过；后续短 A–B 循环曾检出 139.498ms 声画偏差，超过原 120ms 上限。分层核对后已修正 GStreamer MediaCodec OES 队列释放顺序：正式 debug AAR 的短录制、Surface 像素/PTS 对照及 240 秒组合回放通过，具体证据见[输出录制](docs/output-recording.md)。这代表当前 Android 14 / V2244A 目标场景通过，不能扩展为多机型、物理屏幕/扬声器或历史未查实问题全部关闭。

- 本地整个文件描述符和 HTTP/HTTPS 直链输入；播放、暂停、停止、seek、0.5–2 倍速。倍速使用内核即时速率协议，不改变位置、不清空视频缓冲；不支持的源明确拒绝，保留旧速率。音频用锁定源码构建的 SoundTouch pitch 节点补偿输出速率转换的音调变化，复用内核音视频时钟。本轮按用户选择，在音频串行边界清理旧速率下的算法/ringbuffer/设备待播 PCM，保持最新映射与原始 PTS；允许丢弃区间暂时无声，不承诺严格同一采样/下一帧生效。当前验证结果、入口及边界见[倍速切换](docs/rate-changes.md)。
- AUTO / HARDWARE_ONLY / SOFTWARE_ONLY 控制视频候选。诊断来自已有协商输出的解码器；MediaCodec 软件实现不会被误报为硬解。自动选择复用 GStreamer 原有候选排序，没有全局修改插件 rank。
- 输出常驻 GPU GLMemory/2D Shader，NONE 保留原色、GRAYSCALE 输出灰度，保留 alpha，不映射 CPU 像素；支持硬解 OES→GPU 转换→灰度→显示。`setVideoEffect` 在播放中按下一帧切换，不重载媒体、解码器或音频；暂停时产生下一帧后更新。HARDWARE_ONLY 强制硬件纹理输出，AUTO 保持可用解码器选择；GPU 失败不退回 CPU 灰度。标准、资源生命周期及验证方法见 [GPU 视频处理](docs/gpu-video-processing.md)。
- 本地基础控制：`state.mediaInfo` 提供已选轨道的协商格式；`setVolume(0.0..1.0)` / `setMuted` 独立控制本播放器增益与静音并在 stop/load 间保留，不修改系统音量；`seekTo` 支持 FAST 关键帧与 ACCURATE 精确模式。全屏/裁剪由视图宿主负责，进度历史由业务持久化；细节见[集成说明](docs/android-integration.md#本地基础控制)。
- A–B 循环：`setLoop(PlaybackLoop(A, B))` 从 A 开始重复当前片段，`setLoop(null)` 退出；保留暂停和倍速，定位/停止/切源/Surface 替换清理。内核 SEGMENT_DONE 续段，不在 Java 轮询 seek；边界和验证见[区间循环](docs/interval-loop.md)。
- 暂停后 `stepForward()` 前进一个实际输出视频帧，保持暂停、不播放音频。观察 `state.frameStep` 和 `framePositionNs`，不以命令入队冒充完成；循环保留，末尾保留画面。详见[逐帧控制及验证](docs/frame-stepping.md)。
- 音轨发现与切换：从 `state.audioTracks` 选择当前来源的 `AudioTrack`，调用 `selectAudioTrack(track)`；`pendingAudioTrack` 与实际选择分开。暂停不自动播放，硬解可在恢复播放后确认，保留倍速/循环/静音，不重载视频。切换主动丢弃旧待播数据，仅清理音频分支，沿用原视频/时钟；存在有限切换过渡，不承诺物理扬声器无缝；契约和验证入口见[音轨集成](docs/android-integration.md#音轨发现与切换)。
- 内嵌文本字幕：`selectSubtitleTrack(track/null)` 选择当前来源字幕或关闭，默认关闭；观察 `subtitleTracks`、`pendingSubtitleTrack`、`selectedSubtitleTrackIndex` 和 `subtitleCue`。SDK 按实际视频输出帧决定文字，宿主只做纯文本叠层，保留硬解/GPU。支持范围、限制与验证见[文本字幕](docs/embedded-subtitles.md)；已通过单设备生产 JNI/GPU 的切轨、定位、倍速/循环和密集字幕检查；业务字幕层与多设备仍待验收。
- 外挂 UTF-8/BOM SRT：IO 调用 `SrtSubtitle.read(stream, title)`，Main 调用 `addSubtitle(document, generation)` 安装并自动选中。与内嵌目录统一，`SubtitleTrack.external` 标识外挂；切换/关闭复用原入口，不重载音视频。限额、取消和实际验收范围见[文本字幕](docs/embedded-subtitles.md#外挂-srt2026-11-05)。
- 拖动主画面预览：`beginScrub/scrubTo/endScrub/cancelScrub` 共用当前解码器与 GPU 输出。最新目标替换、一次一个在途 seek、关键帧预览间隔至少 100ms，松手强制精确定位；保留播放意图，显式暂停/失焦/取消阻止自动恢复。`state.scrub` 分开报告目标和真实 preroll 时间，详见[拖动预览](docs/video-scrubbing.md)。缩略图、上一帧、书签与续播历史不在本轮范围。
- 网络连续缓冲：`bufferedRange` 按实际媒体时间报告当前可确认的数据段，不将队列百分比或字节比例当作时间；新定位清空旧范围，无法确认时返回空。该范围是保守下界，不是拖回可复用缓存。读取错误报告给应用并记录安全的本机错误字段，见[网络播放](docs/network-playback.md#当前连续缓冲与错误上报2026-11-10)。
- 单次会话多段缓存：显式调用 `loadNetworkWithSessionCache`，通过 `sessionCacheRanges` 观察已确认的多个时间区间，淘汰、切源或回退时更新；`bufferedRange` 仍表示当前位置的连续缓冲。容量、来源限制、生命周期及示例见[会话缓存接入](docs/network-playback.md#会话缓存接入)。SDK 接口和单设备受控专项已验证，JustSoSo 实际场景仍按[实施计划](docs/session-cache-plan.md)验收。
- 一个会话一个 GLib 控制线程，普通邮箱容量 32；相邻 seek/rate/surface/effect/volume/mute/loop 合并，逐帧和切轨各自一次只处理一个请求。pause、stop、拖动结束/取消和解除 Surface 有有界保留入口；release 有保留入口并丢弃尚未执行的命令。取出的执行批次同样有界，关闭时跳过尚未处理的命令。输入/解码/同步/输出用内核现有线程。主线程待派发回调按当前源、事件类型合并，最多二十五类事件和一个待执行投递任务。
- 源代次隔离；来源和播放管线无自动重试或重建循环，系统断开音频流时按下述规则有界恢复输出。stop 销毁管线与输入副本，close 非阻塞结束会话，awaitReleased 确认完成。应用负责离页调用，SDK 不创建后台 Service。
- 本地兼容/错误/资源专项入口为 `tools/run_local_playback_test.py`，直接校验指定 AAR/APK 的真实 JNI、解码和 GPU 输出，逐轮记录 fd/线程/native heap/RSS。视频候选耗尽时明确报告不支持，保留纯音频、可用备用轨与 AUTO 软解回退；实现及实际验收边界见[集成说明](docs/android-integration.md#本地兼容与资源稳定性验证2026-11-05)，专项未全通过时不据此承诺兼容性。
- 首轮支持 arm64-v8a，minSdk 26。程序生成测试画面用于输出/滤镜检查，本地媒体用于真实解码检查。
- debug native 构建包含 `PlaybackSync` 诊断：正常播放每十秒最多一条合并快照，包含时钟、音视频 sink 输入 PTS/segment running-time、样本年龄及缓冲；暂停不周期输出，QoS 只报告新增消息。保留 load、状态、seek/倍速、缓冲边界及释放事件。不逐帧打印、不复制像素、不增加线程，release 编译为空实现。输入时间戳不是物理呈现时间，不能仅凭两者相减断言音画同步；字段及 Logcat 降噪过滤见[诊断说明](docs/android-integration.md#音画同步诊断)。

本地精确 A–B 导出提供独立 `VideoClipExporter`：硬解 Surface→GPU Shader→硬编 Surface，输出原速 H.264/AAC MP4，采用开始时选择的音轨，支持进度与取消。默认原画，显式 `VideoEffect.GRAYSCALE` 重载写入灰度，与播放滤镜独立；保存/权限由宿主负责。源码、支持范围与实际验证见[片段导出](docs/clip-export.md)。AI 模型、DRM、自适应流生产支持或 Web/小程序实现尚未交付。GStreamer 的扩展能力不等同于这些功能已经实现。

## 源码与开发输入

HTTP/HTTPS MP4 直链点播使用 `loadNetwork`，原 `loadHttps` 保留 HTTPS 限制；HTTP 受宿主每域名策略约束，HTTPS 保持证书/主机名校验，首版不自动重定向或重试。独立 Maven 示例提供地址输入，网络错误、Range 定位及取消的契约和验证入口见 [网络播放](docs/network-playback.md)。

SDK 仓库为 https://gitee.com/lin-dream/playback-sdk，主分支为 `master`。`third_party/gstreamer` 与 `third_party/cerbero` 是本仓库直接跟踪的普通文件，不是 submodule，也不需要再次从 GitHub 克隆。上游 C/C++、构建工具、许可证和版本来源随 SDK 一起提交；后续内核修改也直接在本仓库提交。本机 SDK 路径、构建日志、产物和 `.upstream` 下载/生成缓存不提交。

`upstream.lock.json` 记录 Android 官方开发包 SHA-256，以及导入时 GStreamer/Cerbero 的来源、tag、commit 和原始 tree。它记录上游基线；SDK 的 Git 提交记录当前源码与后续修改，不要求修改后的源码继续等同于原始 tag。源码位置、导入范围和维护方法见 [上游源码管理](docs/upstream-sources.md)。

```powershell
git clone https://gitee.com/lin-dream/playback-sdk.git
cd playback-sdk
# 只检查仓库自带源码，不下载、不重置，也不覆盖本地修改。
python -X utf8 tools/prepare_upstream.py --sources
# 下载/校验 Android 预编译开发包、Java helper、证书与许可输入。
python -X utf8 tools/prepare_upstream.py --android
# 下载较慢时可改用有界并发、逐段长度与最终整体 SHA-256 校验：
python -X utf8 tools/download_android_parallel.py
```

这些步骤只检查或准备输入，不编译。新机器还需安装下方列出的工具链，并在 `local.properties` 配置本机 Android SDK。官方全 ABI 压缩包约 968 MiB，首轮只提取 arm64。源码仓库大小不等于 APK 增量；完整 `third_party` 源码不自动打进 AAR，所需原生库与许可按构建配置打包。Java 辅助代码与证书从同一校验包准备，native make 的生成目录与 Java 编译输入分开，避免并发重写源文件。

当前默认 native 构建使用官方同版本静态开发库，再链接我们选定的插件和自己的 native 库。上游 C/C++ **源码已纳入同一仓库**与**已从这些源码重编整个上游**是两件事；后者当前未执行。自己的滤镜、AAudio 输出 sink 和 JNI 始终从当前源码编译。当前直接编译的上游对象包括 pitch、GstBaseSink、input-selector、downloadbuffer、queue、qtdemux、souphttpsrc 和 Android MediaCodec 音视频解码器；其余上游修改必须完成下方源码重编并选择新产物才会生效。queue 候选及其设备验证状态见[网络播放记录](docs/network-playback.md)。

Android 26+ 的音频输出采用 `android/src/main/cpp/aaudio_sink.cpp`，使用系统 `libaaudio`，不再选择 OpenSL ES 静态插件。这是针对含音轨 EOS 清理时观察到的 OpenSL ES 系统锁竞争进行的输出边界替换，不修改官方静态库或屏蔽其错误。复用 GstAudioSink 的单个输出线程及音频时钟，写入按 20ms 分片检查中断，等待容量总计最多约 250ms，异步状态等待截止 100ms。系统报告旧流断开时，输出线程有界重开默认流，设备由系统选择；暂停或失焦时不启动播放，其他错误及恢复失败仍报告并停止。时钟读取独立的设备位置快照，不等待阻塞写入锁。正常释放在输出线程退出后关闭设备，重连则由输出线程关闭旧流；实际系统调用耗时由设备记录，不承诺硬实时上限。首版 PCM 支持 S16LE、8–48kHz、单/双声道，其他输入由已有 audioconvert/audioresample 协商转换；硬解、解封装、倍速逻辑不变。

## 构建与分发

Python 3.10+（python 需在 PATH，原生构建派生归档使用）、JDK 17、AGP 8.13.2、Kotlin 2.3.10、Gradle 8.13、Android SDK 35、NDK r29 `29.0.14206865`。`local.properties` 指定本机 SDK。NDK 版本与锁定 Cerbero 的 Android 工具链一致；native 共享库链接要求 16 KiB 页兼容，产物仍须检查 ELF 和 APK 对齐。

仅在明确执行构建时运行：

```powershell
.\gradlew.bat :android:assembleDebug :android:testDebugUnitTest
.\gradlew.bat :android:publishReleasePublicationToLocalSdkRepository
```

分发目录为 `build/repository`，包含 AAR、POM、Gradle 元数据和 Java/Kotlin sources。完整 native/source/build 资料保留此 SDK 工程和上游 lock；不能只分发一个不可追溯的 so。开发集成可用 composite build，见 [接入示例](docs/android-integration.md)。

独立消费示例位于 [sample](sample/README.md)，拥有自己的 settings/Wrapper，仅解析 Maven SDK。首轮使用上述文件 Maven 仓库，复制到其他目录或迁移远程仓库时通过 `playbackMavenRepository` 指定真实路径/URL；不依赖全局 `mavenLocal()`、`flatDir` 或源码替换。`tools/run_sdk_sample_test.py` 显式执行隔离构建、JNI/资源对照及真实 Surface 回放；2026-11-09 两变体真机和录制成品分析均通过，实际版本、范围及保留的诊断观察见 [Android 集成](docs/android-integration.md#maven-独立接入与描述符兼容修复2026-11-09)。

2026-11-02 已执行以上两条构建命令，产物为 `android/build/outputs/aar/android-debug.aar` 和 `build/repository/com/ai/media/playback-android/0.1.0/`。九项 `NativeEventsTest` 全部通过，无失败或跳过。两种 AAR 均包含 `libgstreamer_android.so`、`libplayback_native.so`、`libc++_shared.so`，ELF LOAD 段均满足 16 KiB 对齐；Java/JNI 类、175 份上游许可、CA 证书和 publication 依赖均已核对。产物校验值和结构记录在 `build/verification/sdk-artifacts.json`。

本轮修复了 GIO OpenSSL 插件的显式静态链接依赖、AGP 无法解析上游相对输出路径的问题，以及聚合库对齐参数的应用位置。输出目录按 debug/release 和 ABI 隔离，无需修改官方开发包。上游 Java helper 保留弃用 API 编译提示，不影响本轮构建。JVM 状态测试不加载 Android 原生管线，不能替代设备播放与性能验收。

2026-11-03 本地基础控制增量已构建 debug/release AAR 及本地 Maven 产物，SDK 16 项 JVM 状态/格式测试通过；使用工程另有 3 项显示比例计算测试通过。新增接口保留原有单参数 seekTo 的 JVM 入口，未修改第三方内核源码或增加线程/依赖。arm64 ELF 16 KiB 对齐、Java 公共类型、debug/release 诊断分离与 APK/AAR 原生库一致性已核对。新版设备安装被拒绝，真实声音/全屏/旋转与定位尚待验证；JVM 测试不代表原生播放验收。

## 修改上游内核

直接编辑 `third_party/gstreamer` 或 `third_party/cerbero`，与 SDK 适配一同提交到本仓库，不再进入上游目录单独提交。构建输入要求 SDK 工作区干净，以便输出能对应到一个确定提交。

Windows 或 Linux 可先只准备源码快照和配置，不运行编译或依赖安装：

```powershell
python -X utf8 tools/build_upstream.py --prepare-only
```

随后在 Linux/WSL 中使用 Cerbero，依赖和系统包按上游 README 准备：

```sh
python3 tools/build_upstream.py --bootstrap
python3 tools/build_upstream.py --build
```

脚本从当前 SDK 提交提取 GStreamer 子树，在忽略的 `.upstream/source-repositories` 中派生供 Cerbero 使用的构建输入仓库，不在 `third_party` 下重新创建嵌套 `.git`。Cerbero 的所有 GStreamer 子项目均使用该快照，记录保存在 `.upstream/source-build-input.json`；Cerbero 工具自身使用本仓库的 `third_party/cerbero`。派生快照不是另一个需要维护或推送的源码仓库。脚本不下载或替换被管理的上游源码，也不会自动提交 SDK 工作区。

原生构建目标输出 `.upstream/source-built/arm64`。构建成功后，用 `-PgstreamerAndroidRoot=.upstream/source-built` 重新链接 SDK。若修改上游 Java helper，也要从同次重建前缀更新对应 Java 输入。修改自己的 GstGLFilter/JNI 仍直接重编 SDK。

源构建步骤可能安装工具、下载第三方依赖并长时间编译，应按当前任务授权执行。`--prepare-only` 成功只证明输入准备，不等于内核编译或真机运行通过。完整 Linux/WSL 原生构建路径尚未运行验证；通过时应记录依赖版本、编译参数、符号、产物校验值和 SDK 源提交。

2026-11-05 字幕时序回放额外发现 MKV 区间硬解参考帧被裁切后误发整段 EOS。现在也由 `amc_video_decoder.c` 编译仓库中的 `gstamcvideodec.c`，先派生 AAC 对象，再替换视频对象进入同一 `libgstandroidmedia-playback.a` 和聚合 so；保留官方归档及其成员清单。字幕自身的 EOF 缓存回放修改在已派生的 input-selector 中。详见[字幕与时序证据](docs/embedded-subtitles.md)，实际同源结果在使用工程记录。

## 生命周期与输入契约

`AndroidPlayer.create(applicationContext)` 是挂起初始化；命令与 close 在主线程。Surface 由视图宿主提供和解除，不进入页面 State。文件由调用者在 IO 打开，只接受完整媒体描述符，不能假定带偏移的 AssetFileDescriptor 或所有 Provider 都可 seek；load 返回前 native 复制 fd，调用者随后关闭原句柄。

源切换增加代次，旧状态/错误被忽略。close 不阻塞 UI，后续命令拒绝；原生 NULL 状态负责 flush 和解除输入阻塞，awaitReleased 只在真正退出后完成。若所选 Provider/设备无法及时结束，应记录为缺陷，不能另起无界线程绕过。SDK 只初始化全局 GStreamer 注册表，没有全局播放器或自动播放。

音频焦点由 SDK 会话持有，暂停、停止、失败、结束及关闭时归还。播放命令拒绝会归还为该命令新申请的焦点；失去焦点时提交保留通道的暂停命令并放弃请求，不自动恢复播放。

## 验证状态与许可

`NativeEventsTest` 覆盖旧回调、释放后不可复活、stop 清理状态和错误分类；这些不替代 native 管线、真实帧、音画同步、性能、阻塞 IO 和长时间资源验证。当前状态在使用工程的验证记录维护，未运行的项目不能记为通过。

GStreamer 与选定插件/依赖各自保留原始许可。显式插件清单见 Android.mk，未选择 x264/x265 等 GPL 编码插件；libav/OpenH264/音频和 HTTPS 依赖仍按实际构建库存与条款交付。官方包中的原始许可与版本记录应随产物保留；外层 SDK 的许可不概括全部依赖。

## 非 flushing 循环的局部源码构建

HTTP 推送读取的 MP4 续段另由 `mp4_demuxer.c` 编译仓库中的 `qtdemux.c`，在派生 `libgstisomp4-playback.a` 只替换同名对象。其余封装/导出对象与官方归档不变，保留 zlib 能力和原许可；push 时间段续接与本地 pull 路径分别验证，见 [网络播放](docs/network-playback.md)。Windows 构建显式统一 NDK 输出与 Clang 依赖文件的正斜杠路径，防止包含的上游源码变化未触发增量编译；debug/release 目录继续隔离。

HTTP 读取的 `retries=0` 由仓库 `gstsouphttpsrc.c` 的重连入口落实；`http_source.c` 使用已有 libsoup 3 头，通过派生 `libgstsoup-playback.a` 替换唯一 `gstsouphttpsrc.c.o`。其他 soup/libsoup 对象继续沿用官方静态库；不是完整上游重编。原部分响应重置计数导致无限续传的证据和受影响读取/取消回归见上述网络说明。

`android/src/main/cpp/pitch_element.cpp` 直接编译仓库内 `third_party/gstreamer/subprojects/gst-plugins-bad/ext/soundtouch/gstpitch.cc`，使用独立 GstPlaybackPitch 类型及符号，链接同版开发包已有的 libSoundTouch.a；无需新增依赖或重编全部 GStreamer。该局部修改处理 SEGMENT_DONE 尾部排空、新 SEGMENT 时间戳重置，以及恒等速率下整数时间戳保真。官方预编译 pitch 工厂仍存在，但 SDK 不实例化它。除这里逐项说明的局部构建入口外，其他上游修改须完整重编或另行建立并验证源码构建入口；保留原许可和上游基线，不将局部构建表述为全量源码内核。

普通文件 fd 经 input_uri.cpp 的 playbackfdsrc 从已授权副本直接 pread，保留 demux pull 调度与调用方文件位置，不通过 proc 路径重新打开；因此也支持只授权描述符的 Provider。非普通 fd 仍为 fdsrc，不伪造可 seek 能力。实际缺陷原因与验证见 [Android 集成](docs/android-integration.md)，循环输出验收见 interval-loop.md。

循环中改变倍速还涉及 GstBaseSink 的跨段时长换算：仓库内 gstbasesink.c 以 elapsed / multiplier 计算真实时长。Android.mk 从源码构建 base_sink.c，由 tools/derive_gstbase.py 在派生的 libgstbase-playback.a 中替换 gstbasesink.c.o，再将该派生库链接到唯一的 libgstreamer_android.so。官方开发包不被修改，不注入第二个 BaseSink 类型、不访问预编译对象私有布局。上游升级时归档成员清单或链接格式不匹配将直接失败，不能悄悄链接回未修复的原库。

2026-11-04 音轨/循环修复另从 `amc_audio_decoder.c` 编译仓库中的 `gstamcaudiodec.c`，复用归档派生工具的 `--member` 参数，只替换 `libgstandroidmedia-playback.a` 中同名对象，再链接到同一聚合 so。处理 selector 的可恢复 NOT_LINKED 输入状态，等待真正的内部排空 EOS，避免备用音轨提前结束；真实源 EOS、取消和释放继续走原生命周期。BaseSink 对切轨重发的同一 SEGMENT 保留已调整的时钟映射及累计倍速补偿；真正的新段按 base 原点换算，避免重复换算和回到 1× 后丢失负补偿。修改层为上游 C 源码及其构建接入，未在 App/JNI 加重载、seek 或静音恢复分支。版本来源、修复前失败、最终二进制和新旧行为设备结果见接入工程采用记录；测试构建不等于验收通过。

切轨响应通过 SDK `audio_cutover.cpp` 与源码构建的 `input_selector.c` 配合：音频 selector 按原播放时钟保留备用轨并处理即时倍速锚点；切轨事件使输出丢弃旧队列数据，新 STREAM_START 的串行边界清理算法、ringbuffer 和 AAudio 待播数据。仅将 playsink 的 aqueue 限为 16 buffers / 320ms，解封装预读预算保持；音频 selector 使用新增的 active-segment-clock-cache 模式，预读仍跟随活跃输入，备用轨缓存按实际播放时钟回收，每轨最多 64 buffers / 4MiB。暂停时不按持续走动的时钟淘汰缓存，恢复后使用更新的 base_time。此策略正在设备回归中，不将候选实现标为验收通过。`gstinputselector.c/.h` 的改动使用派生 `libgstcoreelements-playback.a` 替换唯一同名对象，再进入同一聚合 so；官方静态库和其他 selector 的默认同步方式不改。具体实测和未验证边界见集成说明及接入工程采用记录。

音频输出边界还处理异步解码的尾部事件顺序：有限时间段的尾部 GAP 最多暂存一个区间，等待 SEGMENT_DONE/EOS 确认解码排空，再裁掉已被 PCM 覆盖的区间，将真正剩余的 GAP 交给处理器和输出；真实 flush、切轨的新 STREAM_START 及释放清除旧尾部。音频 selector 裁剪超出有效段的 GAP，防止无效事件占据队列预算；GstPitch 在转发 GAP 前排出算法尾音。实现与验证范围见 android-integration.md，不将这些边界描述为音频完全无缝。
## 当前帧截图

当前帧 PNG 接入及有界 GPU 读回契约见 [frame-capture.md](docs/frame-capture.md)。`captureFrame()` 返回原视频尺寸、滤镜后图像与实际帧时间；SDK 不负责用户目录，宿主在后台编码保存。实现与设备验证状态分开记录。

2026-11-06 已修正 SDK 自有 C++ 在完成通知之后才释放截图请求槽位的时序遗漏；32 次连续请求和实际接入 PNG 写入代码的 MediaStore 发布/像素读回/本次取消清理通过，debug/release AAR 与接入 APK 已重新构建。最终同产物音轨、字幕、拖动、逐帧/循环回放通过；首轮一次逐帧循环解码错误在改前/改后对照中未重现，根因仍未查实，保留失败记录。43 项单元测试沿用 11-05 的 UP-TO-DATE 结果，本轮不冒充重跑。业务页面、旧系统权限和物理输出仍待验收，具体范围见上述说明。
