# GPU 视频处理

Android 显示与滤镜默认采用：硬解优先 → GPU 纹理 → Shader → 渲染。灰度实现已替换旧 CPU RGBA 遍历路径；是否在具体设备实时，仍以同片源设备记录为准。

## 真实入口

- `android/src/main/cpp/grayscale_filter.cpp` 的 `playbackgrayscale` 支持原色 OES 纹理透传和 RGBA 2D 灰度处理。
- `playback_native.cpp` 的 `video_output_description`：构建视频输出链；普通媒体与测试源共用。普通媒体以输出 bin 设置 playbin 的 `video-sink`，不是 `video-filter`；后者在锁定上游中自动添加 CPU videoconvert。输出始终使用同一 GPU 节点并设置 NATIVE_VIDEO，避免 playsink 再插入 CPU 颜色/尺寸转换。
- `Android.mk`：使用已选 opengl 插件及同一官方开发包的 gstreamer-gl-1.0，不增加另一套 GL/解码引擎。自有插件随 SDK 源码编译，无需为此改动上游或全量重编。

```text
硬解原色  MediaCodec → external-OES GLMemory → glimagesink → Android Surface
硬解灰度  MediaCodec → external-OES GLMemory → RGBA 2D → 灰度 Shader → glimagesink → Android Surface
```

`HARDWARE_ONLY` 的输出 bin 入口额外要求 GLMemory，解码候选仅允许实际硬件实现。`AUTO` 优先选择硬解，可使用可用的软件解码器。`SOFTWARE_ONLY` 可上传软解帧后使用同一个 GPU 滤镜。原色硬解帧的 OES 纹理由 `glupload`、`glcolorconvert` 和 `playbackgrayscale` 透传，沿用原缓冲区的 GL 同步和画面元数据。截图在显示线程上转换当前 OES 帧，录制在显示线程把选中的帧转换成独立的 2D 纹理后交给编码线程。

## Shader 与生命周期

片元 Shader 采样输入 RGB，计算 `dot(rgb, vec3(0.299, 0.587, 0.114))`，根据 uniform 在原 RGB 与相同 R/G/B 的灰度间选择，保留 alpha。这是 SDR 灰度显示效果，不提供 HDR 色调映射或视频编码导出。

在 `gl_start` 按 GL 上下文编译一次，在 `gl_stop` 的 GL 线程释放。处理灰度帧时复用 Shader 与内核管理的输出纹理池和 FBO。输入和输出纹理分离，避免读写同一附件。纹理变换、跨线程 GL 同步、时间戳和呈现调度复用 GStreamer。Shader 或协商失败时提交管线错误。

`AndroidPlayer.setVideoEffect` 走既有有界邮箱，相邻效果命令合并。控制线程更新原子 enabled 参数，并请求上游重新协商纹理格式。原管线继续处理下一帧，暂停时保留当前画面。快照 `videoEffect` 确认原生参数，画面呈现由 sink 完成。

`processedVideoFrames` 统计启用灰度时已提交的 Shader 绘制次数。灰度走 OES → 2D 转换、效果和显示三次 GPU 绘制。实际呈现帧数可从输出端单独测量。

## 后续效果和例外

适合 GPU 的颜色/几何/合成效果沿该原生 GL 入口实现，先确认输入纹理类型、采样变换、色彩空间和所有者。CPU AI、截图或编码导出确有需要时，单独定义输入格式、采样频率、有界队列、拷贝预算、取消/清理与失败策略，不能把完整播放链悄悄改回逐帧 CPU 处理。没有实际实现的 AI/导出能力不能登记为已交付。

## 验证

`python -X utf8 tools/check_source.py` 核对已选原生库、GPU 类型/caps/生命周期入口及不允许的 CPU 入口。这只是有限文本约束，不验证 GL 驱动、实际纹理或性能。

构建 SDK/AAR/宿主 APK 后，同一真实有声文件分别运行 NONE、HARDWARE_ONLY+GRAYSCALE、AUTO+GRAYSCALE；核对实际画面为灰度、连续供帧、QoS、CPU/内存、暂停/恢复、seek/倍速、EOS、重复加载及退出。显式 SOFTWARE_ONLY 的结果单独记录，不能替代硬解验收。

debug 采集 `PlaybackVideo`、`PlaybackSync`、`PlaybackAudio` 和本应用系统 WARN/ERROR：

- `event=decoder_output`：协商成功的实际解码器、硬件分类和输出 caps；严格硬解灰度应为 GLMemory/external-OES。
- `event=filter_caps` 记录滤镜输入与输出的纹理格式。原色硬解为 external-OES，灰度为 RGBA 2D。
- `event=shader_ready`：GL 上下文中 Shader 编译成功；一条日志不能证明后续所有帧成功。
- `event=effect_changed`：同一 generation 下切换效果，rebuild=false；结合连续计数、进度和唯一 decoder_output 核对无重载。
- `PlaybackSync`：输出入口计数、QoS、状态与实际释放耗时；入口 PTS 不证明物理音画同步。

release 不输出上述 debug 诊断。设备测量与限制留在采用工程的验证记录；本指南不把编译、JVM 状态测试或文档完备当成所有设备播放通过。

### 2026-12-04 A2 原色 OES 直出

32 位 A2 在红果 TV 实际播放《万妖图录传第十五季》第 1 集 1080p HEVC。两版各从片头采集三段约 9 秒的 SurfaceFlinger 呈现时间戳。旧版为 17.03、22.73、21.62 fps，直出版约 30 fps。直出版实际协商为 OES，最长帧间隔为 66.67–83.34 ms。测量包含应用窗口呈现。

同设备用两版 APK 内的原生库播放受控 1080p30 AVC/AAC HLS 滑动清单，依次打开 A、切到 B、切回 A，观察窗口为 30、10、10 秒。测试 Surface 的最长连续帧间隔从 207、117、220 ms 降到 46、44、47 ms。直出版三次出画用时 1.63、3.28、1.20 秒，三代次均完成释放。直播证据位于 HongGuoTV 的 `build/verification/a2-oes/live-av/`，播放器静音，验证范围覆盖视频输出和 AAC 供帧。公网直播、灰度、截图和录制专项待复验。

### 2026-12-04 硬解切源释放与 A2 播放验证

64 位旧包快速切集第 10 轮复现。管线降状态时，HEVC 的首个纹理输出遇到 MediaCodec `flush()`。继承自 GStreamer 1.28.8 的首帧错误处理持有 `gl_lock` 调用 `gst_buffer_unref()`，而 GL sync meta 的释放回调也获取该锁，阻塞继续释放旧管线。修改在 SDK 编译的 `gstamcvideodec.c`，首帧交付成功后才加入同步队列，失败时先解锁，再释放缓冲。

32 位 A2 的本地 1080p30 HEVC 使用同一硬解、文件和 10 秒计时窗口。旧包的 SDK 输出到测试 Surface 为 246、269、279 帧，候选为 300、295、296 帧。候选完成 30 轮三次连续加载、最后一次的画面验证、动态开关灰度后的供帧及释放回执。Tivplay 0.1.5 测试包在 A2 实际播放 720p25 AVC，连续约 153 秒的日志未出现 GL 帧等待超时。测试记录位于 HongGuoTV 的 `build/verification/arm64-apk-20261204-115641/`。故障复现和候选验证分别使用 64 位旧包及用户指定的 32 位 A2，候选未在原 64 位场景覆盖安装。
