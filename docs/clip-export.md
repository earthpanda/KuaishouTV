# 精确本地 A–B 片段导出

VideoClipExporter 是独立的 Android SDK 能力，不需要创建播放器。调用 suspend export(source, output, request, onProgress)，传入完整的本地文件描述符及新建、空白、可随机访问的输出描述符，默认原画。显式灰度使用 export(source, output, request, VideoEffect.GRAYSCALE, onProgress)；NONE 为原画。调用者保持两者到返回；SDK 复制并释放自己的 fd，不删除调用者文件。保存目录、Uri/权限、进度展示、发布及失败补偿由宿主负责。

## 输出与边界

- 固定原速、无字幕/播放器音量或静音；只应用显式选择的导出效果，不继承播放器滤镜。视频 H.264 硬件重编码，音频解码为 S16 PCM、按采样裁切并编码 AAC-LC；保留源旋转元数据。先支持系统 MediaExtractor 能解析的 AVC、8-bit HEVC、VP8/VP9 SDR，方形像素、偶数尺寸、最高 3840×2160 像素；具体尺寸/速率仍需设备硬件支持。音频为单/双声道、8–48kHz，其他格式明确拒绝，不静默混音或软件视频回退。
- request 使用毫秒范围 [startPositionMs,endPositionMs)，audioTrackIndex 是输入文件的音频轨序号，null 明确表示无音频。expectedAudioTrackCount 可校验宿主目录与实际输入数量；不跨来源沿用旧序号。JustSoSo 捕获已确认的当前音轨及目录数量，音轨切换等待时不提交。
- 视频从前一个关键帧解码，只保留实际 PTS 位于 [A,B) 的帧；继续提供 B 之后的压缩参考，直到解码器输出越过 B，不能在压缩包 PTS 到 B 时提前截断 B 帧依赖。首个入选帧从输出零点开始显示，后续帧仍以 PTS−A 排列，避免无音频来源被 muxer 整体前移或片头空白；首帧覆盖范围之外保留 VFR 的真实时间间隔，不用固定帧率重新造时间戳。
- 音频按输出 PCM 的 PTS/采样率裁切；两路都减去同一个 A，不能各自按首帧重置。AAC 仍有离散编码帧、priming 和尾部填充；保留负时间编码预热包，让 MP4 edit list 表达零点前的裁切，不能丢掉解码器历史。最后向 MP4 muxer 提供带 B−A 时间的空 EOS 样本，明确最后样本持续时间。实际音频边界及同步误差需独立解码确认，不承诺任意毫秒或采样无损拼接。
- DRM、HDR、非方形像素、不可定位输入、空区间/无视频、输入与输出为同一 inode 或输出已有数据均明确失败；不能破坏原文件或默默换范围。当前不支持网络导出、字幕烧录、自选码率、后台任务或断点恢复。

## 源码与资源

公共入口在 VideoClipExporter.kt，internal/export 的 ClipTranscoder/ClipVideoPipeline/ClipAudioPipeline 处理解封装、裁切、硬件 codec 与 MP4；ClipGlRenderer 管理一个独立 EGL context 和 SurfaceTexture，采用硬解 Surface→OES 纹理→Shader→硬编 Surface。没有 Bitmap、glReadPixels、视频 CPU map、逐帧 Java 像素或软件视频回退。音频的有界 PCM 复制不属于视频像素链。

这些是 SDK 自有 Kotlin/GLSL 源码，调用 Android 系统 MediaExtractor/MediaCodec/EGL/MediaMuxer；没有修改 GStreamer 上游或原播放器的管线/时钟。系统编解码实现仍在设备平台。GStreamer 现有视频编码器接收 CPU raw 输入，导出不为此将视频常规读回 CPU。灰度沿同一 OES Shader 计算 dot(rgb, vec3(0.299,0.587,0.114))，保留 alpha，直接提交硬编 Surface；每任务只编译一次 Shader。NONE 仍使用原来的直通 Shader。

效果是任务的不可变值，经 ClipTranscoder/ClipVideoPipeline 传到该任务的 ClipGlRenderer；没有可变全局效果，也不读取播放器状态。旧 export 方法及其默认参数方法、ClipExportRequest 的构造/复制/字段保持，旧调用继续原画；新重载显式传效果。宿主开始前捕获选择，之后更改播放或下一次导出选项不能改变正在生成的文件。

进程内 Mutex 仅控制 admission：一个导出，不排队，重复立即 BUSY。一个固定 ClipExport 工作线程、一个 ClipFrames 回调线程与平台 codec 自有线程；挂起的进度回调返回后仍在原工作线程操作 EGL。输入/输出 buffer 由 codec 有界持有。等待另一轨格式时最多保留一个编码输出块；音频最多保留一个解码 PCM 块，无自建无界数据队列。硬件能力表只是候选，逐个配置兼容硬件候选，每个一次，失败释放后协商下一个；不是重复重启任务或软件降级。

每轮检查取消；SurfaceTexture 每帧最长等待 3 秒、无进展最长 10 秒，不忙等或无限重试。进度回调最多每 200ms 一次，首尾另外通知；回调在 worker 中挂起，调用方应及时返回。取消/失败经 use/finally 释放 extractor、codec、EGL、Surface、muxer、回调线程及 fd，Mutex 在清理后释放。系统 configure/stop/文件 IO 不保证硬实时中断，实际时延和资源趋势另行验证。

SDK 的 100% 表示编码/封装完成，不代表用户相册已发布。宿主采用模板 ClipMp4Writer：Movies/JustSoSo、UUID、API 29+ pending，流/描述符关闭和尺寸检查成功后发布；API 26–28 由宿主申请公共目录写权限。取消/失败仅清理自己的未提交产物，已发布视频由用户管理。页面离开/停止/切源取消，不创建 Service 或全局任务 Scope。

## 本轮实现中的问题与验证（2026-11-06）

基线 SDK 028a5ba / App 7a40224 / 模板 3578ccc。旧播放实现、JNI、GStreamer 及音频时钟未改；仍需覆盖共享 codec/GPU 资源、页面并发/取消以及播放/循环/倍速/音轨/字幕/拖动/逐帧/截图。此前一次未查实的逐帧 DECODE_FAILED 保留，不因本轮通过关闭。

首轮真实导出在配置首个硬件编码器时失败。保留 build/verification/clip-export/20261106-102129-0ed21643/device.log；同参数逐候选对照 20261106-102431-84428490 证实 OMX.qcom.video.encoder.avc 返回 error_neg_2147479551，而 c2.qti.avc.encoder 配置成功。厂商 OMX 内部失败原因尚未查实；已经证实的 SDK 根因是本次新增选择逻辑把能力声明当成配置成功，仅选择首个候选。修改 SDK 自有候选协商职责，失败候选完全释放后尝试其他兼容硬编器，原播放和系统源码不改；未通过修改片源、软件回退或放宽输出断言规避。

真实验证入口 tools/run_clip_export_test.py：最终 AAR 的生产 Kotlin/系统 codec/EGL/muxer，对非关键帧、B 帧/VFR、多音轨/无音频/旋转生成 MP4，再用独立 FFmpeg 核对每帧时间与样本数、首中末像素、音频频率/脉冲时间；同时覆盖 BUSY、取消、错误范围/目录、同文件保护、回调线程退出及生产 GStreamer 灰度/2×/A–B 同时播放。构建/结果会在执行后追加，当前不得以实现和编译代替设备验收。

本次开发发现的另外三项 SDK 实现遗漏均在自有导出层修正，没有修改原播放实现或系统源码：

- 103014 实际输出比 A 相对时间轴整体早约 14.967ms。新增 muxer 过滤掉 AAC 负时间预热包，首个保留音频包晚于零点，MP4 又以最早包归零；音频还失去预热历史。核对 Android 14 MPEG4Writer 的负起点/edit-list 实现后保留这些包；首个入选视频帧明确从零显示，后续仍使用 PTS−A。后续独立解析全部帧时间通过，不改成分别将每个轨道归零。
- 审阅发现 Dispatchers.IO 无线程绑定，挂起的 UI 进度回调返回后可能换线程操作 EGL。这是本次新增代码的生命周期遗漏，静态发现而非已采到的旧播放故障；改为每个导出拥有固定工作线程，并以真正挂起/恢复的回调检查线程身份。EGL 清理执行全部步骤，即使一个释放步骤失败也继续释放其他资源。
- 103744 首帧 RGB 均值误差 9.522/255，绿色通道 21.463；独立按 BT.601 解码则只剩约 1.927，说明像素转换与码流颜色标签不一致。源未携带颜色标签，编码器默认输出 SMPTE-240M 标记；SDK 未显式协商颜色参数是新增兼容遗漏。编码目标现在明确源颜色标准/范围/传递函数，无标签时按尺寸选 SD BT.601 或 HD BT.709、limited/SDR；最终独立解码首中末图误差最高 4.318/255，未修改像素断言。

最终硬件导出证据：build/verification/clip-export/20261106-104819-489c1b70/result.json（V2244A / Android 14；debug AAR SHA-256 4b55362d05dcbf7f721d8f3f96127b036bd0233a0e52cb404a7aa45d8a943aa9）。A=1137ms、B=4479ms，6 个文件均为 80 帧/3.342 秒，首个源帧 1166666µs、末帧 4466666µs；除首帧覆盖零点外，独立时间轴误差小于 1µs，所选音轨为 440/880Hz，音频脉冲偏差在 30ms 内。AAC 独立解码长度约 3.3067 秒，与片段时长相差约 35.3ms；这项已测边界不能表述为采样无损导出。无音频、旋转、取消/BUSY、错误输入、回调退出与边播边导出均通过。实际视频 decoder=OMX.qcom.video.decoder.avc、encoder=c2.qti.avc.encoder。

失败测试记录全部保留。102917 的取消已生效，但测试只捕获 ExecutionException，漏了直接抛出的 CancellationException；修正只在测试异常处理。104534 的输出时间/像素/声音通过后，旋转断言发现 FFmpeg 的旧 metadata 命令没有生成真实旋转矩阵，而且测试不能假定 muxer 的第 0 轨是视频；修正夹具并提前检查真实矩阵、按 codec_type 取视频轨，104819 全量通过，没有为此修改生产旋转逻辑。独立 Demo 安装在 104217 被手机拒绝（INSTALL_FAILED_ABORTED），相册发布/取消清理没有取得本轮实机结果，不沿用截图的相册通过记录。

2026-11-06 接入方用户反馈“我这边验证 感觉是ok了”，确认 JustSoSo 上的 A–B 导出基本使用正常，随后要求三仓提交并推送。此为本机基本体验反馈；独立 Demo 的自动相册检查仍因安装阻塞未执行，不扩大为取消/存储失败、旧系统或多机型均已验收。提交前仅补文档和静态核对，不重新执行构建/设备测试；已有 43 项 SDK、138 项 App 测试和六组导出、五组旧路径回归及产物对应关系见接入方 Spec/采用记录。

## 灰度增量的影响与验证（2026-11-06）

基线 4813e74，接入方 App 09e54ef / 模板 4fb02d2。本轮在自有 Kotlin/GLSL 导出扩展新增显式效果重载与灰度 Shader，不修改系统 codec、GStreamer/JNI/音频处理或旧播放代码；保留默认原画和现有二进制调用入口。模板先更新保存重载、示例与快照说明，再由接入方采用。

验证复用 tools/run_clip_export_test.py 的最终 AAR/真实 ART/硬件 codec 流程，保留六组原画检查并增加六组灰度：每一帧检查中性色，首中末帧与独立 8-bit BT.601 亮度计算比较；仍核对全部 PTS/帧数、音轨频率/脉冲和旋转。不同效果竞争同一 admission、灰度取消清理、播放效果及调用方下一选项在导出开始后变化均单独覆盖。真实结果执行后追加；未执行前不把静态检查当成设备验收。

本轮实际通过：V2244A / Android 14，debug AAR SHA256 a883620e4782db21a9376e522fd822961bf48cf505633baa439ab516589c8adc。build/verification/clip-export/20261106-114015-65e9b93f/result.json 包含 12 组独立解码；每组 80 帧/3.342 秒，PTS 误差小于 1µs；灰度亮度均值误差最高 0.842/255、逐帧通道差均值最高 0.049/255，原画保留原断言最高 4.319/255。实际硬解 OMX.qcom.video.decoder.avc、硬编 c2.qti.avc.encoder；多音轨/无音频、旋转、挂起回调的 worker 身份、跨效果 BUSY/取消及与播放效果隔离均通过。

114558-bb4a2bf5 独立 Demo 使用当前接入方编译的 ClipMp4Writer，实际 MediaStore 原画/灰度发布读回、取消/失败清理通过，14 个文件再次独立解码通过。初次安装因手机非商店来源确认页而超时，失败日志保留在 build/grayscale-export-album.log；完成本次安装确认并核对已安装 APK 哈希后，仅继续同一 Demo（build/verification/resume_grayscale_album.py），日志在 grayscale-export-album-resumed.log。未安装业务包、未调整系统安全/电源/日志配置。

五组旧路径回归在 build/verification/grayscale-export-regression/20261106-114200/results.json 全部通过：音轨、内嵌/外挂字幕、拖动、逐帧/EOS/倍速/两种循环、截图。同一 debug AAR，旧断言未弱化；旧播放 class、ClipExportRequest 和三份 native 库与原画基线字节一致，旧公共 JVM 入口保留。SDK 43 项单元测试实际执行通过，debug/release AAR 和本地 Maven 构建成功；接入方 138 项及 APK 构建通过，产物对应关系见 JustSoSo/build/verification/grayscale-export-artifacts.json。

本轮生产改动只增加导出能力，未发现需修复的生产回归。相册自动测试不代替接入业务页面、多机型/长片/存储失败或物理音画验收；前轮未查实的逐帧错误/截图等待及 AAC 离散边界继续保留。

后续用户澄清：期望保存实际观看时随播放变化的效果，例如前半原画、后半灰度。当前 API 是独立解码/重编码、整段使用单一效果，不记录播放输出或效果历史；以上通过结果仅对应这一固定效果契约。用户要求先提交当前版本作为基线，并已选择开始录制后保存实际播放输出，包含特效变化、倍速与静音；此提交不宣称已满足播放输出导出，也不擅自改变现有 API。提交前新增的澄清文档不影响已测源码和产物，不把历史执行结果冒充重跑。
