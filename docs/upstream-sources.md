# 上游源码与 SDK 同仓库管理

本仓库直接跟踪 `third_party/gstreamer` 和 `third_party/cerbero` 的普通文件。用户只需克隆 `playback-sdk`，即可查看和修改这些源码，不需要 submodule 初始化或再次克隆上游。SDK 自有实现位于 `android/src/main`，各目录的职责与来源不因同仓库管理而混淆。

## 导入基线与范围

- GStreamer 1.28.8：上游 commit `1b2a95a1b72787cda146b46df9605b168e5b683b`，导入 11,715 个文件，约 189.8 MB。
- Cerbero 1.28.8：上游 commit `6fab30afc5d71596a72f878727232da3d4bcf44d`，导入 705 个文件，约 8.1 MB。
- 文件内容、执行位、符号链接和上游许可证按原始 Git 对象导入；原上游的 `.git` 历史元数据不进入本仓库。原始来源、tag 对象、commit 和 tree 保存在根目录 `upstream.lock.json`，后续修改由 SDK Git 历史记录。
- GStreamer 原仓库有一个可选集成测试媒体 submodule：`subprojects/gst-integration-testsuites/medias`。导入前未下载这批媒体，本仓库也不建立该 gitlink；其原 commit 单独记录在 lock 中。它是额外测试数据，不是 Android 播放内核构建输入；Cerbero 上游配方也明确关闭该测试媒体 submodule。
- 保留上游源码自带的测试样本和构建工具输入，例如小型媒体文件、平台工具和补丁；它们不同于我们本机编译产生的文件。仓库较大不代表相同体积会进入 APK。

## 后续修改

在对应 `third_party` 文件中做修改，通过 SDK 根目录的 `git status`、`git diff` 审查，再与适配代码一起提交。无需在上游目录另建 Git 仓库。版本锁描述的是导入基线，不会把后续本地修改自动还原成原版。升级上游时明确更新导入版本、来源与差异，再验证受影响的播放路径。

`python -X utf8 tools/prepare_upstream.py --sources` 只核对已交付的源码布局、必要文件和版本声明，不访问网络、不执行 reset，也不覆盖本地修改。缺失源码应从本 SDK 仓库恢复，不能临时从上游拉原版覆盖。

`.upstream` 保持忽略，用于官方预编译开发包、生成配置、构建快照及下载缓存；`build`、原生中间产物、日志和本机 SDK 路径同样不提交。本次本机原有的两份嵌套 Git 元数据已移到 `.upstream/vendor-git-backup` 保留，供必要时查阅；新克隆与构建不依赖这些备份。

## 构建输入与生效边界

当前默认 SDK 仍链接锁定版本的官方预编译静态核心。修改上游源码后，仅执行普通 Gradle 构建不会自动重编整个 GStreamer；pitch、GstBaseSink、input-selector、downloadbuffer、queue、qtdemux、souphttpsrc 及 Android MediaCodec 音视频解码适配已有明确的局部源码入口，具体方式见 [Android 集成](android-integration.md#非-flushing-循环的局部源码构建)及[网络播放记录](network-playback.md)。其他修改需按实际依赖增加并验证编译入口，或采用完整源码产物，不能只编辑文件就认为已经生效。

`tools/build_upstream.py` 要求 SDK 工作区干净。它从已提交的 GStreamer 子树派生临时的裸 Git 仓库，使 Cerbero 能以该子树为根获取源码；派生仓库只在 `.upstream/source-repositories`，不需要人工维护或上传。快照内容来自 SDK 当前提交，元信息记录在 `.upstream/source-build-input.json`，不会转向上游原版。Cerbero 本身直接使用本仓库已提交的工具代码。

先用 `--prepare-only` 核对快照准备；这一步不安装依赖、不运行编译。完整构建在 Linux/WSL 使用 `--bootstrap` / `--build`。成功后把 `.upstream/source-built` 通过 `-PgstreamerAndroidRoot` 交给 SDK，再重新生成 AAR/APK 并验证真实行为。具体命令见根 README。

源码版本管理、输入快照准备、完整内核编译和手机运行是四项不同结果。本次迁移不修改播放算法，也不代表完整上游源码重编已通过。

## 非 flushing 循环的局部源码构建

`android/src/main/cpp/pitch_element.cpp` 直接编译仓库内 `third_party/gstreamer/subprojects/gst-plugins-bad/ext/soundtouch/gstpitch.cc`，使用独立 GstPlaybackPitch 类型及符号，链接同版开发包已有的 libSoundTouch.a；无需新增依赖或重编全部 GStreamer。该局部修改处理 SEGMENT_DONE 尾部排空、新 SEGMENT 时间戳重置，以及恒等速率下整数时间戳保真。官方预编译 pitch 工厂仍存在，但 SDK 不实例化它。未建立局部入口的修改仍需增加并验证入口或完整重编；保留原许可和上游基线，不将此局部构建表述为全量源码内核。

普通文件 fd 经自有 input_uri.cpp 的 playbackfdsrc 直接 pread 已授权副本，保留随机访问/demux pull 调度及调用方文件位置，fd 在管线 NULL 后关闭；不通过 proc 路径重新打开。非普通 fd 仍为 fdsrc，不伪造可 seek 能力。这是 SDK 输入扩展，不是对上游 filesrc 的修改；Provider 授权缺口与本轮修复/回归见 [Android 集成](android-integration.md#maven-独立接入与描述符兼容修复2026-11-09)。

循环中改变倍速还涉及 GstBaseSink 的跨段时长换算：仓库内 gstbasesink.c 以 elapsed / multiplier 计算真实时长。Android.mk 从源码构建 base_sink.c，由 tools/derive_gstbase.py 在派生的 libgstbase-playback.a 中替换 gstbasesink.c.o，再将该派生库链接到唯一的 libgstreamer_android.so。官方开发包不被修改，不注入第二个 BaseSink 类型、不访问预编译对象私有布局。上游升级时归档成员清单或链接格式不匹配将直接失败，不能悄悄链接回未修复的原库。
