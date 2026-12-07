# Third-Party Notices

本项目使用或改编了以下开源项目。各项目仍归其原作者所有，并适用各自的许可证。

## Material Design Icons

- Upstream: <https://github.com/google/material-design-icons>
- Copyright: Google LLC
- License: Apache License 2.0 ([license text](licenses/Material-Icons-Apache-2.0.txt))
- Local use: player icons in `app/src/main/res/drawable/ic_player_*.xml`, converted from the upstream Material Icons SVG paths.

## Runtime dependencies

PlaybackSDK 的 Maven 包随仓库提供，相关许可和上游依赖声明包含在 AAR 的 `assets/licenses` 和 `assets/third_party` 中。以下依赖通过 Gradle/Maven 获取：

| Dependency | License |
| --- | --- |
| Kotlin and kotlinx libraries | Apache-2.0 |
| AndroidX / Leanback | Apache-2.0 |
| OkHttp | Apache-2.0 |
| ZXing Core | Apache-2.0 |
| Glide | BSD, MIT and Apache-2.0 |

具体版权声明与许可证正文以各依赖上游发布物为准。公开发布 APK 前，应根据实际
打包依赖重新生成并附带完整的第三方通知。
