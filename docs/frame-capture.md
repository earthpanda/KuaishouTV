# 当前视频帧截图

## 已实现边界

`AndroidPlayer.captureFrame()` 在 Main 挂起请求，返回 `VideoFrame`，失败抛 `FrameCaptureException`；原有播放状态不被截图错误改成 FAILED。允许已准备的视频处于播放、暂停或缓冲；无视频帧、正在拖动/逐帧时拒绝。一个会话最多一个请求，5 秒期限，协程取消、已接受的 stop/load/Surface 绑定请求及 close 使旧结果失效。

```kotlin
// Main，任务属于页面；退出/切源取消它。
val frame = player.captureFrame()
withContext(Dispatchers.IO) {
    val bitmap = frame.toBitmap()
    try {
        output.use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    } finally { bitmap.recycle() }
}
```

图像来自滤镜后的实际 sink last-sample；时间取该样本 PTS，经样本自身 segment 转成媒体时间，单位 ns。捕获的是控制线程处理请求时最新输出的样本，不承诺与触摸时刻或屏幕物理扫描完全一致。暂停后修改效果但未产生新帧时，截图保留原画面，不能用最新参数重新“着色”。

图片包括当前 GPU 效果和显示旋转/镜像，保持原始像素尺寸，不含 App 字幕/按钮/黑边/宿主裁剪。非方形像素保留原始栅格，方向交换时 PAR 也交换；`pixelAspectRatioNumerator/Denominator` 随技术结果提供，普通 PNG 查看器按方形像素显示。本版不隐式重采样、不做 HDR 色调映射或视频导出。

## 实现与预算

- 自有 `frame_capture.cpp` 在控制线程保持一个样本引用；在该纹理的 GL context 线程等待已有 GstGLSyncMeta，再从 RGBA/2D FBO 读回。恢复所改的 FBO、pixel-pack buffer/对齐/行长/跳过参数，不改 Shader、解码器、时间轴和正常输出节点。
- 这是显式截图例外，`grayscale_filter.cpp` 及无请求的正常播放仍不做 CPU map/readback。没有新增播放线程、像素流或截图队列；不映射 pooled GLMemory，从而避免给各池槽留下 CPU shadow allocation。
- 单张 RGBA 上限 32MiB，覆盖 3840×2160；拒绝更大尺寸及未支持的格式、布局和透视变换。按需同步读回仍可能占用 GPU 时间，不承诺高频/连续截图或所有设备零耗时。
- 正常峰值包括一次 native 与 Java 像素交接；转换时可能同时有 Java RGBA、原始 Bitmap 和转正 Bitmap，最大约 96MiB，另加原有播放/GPU 资源。Bitmap 分配失败映射 ALLOCATION_FAILED。调用方及时释放 Bitmap 和 VideoFrame，不应持续缓存大量结果。
- `VideoFrame.kt` 在后台将有界 RGBA 转 Bitmap，按样本 affine placement 与 sink 已解析的 orientation 放置，不无条件上下翻转。JNI 的像素只投递给本次 continuation，原有二十一类低频状态事件不增加逐帧负载。
- 修改位于 SDK 自有 native 扩展、JNI 与 Kotlin，未修改/替换 GStreamer 上游 C 源码。

## 宿主保存

SDK 不选择用户目录或申请权限。JustSoSo 的实际接入使用从模板参考采用的 `support/debug/media/FramePngWriter`，后台编码到 Pictures/JustSoSo，文件名含帧时间和 UUID；MediaStore Android 29+ pending 写入成功关闭后发布，26–28 由宿主申请写公共目录权限。State 保留成功 Uri/尺寸/时间；Bitmap 不进入业务 Contract。

取消/失败仅清理本任务未提交行，不覆盖或删除已保存图。提交成功后的取消竞态保留已发布的完整图片；进程被强杀不保证 finally 执行，Android 29+ 未发布项按 MediaStore 的 pending 过期机制清理，不宣称跨进程事务或自动任务恢复。

## 验证入口

`tools/run_frame_capture_test.py --device <serial> --sdk <AndroidSdk>` 从实际 AAR 加载生产 Kotlin NativeSession/JNI，在 shell ART 使用硬解/GPU/Bitmap/PNG；独立 FFmpeg 参考比较色彩、灰度及含真实显示矩阵的旋转片源。测试失败保留证据，不改误差预算制造通过。

加 `--writer-jar <接入项目编译后的jar> --app-demo` 时安装独立 `com.ai.playback.ratetest` 截图验证 Demo，以真实 Application/MediaStore 身份核对实际 FramePngWriter 的编码、关闭、发布、读回与取消；只清理本任务测试图片，结束 force-stop Demo。不安装业务 APK、不输出扬声器声音；保持亮屏只使用该测试窗口的临时 flag，不改系统持久设置。

同时回归现有音轨、字幕、拖动、逐帧/循环与速率路径；实际版本、命令、像素误差与产物哈希见本轮验证记录。构建与静态约束不能代替设备截图和业务 UI 验收。

## 本轮验证状态（2026-11-05）

- SDK 43 项既有单元测试、debug/release AAR、本地 Maven 及接入 App debug APK 构建通过；日志为 `build/capture-sdk-delivery-build.log`、接入工程 `build/capture-app-final-build.log`。最终文件哈希、单元结果和源码对应核对见 `build/verification/frame-capture-final-20261105/delivery-current.json`。debug AAR 与 APK 三份生产库一致，release AAR 与本地 Maven 一致；ELF/ZIP 16KiB 对齐、签名及生产包不含测试追踪已核对。
- 最终 AAR 的真实 Kotlin/JNI、MediaCodec 硬解/GPU、Bitmap/PNG 回放通过，当前测试源码 run_id `20261105-215347-c357787e`。独立 FFmpeg 比较彩色、灰度、旋转图，平均通道误差为 1.1344、0.5549、1.1344，均低于既定上限 4；暂停时只改滤镜参数的截图与旧帧 PNG 哈希一致。八种方向、样本 affine、PAR、实际帧时间、2× A–B 截图与持续供帧、busy/取消/切源/stop/Surface 绑定/close 均通过。证据在 `build/verification/frame-capture/20261105-215347-c357787e/`。
- 同 APK 生产库的音轨、拖动、逐帧/循环和内嵌/外挂字幕回归通过，保留原断言，分别见 `build/verification/frame-capture-final-20261105/regressions.json` 和 `build/verification/frame-capture-regressions-awake-20261105/regressions-remaining.json`。均为单设备、ImageReader 输出，不代表业务 UI 或物理扬声器/屏幕验收。
- MediaStore 实际保存验证**未执行成功**：shell 身份不具备真实 App 的媒体访问身份，改用独立 Demo 后，手机拒绝安装（`INSTALL_FAILED_ABORTED: User rejected permissions`）。本轮最后一次尝试 run_id `20261105-214858-c1c592a6`；未绕过设备限制，不能用内存 PNG/私有文件往返替代相册发布验收。API 26–28 写权限与旧系统保存也未实测。
- 过程失败保留在 `build/frame-capture-test*.log` 与对应 run_id 目录，包括硬解诊断尚未发布、旋转/无帧断言、shell Context/身份不适用和设备离线/息屏。`20261105-214431-2b075799/device.log` 的 Surface 恢复等待超时未充分定位；最终同源码回放在逐次记录 Awake 的条件下通过，不能据此宣称偶发原因已修复。没有为通过而修改生产播放流程或放宽像素/时间断言。
- 当前结论是截图实现、构建及上述自动回归通过，相册发布和接入页面操作待安装验收。无请求时仍保持原 GPU 播放链路；本轮没有修改 GStreamer 上游源码。

## 连续截图完成边界修复（2026-11-06）

独立 Demo 改前回放 `20261106-085902-85cf3c73` 已通过实际接入 `FramePngWriter` 的 MediaStore 发布、PNG 像素读回及取消清理，随后连续截图收到 BUSY，整轮为 FAIL，原始日志保留在该 run_id 的 `device.log`。

触发条件是在上一张结果完成后立即请求下一张。SDK 自有 `playback_native.cpp::capture_frame()` 原来在 JNI 完成通知返回后才清除 admission 槽位；Android 主线程可以先消费该通知并恢复 continuation，新请求便撞上已完成但尚未清理的旧槽位。该测试序列无邮箱满或会话关闭，属于本次新增截图实现的完成/并发遗漏。修复将当前请求槽位在读回结束后、JNI 通知前释放，本次 Command 的 shared_ptr 继续保持结果交接期间的请求所有权；不增加 App 延时/重试，不改上游 GStreamer、播放状态、解码器或 PNG 写入。

验证增加到 32 次连续完成后立即请求，原有并发 BUSY、取消、切源、停止、Surface、释放及像素断言保留；重新构建 SDK/接入 APK 并按最终库复测截图/实际 MediaStore 与四组旧播放路径。实际结果在下方追加，不将改前相册子项通过当成修复后整轮通过。旧系统权限、业务页面及物理输出仍单独验收。

修复后 run_id `20261106-090938-3b470c84` 整轮 PASS：32 次连续完成后立即请求、实际接入 FramePngWriter 的 MediaStore 发布/读回像素及本次取消清理、硬解/GPU、灰度/方向/帧时间、2× A–B 持续供帧及所有旧截图断言均通过。三类独立 FFmpeg 像素误差仍为 1.1344/0.5549/1.1344，预算未改。证据在该 run_id 的 `result.json` 和 `device.log`。

新 debug AAR SHA256 `f5b5d6e43a31f992b2bbb936a79023b44923b58d42aa4b211e7e1971bbabd988`，release AAR/publication 为 `02715a2d209886741c107e4cbdd27eb39f383dd8bac50bdeed7feacde339e338`，接入 APK 为 `4d93ce41871bc1af8cc6dcd341a00f3981c3599b37d52c1f8da6daaa35123f35`。`build/verification/capture-admission-20261106/artifacts.json` / `capture-and-delivery.json` 记录同库及 ELF/ZIP 对齐/签名/测试追踪隔离。SDK 构建单元任务为 UP-TO-DATE，Java classes.jar 未变；43 项沿用 11-05 结果，不记为本轮重跑。

首轮旧路径回放的音轨/拖动通过，逐帧在 EOF 重播后的循环检查出现一次 DECODE_FAILED，保留 `build/verification/capture-admission-20261106/sdk-steps.log`。相同夹具与测试 jar 的改前/改后各两次诊断对照均通过，见 `step-comparison/results.json`；该场景不调用 capture，根因与来源仍未查实，不直接归类为旧 Matroska 错误或本次回归。未重现不等于修复，逐帧/解码生产代码和原断言未改。完整正常环境复测另行记录。

完整正常环境复测已执行：`build/verification/capture-admission-final-20261106/regressions-remaining.json` 记录同库音轨、拖动、逐帧/EOF/2× 循环、内嵌/外挂字幕分别 5.89/8.44/6.77/39.25 秒通过，全部 Awake，原断言保留。首轮偶发解码错误仍未关闭；截图 admission 修复、实际相册及本轮所列回放可判通过，不宣称所有旧流程零回归。业务 UI、旧系统写权限、多设备和物理输出仍未验收。本轮测试已结束，仅安装/停止独立 Demo，未代装接入业务 APK或修改持久设备配置。
