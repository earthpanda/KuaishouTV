# 整段视频与 A–B 区间循环

AndroidPlayer 的临时区间属于当前加载来源，不保存课程或书签。使用现有可定位本地视频即可验证，与魔方内容无耦合。

```kotlin
player.setLoop(PlaybackLoop(1_325, 5_675)) // [A, B), starts at A; preserves pause/speed.
player.setLoop(null) // Accurate seek to queried current position, removing B stop.
player.setVideoLoop(true) // Keep current playhead; next cycles start at zero.
player.setVideoLoop(false) // Clear the active loop mode.
// Collect state.loop; Accepted only means queued, not physically presented.
```

范围至少 500ms，非负且必须能转换为 signed nanoseconds。native 再核对已准备、可定位、非直播、时长已知且 B 不超出时长；无效请求不替换有效区间。`LOOP_UNAVAILABLE` 是独立错误类别。重复设置通过既有有界邮箱合并，不新增控制线程、计时器或 Java 周期定位。

`segment_loop.h/.cpp` 维护范围和 seek seqnum。首次使用 FLUSH|ACCURATE|SEGMENT seek，整段模式查询真实时长并从当前进度开始（后续从零开始），视频从关键帧继续解码到 A，音视频按 segment 边界裁切。匹配的 SEGMENT_DONE 触发不带 FLUSH 的下一段 seek，内核负责 running-time 累积、音频输出和同步。此消息可能在实际播放到 B 前到达；它表示可排队下一段，不能用它计算物理循环时刻。GStreamer 上游参考为 `gst-plugins-base/tests/examples/playback/playback-test.c` 的 `msg_segment_done`，当前使用官方锁定核心和自有源码编译的段控制。

暂停、恢复、瞬时倍速保留模式；已排队内容仍有有限过渡。显式 seek（包括快进/快退）保留整段循环、退出 A–B；停止、切源、失败、真实 Surface 替换和释放清除模式。同 Surface 的布局/全屏变化保留区间。普通 seek 显式用 stop SET/NONE 清除旧 B，不能用 stop-type NONE 保留旧边界。清除会 flushing seek 以丢弃已排队的重复内容，可能短暂重缓冲；清除失败保留真实区间并报告拒绝。续段失败/意外 EOS 终止，不无限重试。

迟到或重复的段完成按 seqnum 拒绝；清除后不会被旧消息重新开启。低频 loop_enabled/loop_cleared 记录操作，续段 marker 最多十秒一条；两路 segment/first_buffer 在循环中也按十秒合并（flush 之后保留首段），release 不安装诊断 probes。不修改系统 Codec2 日志配置。

验证入口沿用 `tools/run_native_rate_test.py`：在既有速率回归后增加真实 qtdemux/H.264/AAC 区间回放，检查非关键帧范围内的视频、至少十轮、续段无 FLUSH、输出 PCM、暂停/倍速/重设、过时消息和清除 B 后整片继续。同步 fakesink 与节奏静音 AudioSink 是测试输出，不证明硬解 GL/AAudio、扬声器听感、屏幕准确性或多设备兼容。AAR/APK 和设备结果以本轮实际记录为准。

循环续段不 FLUSH、不进入 EOS 清理、不重建解码/GL/AAudio/Surface，以保持显示内容。此要求仍需在实际硬解/GPU 屏幕录制中逐帧核对；原生同步 fakesink 的连续帧间隔不能证明屏幕没有黑帧。整段和区间互斥，以 state.loop.wholeVideo 区分。原生测试另生成约 1.8 秒短视频，跨真实 EOF 连续回放至少十轮，并覆盖整段 seek 保留和关闭后正常 EOS。

测试命令：`python -X utf8 tools/run_native_rate_test.py --device <adb-serial> --ndk <ndk-path>`，只测循环可加 `--loops-only`。脚本先确认 APK 安装成功，再打开独立的 `Playback native test` 前台状态页；测试输出静音且不展示视频，测试期间保持该页前台。每次运行使用唯一 run_id，不能把旧结果当成本次通过。测试直接编译当前 `segment_loop.cpp` 并链接 debug AAR 的 GStreamer/倍速实现；这是原生模块集成测试，最终 APK 的完整 JNI/硬解/GL/AAudio 路径仍须单独验证。

设备迭代曾发现 SEGMENT_DONE 报告的 B 比请求值少 64ns（2,324,999,936 对 2,325,000,000），按位置严格相等过滤会漏掉续段。现在按 seek seqnum 匹配完成消息，实际裁切仍由 seek stop 管理，测试另检查已呈现视频 buffer 的范围。厂商冻结测试进程导致的超时与原生断言失败分别记录，不能混为播放死锁或测试通过。

## 2026-11-03 非 flushing 换段修复

真实 fd 输入先前使用 fdsrc 的推送调度，续段可能由 qtdemux 的 byte seek 路径将段外位置转换为 GST_CLOCK_TIME_NONE 的 base；旧测试使用 filesrc，漏掉了这一输入差异。随后采用的 proc 路径/filesrc 方案保留了 pull 调度，但没有覆盖 Provider 只授予 fd 读取权、拒绝重新打开路径的情况。2026-11-09 已在 input_uri.cpp 改为直接 pread 已授权副本的 playbackfdsrc，继续保留随机访问/pull 调度、调用方文件位置与 fd 到 NULL 后关闭的所有权；管道等维持流式 fdsrc。跨 UID 权限对照及本轮循环回归见 [Android 集成](android-integration.md#maven-独立接入与描述符兼容修复2026-11-09)，不通过解析外部路径或扩大存储权限绕过。

官方预编译 pitch 在非 flushing SEGMENT 后沿用 next_buffer_time，导致新一轮输出 PCM 仍使用上一轮 PTS。pitch_element.cpp 以独立 GType 编译仓库内 gstpitch.cc，链接已有 SoundTouch 静态库：SEGMENT_DONE 排空旧段尾部，SEGMENT 清除时间戳游标；时间缩放比为 1 时保持整数，其他比例使用 double，避免请求 B 被 float 改写。换段不伪造 FLUSH_STOP，不重建音频设备或主时钟。

原生测试新增普通 fd 与管道分流、音视频段 base/递增 running-time、每轮持续 PCM、整段续段次数上限和静音/取消静音组合。测试通过不替代硬解、GL、AAudio 或屏幕验收；真实片源首尾自带黑帧也不会自动过滤。具体运行结果及 run_id 留在 build 日志及使用工程采用记录。

## 即时倍速跨循环边界

SEGMENT_DONE 续段使用最近一次 flushing configure 的 segmentRate，最新即时倍率由 GstPipeline/GstBaseSink 继续持有；不能用最新有效速率替换基础 rate 再被 sink 乘一次。音频补偿 probe 同时保存基础 rate 与即时 multiplier，在非 flushing SEGMENT 后继续用二者的乘积补偿音高，FLUSH_STOP 才清除 multiplier。仓库 GstBaseSink 修正跨段 actual_duration 为 upstream_duration / multiplier；原先的乘法会在 2× 时把下一段排到未来，出现长等待。base_sink.c + tools/derive_gstbase.py 从源码构建并替换派生 gstbase 归档中的唯一对象，不改原始开发包。

测试对整段及 A–B 分别在循环中连续切换 2/1/0.5/1.5/1×，每档跨多个段，测实际同步 fakesink 输出帧率、最长间隔和 PCM 音调，检查没有双重变速、长等待或续段 FLUSH；另用真实 playbin 覆盖内部队列后的即时音高补偿。脚本截止 240 秒以覆盖新增组合，不能用只运行切速后两三秒的检查代替。加 `--headless` 可通过 shell ART 运行静音数据回放而不切换页面，详见[倍速验证](rate-changes.md)。最终设备画面仍需硬解/GL/AAudio 单独确认。
