# 实际播放输出录制

## 2026-11-16 变更影响专项

多段缓存故障恢复的诊断探索涉及图形资源初始化/清理的局部整理，普通录制也处于影响范围。使用相同测试输入和 V2244A 设备，当前 debug AAR `c8bf3d009f16b1ef0f0e80b980d2517194a53a777053f1c84d29eb33f333cd1e` 首次 `output-recording/20261116-173114-0c6eb87d/` 设备侧播放、录制和清理通过，但独立文件检查 FAIL：文件时长 10.474633 秒，相对测试记录的停止前状态 10.090 秒多约 385ms，超过原 250ms 上限；音轨 10.453333 秒，与视频约差 21ms。该轮没有记录停止请求实际排队时间，不能据此认定是文件末尾丢同步或确定延迟发生位置。

早于故障恢复候选的 `67a5...` 三库重包 AAR `c81fab5a56dee41d3eecff883f7adb224d05573d4068bc363e988ffcfdfcfbc4` 同样本 `output-recording/20261116-173256-ce9b26a6/` PASS。增加测试进程停止请求时间记录、保持原断言后，当前库 `20261116-173549-64771c2c/` 和旧库 `20261116-173654-3774964c/` 均 PASS；两次从测试侧请求到主线程提交约 2–4ms。首次失败未复现，且缺少该轮停止请求时间，来源仍未查实，不能以复测成功抹去，也不能仅凭新旧各一次判定回归。图形初始化/释放及终帧空值处理在自有 native 录制层，非 GStreamer 或 UI；本轮没有针对首次延迟修改播放器。继续保留该未关闭项，不能宣称完整旧录制流程零回归。

为区分控制线程排队与音频解绑等待，另加仅测试进程显式开启的停止时序诊断，不改变停止逻辑。debug AAR `51f7c10430560f6eaf4de48848580f5a1639df0fc71722d17282b2488aced0d1` 的 `output-recording/20261116-175045-dc1af5c4/` PASS：从 native 接收停止请求到写入结束时间约 11.6ms，其中音频解绑约 9.9ms；成品容器时间相对实际结束时间约多 20.6ms。该轮没有复现首次 385ms 的差距，不能据此推断首次延迟由音频锁、命令队列或其他部分造成。用户普通使用不启用该诊断日志。

追加复现 `output-recording/20261116-175444-7b70000d/` **FAIL**：JNI 已接收停止后，音频解绑约等待 434.935ms，录制结束时间随后才写入；成品视频 10.585522 秒、音频 10.560000 秒。解绑和音频设备写入共用互斥锁，写入可等待设备容量；此次具体是哪次设备调用或调度导致等待尚未单独量化。旧版源码同样先解绑再确定结束时间，属于 SDK 自有音频/录制适配层的既有能力缺口，并非本次多段缓存引入或 GStreamer 修改。首次失败缺少相同时序，不能确定两次原因完全相同。

候选修复在 SDK 自有录制层区分确定结束时刻和最终封装：先冻结视频边界，继续接收解绑过程中确认已经播放的 PCM；解绑完成后才按该边界完成编码。取消仍走原有取消路径，不修改播放设备状态或 GStreamer。首版候选 debug AAR `fb236733da6b4703c122d8ddee8bf9d1de520a7ea1f1e92f34f4dc0b2f31cad4` 真机 `output-recording/20261116-180251-1a831f56/` PASS：文件 10.1388 秒，原色/灰度、倍速、静音、暂停、循环以及取消/停止/切源/释放和独立解码检查通过，音画脉冲差约 40–62ms（原 120ms）。该轮并未刻意重现长等待；随后增加截除边界后的 PCM 和仅测试进程启用的慢解绑模拟，后续结果如下，不能用首版结果代替。

更新后的 debug AAR `9021f56bdc2bd4e14a3313aff6c48c0a6d3e5f7b2a2667af2f3fbf74bc0b121b`，在 `output-recording/20261116-180636-bf47e453/` 使用显式测试开关于解绑前模拟 500ms 等待，原断言未放宽，PASS。日志记录解绑区间约 544ms，结束时间固定在等待开始前；文件 10.173133 秒，停止前 80ms 音频窗口有声音，音画脉冲差约 40–75ms。原色/灰度、静音、音量、倍速、暂停、循环、取消/停止/切源/释放和文件解码检查通过。这是模拟解绑延迟，不声称重现了设备锁竞争本身；该机型和片源不能代表所有设备或边界。最终包的正常收尾验证另行记录。

同一 AAR 不启用模拟的 `output-recording/20261116-180755-6026eef3/` PASS；音频解绑实际约 183ms，结束时间仍固定在解绑前；文件 10.1251 秒，停止前音频窗口与原有像素、声音、同步、暂停、循环和生命周期断言通过，音画脉冲差约 40–61ms。上述检查覆盖实际软件播放输出和文件，不代表物理音画及其他设备均已验证。字幕故障恢复和正式多段缓存接入仍是独立未完成项。

这是当前播放器输出的实时录制：开始后原色、灰度、后续 GPU 效果、倍速、音量/静音、音轨切换、定位和循环均直接进入同一 MP4。与 `VideoClipExporter` 独立：后者读取源文件，按一组固定参数离线重编码；不能替代本功能。

## 接口与所有权

Main 调用 `player.startRecording(emptyOutputPfd, RecordingOptions(width, height))`，返回 `PlaybackRecording`。设置 `setComposition(crop, transparentSubtitleBitmap, viewportWidth, viewportHeight)`，等待 `awaitStarted()`，观察 `state`，最后 `finish()` 得到实际时长/帧数，或 `cancel()` 等待释放。调用者持有原描述符；native 只关闭副本，调用者关闭输出后才发布文件。`PlaybackRecordingWriter` 的宿主参考在模板及 JustSoSo support/debug，含 MediaStore pending 与失败补偿。

同会话一次一个录制，不排队；准备和收尾不能开始第二个。文件必须是新的空普通文件，不覆盖来源。显式 stop/load/close、真实 Surface 更换取消，正常 EOF 完成录制。页面离开取消 Job，不创建 Service；最长一小时，进程被杀后不恢复未完成录制。错误只终止录制，禁止把录制失败作为播放管线错误或自动退回软件/CPU 视频路径。

画布开始时固定（偶数宽高 16–1920），后续视口比例变化会将当前整个视频区域等比放入该画布，包含该区域自身黑边/裁剪，不录操作栏和系统界面。录制是 SDR H.264 Surface 硬编和 AAC 48kHz 双声道，设备不支持该画布或共享 EGL 时明确失败。记录软件最终显示回调与设备消费 PCM，不宣称屏幕扫描或扬声器物理采样测量。

## 接入层与线程

- `playback_native.cpp`：沿现有邮箱/来源代次安装录制，glimagesink 的 `client-draw` 回调只提交滤镜后的 GLMemory/2D 样本和单调时间；返回 FALSE，让原显示照常执行。播放流程不因录制重新解码。
- `output_recording.cpp`：每个在途录制一个固定 worker，使用平台 libmediandk / EGL / GLESv2（系统库，无新增第三方）。借用 GStreamer EGLDisplay、创建共享 context/编码 Surface；只保留最新一个待处理视频样本和一个工作样本，使用有限 EGL fence 等待，视频不做 CPU map/glReadPixels，不使用全局 glFinish。借用的 display 不能 eglTerminate。不得在队列锁内释放 GstSample/GstGLContext，因为释放可能同步派发至 GL 线程。
- `aaudio_sink.cpp`：仅录制期间保留有限的最终写入 PCM，依据 AAudio 消费位置/单调时间确认已播部分；pause/flush/关闭前提交已消费部分，丢弃尚未播放的数据。未录制时不分配 PCM 副本，不增设播放线程。数据已包含现有 pitch/音量/静音处理，录制不重新推算源时间戳。Recorder PCM 队列上限一秒，编码前保留 200ms 消费确认窗口；无声来源、暂停和缓冲缺口补静音。
- `PlaybackRecording.kt`：Main 控制和 10Hz 小状态监测，不传输逐帧像素/PCM。字幕由宿主现有文字层生成透明 ARGB_8888 Bitmap，仅内容/布局变动时上传。默认无宿主叠层，SDK 不能凭空录到 App 控件。

每个编码输出先等待音视频格式，待封装包上限 2MiB；无帧准备截止四秒、GPU fence 单次截止 50ms、编码 EOS 截止五秒。系统 codec/驱动调用自身不承诺硬实时截止。取消和完成均在资源/描述符副本释放后才报告终态；宿主只删除本任务未发布文件。

## 变更影响与验证

基线 f8cd561：保留固定效果导出公共 API，允许新增录制显示钩子/AAudio 消费跟踪；无录制时的原播放、调速清 PCM、静音/音轨、字幕、循环、拖动、步进和截图必须回归。修改为自有 native 输出/录制扩展和 Kotlin API，没有改 GStreamer 上游源码或系统 codec 实现。

`tools/run_output_recording_test.py` 运行真实生产 JNI/GPU/AAudio 并独立解码输出：同一文件内切原画/灰度/2×/静音/增益/裁剪/透明叠层、暂停与循环，核对像素、声音、单调时间轴及闪光/音频脉冲对应；另覆盖暂停/无音轨/旋转、重复/取消/停止/切源/解绑/释放。传入 `--writer-jar` 可安装独立测试 Demo，执行采用方实际编译的 MediaStore Writer，不安装业务 APK。

### 2026-11-06 本轮结果

V2244A / Android 14，debug AAR SHA256 `a8c0f4a8ad98b3a89cb1add830a329e836235e94f877d2de30fc83f3af042624`，native SHA256 `872580a9cd5875e05b85c6ce2f52186c6d267632bb6af4bd9caac1f3ed3e4dd4`。录制证据 `build/verification/output-recording/20261106-150916-10aa6dcc/result.json`、`device.log`、`output-trace.log`：

- 同一文件 412 帧、容器 10.311s / 录制 10.253s，原色→灰度→原色、2×、静音/恢复、半音量、裁剪、透明宿主叠层、暂停定格及循环通过。实际半音量比 0.521，2× 闪光周期 0.500s，闪光/音频脉冲对应偏差约 40–93ms。这是独立解码与软件输出时间的对照，不是物理屏幕/扬声器同步测量。
- 暂停/无音轨/旋转、重复、取消、显式停止、切源、Surface 解绑、释放与正常 EOF 完成通过；四轮录制/取消前后 fd 为 254→254。实际 support Writer 的 MediaStore 关闭后发布、原色/灰度读回、取消和开始/解绑回调双重异常清理通过，播放继续。
- debug/release AAR、43 项既有 JVM 测试和本地 Maven 构建成功，发布 AAR 等于 release 产物；采用方 debug APK 的三份 native 库等于本轮已测 AAR。最终 JVM 任务 UP-TO-DATE，本轮早先实际执行结果 0 failure/error/skipped，不表述为每次重新执行。
- 同一最终 AAR 的旧 audio/subtitles（`output-recording-final/20261106-150916`）、scrub（`output-recording-final-resume/20261106-151537`）、steps（`output-recording-final-compare/20261106-151903`）及 capture/clip（`output-recording-final-remaining/20261106-152205`）各有通过回放，沿用旧断言。先前一次 steps 失败仍保留，不能写成所有执行均通过或零回归。

### 过程问题与修改层

首轮暂停/恢复 Main 请求超时保留在 `build/verification/output-recording/20261106-142017-44ed6645/device.log`。新录制实现曾在队列锁内释放 GstSample/GLContext；上游 `gstglsyncmeta.c` 释放可同步派发至 GL 线程，有锁顺序风险。自有 `output_recording.cpp` 改为锁外释放，并在资源收尾前关闭回调入队；相同操作后续多轮通过。没有失败现场 native 线程栈，具体锁环属于代码支持的推断，未改 GStreamer 上游或系统 codec 源码。

录制静音测试最初错误地把 UI 命令确认当作已经听不到声音。现有 playbin 音量位于上游，其下算法/ringbuffer/设备已经排队的 PCM 仍可能播放；本轮最终 PCM 记录在 2.991s 进入静音，命令为 2.602s，约晚 389ms。成品按最终 PCM 边界核对静音及恢复，通过原定 RMS 阈值；没有为了测试清掉实际已播声音，也没有证据表明新录制额外混入丢弃 PCM。调速的原有清缓冲语义保留。

只在 debug 且录制中记录开始、PCM 静音状态变化及终态，不输出音频内容；release 不含这些诊断。测试期间限频读取指定标签，避免手机其他日志覆盖与连续客户端未及时输出，不改系统日志/电源设置。安装确认超时、ADB 暂时不可用和诊断读取失败均留原失败记录，不放宽旧断言。宿主 Writer 的回调异常清理属于本轮保存适配遗漏，由模板/采用方修正，不冒充内核修复。

`output-recording-final-resume/20261106-151537/steps.log` 在未录制的 39 次 VFR 步进后、2× 循环步进时报一次 `DECODE_FAILED / gst-stream-error-quark:1`，与已留历史症状相似；不能因本次出现就断言是新录制引入。用留存旧 native `2173751afc6a2558109ee170f66eb51a4c9e4a545ea8cfaee5aeff7a155ff75b` 与最终新库按同一测试顺序对照，二者通过（`output-recording-final-compare/20261106-151903` 的两个 steps 日志）。baseline 实际对象为命令中的旧 APK，日志首行记录旧 native 摘要，JSON 的 `aar_sha256` 仅为本轮控制产物。有限重跑未查实偶发根因/频率，不能证明没有本轮时序影响，也不宣称已修复；未改内核或加重试绕过。

后续传文件遇到本机默认 ADB 服务不可用，未进入播放测试的项单独保留并补跑；最后 capture/clip 通过临时 host ADB 端口 5038 执行，完成后已停止该服务，不更改手机或默认 ADB 服务。这是测试工具环境调整，不是播放器修复。

仅此单设备短测试。用户随后反馈 JustSoSo 当前录制效果良好，确认本机基本体验并授权三仓提交；未逐项确认的页面交互边界继续保留。旧系统存储权限、空间不足、HDR、多机型及一小时长录制未运行；当前固定 SDR 画布、硬件编码和 EGL 兼容边界保留。历史未查实的逐帧解码错误/截图等待超时及离线导出 AAC 尾差不在本轮修复结论内。提交前只补充记录并静态核对，未重新构建/运行，也未推送。

### 录制耐久专项（2026-11-06～11-09）

本轮以 SDK `1edb7b1` 为基线，生成 12 秒 720p/H.264 B 帧、双 AAC 音轨、字幕及同源闪光/声音脉冲夹具，循环供实际 1800 秒录制。测试代码位于 `RecordingEnduranceShell/Activity`，脚本 `tools/run_recording_endurance_test.py`；`--headless` 不安装应用，使用独立 ART 进程、测试 ImageReader 和真实生产 JNI/GPU/AAudio。它合成实际字幕 cue 的出现/消失标记，不等于已验证字形或业务 UI。窗口宿主使用自身 KEEP_SCREEN_ON；脚本每十秒发送 WAKEUP/无界面动作键，不滑动、不更改持久电源或系统日志配置。

短测揭示的根因与修改边界：

- 触发：录制中整段循环，16 秒切 2×，32 秒换音轨，约 33.6 秒录制因 `AAudio recording backlog exceeded one second` 退出。三次失败见 `recording-endurance/20261106-170352-6f567907`、`170722-2cc9f87c`、`171417-e3f8cf1b`。末次诊断为 written=1752480/read=1750080，当前时间戳位置仅 1700784、时间戳年龄 3ms；100 包/48000 帧确已积压，不能归因于包数统计或靠放宽队列关闭问题。
- 因果：清缓存后，FramesRead 含丢弃帧，而设备返回的新时间戳位置仍落在清理前的坐标中。旧代码无条件用时间戳覆盖 read，导致已消费 PCM 无法出队。Android 14 AOSP 的 [AudioStreamTrack::requestFlush_l](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/android14-release/media/libaaudio/src/legacy/AudioStreamTrack.cpp) 对 read 补齐但只 reset32 时间戳计数的实现可解释这一现象；下载副本保留在 `build/verification/recording-endurance/aosp-aaudio/`。没有读取厂商系统库实现，不将 AOSP 代码比对表述为已证明厂商二进制完全相同。
- 来源：`414114b` 起的消费位置取值缺少清缓存后的时间戳一致性检查；`1edb7b1` 新录制直接复用该位置，新增的 PCM 确认队列因此暴露兼容遗漏。普通播放时钟缺口与新录制验证遗漏分别记录，不能仅凭这轮首次发生就断言是本轮改动引入。
- 修改：SDK 自有 C++ `audio_device_position.h` 统一读者快照/消费插值，`aaudio_sink.cpp` 在成功 flush 后记录提交位置与单调时间。旧代时间戳不参与新代计算；若一个新时间戳仍位于 flush 下界之前，同一 stream 后续使用 FramesRead/当前单调时间，直到新建 stream；不能等 raw position 追上下界后重新混用已丢失的偏移。正常有效时间戳、暂停不前进、写入上界、既有中断写入/清理契约保留。未改系统 AAudio、GStreamer 上游或 App API；因播放时钟也使用该快照，普通播放/倍速/切轨/循环和同步均属于本轮回归范围。
- 回归输入：测试 JNI `audio_device_position_test.cpp` 使用现场真实计数，覆盖正常/旧代/失配/追上下界/重复 flush/暂停/stream 重建；真实生产 60 秒回放 `172024-ae733739` 的主录制完成，成品独立分析通过，后续取消句柄检查仍失败，整项结果保留 FAIL。该成品 60.119211s、1921 帧、最大帧间隔 243.112ms，原色/灰度、1×/2×、440/880Hz、半音量比 0.498、静音/暂停及字幕标记通过；首段声画脉冲差 24.9–39.6ms。这些是软件输出/文件证据，不能替代物理输出测量，也未证明长时间同步。

另对 debug PCM 静音边界日志增加连续 20ms 确认，避免正弦过零的几个全零样本造成刷屏；只改诊断，不改实际 PCM。native 错误默认只记组件/工厂/域/码，原始细节仅 debug 且独立合成素材测试进程显式设置 `PLAYBACK_TEST_ERROR_DETAILS=1` 时输出。未运行或失败的资源、写入失败隔离、长测及历史逐帧专项继续保留，不以主录制成品通过冒充整轮完成。

11-09 继续核对：原 1800 秒运行 `173432-1184999d` 在 1498.918 秒 / 48456 帧中断，没有完成事件；拉回 126802126 字节残留 MP4，ffprobe 报缺少 moov，原 FAIL 不改。远端退出码当时未保存，无法从现有 SDK trace 查实终止原因；新增脚本的 `execution.json` 保存退出码、最后进度及独立清理结果，不把未知原因写为 ADB 断线或内核崩溃。

取消句柄的独立对照 `20261109-090742-23a2b9cf/descriptor-summary.json`：仅系统 H.264 Surface/AAC 编码器，12 次创建/关闭后保留 48 个 ashmem `MessageQueue`，空等 6.1 秒仍为 48，下一次创建后回到 4 个；总 fd 111→67。Android 14 AOSP `ClientManager.cpp` 在 register 时清理五秒失活连接与实测吻合；没有审计厂商系统二进制。SDK 原计数测试 `090915-846b98a9` 同样在下一轮创建后从 224 降至 210，本次还实际执行了写入 EFBIG 隔离、切源/Surface/停止/关闭，原即时计数失败仍保留。这证明新增测试的测量阶段混入了系统缓存，不能等同 SDK 泄漏，也不证明不存在其他泄漏。

修订只在测试层：在暂停播放、空等 6.1 秒再做相同系统编码器创建/释放后比较总 fd/线程；两批各 12 次 SDK 取消，保持增量不超过 2，不过滤 MessageQueue；每次取消立即核对自己的输出文件 fd 已关闭。长录制资源窗口覆盖两个整段/A–B 交替周期（四分钟）而非原先偏重其中一种模式的三分钟，预算不变；原输入和失败证据不重写。修订后新结果仍需实际运行。

修订后 `20261109-091249-ea486cdd` 为 `PASS_LIFECYCLE_ONLY`：24 次取消的两端 fd 均为 228，线程 46→45，每次任务文件句柄核对通过；源更换、Surface 解除、stop/close、EFBIG 失败后播放继续实际通过，退出码 0。只代表资源/生命周期短测；不计为 60 秒或 1800 秒主录制通过。

11-09 的 `20261109-091444-822fd174` 已实际录制 1800.096 秒 / 58231 帧，ART 退出 0。独立解码容器为 1800.164222 秒，无解码错误，视频 PTS 严格递增、最大间隔 265.633ms；首/中/末的脉冲声画差约 39–44ms，原色/灰度、两种速度、静音/半音量、暂停定格及实际 cue 标记检查通过。24 次取消在匹配缓存阶段均为 fd 310→310 / 线程 45→45；切源、Surface、stop/close 和 EFBIG 隔离通过。**整轮仍为 FAIL**，不能把完整录完当作耐久验收通过：

- 末段第 29 分钟的第二音轨全窗口 FFT 主峰为 886.79649Hz，超过 880±5Hz 原预算。局部分析显示主要载波仍接近 880Hz，但频谱展宽、多个短静音，尚不能确定是否全部来自音频时间映射；保留原失败，并增加仅合成测试进程 opt-in 的每秒 PCM 时间片间隙/重叠诊断，不捕获音频内容、不进入 release。
- 活动录制早/末四分钟总 fd 中位数 355.5→364，增量 8.5，超过 +2；线程 53→53，native heap/RSS 没有增长趋势。`media-analysis.json` 与 `resource-analysis.json` 独立保留数值；分析入口收集独立失败后统一报错，原阈值和原始 `result.json` 均不改。
- 不录制但执行相同控制顺序的 600 秒对照 `20261109-094628-5112616c` 已完成，只记 `DIAGNOSTIC_COMPLETED`。匹配窗口 fd 中位数 302.5→302，MessageQueue 保持 19；分钟快照可见 dma-buf/sync_file 数量变化。该对照不足以解释原 30 分钟录制增长的具体所有者，不认定已经证明是系统缓存或已经无泄漏。分类比较在 `build/verification/recording-endurance/resource-counterpart-analysis-20261109.json`。

同一修正 AAR 的旧回归 `recording-endurance-regressions/20261109-095835-a958c674`：生产音轨、内嵌/外挂字幕、拖动、完整两种循环、MediaCodec 音频和调速映射六组沿用原断言，全部 exit=0；原有逐帧压力对照独立记录。`step-stress/20261109-095713-f8eb9d2a` 第一配对中，新版通过，保留旧 APK 的 native `2173751a…` 在 39 VFR 帧/EOF 重播后、2× 循环重配时再次报相同 `gst-stream-error-quark:1`。这证明旧版本本身也能触发该症状，尚未查实具体组件/根因，不能据此排除新版其他时序影响或宣称已修。按脚本设计在失败配对后停止，实际只运行一对，不冒充计划十对完成。

音频时间映射继续取证与局部修正（11-09）：`20261109-100450-7fb964b7` 的 opt-in 诊断在时间戳失配后出现反复 PCM 时间片重叠（约 6–28ms，切换时一次约 69ms）和间隙。`publish_position` 已按连续帧计数确认 PCM，却对每片重新使用 FramesRead/当前采样时间反推起点；这类读数按 burst 更新，采样时间抖动并不代表 PCM 本身断开。录制器再按这些绝对起点摆放声音，会重复覆盖或补零，属于 SDK 自有录制时间映射缺口。`1edb7b1` 原录制实现已有逐片映射；本轮永久回退到 FramesRead 的兼容修正扩大了这条路径，不能将其全部推给系统，或认定旧版本表现与本轮一定相同。

现新增内部 `audio_recording_timeline.h`：连续已消费 PCM 以帧序号与同一段的单调时间锚点映射；pause/flush/stream 更换、设备欠载计数变化或帧序号不连续后重新对齐，保持实际中断的无声时间及先后顺序。该映射不控制播放时钟、不将未播 PCM 写入、不以平滑掩掉真实欠载；没有修改 GStreamer 或 Android 源码。设备 JNI 测试覆盖现场计数、采样抖动、暂停/欠载间隙、清理及 44.1kHz 小片段的舍入累计。

修后 `20261109-101111-a8949311` 为真实 60 秒全流程 PASS：60.080 秒 / 1956 帧，成品 60.0988 秒、最大视频间隔 235.844ms；音轨 439.82456/879.47673Hz、半音量比 0.500784，声画脉冲偏差约 −10.8～29.9ms，暂停/静音/效果及取消/释放/写入失败隔离通过。每秒时间片诊断不再有反向重叠，真实中断仍保留；这不等于声音绝对无缝。新的 1800 秒复测为 `20261109-101437-4436d456`，使用固定十秒资源采样桶与逐分钟句柄名称快照，避免旧递推采样在操作阶段中漂移；+2 预算未变，原 30 分钟 FAIL 不改。工具自动保存源码快照和产物摘要，之后编辑不能冒充已经加载的测试输入。

同一主进程/主录制身份过滤后的短测对比在 `recording-endurance/audio-timeline-before-after-20261109.json`：修前 58 份报告共 119 次时间片反向重叠、最大 68.867ms；修后 58 份报告为 0。对应稳定第二音轨窗口的总短静音约 155→54ms、最长约 46→24ms；窗口按两次实际动作时间选择，并非逐采样相同输入，不能据此声称所有声音差异只由本修正造成，也不能把残留间隙一律认定为录制错误。正常控制/设备中断仍按真实时间保存。

测试入口维护：`run_local_playback_test.py` 原先编译测试目录全部 Java，会误混合 JNI stub 宿主与依赖真实 AAR/Kotlin 的导出/录制宿主。SDK 基线 `1edb7b1` 的已提交源列表独立编译即失败，说明不是本轮音频修正造成；`ClipExportActivity` 至少从 `f8cd561` 已加入该目录，未确定这个入口首次失效的更早提交。现复用 `run_native_rate_test.py` 的明确 Native 测试源列表，只调整测试构建范围，不修改既有行为断言或 JNI stub；本轮编译对照 `build/verification/recording-test-source-boundaries/20261109-091849/results.json` 保留原失败和修后成功。

11-09 最终长测 `recording-endurance/20261109-101437-4436d456/result.json` 为 **PASS**：实际录制 1800.197 秒 / 57141 帧，文件 1800.294744 秒，完整独立解码无错误、视频 PTS 严格递增、最大帧间隔 282.967ms。30 轮共 300 个既定动作全部执行，原色/灰度、两种循环、1×/2×、两条音轨、音量/静音、暂停定格及实际 cue 标记通过。第 0/15/29 分钟声画脉冲差约 −17.1～65.8ms，440/880Hz 与半音量原断言均通过；这是软件输出与成品检查，非物理面板/扬声器测量。前后四分钟 fd 中位数 362→362、线程 53→53；native heap 中位数约 +1.77MB，RSS 约 −70.75MB，未为后两项新增通过阈值。24 次取消的匹配边界 fd 299→299、线程 45→45，任务文件句柄关闭；切源/Surface/stop/close 及 EFBIG 写入失败不终止播放通过。`execution.json` 保存 ART 退出 0，`coverage-analysis.json` 保存 300 个动作与 178 次 Awake 采样核对。

该轮原生 Logcat 没有对应 PID 的消息，`native-diagnostic-availability.json` 明确记 UNAVAILABLE；不能据此宣称没有原生错误或已核对该轮 PCM 时间片日志。独立的状态失败检查、录制进度和成品断言有效。该轮 AAR `72cbd78f…` 已归档为 `build/verification/recording-continuity-artifacts-20261109/android-debug-endurance-tested.aar`，native 为 `f1cc3751…`。原 30 分钟 FAIL 及其 +8.5 fd 的具体所有者仍未查实，不因新轮通过就登记“泄漏根因已修复”。

同一长测 AAR 的短生产回归 `recording-endurance-regressions/20261109-104930-58471e76`：audio 5.839s、subtitles 38.064s、scrub 9.298s，全部 exit=0，沿用原断言。`step-stress/20261109-105123-f0679855` 旧/新各两轮逐帧、VFR、EOF 重播和 2× 循环通过；测试专用内核文件日志已拉回。有限通过不关闭旧版也曾复现的偶发解码错误。

#### 静音诊断遗漏与测试日志（11-09）

短录制回归 `output-recording/20261109-104629-465038ad` 的设备步骤完成，但成品分析因没有 `pcm_state silent=1` 而 FAIL。独立解码静音稳定窗口 RMS 约 0.0000191，低于原 0.0003 阈值；为查实来源，临时测试进程用转发原始 AAudio write 的只读统计探针，确认连续静音窗口实际提交的 S16 采样为 −1/0/+1、最大绝对值 1。上游 audioconvert 默认 TPDF/20-bit threshold 与此相符，但没有逐节点截获来确定噪声生成点。原 debug 日志已有严格全零判断，本轮 20ms 连续确认暴露其量化底噪漏报，属于诊断算法遗漏；不是录制突然有可闻声音的证据。

修正位于自有 `output_recording.cpp` 的 `PLAYBACK_DIAGNOSTICS` 内：仅把 ±1 LSB（最高 −90.3dBFS）归为诊断静音，继续要求连续 20ms；不改 PCM、编码、播放映射及原成品 RMS/时序断言。日志采集新增显式 `--direct-log`，API30+ 独立 ART 中把四个 SDK 标签保存到本任务文件并继续转发 logd，按实际 PID/录制身份取原始边界。辅助库不在 Android.mk/AAR，不改系统标签属性或业务 App。release 不包含上述日志判定和测试环境开关。

一次性探针证据为 `recording-pcm-input/20261109-105253`，**仅作诊断，exit=1**：主录制完成，但旧的即时四轮取消 fd 断言报 183→187；该次没有句柄所有者快照，不能直接归为系统缓存，也不改原失败。已有平台缓存对照和本轮 24 次匹配边界检查分别保留，不能用一次短测重跑覆盖这些不同测量。日志修正后的实际短录制与最终产物核对在下文追加，不以构建成功冒充运行通过。

#### 最终短回归与未关闭项（11-09）

日志修正 AAR `d2dae88e…` 的首次短测 `output-recording/20261109-110556-ab1bb929` 在旧即时资源断言报 fd 184→190，原 FAIL 保留。按实际 PID 15111 找回同一进程的 direct log，静音/恢复边界已正常确认。该次没有原始句柄归属快照，不能声称已查实六个句柄全部来自系统缓存。

将已由平台独立对照支持、并在长测使用的相同缓存阶段测量提取为测试专用 `RecordingResourceProbe`，供两个测试宿主共用；四轮短取消的 fd +2 预算保留，增加线程 +2 及每次取消立即核对任务输出文件句柄，不剔除任何缓存 fd。NDK 测试 JNI、shell/独立 Demo 装载与源码清单同步更新；不进入 AAR。此为测试测量职责整理，不改变 SDK 释放时机。`output-recording/20261109-111114-e37012de` 的设备步骤完成，fd 167→167 / 线程 37→36，各次输出句柄关闭；独立解码的灰度/原色、静音/增益（比值 0.503225）、暂停、裁剪/透明叠层、旋转、公共时间轴等旧断言通过。

**该短测整体仍 FAIL**：声画脉冲偏差为 40.183ms / 139.498ms，后者超出原 120ms。`media-analysis.json` 单独保留其余成品检查及同步 FAIL；测试仅延后抛出同一断言以完成独立检查，没有放宽误差、改 PCM 或加固定延时补偿。长测补充的第 0/15/29 分钟两组 2× 窗口采样诊断为约 25～109ms（`two-speed-sync-diagnostic.json`），不能覆盖这份两秒 A–B 片段的所有边界。

使用已保存、用户确认过基本体验的原录制 native `872580a9…`，与失败短测相同 DEX、相同字节片源和控制顺序执行旧版对照，JVM API Jar 逐字节相同；证据 `recording-sync-baseline/20261109-112031`。旧版设备步骤 exit=0，原同步选取窗口为约 39.619/48.930/98.997ms；补充观察到另一处 1× 循环边界约 143.093ms。新版相应 2× 片段约晚 40ms，当前样本提示本轮影响风险；不同实际控制/播放相位、旧版已有的边界偏差尚未分离，不能仅凭这对有限样本认定是旧问题或已证明新回归。问题可能位于播放输出时序或录制时间映射，具体根因、首次引入提交和责任层仍待查实；本轮未对此加补偿或改上游源码。

共享测量重构后的当前 AAR 再执行 `recording-endurance/20261109-112219-772ea310`，结果为 `PASS_LIFECYCLE_ONLY`：原设备位置/录制时间片策略检查、24 次取消及切源/Surface/stop/close/EFBIG 隔离通过，仅代表短生命周期回归，不冒充再跑一次 30 分钟。debug/release AAR、本地发布及 App APK 构建成功；日志修正发生在 debug 条件内，长测版本与当前版本、release 对照及最终包摘要在 `build/verification/recording-continuity-artifacts-20261109/final-verification.json` 区分。

本轮结论：30 分钟既定场景通过，短区间循环同步仍未达验收，**整体验收未通过**。后续应先用相同源时间标记同时核对真实显示回调/Surface 与 AAudio 消费及录制落点，分离循环供帧、播放时钟和录制映射，再按查实层级修复；不通过延迟一条分支或放宽测试来关闭。旧句柄增长所有者、历史逐帧偶发问题、物理输出/多机型边界仍保留。测试已结束，未安装业务 APK，本轮未提交或推送。

#### 短 A–B 纹理时序根因与修正（11-09 后续）

允许改变的是错误丢帧清理造成的图像提前；必须保留硬解→OES→GPU→显示/录制、正常时间调度、首次 preroll、暂停、定位、两种循环、逐帧、字幕和释放契约。共享修改在 MediaCodec 视频解码器，回归范围因此包含无录制的播放与截图，不能只验成品同步。

分层证据位于 `build/verification/recording-sync-probe/`。`20261109-120526-current` 使用保存的原失败片源、相同控制顺序及显式校验后的聚合库，同时记录解码输出、OES 更新、最终 GL 回调、测试 Surface 像素与 AAudio 原始计数。Surface 图像与录制视频通常只差约 1ms；最终 GL 回调按 PTS 调度基本正确。但循环边界的实际白闪已出现时，其对应 source phase 仍为 0.9 秒，应该到下一整秒才出现。`presentation-analysis.json` 对每个边界稳定报 FAIL。

查实的因果链是 `gst_video_decoder_finish_frame()` 裁掉段外参考帧 → 该帧的 GL sync meta 被释放 → `_amc_gl_render_on_free()` 以非等待模式遍历整个此前队列 → 连续 release/update/pop 仍由下游持有、尚未显示的帧。它们共享同一 OES/SurfaceTexture，后续较早的 PTS 因此配上较晚图像。日志中 2.966/3.000/3.033/3.066 秒纹理先被连续更新，随后才显示 2.933/2.966 秒 PTS，直接支持这条链。AAudio flush 后的 raw timestamp 另有计数偏移，探针未校准的时间戳不当作物理发声证据。

来源和层级：这段“free 时遍历到未来帧”的实现从 `a9bd60a` 纳入的 GStreamer 1.28.8 源码即存在，`00c0092` 仅增加分段 EOS 处理，未改该队列逻辑；旧 native 对照也出现过边界偏差。属于继承的内核队列所有权缺口，以及此前只检查时间戳/有限窗口而未检查实际图像内容的验证遗漏。本轮连续 PCM 映射曾使部分 2× 样本另外增加约 40–50ms，不能把全部数值差异归到该上游逻辑；这次以修后真实输出同时达标验证，不增加固定音频延迟，也不宣称逐项解释了全部历史波动。

实际修正在仓库内的 GStreamer C 文件 `gstamcvideodec.c`：同步结果按 GL meta（含复制的 meta）记录仍存活的消费者；free 仅回收队列头连续无人使用的帧，遇到仍被下游持有的帧即停止。真正的 wait 才允许推进到请求帧；纹理变换只访问发起 wait 的有效 buffer，避免队列保留已释放 buffer 后访问弱指针。保留有序 MediaCodec 归还、计数和原 flush/close 路径。通过既有派生 androidmedia 归档替换同名对象，链接唯一聚合 so；没有改 Android 系统、App 业务或加 CPU 视频读回。

测试增加 `--trace-presentation --direct-log`：仅独立测试进程读取 Surface 中心像素，对照最终显示回调的源时间；生产 GPU 链不读回。逐帧 OES/GL/PCM 诊断只在 debug 且显式环境开关开启时输出，release 排除。MARK 额外记录单调时钟，保留原快照输入及原时序预算，用来区分状态轮询和控制延迟。

保留的实验/失败，不能算通过：

- `115729-current` 误加载构建目录旧聚合库，不能据此否定修正；之后显式从 generated 目录选择并保存库摘要。
- `120824-current` 的提前按 output segment 裁帧候选阻断首次 preroll：输出段要等正常 finish 才更新，提前丢帧又压住 SEGMENT。该候选已撤回，最终方案不复制/猜测基类段事件逻辑。
- `121608-current` 的新队列修正通过 13 个 Surface 白闪对照，稳定音画脉冲约 35–81ms；设备步骤/取消释放完成。但原快照 end=10.168s、实际成品约 10.464s，超过 250ms 的公共时长预算，**整项仍 FAIL**。有 AAudio 拦截探针，尚未查实这次超差来自状态轮询、命令等待还是录制处理，不以随后通过重写该结果。

去掉 AAudio 拦截探针后，同一队列修正的 `output-recording/20261109-121829-5ed2122a` 实际通过全部原成品断言和新增 Surface 检查：10.231378s / 404 帧，声画偏差 39.396/65.356ms（原 120ms），半音量比 0.504066，1×/2× 周期 1.000389/0.501256s，fd 185→185、线程 37→36；原色/灰度、静音、暂停、几何/叠层、旋转、取消/释放通过。该 AAR 是原 JVM 内容配重编 native 的明确标识候选包；正式 Gradle AAR/APK、受影响旧路径及较长组合录制结果在后续补录，不能把候选通过冒充正式产物已回归。

正式 Gradle debug AAR `0b24143a…` 的 `output-recording/20261109-122758-6c269e3e` **PASS**：10.201344 秒 / 394 帧，原 120ms 同步断言实际为 39.621/100.069/95.342ms，新增 Surface 像素/源时间检查通过，半音量比 0.498220，1×/2× 周期 0.999934/0.499261s。原暂停/静音/几何/叠层/旋转、公共时长与资源释放检查均通过；MARK end=10.068s、完成状态=10.175s，额外单调标记保留原断言输入，未用于放宽预算。它证明该正式包本机短场景达标，不把 `121608` 的探针超差或历史未查实失败改成通过。

`recording-oes-artifacts-20261109/artifacts.json` 校验正式 debug/release 派生 androidmedia 归档中的解码对象与实际源码构建对象逐字节相同；APK 三份播放库等于上述 debug AAR，本地 Maven 等于 release AAR。旧 JVM API 不变、没有测试辅助库进入 AAR/APK，release 无显式测试时序开关/日志，ELF/APK 16KiB 对齐与签名通过。SDK 构建日志 `build/recording-oes-final-sdk-build.log`、采用方日志 `JustSoSo/build/verification/recording-oes-final-app-build.log` 均成功；JVM 单元任务 UP-TO-DATE，沿用之前实际执行记录，不算重跑。正式 APK 未代装，受影响运行回归在后续补录。

正式包的受影响回归已补齐：`recording-oes-regressions/20261109-122757` 使用 debug AAR `0b24143a…`，录制、音轨、字幕、拖动、整段/A–B 循环、MediaCodec 音频、调速、旧/新逐帧对照（各 2 轮）、截图和固定参数导出全部 exit=0；其中循环/切轨/调速回归耗时 354.293s，逐帧对照 37.357s。四分钟组合录制 `recording-endurance/20261109-123631-8878247b` **PASS**：240.152033s、7784 帧、字幕叠层 6455 帧，三组 1×/2× 声画脉冲偏差最大 68.781ms，半音量比 0.4967–0.5004，暂停画面最大差 0.0257；资源样本 54 份、线程 52–53，记录中没有达到长期增长分析阈值。测试期间每 5 秒发送 WAKEUP/中性 SHIFT_LEFT 保持设备亮屏，未修改系统电源或日志属性。

最终产物核对见 `build/verification/recording-oes-artifacts-20261109/artifacts.json`：debug AAR SHA-256 `0b24143a…`，release AAR 与本地 Maven publication 相同，JustSoSo debug APK 内三份播放库与 debug AAR 相同；正式解码对象与 Debug/Release 派生 androidmedia 归档逐字节核对，release 不含测试库和 opt-in 时序日志，APK 签名与 16 KiB ELF 对齐通过。APK 没有代替用户安装，真实业务 UI、其他设备和物理音画仍需单独验收。
# 2026-11-18 缓存回退的录制图形交接准备

为后续正式缓存回退，将已有仅 debug 的旧帧释放与新图形上下文交接整理为录制器内部能力。录制回调登记在途帧，交接等待录制线程及回调释放旧 GL 引用，再接收新帧并重建录制图形上下文；不增加公共 API，当前正式播放器尚未触发此能力。普通录制受影响：每帧新增在途登记和互斥同步，回退以外仍按原时间线编码。修改层为 SDK 自有 C++ 录制器与 debug 回退调用，非系统或 GStreamer 上游；这是正式接入前的能力缺口整理，不声称修复了已发布播放器的缺陷。

debug AAR `e3e157240e5b9b4af22da4a0b4e0fa3b4daebe84c49693a55813841582da2a44`、release AAR `d41e1191d64b415b6ef3c3373d02dabfbf736f074a1ef9ca7c9fadc6fe862a51` 均构建成功。vivo V2244A / Android 14：debug 普通录制 `output-recording/20261118-144005-10e5c3c1/` 的原色/灰度、PCM、倍速、暂停、音画脉冲、取消、停止、切源和释放专项及独立成品分析 PASS；受控缓存故障录制交接 `network-playback/20261118-144147-c3ea79e6/` PASS，成品故障前后非黑、有声音频及恢复后画面变化见 `local-playback/20261118-144206-031a211d/recording-fallback-analysis.json`。交接门闩期间停止 `20261118-145000-eba2da95/`、取消录制 `20261118-145046-d9962082/`、切源 `20261118-145410-06f8bd7a/`、暂停恢复 `20261118-145452-3a795158/` PASS。以上均为单设备 debug 注入，未验证正式缓存或回退中音画同步、物理播放或多设备。

切源首次 `20261118-145249-d83c996c/` 因主机 ADB daemon 连接失败、服务器无请求而未启动播放器，整轮 FAIL，原记录保留，不能认定为播放器失败。release 普通录制 `output-recording/20261118-144302-024badc9/` 的设备步骤通过，但现有完整成品验证要求只在 debug 提供的诊断时间戳，整轮 FAIL；独立补充检查 `release-coarse-analysis.json` 确认原色/灰度/原色及静音/有声稳态，不能替代原时间线与音画同步断言。正式缓存回退接入、release 下交接及受影响最终产物回归仍待完成。

上述验证后复核发现一般录制的帧回调还会无条件再次唤醒录制线程，已调整为仅在交接等待且最后一个在途回调结束时唤醒；因此上述产物属于调整前候选，不能当作当前代码的最终验证，需重新构建并复测普通录制和受控交接。

调整后重新构建 debug AAR `d8f558c7eaa624d967f4303f3a4888e87e380e9223ec149bbae27d7be1f27e0e`、release AAR `37364393b4dd865e0fb719b5ab97888c950fb4caa5cedafa4b043632060cd305` 成功。同设备 debug 普通录制和成品分析 `output-recording/20261118-145828-260e690f/` PASS；缓存故障注入的录制交接 `network-playback/20261118-145936-b36ae046/` 及门闩中停止 `20261118-150030-1ea3c333/`、取消 `20261118-150130-6bd6ac9e/`、切源 `20261118-150222-4a4715c7/`、暂停恢复 `20261118-150307-40fd05a9/` 均 PASS。release `output-recording/20261118-150418-cd5b033f/` 设备步骤通过，原完整分析仍因缺少 debug 时间戳而 FAIL；该目录 `release-coarse-analysis.json` 独立验证原色/灰度/原色和静音/有声稳态通过，不代替完整音画时序。正式回退、release 交接、故障期间音画同步和多设备仍未验收。

后续字幕候选 debug AAR `51b186d101d67684e189bc7d4c78c5bdf4c9a761bd7f484a77253fc05f9417ed` 的受控缓存故障录制交接 `network-playback/20261118-181816-f22d70e6/` PASS。此为诊断注入及单设备专项，不代表正式缓存回退、release 交接或音画同步已验收。

同一 debug AAR 的普通录制 `output-recording/20261118-182006-ddb47e3c/` PASS，独立分析成品画面、PCM 和时间轴，设备专项涵盖效果、倍速、静音、循环、暂停、停止、取消和切源；不替代正式缓存回退录制或多设备验证。

## 2026-11-19 正式缓存回退录制

SDK 在 `f3a0a80` 中已将录制交接接入正式缓存回退。此次复用 `2b630fd` 的 release AAR `267214a3a441c498ba643b9cffbd0d4f0e56db7e7d4cff16215c5e8de4ab2694`，使用 Vivo V2244A / Android 14。测试启动一次录制，以 8 MiB 缓存播放受控 HTTP 片源，定位到 220 秒时由服务端对非零范围请求返回弱 ETag。测试核对同一来源代次的回退状态和真实目标帧，服务端核对回退前后的请求。继续使用原录制对象完成 MP4，随后等待播放器进入 RELEASED。

三轮专项均通过。证据位于 `build/verification/kotlin-network-subtitle/`，各轮保留成品、请求日志和 `recording-fallback-analysis.json`。

| 轮次 | 成品时长 | 回退期间最长帧间隔 | 两侧稳态音画偏差最大值 |
|---|---:|---:|---:|
| `20261119-145835-1921f805` | 9.445 秒 | 1.104 秒 | 42.3 ms |
| `20261119-145959-b86fa589` | 9.365 秒 | 1.043 秒 | 41.1 ms |
| `20261119-150040-0ccc3358` | 9.171 秒 | 0.939 秒 | 42.9 ms |

FFmpeg 独立解码每轮全部 232 帧，核对回退前后的红绿标记，三轮时间戳严格递增，未发现黑帧。AAC 解码后的音频时长与 MP4 共用时间线，回退前后每侧至少两组闪光与声音脉冲满足原有 120 ms 预算。帧间隔显示回退期间成品会暂时保持上一帧。测量覆盖 MP4 内的画面与声音，交接期间的新操作另由 2.3 验证。

首轮 `20261119-145716-7cf57914` 使用 2 MiB、无节流的受控源，首帧停在约 67 ms，尚未进入录制或缓存回退，保留原失败记录。后续使用 8 MiB 并让服务器按块发送，保留原有成品断言。首轮启动等待的具体内核原因仍待确认。本轮变更限于测试和验证记录。

普通录制使用同一 SDK 提交的 debug AAR `d89da5347aecf6e2234de9d05808a7599ee9778b06aa788d68331e21a2374ee2`，运行 `run_output_recording_test.py --direct-log`，`output-recording/20261119-150127-93a8cbe1/` 通过。覆盖实时色彩、裁剪、音量、静音、变速、循环、暂停、旋转、取消、切源及资源释放。release 的回退后选轨录制 `20261119-150225-fe288cb2` 通过，实际输出为第二音轨。

同一 debug AAR 的停止边界专项增加 `--trace-stop --delay-stop`，模拟解绑前等待 500 ms。`output-recording/20261119-151522-ab857198/`、`20261119-151625-434db409/`、`20261119-151724-8ad36189/` 三轮通过。日志显示音频解绑耗时 542.1、544.2、532.4 ms，结束时间均在解绑开始前确定。成品分别为 10.103、10.113、10.127 秒，均保留停止前 40–120 ms 的声音并满足原有时长及音画预算。取消、切源、释放及录制结束后继续播放的原断言通过。

对上述三份 release 真实回退成品另解码末尾 PCM。距容器结束 120–40 ms 的归一化 RMS 为 0.00181–0.00183，超过原普通录制末段有效音频阈值 0.001。各轮 `recording-stop-pcm.json` 保存测量值，正常停止与回退可以在同一录制任务中完成。模拟慢解绑的验证使用 debug，release 验证正常收尾。本轮仅补验证，历史 434.935 ms 自然解绑等待对应的结束边界缺口及修复仍见本文件开头。

测试片源 `cache-recording-pulse-20261119.mp4` 的 SHA-256 为 `ca0d639e09377fb7a0799053617a7c98670affcb05271877b186397ea04a45df`。可在已有的 `build/verification` 目录下用以下 PowerShell 命令生成，再执行专项。

```powershell
ffmpeg -hide_banner -loglevel error -nostdin -n -f lavfi -i testsrc2=size=320x240:rate=30:duration=240 `
  -f lavfi -i 'aevalsrc=0.017*sin(2*PI*440*t)+0.32*sin(2*PI*880*t)*lt(mod(t\,1)\,0.13):s=48000:d=240' `
  -vf "drawbox=x=110:y=80:w=100:h=80:color=0x501010:t=fill,drawbox=x=110:y=80:w=100:h=80:color=white:t=fill:enable='lt(mod(t,1),0.133)',drawbox=x=5:y=5:w=45:h=30:color=red:t=fill:enable='lt(t,100)',drawbox=x=5:y=5:w=45:h=30:color=lime:t=fill:enable='gte(t,100)'" `
  -c:v libx264 -preset ultrafast -b:v 600k -minrate 600k -maxrate 600k -bufsize 600k `
  -x264-params nal-hrd=cbr -g 30 -pix_fmt yuv420p -c:a aac -ac 2 -movflags +faststart build/verification/cache-recording-pulse-20261119.mp4

python -X utf8 tools/run_kotlin_network_subtitle_test.py --sdk $sdkPath --device $testDevice `
  --artifact android/build/outputs/aar/android-release.aar --fixture build/verification/cache-recording-pulse-20261119.mp4 `
  --formal-cache-load --mode recording-cache
```
