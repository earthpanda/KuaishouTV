# 倍速切换

## 调速事件与 reset-time flush（2026-11-09）

基线 SDK `303f005`。本轮先追查上一轮独立示例的 segment 格式断言，再验证 HTTP MP4。BaseSink 在首个 TIME 段之前或普通 seek 的 FLUSH_STOP 之后也可能收到广播 INSTANT_RATE_SYNC_TIME；原实现直接按 TIME 转换 UNDEFINED/BYTES。自有 `4409fa7` 的前向映射分支还会在转换失败时使用未初始化位置，属于原有格式边界缺口与后续实现遗漏的叠加；仅凭上一轮日志不能证明两次断言都由同一事件顺序触发。本轮确定性事件回放覆盖这一边界，旧库失败、新候选结果分开记录。

真实 HTTP 回放又确认了旧通知重放：暂停定位 1000ms → 2× → A–B 500..2500ms，调速 seqnum 658；普通 flushing seek seqnum 670 清空段后，上游 pad 仍可重发旧的 sticky 658，促使同步广播再次到达。无段延迟应用的中间候选把旧倍率 2 乘到新 seek 已包含的 rate=2，得到 4× 及错误 base；证据 `build/verification/local-playback/20261109-175839-8b04fa16/controls-trace.log`。这不是网络服务器或 UI 抖动；中间候选扩大了原本未兼容的事件边界，不能标为已修完。

修复在现有源码构建的上游 BaseSink C 及 SDK C++ 音频输出/补偿层：reset-time=true 的 FLUSH_STOP 记录取消边界，使用 GStreamer 可处理回绕的 seqnum 比较忽略更早的 rate/sync；旧通知不再请求管线协调，旧 sync 也不再向 selector 传播。合法的新通知在无 TIME 段时保留最新锚点，TIME 到来再应用；BYTES 不做 TIME 运算。音频输出在处理器之前消费旧通知且不触发旧 PCM 清理，独立 pitch 入口也有同一边界。局部 reset-time=false 仍保留最新倍率/时钟，不增加 seek、线程或重试。

测试新增首段前/flush 后、多次调速、BYTES→TIME、seqnum 回绕、旧 rate/sync 在新段前后重发、独立 pitch 与实际 output bin 检查，并保留原未来/重复段及循环断言。上述确定性检查及完整调速最终候选通过，证据为 `build/verification/network-final-regression/20261109-190246-5cdb7c72/`；其余旧路径回归结果与最终产物统一在 [网络播放](network-playback.md)。下文历史通过不作为本轮结果。

### 局部清理被真实 seek 取消

原回归 `network-final-regression/20261109-184440-a00abd39/` 在连续暂停调速后，最后一次普通 seek 触发 `Audio output reset failed`（start=1、stop=1、segment=0），未通过。局部 reset 与真实 FLUSH_START 共用下游 pad 的 flushing 标志，但没有所有权交接：真实 START 可能因 pad 已在局部清理中而被拒，随后局部 STOP 清掉该标志；另一时序则在真正取消后重发旧段，并把预期拒绝上报为 STREAM/FAILED。来源是既有音频局部清理的取消边界遗漏，修改层为 SDK 自有 C++ `audio_cutover.cpp`，不是 Android Codec 或网络源。最早引入提交未重建查实。

新增固定窗口使用真实生产音频 output bin，在局部 START、STOP、旧 SEGMENT 三个边界分别触发真实 flush。改前本轮库 `network-final-regression/20261109-185843-6302c0a3/` 与已留存 Maven 发布库（SDK `8878b0d`、native `ddb6bd1a…`，`build/audio-cancel-published-baseline-result.log`）在首个窗口均得到 accepted=0、real_delivered=0；释放局部清理后输出已不在 flushing。这是同一测试对留存二进制的复验，不是历史源码重新构建，证明问题至少存在于该发布库。

修复给同一输出所有者增加短临界区交接：真正 START 立即标记取消，不等待调速 control/stream 锁；若局部清理在途，只保留这一事件，完成局部 STOP 后、释放串行边界前转交原始 START。真正 STOP 继续由上游持有的串行语义排序，旧 PCM/完成事件被丢弃，不恢复被取消的旧段。非取消的实际清理失败继续报错；没有新增线程、seek、重试或错误吞并。三个窗口均验证原始 START 到达 sink、清空状态保持、旧 PCM/段不泄漏、无虚假 ERROR，并在上游 STOP(TRUE) 与新位置段后恢复 PCM；保留原 2 秒截止。

修后 `20261109-190246-5cdb7c72/` 完整调速专项 PASS，59.29 秒，run_id `735a396592cc4e35b35990b06bb1ddab`；三个窗口均 accepted=1、real_delivered=1、first/sink_flushing=1、旧 PCM/段/ERROR=0。原七档完整调速、稳态音高、九次暂停 A–B 调速及“普通 seek 取消 pending rate”全部通过，没有修改原断言或容差。受测 debug native `2ffe19879dd06015fbd7b4a25ec78ca7b2240e3790fc2cfaf83a6869d4de13c9`。

旧 RATE 对当前进度执行 FLUSH|KEY_UNIT：关键帧吸附造成回退，清空缓冲造成静止。中间的 FLUSH|ACCURATE 只能解决前者。本实现使用 GStreamer 1.28.8 已有的即时速率协议，不改变媒体位置、不清空视频或重启解码器，也不等待下一关键帧。2026-11-05 用户进一步确认调速时丢弃旧 PCM，允许因此短暂无声，优先最新倍速和音画同步；音频输出局部清理的本轮状态见文末。

## 入口及所有者

- `playback_native.cpp`：既有有界控制线程处理 RATE。要求已准备、稳定的 PAUSED/PLAYING 普通媒体；准备中、实时测试源和不支持的输入拒绝。相同速率在准备后直接确认。请求使用 `audio_rate_filter.cpp` 的 `playback_request_instant_rate`，start/stop NONE，仅带 INSTANT_RATE_CHANGE。不支持时保留已确认速率，不静默回退到 flushing seek。
- `GstPipeline`：由 demux 的 INSTANT_RATE_CHANGE 和 sink 的 INSTANT_RATE_REQUEST 协调共同 running-time，向音视频输出发送 INSTANT_RATE_SYNC_TIME；SDK 不自己建立时钟或发第二套同步时间。
- `audio_rate_filter.cpp`：创建常驻的仓库源码 SoundTouch pitch 独立类型。其 tempo/rate 保持 1，PTS 和媒体时长保持原始尺度。GstAudioBaseSink 按协调后的 segment.rate 转换输出采样数；pitch 用其倒数预先补偿音调。事件倍率相对于最近普通 SEGMENT 的 rate，不能将连续请求的倍率连乘。
- `playback_create_audio_output` 把格式转换、补偿和输出 sink 组成无队列的音频 bin，交给 playbin 的 audio-sink。补偿位于内部播放队列之后，避免 audio-filter 提前处理的旧音高 PCM 在切速后继续排队数秒；调速清理复用同一输出所有者，丢弃算法与设备的旧 PCM，不通过 seek 清空视频。
- 普通 seek/Surface 重建的 SEGMENT：同步设置 pitch 的 output-rate 等于输入 segment.rate，使 SoundTouch 不再承担第二次 tempo 缩放；更新 pitch 倒数。倍速后的 seek 仍由原有 seek 操作负责，不能把普通定位的 FLUSH 误判为倍速触发。
- LATENCY 消息：控制线程调用内核的 `gst_bin_recalculate_latency`，使用已有延迟协商。AAudio 设备缓冲、输出线程和关闭所有者不变。

非串行即时事件可能与音频链同时运行；适配器自身的 segment rate 由互斥锁保护，SoundTouch 公开参数由插件的对象锁保护。probe 随 pad 销毁，不引用 Session、不增加工作线程、逐帧 Java 回调或无界命令队列。官方开发包已有 SoundTouch 2.4.1 静态库，本轮选择 soundtouch 插件，无新增下载；原始 LGPL 等许可随现有许可资料交付。

## 明确边界

内核即时协议消除全管线清空和重新 preroll。按用户最新选择，旧速率的算法、ringbuffer 与设备待播 PCM 在音频串行边界丢弃；新 PCM 仍以原媒体 PTS 和共同的最新速率时间映射定位，允许丢弃区间暂时无声，不能将后续音频提前播放来填空。音高补偿和输出改变并非同一物理采样点，不能承诺严格下一采样及零过渡。非 1× 的音频会经过额外 DSP/采样转换，音质、设备负载和瞬态仍需实际试听。接受回调表示内核接受请求，不能代替实际输出验证。

诊断的 sink 输入 PTS 属于上游 segment。即时变速并不发送新的普通 SEGMENT，probe 不持有 sink 内部协调后的 anchor，因此 instant_override=1 时 running_ms 输出 -1；同时记录 instant_rate_notice 与 first_input_after_rate，确认事件传播和后续供帧。不能从两路入口时间戳相减宣称物理同步，也不能把首个入口 buffer 的时间当成实际呈现时间。

## 可重复验证

`android/src/test/cpp/instant_rate_test.cpp` 在真实 qtdemux、H.264/AAC 解码后，通过有界节奏的静音 GstAudioSink 捕获 **AudioBaseSink 速率转换之后** 的 PCM，视频使用同步 fakesink。独立测试 APK 不操作业务页面、不通过扬声器发声，不证明 MediaCodec/GPU 或物理同步。测试失败会返回失败，不能用 JVM 状态测试替代。

构建 debug AAR 后显式运行：

```powershell
python -X utf8 tools/run_native_rate_test.py --device <adb-serial> --ndk <android-sdk>/ndk/29.0.14206865
```

需要 JDK、Android SDK 35 工具、NDK、ffmpeg 和已解锁的 adb 设备；脚本生成 60 秒 440Hz 有声 MP4，编译/签名并安装独立 `com.ai.playback.ratetest` 测试包，原始结果保存在 `build/native-rate-test/result.log`。检查多次 0.5/1/1.5/2× 的请求耗时、进度斜率、实际输出音调、视频间隔、仅音频输出发生明确标记的局部 reset，并覆盖暂停后变速、非 1× seek 后继续变速、EOS 和释放。之后仍需业务 APK 上同片源的硬解 GPU、AAudio、快速连续操作、效果切换和退出验收。

也可加 `--headless`，将测试 dex、同版 AAR 原生库和本地夹具放到 `/data/local/tmp/playback-rate-test`，通过 shell ART 执行静音捕获；不安装或启动 Activity，不操作业务页面，不修改系统冻结/日志策略。普通 ELF 进程缺少 Android JNI 运行环境，不能替代此入口。`--loops-only` 可单独执行循环组合；每次返回码与本次原生完成标志均须成功。节奏捕获依赖实际线程调度，设备需保持亮屏约 3 分钟；脚本只读记录前后 wakefulness，息屏/Dozing 不计通过，不自动唤醒手机。该方式仍不验证 MediaCodec、屏幕或实际 AAudio 扬声器输出。

PCM 音调用 RMS 的 10% 正负门限提取完整周期，取周期中位数，并要求至少 95% 的周期在中位数 ±2 个采样内，要求仍为 440±6Hz。循环小振铃会让直接数零点误报；短静音又会让“总周期数/整个窗口时长”误报低音。两份排查窗口的旧估算约 446.88Hz/420.83Hz，离线 FFT 均为约 439.58Hz；后者实际包含约 42ms 零值。确定性夹具核对 440Hz+短静音、220Hz+短静音以及混合音高，防止错误音高混入稳态。真实输出另要求最长静音小于 250ms、非零样本超过 90%，帧间隔/速度独立验证。测试同时输出模拟设备每次 10ms 等待的实际均值与最大值，以区分输出节奏与测试线程延迟，不用它自动豁免失败。

回归还使用真实 playbin 的队列及流同步器，分别以 1×/2× 为基础 segment，填充 2× 队列后直接切回 1×：350ms 后采集首个 600ms PCM 窗口，并继续检查后续循环的实际声音、视频，以及只清理一次音频输出、视频不 FLUSH。旧 audio-filter 结构会让变速前已处理的音频在下游队列滞留数秒，直接 demux→decoder→sink 测试无法检出这一结构问题。构建/本次运行结果记录在使用工程采用记录中；算法和设备缓冲仍可能出现短过渡，不承诺零静音。

局部源码 BaseSink 另修正前向即时切速的 anchor：输出端已进入排队的下一段时，共同时钟可能早于该段；旧实现遇到负媒体位置会跳过更新，正位置又可能被 `gst_segment_do_seek` 夹回 start/stop，改变时钟定位点。现在保留裁切范围，以共同 running-time 为中心调整 segment 的 base/offset/rate：未来的 base 按旧/新速率之比缩放与 anchor 的距离，当前或已过期的段直接保存外推 offset，不移动 anchor。使用真实 BaseSink 事件分别验证负外推位置、正但早于 start 的位置、晚于 stop 的位置及下一段连续性；这些确定性用例与多轮视频/PCM 回归分开计证。反向播放不是当前 SDK 能力，本次保持其原处理路径。

2026-11-03 测试入口调整为直接启动可见的 `Playback native test` Activity，再在独立测试线程运行；保留 instrumentation 入口供其他环境使用。原因是当前 vivo 会冻结无前台界面的测试进程。测试期间保持状态页前台，不修改系统冻结/日志策略；该页没有视频输出，实际无黑屏与声音连续性须在业务播放器验证。当前脚本还会继续运行整段/A–B 回归，详见 [循环播放](interval-loop.md)。下段保留首轮构建时的历史状态。

本轮 SDK debug/release AAR、本地 Maven 和 JustSoSo debug APK 已构建，12 项 JVM 状态测试通过；新增原生测试 APK 已编译/签名，但设备输出验证尚待完成。首次直接运行无 ART 的原生程序触发 Android JNI 环境初始化失败；app_process 方式也未完成；因此使用独立 Android instrumentation 测试包。锁屏设备拒绝安装尚不构成播放算法通过或失败的证据。产物的 ELF/ZIP 16KiB 对齐、签名、SoundTouch 许可及 release 诊断移除已核对，记录在使用工程 build/verification/rate-artifacts.json。

非 flushing 循环中，下一段保留基础 segment.rate，而不是把即时倍率再次写入基础速率；音高 probe 保留即时倍率至下一次 flush。GstBaseSink 的跨段时间修复与派生归档构建见 [循环播放](interval-loop.md)。新增多档倍速跨多个边界的输出帧率/最长间隔/PCM 回归，不能用切速后短时供帧代替循环边界验收。

## 调速旧 PCM 清理（2026-11-05）

基线 SDK 423d2d0 / 接入工程 b3a0423。新增完整调速窗口检查，保留调速前 200ms 至调速后 2400ms 的全部输出 PCM；改前在 V2244A 上 2→0.5× 实测 333.90ms 静音，AudioBaseSink 同期报告 +333.895833ms 采样时间不连续，且没有视频录制、切轨或 seek。记录 `build/rate-transient-before-20261105.log`。此前仅等待 650ms 后测稳态的检查不足以覆盖这个瞬态，新增检查不替代原稳态音高、速度、循环和释放断言。

用户在看到上述原因后明确选择：调速可以清空旧 PCM；以最新速率映射保持音画同步，丢弃区间的无声可以接受。因此原“倍速完全不发任何 flush”仅对视频/解封装/解码及全局时钟继续成立；音频输出局部 reset 是有意改变，不能把旧的音频零 flush 断言直接当作新契约。持续播放、稳态声音、正确音高及循环/暂停/定位/切轨等非目标行为仍须验证，不因接受过渡无声而放宽这些要求。

根因证据指向即时速率映射与已经提交的旧 PCM 不能同时重新定时：输出原实现等待旧数据并沿用 next_sample 对齐，随后发生重新同步。问题层是原生音频输出与即时倍速接入的兼容边界，修改在 SDK C++ 音频输出所有者 `audio_cutover.cpp`；尚未重建历史版本，具体最早引入提交仍未查实，不能归咎于上一轮切轨互斥修复。

复用已有局部音频清理路径，在成功转发最新 INSTANT_RATE_CHANGE 后合并为一个待清理标记。下一次音频串行 buffer/GAP/完成事件边界清理算法、ringbuffer 和 AAudio 待播数据，再重发原 SEGMENT；reset-time=false 保留共同播放时钟与最新倍速映射，原始 PTS 不重写，不向源发 seek，不清视频。切轨的新 STREAM_START 与调速清理合并；正常 seek/stop 清除旧标记，暂停下不抢占 PCM/preroll 的流锁；无额外线程、定时重试或依赖。

后续完整回放又抓到清理与循环控制重叠：`build/rate-pcm-reset-full-mapping-diagnostic-20261105.log` 在调速后收到有效 SEGMENT_DONE，但非 flushing 续段请求返回 FAILED。固定窗口在清理期间发送同类续段，改前结果 `accepted=0/delivered=0`，`build/rate-pcm-reset-control-before-20261105.log`。再使用保留的基线三库（native SHA a7a96fd…、与 423d2d0 的 audio_cutover 源码摘要一致）复现同样结果，`build/rate-pcm-reset-control-423-baseline-20261105.log`；这是对已留存二进制的复验，没有重建历史版本。说明既有局部清理遗漏了上游控制入口，本轮每次调速也清理 PCM，扩大了暴露机会；不能归因于系统 Codec 或视图操作。

最终使用同一输出所有者的 `playback_send_audio_control`：在进入 `gst_element_send_event` 的 STATE_LOCK 前协调非 flushing 的倍速/循环请求与清理；即时下游通知继续复用原递归锁，普通 flushing seek/停止不走该锁。`audio_rate_filter.cpp` 和 `segment_loop.cpp` 两个发起方统一走此内部入口；输出 bin 只有一个稳定名称供当前 pipeline 定位，不存第二份可写状态。中间候选曾把锁放在 bin 分发内部，固定窗口发现 STATE_LOCK→control 与 control→同步分发的反序，2s 原截止失败；保留 `build/rate-pcm-reset-control-transitions-final-20261105.log`，该候选不交付。最终没有自定义 bin vfunc、额外 seek、线程、重试或公共 API 变更，GStreamer 上游和 App UI 均未改。

初版 PCM 清理候选在 V2244A / Android 14 / arm64（ADB `10.192.34.183:40013`）完成以下执行；尚不包含后续控制入口修复，不能冒充最终库结果：

| 对象 | 本轮结果与证据 |
|---|---|
| SDK debug/release AAR、本地 Maven、App debug APK | 构建成功，分别见 `build/rate-pcm-reset-sdk-build-20261105.log` 与 JustSoSo `build/rate-pcm-reset-app-build-20261105.log` |
| 完整调速瞬态 | `--headless --rate-transitions-only`，run_id `23ed5762749148dfa949ff74bb58936b` PASS，`build/rate-pcm-reset-transient-fixed-20261105.log`。7 次调速逐次确认一次旧 PCM 清理、原速率映射/clock/base_time 保留及 next_sample 丢弃，随后稳态 440±6Hz 及原静音断言通过。全部瞬态原样统计，最大静音分别为 50/190/280/66.67/36.10/437.33/107.67ms，不宣称比旧方案更短或无声过渡已消失 |
| MediaCodec 音轨及循环 | `--headless --amc-audio-only`，run_id `f12078b3b2de4a1f803fa2bf88d99e46` PASS，`build/rate-pcm-reset-amc-20261105.log`。真实新轨 PCM/中文标签、0.5/1/2× 切轨、静音、A–B、自然 EOS、整段循环、2→1× 和释放通过 |
| 生产 JNI／硬解／GPU／静音 AAudio | `--headless --sdk-audio-only`，run_id `b2ce5f6325ae4af0b8b391ca2cc5e8a5` PASS，`build/rate-pcm-reset-sdk-audio-20261105.log`。暂停/播放切轨、非黑视频、倍速/循环、停止、过期来源及带 pending 释放通过；不是扬声器录音 |
| 初版产物一致性 | APK SHA-256 `387e2530a4a71820ea13b580a015ec539f08f2d76a341c23b19512245fd31dcd`；debug native so `d39a3c683719f50870a7bd4bd70879cc200cdaab7bf5ffbce25599f10e88d17a`。APK/debug AAR/设备生产库一致，release AAR/本地发布一致；签名、debug/release ELF 与 APK 的 16KiB 对齐、测试 trace 未入生产库检查通过。保留清单 `build/verification/rate-pcm-reset-20261105/artifacts-initial-candidate.json` |

旧默认回归的首轮在 2→0.5× 测到 340.50ms 静音而失败，`build/rate-pcm-reset-rate-loops-20261105.log`；该夹具原本仅接 standalone pitch，没有生产输出 bin 的清理路径。集成夹具改为调用真实 `playback_create_audio_output`，保留稳态 PCM、音高/位置斜率、视频间隔、暂停/seek/EOS/释放等原断言；允许的音频 reset 用明确事件标记计数，不豁免视频 flush。新夹具首轮漏保留 AAC→volume 的格式转换，在播放前无法协商，记录 `build/rate-pcm-reset-rate-loops-production-20261105.log`；恢复原转换后继续回归，不作为生产故障。`rate-pcm-reset-rate-loops-final-20261105.log` 另有一次暂停循环映射校验失败，首次未记录前后字段，无法确证与上述控制重叠是同一次原因；保留失败并新增字段诊断、连续 9 次暂停调速及 pending 调速后的普通 seek 取消检查，初版专项 `rate-pcm-reset-paused-loop-mapping-20261105.log` 通过。最终库也已执行并通过这些检查，结果在下表；这不能补足首次失败缺失的因果证据。

最终控制入口修复版：SDK debug/release AAR、本地 Maven 构建成功（`build/rate-pcm-reset-order-sdk-build-20261105.log`，3m21s），App debug APK 构建成功（JustSoSo `build/rate-pcm-reset-order-app-build-20261105.log`，1m48s）。APK SHA-256 `eb67180bfc14eacb1ca2675ffeb6d704c2f76554546d6c32346345dd855f0fa1`，debug native so `e7527ab68d7fe154ecebb7cff982787e85173f285aa58e8a972a8c083f75891b`；APK/debug AAR/设备三库一致，release AAR/本地发布一致，GStreamer so 仍为 `743f9f1c7bbdbe3421fd5f8a4f806b4763a892c6fe50381ed6a04431df8e1c6d`。签名、debug/release ELF 与 APK 的 16KiB 对齐、测试 trace 未进生产库检查通过，完整源码/产物摘要在 `build/verification/rate-pcm-reset-20261105/artifacts.json`。

| 最终库对象 | 本轮执行结果 |
|---|---|
| 可控并发与完整瞬态、暂停、取消 | `--headless --rate-transitions-only`，run_id `c546b6cc8fbb4f7392c13169211fec34`，`build/rate-pcm-reset-order-transitions-20261105.log` PASS。固定窗口的倍速/续段/同步各 accepted=1、delivered=1；7 次完整调速逐次清理 PCM、保留最新映射/clock/base_time/原始 PTS，恢复后原音高及稳态断言通过；9 次暂停 A–B 调速/恢复及 pending 调速被普通 seek 取消通过。完整瞬态最大静音 36.31/203.31/336.00/102.31/21.23/404.65/79.00ms 原样保留，不以静音容忍豁免稳态检查 |
| 完整倍速与两种循环 | `build/rate_pcm_regressions_20261105.py <device>` 复用同版 so/DEX/片源。`build/rate-pcm-reset-order-full-rate-loops-20261105.log` PASS，186.08s；连续倍速、位置/音高/视频间隔、暂停/非 1× 定位、整段/A–B 多轮、静音、自然 EOS、清除循环和释放通过。原 PCM、次数、速度及截止不变 |
| MediaCodec 音轨与循环 | `build/rate-pcm-reset-order-amc-20261105.log` PASS，83.43s；真实解码 PCM、音轨选择、0.5/1/2×、静音、A–B/整段循环、自然 EOS 和释放通过 |
| 生产 JNI／硬解／GPU／静音 AAudio | `build/rate-pcm-reset-order-sdk-audio-20261105.log` PASS，4.73s；暂停/播放切轨、非黑视频、倍速/循环、停止、过期来源及 pending 释放通过 |
| GPU 拖动定位 | `build/rate-pcm-reset-order-sdk-scrub-20261105.log` PASS，8.52s；快速目标替换/最终精确落点、倍速、播放意图恢复/显式暂停、取消、退出 A–B、保留整段循环及销毁通过 |
| 硬解/GPU 下一帧 | `build/rate-pcm-reset-order-sdk-steps-20261105.log` PASS，6.69s；39 次 VFR 实际帧、末尾重播、2× A–B/整段各两次跨界及释放通过 |

前三组输入 SHA、实际返回码和前后 Awake 在 `build/verification/rate-pcm-reset-20261105/regressions.json` 及各日志记录。三组实际命令为 `python -X utf8 build/rate_pcm_regressions_20261105.py 10.192.34.183:40013`（执行时脚本仅包含这三组）。原地址离线、重连超时后，用户恢复连接；在同一 V2244A / Android 14、ADB `10.192.34.183:42555` 执行 `python -X utf8 build/rate_pcm_regressions_20261105.py 10.192.34.183:42555 sdk-scrub sdk-steps`，复用同版 so/DEX/片源且先核对设备输入摘要，两组返回码均为 0、前后 Awake；独立记录在 `build/verification/rate-pcm-reset-20261105/regressions-additional.json`，不覆盖前三组。两组进程已正常结束，检查无残留 NativeRateShell；未安装或操作业务页，不修改设备电源/日志设置。

实现、构建与已声明受影响范围的单设备原生回归通过；业务页面实际听感、屏幕/扬声器物理同步及多机型仍待验收。

本轮静态 source/input、三仓差异检查、App 290 Kotlin/0 违规、模板 278 payload/普通与 Room 正反夹具及各 94 链接通过；没有重跑不受 native 行为修改影响的 JVM 测试。

以上只验证原生映射、PCM 及 GPU 输出边界；不把共同 clock 或 sink 入口 PTS 当成屏幕/扬声器的物理同步证明。新版业务 APK 由用户自行安装，本轮未代装，未改变系统日志或持久电源设置。以上为提交前验证记录，提交及推送状态以 Git 为准。
