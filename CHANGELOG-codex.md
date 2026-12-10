# 快手 TV 构建与盒子验收

验收日期为 2026 年 12 月 9 日。设备为 DBBOX5C，ADB 地址为 `10.192.34.202:5555`。

## A. 扫码登录

- `LoginActivity.kt` 和 `network/KuaishouLogin.kt` 通过 `user is JsonObject` 判定已扫码，显示等待扫码、手机确认、换票和成功四态。`707` 自动换码，每轮入口最多生成五次。换票从身份站获取 `authToken`，再由短视频站 STS 下发 Cookie。请求通过 CookieManager 保留服务端 Cookie 和有效期。
- `WebLoginActivity.kt` 参考收录 02 的 `web_login_controller.dart` 与 `kuaishou_account_service.dart`。桌面 UA 打开直播站，官网处理扫码。登录后继续到短视频站。由同源 `localStorage` 读到的 `kwfv1` 补入对应站点 Cookie。原生扫码使用收录 03 的 Cookie 登录判定思路。
- 原生扫码实测 `scanResult userObject=true`、`acceptResult qrToken=true`，`callback`、`passToken`、`sts` 均返回 HTTP 200 和 `result=1`。`sso wwwLogin=true` 且 www Cookie 名单中出现 `kuaishou.server.webday7_st`。关联的关注接口验收见 B。
- 官网直播 WebView 实测 `merged kwfv1 host=live.kuaishou.com accepted=true`，扫码后 `liveLogin=true wwwLogin=false`，跳转到短视频站。短视频站独立扫码确认后，记录 `WebView wwwLogin=true`，可见 `kwfv1` 和 `kuaishou.server.webday7_st`。
- 证据见 [盒子二维码](../../03-test/shots/codex-tv-A-qr.png)、[官网直播登录](../../03-test/shots/codex-tv-A-web.png)、[官网短视频登录](../../03-test/shots/codex-tv-A-web-www.png)、[原生日志](../../03-test/logs/codex-tv-A-B.txt)、[WebView 日志](../../03-test/logs/codex-tv-A-web.txt)。

## B. 关注

- `KuaishouFeed.kt`、`TvContentGateway.kt`、`KuaishouContentRepository.kt` 传递 `teslaFollowFeed(pcursor)` 的字符串游标。`HomeViewModel.kt` 复用去重、分页和播放队列，空游标、重复游标和 `no_more` 结束分页。`LanternActivity.kt` 与 `activity_lantern.xml` 增加「关注」，遥控确认后根据登录状态加载或打开二维码。
- 盒子通过 `input keyevent 22 23` 进入关注并触发登录。原生换票和官网短视频扫码分别获得 www 会话后，`teslaFollowFeed` 均给出 `HTTP 200` 和 GraphQL `UNAUTHENTICATED`。本次未获得关注视频，也无法验证关注播放。
- 证据见 [关注提示](../../03-test/shots/codex-tv-B-auth-required.png)、[官网会话复测](../../03-test/shots/codex-tv-B-after-web.png)、[原生日志](../../03-test/logs/codex-tv-A-B.txt) 和 [官网会话日志](../../03-test/logs/codex-tv-A-web.txt)。

## C. 我的

- `KuaishouLogin.kt` 请求 `/rest/v/profile/get`。同账号存在直播站会话时可读取 `POST /live_api/baseuser/userinfo` 的 `data.ownerInfo`，还可尝试收录 03 的 `visionProfile`，最后用扫码资料或 www Cookie 的 `userId` 补齐。`LanternActivity.kt` 渲染返回的头像、昵称和快手号。退出清 CookieManager、私有 SharedPreferences 与 WebView 存储，回到匿名会话。
- `input keyevent 20 22 23` 选择退出。盒子记录 `logout wwwLogin=false`，随后重建游客 Cookie。短视频站资料请求为 `profile HTTP=200 result=50 fields=[]`，公开资料回退为 `visionProfile HTTP=200 result=21 fields=null`。最终版在两个官网分别登录后，重启 App 并打开「我的」，直播站返回 `live profile HTTP=200 ownerFields=[uid, nickname, avatar]`，界面显示真实头像、昵称和快手号。
- 证据见 [我的页](../../03-test/shots/codex-tv-C-profile.png)、[退出后](../../03-test/shots/codex-tv-C-logout.png)、[C 日志](../../03-test/logs/codex-tv-C.txt)。

## D. 推荐

- `KuaishouSession.kt` 在设备内用隐藏 WebView 预热。加了分段超时和一次重试，移除了资产文件导入会话的旧入口。`HomeViewModel.kt` 在预热完成后等待在途首批结束，列表空时补请求。`LanternActivity.kt` 显示失败文案和「按 OK 重试」，保留 45 秒补偿。
- `pm clear` 后 `am start -W`，15:31:53.114 开始启动。15:31:58.484 返回 20 条，约 5.37 秒。15:32:00.874 累计 60 条。
- 证据见 [推荐冷启动截图](../../03-test/shots/codex-tv-D-cold.png) 和 [D 日志](../../03-test/logs/codex-tv-D-cold.txt)。

## 构建、安装与采证

```powershell
$env:JAVA_HOME = 'C:\Android\jdk17\jdk-17.0.21.1+2'
.\gradlew.bat --no-daemon --offline :app:assembleDebug
adb -s 10.192.34.202:5555 install -r -g -t app/build/outputs/apk/debug/app-debug.apk
adb -s 10.192.34.202:5555 shell pm clear com.earthpanda.kuaishoutv
adb -s 10.192.34.202:5555 shell am start -W -n com.earthpanda.kuaishoutv/com.dongpiandi.kuaishoutv.LanternActivity
adb -s 10.192.34.202:5555 shell am start -W -n com.earthpanda.kuaishoutv/com.dongpiandi.kuaishoutv.WebLoginActivity
adb -s 10.192.34.202:5555 shell input keyevent 23
adb -s 10.192.34.202:5555 shell screencap -p /sdcard/codex-tv.png
adb -s 10.192.34.202:5555 pull /sdcard/codex-tv.png
adb -s 10.192.34.202:5555 logcat -d -v time -t 2500 KuaishouLogin:I KuaishouFollow:I KuaishouSession:I KuaishouFeed:I LanternHttpTiming:I AndroidRuntime:E '*:S'
```

离线构建和安装通过。额外执行的离线单元测试缺少本地 `junit:4.13.2` 和 `kotlinx-coroutines-test:1.9.0`，停在依赖解析。

[交付 APK](../../02-apks/KuaishouTV-earthpanda_v0.1.0-debug.apk) · [构建日志](../../03-test/logs/codex-tv-assemble.txt)

## E. 直播分类和清晰度

- `KuaishouLive.kt`、`HomeViewModel.kt` 和首页布局增加直播分类条。遥控器方向键移动，按 OK 加载分类房间。分页依据 PureLive TV 参考里的 `gameboard/list` 页码和 `non-gameboard/list` 游标。盒子返回 72 个分类，选中 `22008` 后返回 20 间房。
- `TvPlayerActivity.kt` 和 `PlaybackDataViewModel.kt` 把可用线路的名称、码率和格式呈现在清晰度菜单。进入直播后用方向键选择档位，切换后在盒子实测日志看到 `live source quality=超清 bitrateKbps=2000 format=FLV`，画面恢复播放。
- 真机使用 `input keyevent 21 20 22 23` 进入分类，进入房间后用方向键和 OK 打开清晰度菜单并选择档位。[分类截图](../../03-test/shots/codex-tv-E-category.png) · [清晰度菜单](../../03-test/shots/codex-tv-E-quality.png) · [切换后播放](../../03-test/shots/codex-tv-E-quality-selected.png) · [日志](../../03-test/logs/codex-tv-E.txt)

## www 同源复测与登录验收修正

1. 在盒子的短视频站 WebView 里执行同一段同源 `fetch`。访客样本与短视频首页显示账号后的样本均为 HTTP 200、`data.teslaFollowFeed=null`、`UNAUTHENTICATED / No Login`。随后重开 WebView 再试，结果相同。这里测试的是页面上下文中的原始 `fetch`。响应没有给出签名缺失或校验失败的明确证据。[脚本](../../03-test/ks-www-same-origin-probe.js) · [日志](../../03-test/logs/codex-www-probe.txt) · [官网已登录截图](../../03-test/shots/codex-www-session.png)
2. 抓取请求参数这一分支需要先有可用的请求。logged-in 样本日志只记录 Cookie 名称，其中有 `did`、`userId`、`kpf`、`kpn`、`kwfv1`、`kuaishou.server.webday7_st`，未观察到 `kuaishou.web.cp.api_st`。访问凭据留在设备上。
3. 同一 www 会话 `GET /profile/{uid}` 为 HTTP 200，页面有 `window.INIT_STATE`，无 `window.__INITIAL_STATE__`，在状态脚本中未匹配作品候选字段，页面也无 `/short-video/` 链接。收录版 `minexxa/kuaishou-tv` 只接推荐流，收录的 `visionProfilePhotoList` 是单作者作品，`/rest/v/relation/fol` 是关注作者名单。没有找到已验证的移动端个人关注视频源。[收录记录](../../SOURCES.md)
4. 同源 `GET www.kuaishou.com/rest/v/profile/get` 为 HTTP 200、`result=50`，只有 `ab8d`、`error_msg`、`result`。盒子此前用该账号的直播站会话实测 `POST live.kuaishou.com/live_api/baseuser/userinfo`、JSON `{}` 为 HTTP 200，`data.ownerInfo` 可映射出身份、昵称和头像，账号页实显昵称、头像和快手号。[资料截图](../../03-test/shots/codex-tv-C-profile.png) · [资料日志](../../03-test/logs/codex-tv-C.txt)
5. **ASSERT** `KuaishouLogin.verifySession()` 只有在 `teslaFollowFeed` 返回 `result=1` 和类型为数组的 `feeds`，或可信的本人资料接口返回身份时才允许两个登录页发出 `RESULT_OK`。空 `feeds` 数组仍证明接口接受会话。Cookie 名存在、缓存和公开作者资料只供触发检查或补充字段。重打包的 APK 未包含临时 WebView 探测入口，复现可在已登录的 `www.kuaishou.com` 页面控制台执行上面的 JavaScript。[最终构建](../../03-test/logs/codex-www-final-build.txt) · [断言日志](../../03-test/logs/codex-www-assert.txt)

## 0.1.3 推荐首批和连续翻页

- `HomeViewModel.kt` 的 `prepareRecommendations()` 先查设备私有缓存，缓存有效期为 30 分钟。无缓存时优先请求公开推荐第 1 页。遇到短页时继续请求并按 `photo.id` 去重，凑齐 20 条才一次提交给 UI。`KuaishouContentRepository.kt` 负责保存完整首批，游客缓存和账号缓存按会话区分。首批凑齐前显示准备提示，达到请求上限或网络出错后显示 OK 重试，仍有 45 秒空列表补偿。
- `HomeViewModel.kt` 沿用收录 06 的 `FeedRepository.kt` 单请求、去重思路，以及 `StreamViewModel.kt` 的末尾预取。空页、`result != 1` 或连续两页无新增时回请求第 1 页并前插。回卷仍为空时保留列表，继续下滑会重新尝试。请求异常时保留已有卡片，并在焦点处按 OK 重试。
- `LanternActivity.kt` 在进入倒数三行或滚动停稳 300 毫秒后检查是否需要预取。遥控菜单、长按 OK 和底部可聚焦按钮均能刷新。前插通过 `HomeRowAdapter.kt` 的视频 ID 做行差分，按选中视频恢复位置。焦点处于底部刷新按钮时恢复列表位置并保留按钮焦点。`TvPlayerActivity.kt` 以当前播放 ID 保留播放队列位置。
- 无推荐缓存时，盒子记录 `reco page=1 raw=20 playable=20` 和 `recommend startup source=network total=20 elapsed=2009ms`。重启同一应用后记录 `source=cache total=20 elapsed=254ms`，耗时从 ViewModel 开始计算。[首批截图](../../03-test/shots/codex-reco-0.1.3-first-20.png) · [缓存启动截图](../../03-test/shots/codex-reco-0.1.3-cached-20.png) · [启动日志](../../03-test/logs/codex-reco-0.1.3-startup.txt)
- 同一盒子的登录态续页多次返回 0–5 条，`raw` 与 `playable` 相等。日志记录了 `recommend reset from=3 reason=empty` 和 `recommend reset page=1 received=2 added=2 total=40 explicit=false`。追加量以服务端实际返回为准。[加载更多](../../03-test/shots/codex-reco-0.1.3-loading.png) · [已更新 2 条](../../03-test/shots/codex-reco-0.1.3-scroll-2.png)
- 304 秒轮测从 20 条增至 116 条。先批量发送 40 次向下，再反复发送 6 键短包。测试未见卡死。PSS 从冷界面的 `132576 KB` 上升到首轮 `151820 KB`，余下采样在 `155773–165519 KB` 间波动，末次 `159878 KB`。设备日志环形缓冲区保留了轮测后段。[轮测结束截图](../../03-test/shots/codex-reco-0.1.3-five-min.png) · [分页日志](../../03-test/logs/codex-reco-0.1.3-five-min.txt) · [PSS](../../03-test/logs/codex-reco-0.1.3-pss.txt)
- 菜单键请求第 1 页，录得 `received=1 added=1 total=21 explicit=true`，界面显示「已刷新」。随后打开推荐视频，播放代理返回 `upstream status=200`，盒子进入 `TvPlayerActivity` 并出画。[刷新截图](../../03-test/shots/codex-reco-0.1.3-menu.png) · [播放截图](../../03-test/shots/codex-reco-0.1.3-playback.png) · [操作日志](../../03-test/logs/codex-reco-0.1.3-final-controls.txt)
- 正式包用 `adb -s 10.192.34.202:5555 shell input keyevent --longpress 23` 验证长按，录得第 1 页 `explicit=true`，该次服务端返回 0 条。直播首页预取记录 `received=50`。本轮交付重点为推荐，关注和我的页的完整回归待验。[遥控日志](../../03-test/logs/codex-reco-0.1.3-final-controls.txt)
- 临时测试包向推荐请求注入 `UnknownHostException` 来复现请求失败，盒子的 20 条旧视频仍在，底部显示「加载失败，按 OK 重试」。撤掉故障后按 OK，日志再次收到 `raw=0 playable=0` 的服务端响应，列表仍保留 20 条。盒子已重装正式交付包。此项验收模拟了应用请求故障，测试期间盒子 Wi-Fi 保持连接。[失败截图](../../03-test/shots/codex-reco-0.1.3-failed.png) · [恢复截图](../../03-test/shots/codex-reco-0.1.3-recovered.png) · [故障日志](../../03-test/logs/codex-reco-0.1.3-fault.txt)

```powershell
$env:JAVA_HOME = 'C:\Android\jdk17\jdk-17.0.21.1+2'
.\gradlew.bat --no-daemon --offline :app:assembleDebug
adb -s 10.192.34.202:5555 install -r -g -t app/build/outputs/apk/debug/app-debug.apk
adb -s 10.192.34.202:5555 shell am force-stop com.earthpanda.kuaishoutv
adb -s 10.192.34.202:5555 shell am start -W -n com.earthpanda.kuaishoutv/com.dongpiandi.kuaishoutv.LanternActivity
adb -s 10.192.34.202:5555 shell "input keyevent $(('20 ' * 40).Trim())"
adb -s 10.192.34.202:5555 shell input keyevent 82
adb -s 10.192.34.202:5555 shell dumpsys meminfo com.earthpanda.kuaishoutv
adb -s 10.192.34.202:5555 logcat -d -v time KuaishouFeed:I LanternHttpTiming:I AndroidRuntime:E '*:S'
```

离线构建通过。APK 内部版本为 `0.1.3`、`versionCode=4`，交付沿用约定文件名。[APK](../../02-apks/KuaishouTV-earthpanda_v0.1.0-debug.apk) · [构建日志](../../03-test/logs/codex-reco-0.1.3-assemble.txt)

## 0.1.4 关注网页容器

- `FollowActivity.kt` 全屏打开官网 `/follow`，遇到官网 404 时尝试 `/myFollow`。沿用盒子 WebView 会话与遥控操作。方向键上下翻屏，OK 点击，返回退出。主页面加载失败时显示独立的「重试」按钮并移入焦点。
- 使用 `.\gradlew.bat --no-daemon --offline :app:assembleDebug` 得到 `BUILD SUCCESSFUL`。本版构建与安装已完成，登录后浏览仍待盒子复测。[构建日志](../../03-test/logs/codex-0.1.4-build.txt)

## 0.1.5 关注网页入口

- `FollowActivity.kt` 保留测试侧确认的 `/myFollow` 作为首地址。`/follow` 在盒子上跳至 `/404`。沿用可聚焦的重试按钮和遥控操作。
- 测试侧在 DBBOX5C 观察到 `loaded path=/myFollow`，未登录时官网显示登录按钮。本机 `.\gradlew.bat --no-daemon --offline :app:assembleDebug` 返回 `BUILD SUCCESSFUL in 56s`。[盒子截图](../../03-test/verify-codex/A_follow_myFollow.png) · [构建日志](../../03-test/logs/codex-0.1.5-build.txt)

## 0.1.6 直播站本人资料

- `KuaishouLogin.kt` 优先向直播站 `POST /live_api/baseuser/userinfo` 获取本人 `ownerInfo`。用服务器返回的身份字段确认会话，昵称、头像和快手号兼容多种字段名。已有登录身份时，拒绝不同身份的资料。`/rest/v/profile/get` 只在有 www 会话且直播资料未验证时回退。`LanternActivity.kt` 未登录仍显示「扫码登录」入口。
- `.\gradlew.bat --no-daemon --offline :app:assembleDebug` 返回 `BUILD SUCCESSFUL in 33s`。先前的登录态已记录 `live profile HTTP=200 ownerFields=[uid, nickname, avatar]`，本次登录态真机回归待已有会话可用时复测。[历史真机日志](../../03-test/logs/codex-tv-C.txt) · [本版构建日志](../../03-test/logs/codex-0.1.6-build.txt)
- 匿名 POST `{}` 实测为 HTTP 200，`ownerInfo` 无身份、昵称和头像，`kshellBalance.result=6001`，提示「当前登录失效，请重新登录。」App 在未登录时显示「扫码登录」。[匿名响应](../../03-test/logs/codex-0.1.6-profile-anonymous.txt)

## 0.1.7 直播分类焦点

- `item_live_category.xml` 明确允许 chip 在遥控和触摸模式取焦点。`LanternActivity.kt` 先创建并保留「热门」，异步追加其余 chip。直播标签下键优先已选分类，缺项时回第一个 chip。左、右循环并加载目标分类，上键回标签，下键进房间列表。
- `HomeViewModel.kt` 使用 `KuaishouLive` 记录分类名称、分页序号和房间数。DBBOX5C 的 `uiautomator dump` 在直播标签按下后返回 `focused=热门`。12 次右键绕回热门，11 个具体分类均返回 `page=1 rooms=20`。随后左键回原神，上键回直播标签，下键两次进入房间列表。
- `.\gradlew.bat --no-daemon --offline :app:assembleDebug` 返回 `BUILD SUCCESSFUL in 28s`，`adb install -r -g -t` 返回 `Success`。[焦点截图](../../03-test/shots/codex-0.1.7-category-focus.png) · [焦点与房间日志](../../03-test/logs/codex-0.1.7-category-focus.txt) · [构建日志](../../03-test/logs/codex-0.1.7-build.txt)

## 0.1.8 冷启动连按推荐分页

- `LanternActivity.kt` 根据可见行和焦点行直接预取倒数三行，并限制自动请求的触发间隔至少 500ms。原有的 300ms 滚动空闲检查继续作为补偿。首批还在加载时先记住下键，20 条卡片提交后把焦点送入卡片网格。请求仍由 `HomeViewModel.kt` 合并在途分页触发。
- 将设备私有目录内的 `shared_prefs/kuaishou_tv_recommendation.xml` 移到 `cache/`，保留设备登录与观看记录。启动后运行 `adb -s 10.192.34.202:5555 shell 'i=0; while [ $i -lt 40 ]; do input keyevent 20; sleep 0.17; i=$((i+1)); done'`。`sleep` 为 170ms，另有设备执行每条 `input` 的开销。
- DBBOX5C 录得 `recommend startup source=network total=20 elapsed=3391ms`、`reco prefetch row=6 totalRows=8`，以及 `reco page=2` 至 `reco page=20`，末次 `total=403`。`.\gradlew.bat --no-daemon --offline :app:assembleDebug` 返回 `BUILD SUCCESSFUL in 54s`，`adb install -r -g -t` 返回 `Success`。[连按截图](../../03-test/shots/codex-0.1.8-reco-cold-40.png) · [分页日志](../../03-test/logs/codex-0.1.8-reco-cold-40.txt) · [构建日志](../../03-test/logs/codex-0.1.8-build.txt)
- 另用盒子端单进程以 170ms 固定间隔发出 40 次下键，实测发键耗时 6634ms，输入从冷启动开始。首批 20 条在 2994ms 出齐，下滑期间触发 `row=2 totalRows=4` 和 `row=6 totalRows=8`，推荐页推进到 `page=2 raw=18 playable=18`。[170ms 连按日志](../../03-test/logs/codex-0.1.8-reco-170ms.txt)

## 0.1.9 网页扫码与本人资料验收

- `WebLoginActivity.kt` 将网页控件加入遥控焦点序列，优先高亮登录按钮。方向键换焦点并滚入可视区域，OK 打开官网扫码弹窗。对已有失效会话提供 OK 重开登录，清除 WebView Cookie、站点数据及本地账号资料。
- `LoginActivity.kt` 将扫码前和手机确认分开显示。`KuaishouLogin.kt` 的成功判据要求直播站 `data.ownerInfo` 包含通过站点身份核对的 UID、昵称和头像。`wwwLogin` 仅做诊断日志。`LanternActivity.kt` 在资料会话过期时允许重新进入登录。
- `.\gradlew.bat --no-daemon --offline :app:assembleDebug` 返回 `BUILD SUCCESSFUL in 1m`。`adb -s 10.192.34.202:5555 install -r -g -t app/build/outputs/apk/debug/app-debug.apk` 返回 `Success`。[构建日志](../../03-test/logs/codex-0.1.9-build.txt)
- 盒子执行 `adb -s 10.192.34.202:5555 shell am start -W -n com.earthpanda.kuaishoutv/com.dongpiandi.kuaishoutv.WebLoginActivity` 和 `adb -s 10.192.34.202:5555 shell input keyevent 23`。日志记录 `WebView remote OK activated=true loginControl=true`，画面显示官网快手 App 扫码弹窗。盒子旧会话曾返回 `live profile HTTP=200 wwwLogin=true profile=false ownerFields=[]`，应用继续显示登录流程。重开后记录 `logout wwwLogin=false feed=false profile=false`。本人资料通过和「我的」页实显待扫码后验收。

## 0.1.10 · 独立 TV 播放器与 arm64 打包

- `:player` 收录播放 Activity、播放器界面、媒体路由、Range 代理、预取、播放状态、遥控跳转与运行时预热。公开入口位于 `com.dongpiandi.kuaishoutv.player.api`。宿主通过 `PlayRequest.extras` 的进程内连接复用首页续页、房间刷新、历史进度和内容服务。`:player-host` 持有双方共用的资源及类型。应用仍使用仓库 `sdk-maven` 中的 `playback-android:0.1.2`。
- `app/build.gradle.kts` 限定 `arm64-v8a`。清单合并后仅回环 `127.0.0.1` 允许明文，从而支持模块内部代理。测试构建保留 `LanternPlayback`、`LanternMediaProxy` 与 `LanternHttpTiming` 日志标签。
- 在 JDK 17 下执行 `./gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble`。构建生成 `player-debug.aar` 和 `player-release.aar`。对 APK 执行 `aapt.exe dump badging app/build/outputs/apk/debug/app-debug.apk`，输出 `native-code: 'arm64-v8a'`。设备出画、首帧和直播三档切换交给测试台架确认。

其他 Android App 可以声明 `implementation(project(":player"))` 后使用以下入口。示例 URL 由调用方传入，播放器根据清晰度标签和 URL 判断媒体格式。

```kotlin
import android.app.Activity
import android.os.Bundle
import com.dongpiandi.kuaishoutv.player.api.KuaishouPlayer
import com.dongpiandi.kuaishoutv.player.api.PlayRequest
import com.dongpiandi.kuaishoutv.player.api.QualityOption

fun openLivePreview(
    activity: Activity,
    hlsUrl: String,
    flvUrl: String,
    hevcUrl: String,
) {
    KuaishouPlayer.prepare(activity)
    val options = listOf(
        QualityOption("hls", "高清 HLS", listOf(hlsUrl)),
        QualityOption("avc-flv", "蓝光 8000 FLV", listOf(flvUrl)),
        QualityOption("hevc", "蓝光 8000 HEVC", listOf(hevcUrl)),
    )
    val request = PlayRequest(
        urls = listOf(hlsUrl, flvUrl, hevcUrl),
        title = "房间预览",
        subtitle = "主播 · 120 人在线",
        isLive = true,
        badge = "直播中",
        qualityOptions = options,
        extras = Bundle().apply { putString("entry", "demo") },
    )

    KuaishouPlayer.play(activity, request)
}
```
