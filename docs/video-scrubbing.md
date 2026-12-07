# 拖动时主画面预览

## 2026-11-10：取消固定定位等待期限（本轮实施）

用户在上轮验收后调整需求：慢网继续等待目标帧，不以固定 5 秒结束定位；用户再次拖动时由最新操作替换旧目标。上轮日志已证明数据持续传输时 5 秒限制会中断定位，因此这属于既有 SDK 定位等待策略的需求变更，改动在 SDK 自有 C++ 状态机，不改 GStreamer 上游；公开 `TIMED_OUT` / `SCRUB_TIMEOUT` 枚举保留兼容。底层 HTTP 的 15 秒读写设置和零重试保留，实际失败按既有来源错误路径上报应用并记安全本机日志，不根据一般读取错误猜测其必然超时。

基线 SDK `900787b`、App `8f6f151`，工作区干净。必须保持最新目标与源代次隔离、刷新旧待播数据、拖动预览限频、松手精确定位、暂停/播放意图、倍速/循环/音轨/字幕，以及停止、切源、释放和录制边界。受控慢网络应验证同一目标超过 5 秒后仍可完成，新目标可取代旧目标；本地播放与真实失败/阻塞取消回归分别记录，历史结果不作为本轮通过。

本轮回归发现的既有循环缺口：整段循环开启时，拖到接近片尾并最终定位；如果解封装器在目标帧 preroll 完成前就报告本段完成，旧 SDK 的 bus 分支直接因 `scrub.active()` 忽略该消息，恢复播放后没有下一段可衔接，位置会停在片尾。设备现场 `build/verification/scrub-loop-trace-20261110-160746/pid-1.log` 的 sequence 2235 在 SETTLING 时收到 SEGMENT_DONE，之后完成定位、进入 PLAYING，但后续 5 秒仍停在 12 秒。改前 `900787b` 的相同分支同样丢弃消息；设备已安装的旧库在同素材和操作下也曾停住（`build/verification/scrub-loop-audit-20261110-154538/baseline-1.log`），支持这是原有实现/验证缺口，而非本轮网络缓冲引入。旧库失败现场没有同等细粒度事件日志，不能把每一次历史等待都归为同一原因。

修正在 SDK 自有 `segment_loop` 与控制线程：至多保存一个与当前循环序列匹配的完成信号，最终 preroll 完成后才按原 non-FLUSH 路径排入下一段；新定位、退出循环、切源或释放会使旧序列失效。没有改上游 GStreamer、Android 系统或业务 UI，也没有用额外定时重试替代循环协议。修后相同设备与接近片尾目标四轮回绕通过（`build/verification/scrub-loop-trace-20261110-161110/`）；第二轮日志记录 sequence 2243 在 SETTLING 时被暂存，preroll 完成后成功排入 sequence 2344。该隔离探针只在 debug 测试进程显式设置 `PLAYBACK_TEST_LOOP_TRACE=1` 时输出，不改变默认日志。

## 2026-11-10：最新目标与可重试超时（实现完成，待业务实机验收）

背景：Oceans 初次缓冲时拖动，在原有 native 库上稳定复现最终目标超过 5 秒未出帧，`SCRUB_UNAVAILABLE` 导致整个管线释放。用户确认严格保留最新目标 5 秒上限：位置变化后取消旧定位并重新计时；即使网络仍在接收，超过 5 秒也报定位超时，不在本轮按进度延长等待。再次改变位置要能发起新定位。证据与用户原始日志边界见使用工程 `docs/feature/mediaplayback/test-media-playback.md` 的对应记录。

目标与边界：当前手势内新目标、松手等待时重新拖动、以及超时后再次移动都以最新目标为准；尽快取消过期网络/解码工作，序列号和源代次防止迟到帧或结果覆盖新目标；频繁移动保留有界合并和预览限频，松手仍需精确帧确认。超时必须是可辨识、可记录的定位错误，不将整个会话标为不可恢复，保留用户再次拖动/停止/切源/释放的能力。可取消、恢复和 UI 报错以实际验证为准，不将旧请求异步完成视为目标成功。

改前基线：SDK `890992f`；JustSoSo `ffd02d0` 加上此前未提交的公网片源页面及诊断记录。涉及共享 GStreamer seek/flush、native 控制线程/邮箱、JNI 事件聚合、公开 Kotlin 状态及业务普通/全屏进度条。必须保持本地与网络播放、准确预览、0.5/1/2 倍速、静音、暂停/失焦、整段循环与 A–B 原有语义，以及录制/截图的资源边界；停止、切源和释放不得被卡住。纯静态或历史通过不能替代本轮对应回归。

本能力更新正在播放的视频主画面，不提供缩略图或倒放。复用原有解码器、GLMemory/Shader/Surface 和音视频时钟；生产代码没有 CPU 像素读回、额外帧缓存、解码线程或 Java seek 定时器。

历史状态（2026-11-04）：当时记录 27 项 JVM 测试、debug/release AAR 和本地 Maven 构建通过；首轮真实 playbin 验证发现预览限频计时点偏差。该记录不是本次修改的验证结果。

2026-11-04 使用工程用户反馈功能自测正常，并授权提交、推送当前版本。该反馈记为本机实际使用结果；未逐项确认的场景、限频修复后的原生复验、取消竞争、生产 JNI/GPU 及受影响旧流程的自动回归仍保留待验证状态。本次提交不另改播放逻辑或重新构建。

## API 与状态

在主线程使用，命令 Accepted 仅代表入队：

```kotlin
player.beginScrub()          // onStartTrackingTouch
player.scrubTo(positionMs)   // onProgressChanged(fromUser=true)，只替换最新目标
player.endScrub(positionMs)  // onStopTrackingTouch，最终精确定位
player.cancelScrub()        // ACTION_CANCEL，放弃待发目标并保持暂停
```

开始条件：当前来源已准备、非实时、有视频、可定位、时长已知、Surface 有效，且没有逐帧进行中。新的手势可以替换尚未完成的手势。位置限制到 `[0, durationMs-1]`，避免请求文件结束之外的无帧位置。稳定状态下键盘/无障碍调整可继续使用 seekTo；已有定位尚未完成时，接入方通过新拖动会话提交新目标。

`state.scrub` 包含递增操作 ID、DRAGGING/SETTLING/COMPLETE/TIMED_OUT、requestedPositionMs 和可空 framePositionNs。前者是最新请求，后者是实际视频 preroll 映射后的媒体时间；预览未出帧时保持未知。不能根据目标文字推断画面已呈现，真实屏幕和扬声器仍需单独验收。新来源代次、新操作 ID 和同一手势内的目标修订号共同隔离迟到结果，包括 A→B→A 返回同一数值的情况。

## 调度与播放意图

`video_scrub.h/.cpp` 在现有 GLib 控制线程维护一个在途定位、一个可替换目标。预览使用 FLUSH/KEY_UNIT/SNAP_NEAREST，两次预览 dispatch 间隔至少 100ms；新目标通过刷新定位替换在途操作，松手追加 FLUSH/ACCURATE，不受预览限频约束。长 GOP 时预览会跳跃，不能保证每个触摸目标都出帧。定位允许重新缓冲，不重建 Surface。

完成判定同时要求本次 seek seqnum 对应的视频 SEGMENT/新 buffer、已完成 PAUSED 状态，以及 sink last-sample 的有效媒体时间。ASYNC_DONE 不保证携带 seek 身份，不能单独作为完成依据。不设置定位总期限；新的 FLUSH seek 取代旧工作，旧序列的 buffer 不送到画面。真实管线错误仍走失败与释放路径；停止、切源和关闭主动取消读取。旧版超时状态及错误码为兼容保留，本版不以固定时间触发。

拖动期间暂时暂停音视频，但保留原 wantsPlay；最终 preroll 完成后才恢复该意图。显式 pause 或音频焦点丢失清除 wantsPlay。cancel 丢弃尚未发出的目标，等待已有定位落稳并保持暂停。停止、切源、失败、Surface 实际更换及释放清理操作；同 Surface 全屏不重建会话，隐藏正在使用的 SeekBar 时宿主应取消手势。

拖动开始退出 A–B，保留整段循环和速度。拖动中拒绝普通播放/定位/倍速/循环重配/逐帧；允许暂停、停止、切源、释放、音量、静音和 GPU 效果参数更新。邮箱合并相邻移动，同一操作结束/取消移除待发移动并走有界保留入口，避免最后目标被普通邮箱挤掉。

## 验证与回归

沿用既有构建授权执行，测试不会操作业务 App：

```powershell
.\gradlew.bat :android:testDebugUnitTest :android:assembleDebug --no-build-cache
python -X utf8 tools/run_native_rate_test.py --headless --scrub-only --device <serial> --ndk <ndk-r29>
python -X utf8 tools/run_native_rate_test.py --headless --sdk-scrub-only --device <serial> --ndk <ndk-r29>
python -X utf8 tools/run_network_playback_test.py --scrub-only --device <serial> --sdk <android-sdk>
```

软件测试使用真实 playbin/本地文件/音频链，检查大量更新合并、100ms 限频、最终非关键帧落点、暂停无音频设备写入、取消及整段循环/速度保持。生产 JNI 测试使用硬件 AVC、真实 GPU shader/AAudio 和测试专用 ImageReader 检查输出；像素读回仅在测试源集中。设备必须保持亮屏，脚本不自动修改电源或冻结设置。

影响范围包括 Session 命令、状态与 sink preroll，故还需回归既有连续整段/A–B、倍速、静音、普通定位、逐帧/EOF 重播及释放。各次真实结果、失败证据与未验证项记录在使用工程的 Spec/采用记录；单测、编译或生成器通过不能代表这些行为已验收。其他设备、片源、业务 SurfaceView 触控和物理输出不能由本设备的合成夹具推定通过。

2026-11-10 本次回归：本地 playbin 的最新目标、同值往返、5 秒重计/原地松手、超时重试及播放转暂停通过；生产 JNI 硬解/GPU 的连续定位、暂停/恢复、0.5/1/2 倍速、A–B 退出、整段循环和释放通过。受控 HTTP Range 的持续慢传输在约 5.13 秒超时，切到新目标后实际取得 4 秒帧并恢复播放；普通网络/失败/取消回归通过。最终 debug AAR SHA-256 `d7231f0a6507af50364daa4dba7ca9ee51faddee80c537a2b29ce8a9ec08ce66`，SDK 49 项 JVM 测试通过；`VideoScrub` 的公开 JVM 签名与改前一致，新增 `ScrubStatus.TIMED_OUT` / `PlaybackErrorCode.SCRUB_TIMEOUT` 需要接入方处理。对应日志、设备、两次本轮引入问题及修复过程见使用工程 `docs/feature/mediaplayback/test-media-playback.md`。设备测试使用与最终 AAR 相同的生产 native 库，但不替代业务 UI、公网 Oceans 或真实屏幕和扬声器验收。
