# 内嵌字幕

## 内嵌图形字幕（2026-12-01）

32 位电视使用 SDK `894f56b` 通过 SMB 播放《功夫熊猫》MKV，进入 PLAYING 后收到大量 `subpicture/x-pgs not accepted`，随后 Matroska 解封装器以 `not-negotiated (-4)` 停止，App 收到 `DECODE_FAILED`。该段 SMB 已交付 28,755,400 字节，日志中无对应读取失败。旧文本字幕 sink 的 caps 自 `00c0092` 起限定为 `text/x-raw`，图形轨道协商是既有兼容缺口。保留同源去除 PGS 的 A/B 对照待实测。

SDK 字幕 sink 接收 PGS、DVD VobSub 和 DVB。桥接层复用同一个 GStreamer 聚合库内的 FFmpeg 三个字幕解码器。VobSub 优先使用 codec_data，也接收 Matroska 发来的 DVD 调色板事件。缺少 VobSub 画布尺寸时，根据视频高度选用 480 或 576 行。DVB 接收 MPEG-TS 的 PES 字幕数据，移除传输头后交给解码器。字幕按视频帧的媒体时间由 GStreamer GL 合成器绘制。图形轨与文本共用选轨菜单，默认关闭。SDK 最多保留三个图形字幕显示状态，每个状态最多两个 Mi 像素。

SDK 使用既有选择器的异步重放来确认图形轨切换。已缓存的压缩包可能缺少更早的 PGS 调色板或对象，跨轨切换或定位后可能要等下一个完整显示集。暂停画面上的切换和关闭随下一张视频帧呈现。首轮范围为播放器中显示内嵌图形字幕。

按用户要求适配《功夫熊猫》的底部字幕。PGS 画布下三分之一内的字幕块在 SDK 合成时一起移动，下缘对齐到距画面底边约 4% 的位置。上方 PGS 与 DVD VobSub、DVB 使用原坐标。

双 ABI AAR `0.1.0-dev-20261201050340572` 构建成功，62 项 SDK 单测通过。PlayTV 的 32 位电视使用同库测试 APK 经 SMB 3.1.1 播放《功夫熊猫》原片，识别 3 条 PGS。默认关闭播到 47.6 秒，打开第 1 轨从头播放到 46.2 秒，在 39 秒附近的电视画面确认显示字幕。两轮均完成暂停、定位、停止和释放。一次从 35 秒直接起播未在 30 秒内进入播放，原因待核对。另一次因测试 Activity 取消未计入。

同一电视显示了本地 PGS、VobSub 和 DVB 样片上的图形。PGS 关闭对照未出现字形，内嵌文本返回预期字符串，原片去除 PGS 的对照片段可播放和定位。早期的 DVD/DVB 转码样片没有得到可见图形，后续用 SD 坐标内的标准样片复验。DVB 的像素高度及擦除时序仍待对照。原片逐轨切换、20 次重复验证、外挂 SRT、倍速、循环和步进回归未覆盖。本轮的电视画面和逐场景日志保存在 PlayTV 的 `build/verification/bitmap-subtitles`。

内嵌文本字幕已实现，最终 APK 同库字幕专项已通过；受影响旧路径验收仍有一次待查的完整音频回放错误，业务 UI 另验。允许新增字幕分支、状态和选择，必须保留原视频硬解/GPU、AAudio/音轨、即时倍速、两种循环、定位/拖动/逐帧及资源释放。改前 SDK d27a356 的通过记录只作基线。

`SubtitleTrack` 包含 generation/index/title/language/codec；来自 `state.subtitleTracks`，最多 64 轨，元数据每字段最多 256 个 Unicode 字符。未知标签留空（例如 MP4 handler_name 不保证由内核映射成 title），不伪造标题。`selectSubtitleTrack(track)` 选择，`null` 关闭；默认关闭、不做语言自动偏好及持久化。Accepted 表示入队，pending 独立；native 同时核对 current-text 和文本输出 STREAM_START 后确认。播放中的未完成选择 3 秒截止、无重试；暂停冻结截止，允许恢复播放再确认，不自动播放。选择失败关闭文字并报告 SUBTITLE_UNAVAILABLE。

原生 `subtitles.h/.cpp` 使用 playbin 的自定义 text-sink/appsink。新增链接锁定开发包中已有 LGPL subparse 静态插件；没有外部下载、字体包、Pango 视频叠加器或新线程。playbin 为文本分支提供原有有界 queue，appsink async=false、最多 2 buffers；每个输入最多 32KiB，输出最多 4096 Unicode 字符，16 条候选，合并输出最多 16KiB。流切换及 flushing seek 清理旧候选。只映射文本 buffer，禁止映射视频或改变硬解/GPU 输出。

文本 appsink 保持 sync=true，按内核时钟节流，防止提前读完整条字幕并淘汰尚未显示的候选；此前 sync=false 仅为诊断实验，已撤销。自定义 text-sink 接收 playsink 的 subtitle-flush 协议，仅清理文本队列并解除未来字幕的等待，不全局 seek 或清理音视频。若所有文本输入已提前 EOS，input-selector 可能没有后续数据落实 pending 选择；新增显式 text/x-raw 缓存回放请求，在现有 GStreamer 异步执行器处理有界快照，不创建自有线程。普通音轨选择不触发该私有事件。最终结果以使用工程本轮验证记录为准。

字幕拥有开始/结束媒体时间，先与当前 GstSegment 裁切，再转换为 stream time。已有 GLib 控制线程每 20ms 引用视频 sink 的 last-sample，读取实际画面 PTS/segment，按该媒体时间选取字幕，覆盖暂停 preroll、定位、步进、拖动、非 1× 与循环；不从 Java 墙钟或状态进度外推。只有文字/区间变化才通知 UI，跨 JNI 用有界 Base64/UTF-8，中文及补充平面字符不会损坏。`SubtitleCue` 的 ns 区间可能因 seek/循环裁切；它表示画面对应字幕，不代表物理屏幕扫描时间。没有有效视频 sample 时不显示字幕。

宿主用平台字体以纯文本显示 `state.subtitleCue?.text`，保留换行，不解析 HTML。普通/全屏沿同一个视频区域叠层，字幕不跟随裁剪缩放或阻挡视频触摸。关闭只关闭文字展示、继续消费文本，不切 playbin flags 或重建音视频；停止/切源/失败/释放清理列表、待选和文字，来源代次及操作 ID 隔离迟到结果。资源在管线 NULL、流线程退出后回收。

文本链路面向可解析成 `text/x-raw` 的内嵌文本，技术样片覆盖 MKV UTF-8/SRT 和 MP4 tx3g/mov_text。Pango 标记提取为纯文字，显示需要有效的 PTS、时长和有界 UTF-8 输入。

验证入口（已有会话授权下执行）：

```powershell
python -X utf8 tools/subtitle_fixture.py
python -X utf8 -u tools/run_native_rate_test.py --headless --sdk-subtitles-only --device <serial> --ndk <ndk> --artifact android/build/outputs/aar/android-debug.aar
```

样片纯程序生成，无联网素材：8 秒 H.264/AAC、中英文两轨、中文标题/多行/emoji、明确空白间隔，另有无字幕对照与 40 条密集字幕。设备 runner 不安装业务 App、不改电源/系统日志设置，要求测试前后 Awake。生产 JNI/MediaCodec/GL + 测试专用 ImageReader 检查字幕及持续画面，像素捕获仅测试源集。字幕文字时间、真实 UI 可读性和物理音画同步分别验收。共享 native/回调变化还需按实际影响回归旧音轨、声音、循环、拖动、步进和释放；结果与输入版本记录在使用工程采用记录。

## 时序证据

debug 的 PlaybackSubtitles 在最终选择结果记录 generation/id/target/success，在文字区间变化时记录 visible、实际 frame_ns、start_ns/end_ns 和被替换区间 previous_start_ns/previous_end_ns。关闭/切轨/停止清除也保留边界；无有效输出帧时 frame_ns=-1，不能把它当作正常播到结束。日志不包含字幕正文、无逐帧输出；release 不包含成功边界诊断。

测试夹具在视频像素中独立编码空白与四句字幕的灰度标记。测试源集 ImageReader 读取真实硬解/GPU 输出，对照已知中英文期望，在每次画面标记变化后的 100ms 调度窗口之外检查错句、漏句及该消失而未消失；所有要求区间必须实际观察到。该窗口是测试检查边界，不是已测得 UI 延迟或零误差保证。另保留暂停/精确定位的原文字断言和超过候选缓存的密集字幕回放。宿主 pre-draw 日志只能证明文字层进入绘制，不能测量物理屏幕扫描；实际业务页面仍须用户安装同源 APK 后核对。

本轮额外复现 MKV 在区间外参考帧触发硬解 EOS：改前安装包关闭字幕时同样只出第一轮视频。MediaCodec 视频源码现区分分段裁切返回的 EOS 与真正的流结束，继续排空到 SEGMENT_DONE；通过新增 amc_video_decoder.c 派生对象替换进入实际 so。该修复涉及共享硬解，必须回归旧 GPU 定位/步进/自然 EOS 与循环，不能只验证字幕文字。

2026-11-05 最终 APK 的三份生产 so 已逐份核对，字幕专项、中英/空白/暂停/定位/倍速循环/40 句按序及四组 JNI/GPU/循环旧回归通过。完整实际 MediaCodec 音频回放曾在整段循环中切轨报 Matroska flow error，随后完整诊断和改前/改后专项均成功，尚未查实来源，不能据此宣称零回归。测试程序的 bus ERROR 退出改用 `_Exit`，避免仍运行的线程碰到全局析构后的采样锁；只修测试二次异常，原 bus ERROR 继续失败。生产逻辑未因此增加重试/延迟/特判。

runner 持续采集 PlaybackSubtitles 后按测试 PID 过滤；若设备未提供日志，则明确输出 UNAVAILABLE。画面标记与文字回调的断言独立于 logcat；候选库的自然到期毫秒数不归给无边界日志的最终 APK。具体 SHA、运行证据与业务 UI 未验范围见接入工程 `docs/media-playback-adoption.md` 的“亮屏后最终 APK 补验”，不把内核通过扩大为真实页面/屏幕扫描已验证。


## 外挂 SRT（2026-11-05）

新增的是 SDK 字幕扩展能力，不是修改上游解码器。源码核对 `gst_play_bin_set_suburi` 仅给 `next_group` 赋值，因此不能用该属性承诺当前视频即时导入。采用有界文档解析/缓存，复用原生字幕模块和实际输出帧时间；没有主视频 seek/load、解码器/Surface 重建或 Java 字幕时钟。

- IO：调用者以 `input.use { SrtSubtitle.read(it, title) }` 读取。只支持 UTF-8/BOM、序号和标准 `HH:MM:SS,mmm --> HH:MM:SS,mmm`；保留中文、emoji、多行及重叠，SRT 标签作为普通字符。拒绝非法编码、控制字符、倒置/溢出时间和空文件。2MiB 输入、4096 句、单句 4096 Unicode 字符、正文 1MiB，同时可见文本含换行最多 16KiB；失败不返回部分文档，流仍由调用者关闭。调用者必须在读取前捕获 `state.value.generation`。
- Main：`player.addSubtitle(document, capturedGeneration)` 检查当前来源/准备状态及字幕操作、拖动和步进互斥，经原有 32 容量邮箱传递有界二进制文档。来源过期、宿主退出应直接丢弃。Accepted 不是显示完成；`pendingSubtitleTrack` 等 native 确认。原生先完整校验再替换唯一外挂，使用保留索引 64，与 0..63 的内嵌目录隔离；只有显式 external 行才允许额外目录项，旧音轨协议和 64 内嵌上限不变。
- 显示：native `ExternalSubtitles` 持有排序区间及前缀最长结束时间，定位/循环后仍查找所有有效重叠句；现有 `PlaybackSubtitles::cue` 直接用 video sink last-sample 的媒体时间取句。原生每 20ms 既有检查不变，无新线程、主时钟或视频像素读取。纯文本仍经同一有界回调和宿主字幕层。
- 切换：安装自动选中；关闭为 `selectSubtitleTrack(null)`，再次从当前目录选择外部或内嵌。外部文件不持久化，不绑定下一个视频；停止/切源/释放清文档、目录及文字。App/SDK 文件读取取消必须关闭本次流并核对任务与来源身份；中断不能保证任意 Provider 的底层 read 立刻退出，当前技术页只读共享根目录文件。

验证基线为 SDK 00c0092；允许新增外部字幕，其余声音/音轨、GPU、倍速、循环、定位/拖动/步进及内嵌字幕必须保持。本轮单测与构建证据 `build/srt-sdk-build.log`，原生区间测试 `build/external-subtitles-timeline.log`；独立 GPU 测试在原有字幕回放后追加外部安装/替换/拒绝/关闭/切回、2× 两种循环、无内嵌来源、步进/拖动和代次隔离，不删除旧断言。实际执行状态由使用工程采用记录维护，设备息屏时不把测试程序构建当成 GPU 回放通过。既有 AMC 偶发 flow error 仍未查实。


本轮最终结果：43 项单测（含最终重叠容量边界补验，`build/srt-sdk-unit-final.log`）、debug/release AAR、App APK 构建成功。`build/srt-apk-native-aligned-test.log` 直接使用最终 App 库，1255 张硬解/GPU 画面、内嵌旧用例及外部安装/替换/失败/切回/2× 循环/无内嵌/步进/拖动/清理通过；`build/srt-apk-audio-regression.log` 同库旧音轨回归通过，均前后 Awake。独立像素标记断言窗口仍为 100ms。

首轮 `build/srt-apk-native-test.log` 的失败未删除：新增外部 MKV 测试误将封装前 SRT 的 500ms 与封装后 +21ms 的视频/字幕配对，精确 preroll 在开始边界暴露错句。ffprobe 的视频 start_time=21ms、内嵌首句=521ms；测试生成器现导出测得原点供外部夹具配对，不再猜偏移。仅修正本轮测试层配对遗漏，生产库/旧断言未改；随后同 APK 重跑通过。版本、媒体原点及 APK/AAR 库一致性在 `build/srt-artifacts-and-timing.json`。业务 UI 与真实屏幕/听感、多设备和既有 AMC 偶发报错仍单独待验收。
