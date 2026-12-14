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

## 0.1.11 推荐缓冲

- `HomeViewModel.kt` 保留 20 条首屏，在设备上连续补足 40 条未看缓冲。两页并发，按响应到达顺序追加，按视频 ID 去重。短页继续向后，连续两页无新增时回拉第 1 页前插。
- `KuaishouFeed.kt` 设置推荐请求 6 秒超时。`LanternActivity.kt` 在剩余六行内或不足 40 条时预取，滚动结束后另做 180ms 检查。`activity_lantern.xml` 增加加载占位。命中 30 分钟缓存时先显示缓存，再静默拉第 1 页。
- `.\gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble` 返回 `BUILD SUCCESSFUL in 1m 17s`。真机的八次滑屏时延与真实返回条数待手机台架测量。[构建日志](../../03-test/logs/codex-0.1.11-build.txt)

## 0.1.12 本地关注

- `LocalFollowStore.kt` 用设备私有 SharedPreferences 按主播 ID 保存关注、近期作品与更新时间。`KuaishouContentRepository.kt` 收到推荐页时更新匹配主播，保留每位主播最近六条所见作品。`HomeRowAdapter.kt` 支持触摸长按，`LanternActivity.kt` 支持卡片 INFO 键，推荐的遥控长按 OK 仍执行刷新。
- `LocalFollowActivity.kt` 给关注 tab 提供本地主播、作品播放、取消关注与去推荐页的空态入口。保留单独的官网关注入口。`.\gradlew.bat --no-daemon --offline :app:assembleDebug` 返回 `BUILD SUCCESSFUL in 55s`。手机上的两人关注、杀进程恢复及取消待验。[构建日志](../../03-test/logs/codex-0.1.12-build.txt)

## 0.1.13 直播导航与重试

- `LanternActivity.kt` 和 `HomeViewModel.kt` 补齐 tab、分类、房间网格及重试的返回路径。热门为空、分类为空和直播列表请求失败均显示可聚焦重试。分页失败时保留现有房间。
- `TvPlayerActivity.kt` 的直播 MENU 展开操作条并聚焦最近的有效操作。返回先关闭面板，再隐藏操作条，最后退出播放。最终无法换房时，`activity_tv_player.xml` 的「直播播放失败 · 重试」获得焦点，OK 重拉当前房间。
- `.\gradlew.bat --no-daemon --offline :app:assembleDebug` 返回 `BUILD SUCCESSFUL in 47s`。遥控按键和故障恢复由手机复测。[构建日志](../../03-test/logs/codex-0.1.13-build.txt)

## 0.1.14 播放器操作条和键位提示

- `TvPlayerActivity.kt`、`activity_tv_player.xml` 补上弹幕入口、播放倍速、画面比例和本地关注。直播支持原比例和裁切铺满，点播可调倍速。弹幕入口在缺少数据源时提示暂不可用。`PlaybackHost.kt` 与 `KuaishouPlayback.kt` 把关注状态交给应用本地库。
- 面板显示方向键、OK 和返回提示。操作条左右移焦，上键回暂停，下键回最近操作。清晰度按钮显示当前档和码率，面板继续用 ✓ 标记当前档。
- `.\gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble :player:testDebugUnitTest` 返回 `BUILD SUCCESSFUL in 47s`。`aapt dump badging` 输出 `versionName='0.1.14'`，`native-code: 'arm64-v8a'`。APK 为 `44,016,736` 字节。播放切档、INFO/长按和焦点由手机台架复测。[构建日志](../../03-test/logs/codex-0.1.14-build.txt) · [APK](../../02-apks/KuaishouTV-earthpanda_v0.1.14-debug.apk)

## 0.1.15 分类选中项和空态

- `LanternActivity.kt` 请求把选中的直播分类滚入可视区域。`LocalFollowActivity.kt` 区分本地关注为空和官网关注需要登录，账号页继续显示「扫码登录」，直播分类无房间时显示独立空态和重试。
- `HomeViewModelTest.kt` 用可控响应顺序验证双页并发、较快的一页先上屏、两页空结果触发回卷去重前插，以及切换 tab 时取消两条在途请求。`.\gradlew.bat --no-daemon --offline :app:testDebugUnitTest :player:testDebugUnitTest` 返回 `BUILD SUCCESSFUL in 20s`，应用和播放器共 27 项通过。[单测日志](../../03-test/logs/codex-0.1.15-tests.txt)
- `.\gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble :player:testDebugUnitTest` 返回 `BUILD SUCCESSFUL in 38s`。`aapt dump badging` 输出 `versionName='0.1.15'`、`native-code: 'arm64-v8a'`，APK 为 `44,016,736` 字节。本轮使用本机构建、JVM 测试及静态打包检查，滑屏时延和播放交互留给手机台架。[构建日志](../../03-test/logs/codex-0.1.15-build.txt) · [APK](../../02-apks/KuaishouTV-earthpanda_v0.1.15-debug.apk)

## 0.1.16 推荐冷启动、失败日志和触屏控制条

- **冷启动**。`HomeViewModel.kt` 在 `fetchRecommendationStartPage()` 收到第 1 页的可播内容后，才允许两页并发续拉。30 分钟内的首批缓存可以先显示。第 1 页为空、业务失败或请求失败时保留缓存并显示重试，滚动预取暂停。OK 仍从第 1 页重试。`LanternActivity.kt` 保留匿名会话预热和 45 秒空列表补偿，去掉预热完成时立即触发的重复请求。推荐缓存只保存视频、时间和会话范围，页码在进程内维护。`HomeViewModelTest.kt` 断言有缓存时请求序列为 `1 → 1 → 2/3`，无缓存遇到空页和业务失败时为 `1 → 1 → 1 → 2/3`。两页空结果回卷测试记录 `recommend reset page=1 received=20 added=20 total=40 explicit=false quiet=false`。[推荐构建和单测](../../03-test/logs/codex-0.1.16-recommendation.txt)
- **失败日志**。`KuaishouFeed.kt` 保持 `KuaishouFeed` 和 `reco page=N`，在 `awaitBody()` 取得响应头时记录状态码，保留超时的原始异常。`KuaishouFeedTest.kt` 的离线输入产出 `failed=HTTP429 code=429 exception=FeedHttpException`、`failed=SocketTimeoutException code=none exception=SocketTimeoutException`、`failed=GraphQL code=200 exception=FeedGraphQlException`。[实际单测输出](../../03-test/logs/codex-0.1.16-verification.txt)
- **触屏**。`TvPlayerActivity.kt` 和 `activity_tv_player.xml` 把点按和竖滑接在覆盖画面、位于控制按钮下方的不可聚焦触摸层。轻点画面通过原有 `showPlaybackControls()` 展开底条。真机复测可检查 `LanternPlayback` 中的 `touch controlsVisible=true`。本轮完成本机构建与打包检查，Pixel 8 的点按、滑屏时延及真实上游响应留待台架实测。
- **构建和发布文件**。`app/build.gradle.kts` 更新为 `0.1.16` 和 `versionCode=17`。以下命令返回 `BUILD SUCCESSFUL in 47s`，应用 25 项和播放器 5 项单测通过。`aapt` 确认最低 SDK 26、`native-code: 'arm64-v8a'`，`apksigner` 验证 v2 签名通过，APK 为 44,016,836 字节。版本包和约定路径的 APK 均已更新，SHA-256 相同。[构建日志](../../03-test/logs/codex-0.1.16-build.txt) · [校验记录](../../03-test/logs/codex-0.1.16-verification.txt) · [APK](../../02-apks/KuaishouTV-earthpanda_v0.1.16-debug.apk)
- **独立性声明**。推荐请求由设备直连快手，缓存留在应用私有存储，触屏控制本地处理。

```powershell
$env:JAVA_HOME = 'C:\Android\jdk17\jdk-17.0.21.1+2'
.\gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble :app:testDebugUnitTest :player:testDebugUnitTest
& 'C:\Android\sdk\build-tools\34.0.0\aapt.exe' dump badging app/build/outputs/apk/debug/app-debug.apk
& 'C:\Android\sdk\build-tools\34.0.0\apksigner.bat' verify --verbose app/build/outputs/apk/debug/app-debug.apk
```

## 0.1.17 直播界面

- `TvPlayerActivity.kt`、`activity_tv_player.xml`、`player_styles.xml` 增加九项直播操作，显示当前档位、比例、倍速和弹幕开关。播放时用方向键切相邻房间，展开控制后方向键在三行按钮间移动。返回恢复进房前的焦点，「换台」返回并聚焦当前房间。[APK](../../02-apks/KuaishouTV-earthpanda_v0.1.17-debug.apk)
- `PlaybackHost.kt`、`KuaishouPlayback.kt` 为胶囊提供分类名和在线人数订阅入口，清晰度来自当前实际选档。工程里的直播弹幕仍是离线解码骨架，当前没有可供订阅的 `currentWatchingCount` 生产源，人数段隐藏，30 秒变化待弹幕联通。直播倍速由播放器报告实际值，改变是否生效需手机复测。
- `LanternActivity.kt`、`HomeViewModel.kt`、`activity_lantern.xml` 保存分类、显示网格骨架、提供分类条重试及原卡片焦点恢复。列表和分类失败时分别显示对应提示，空分类可回热门，拉流失败可选择重试或换一个。封面沿用约 16:9 的 `CENTER_CROP`。
- `.\gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble :app:testDebugUnitTest :player:testDebugUnitTest` 返回 `BUILD SUCCESSFUL in 1m 12s`。`aapt` 输出 `versionName='0.1.17'` 与 `native-code: 'arm64-v8a'`，APK 签名验证通过。触屏、遥控和播放三档由台架验证。[构建日志](../../03-test/logs/codex-0.1.17-live-build.txt) · [打包校验](../../03-test/logs/codex-0.1.18-verification.txt)
- **独立性声明**。分类和直播由设备联网访问快手。已有 `MediaProxy` 在 App 进程内创建临时回环端口，进程内自闭环，无需 PC。本版源码检查能定位该绑定，既有 logcat 记录 `LanternMediaProxy upstream status=200`，该日志只含状态，真机上游域名证据待验收补齐。[已有播放器日志](../../03-test/logs/codex-reco-0.1.3-final-controls.txt)

## 0.1.18 本地作者关注

- `LocalFollowStore.kt` 新建 SQLite `followed_author` 表，以作者 ID 为主键，替换历史关注 JSON 并在迁移提交后清理旧记录。作者关注独立于作品播放进度。`KuaishouContentRepository.kt` 用推荐和直播列表命中的内容更新已有关注。
- `LocalFollowActivity.kt` 采用 PureLive TV 单列头像行。每位作者一个焦点，显示来源和更新时间。视频优先播放推荐缓存中的同作者作品，直播通过已保存作者 ID 从快手房间页确认在播。长按或 INFO 可取关。推荐卡的操作和「已关注」角标同步更新，直播操作条和胶囊复用同一份关注状态。[关注布局调研](../../03-test/FOLLOW-SOURCES.md)
- `.\gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble :app:testDebugUnitTest :player:testDebugUnitTest` 返回 `BUILD SUCCESSFUL in 1m`，共 30 项 JVM 单测通过。宿主 SQLite 用实际建表 SQL 验证了主键、视频与直播两种来源、重开、删除和清库。`aapt` 确认 `0.1.18`、`versionCode=19`、`arm64-v8a`，签名验证通过。App 内旧数据迁移、杀进程恢复和触摸操作仍待手机台架。[构建日志](../../03-test/logs/codex-0.1.18-build.txt) · [打包与 SQLite 验证](../../03-test/logs/codex-0.1.18-verification.txt) · [APK](../../02-apks/KuaishouTV-earthpanda_v0.1.18-debug.apk)
- **独立性声明**。关注关系写在设备私有 SQLite，无需登录、电脑、外部文件或局域网服务。打开直播时由设备访问快手。安装包的 `assets` 扫描只见播放器许可证、CA 证书及上游依赖清单。APK 按约定同步到 `02-apks/KuaishouTV-earthpanda_v0.1.0-debug.apk`。

### 本次需要扫码的验证点

| 项目 | 操作与通过条件 |
| --- | --- |
| 我的页本人资料 | 在待验设备上打开「我的 → 扫码登录」进入 `LoginActivity`，另一台手机用快手扫一扫并确认。`POST /live_api/baseuser/userinfo` 必须返回 `data.ownerInfo` 的 UID、昵称、头像，同时「我的」页实际显示头像、昵称、快手号或 UID。记录 `KuaishouLogin ASSERT ... profile=true` 及截图。 |
| 退出登录 | 同一轮扫码后打开「我的 → 退出登录」。截图应回到「扫码登录」入口，日志为 `logout wwwLogin=false feed=false profile=false`。重启后查匿名推荐。 |
| www 业务接口及推荐 A/B | 需要设备自己建立 www 会话。`wwwLogin=true` 用于识别站点会话，登录通过仍看直播站 `ownerInfo` 和「我的」页。一旦同一推荐端点能提供两组各 20 条，再按 `author.id` 重合度低于 60% 的标准比较。当前匿名端点无可判定结果，A/B 暂不占扫码窗口。[推荐调研](../../03-test/RECO-SOURCES.md) |

首选原生 `LoginActivity`。需要时点同页「使用快手网页登录」，走 `WebLoginActivity` 的直播站入口。手机触摸，电视用方向键和 OK。原生代码有最多 5 轮自动出码的循环，扫码前显示「等待扫码…」，扫码后当前实际文案为「已扫码，待手机确认…」。按本次验收指定的逐字文案仍有差异，手机与电视的出码尺寸、707 自动换码及这版的本人资料确认均待真机。

匿名先验通用推荐、直播列表和三档播放、推荐卡与直播间本地关注、杀进程恢复及清空。在线人数无登录前置，当前需弹幕事件源。采集日志和截图是可选的验收手段，运行及扫码均在设备内完成。

## 0.1.19 直播失败停留与主动换台

- `TvPlayerActivity.kt` 的直播失败与 EOS 都停在当前房间并保留队列和索引。第一次终止就显示「重试」「返回列表」。连续三次失败后，标题变为「该分类直播暂不可用」。`LivePlaybackFailures.kt` 在确认收到画面后清零计数。
- `KuaishouLive.kt` 在无可用候选时请求 `GET /u/{author.id}`。解析区分无候选、确认下播和网络异常。下播要求主播匹配、存在明确下播状态，且无有效流信息。连续三次回源仍取不到候选时显示换网提示。`KuaishouLive` 输出 `live parse room=… author=… candidates=… http=… reason=… kind=… host=…`。`LanternPlayback` 输出失败次数与 `breaker=true|false`，以及主动换台时的 `live switch … source=user`。
- 上下键切换直播控制条显隐。控制条显示且焦点在画面时，左右键换台；`MENU` 或 `OK` 可把焦点移入操作条，随后左右键选择按钮。触屏可点「换台」选择相邻房间。两种换台入口共用 1.5 秒节流。错误页的「返回列表」聚焦当前房间。
- `app/build.gradle.kts` 更新为 `0.1.19`、`versionCode=20`。JDK 17 下执行 `.\gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble :app:testDebugUnitTest :player:testDebugUnitTest`，最终输出 `BUILD SUCCESSFUL in 27s`，应用 26 项与播放器 7 项测试全过。新增用例覆盖下播误判、三次回源失败和出画复位。`aapt` 确认仅 `arm64-v8a`，签名验证通过，版本包和覆盖路径的哈希一致。盒子异常网络与手机正常播放、遥控连按待真机验收。[构建日志](../../03-test/logs/codex-0.1.19-live-failure-build.txt) · [验证记录](../../03-test/logs/codex-0.1.19-live-failure-verification.txt) · [APK](../../02-apks/KuaishouTV-earthpanda_v0.1.19-debug.apk)
- **独立性声明**。解析和播放由设备请求快手及其直播 CDN。`MediaProxy` 进程内自闭环，无需 PC，且 `LanternMediaProxy upstream status=… host=…` 已记录真实上游主机名，真机日志待采。打包核验的 179 项资产均为许可证、证书或第三方依赖清单。

## 0.1.20 扫码资料缺失时的账号页

- `HomeViewModel.kt`、`LanternActivity.kt` 和 `KuaishouContentRepository.kt` 在本人资料不可用时显示「扫码登录」并保留本机观看记录。有 Cookie `userId` 时立即显示「已登录 · 快手号 …」及「资料暂不可用，请扫码验证」，并允许清除该会话。
- `KuaishouLogin.kt` 用直播站 `data.ownerInfo` 判定资料已验证。UID、昵称、HTTPS 头像任一有效即可，有可核对的不同 UID 时拒绝。Cookie 和 www 资料回退只用于提示与诊断。当前产品的关注流在本地，验证路径使用 `ownerInfo`，`feed=false`。两条资料请求均记录分段的 `jsonKeys`，包括嵌套对象和数组路径。日志保留 HTTP 状态与数字结果码，响应字段值和非字段形态的动态键已脱敏。
- `LoginActivity.kt` 区分「等待扫码…」「已扫码，待确认…」和「已登录但资料暂不可用」。资料暂不可用时保留扫码页，可手动再扫或选择 App 内的快手网页登录。返回「我的」会重新检查资料和 UID 提示。`WebLoginActivity.kt` 同样显示资料暂不可用的状态。
- 以 PC Chrome UA、不带 Cookie 做匿名对照。`POST live.kuaishou.com/live_api/baseuser/userinfo` 返回 HTTP 200、`ownerInfo` 占位字段和 `kshellBalance.result=6001`。`POST /live_api/baseluser/userinfo` 返回 404。`GET www.kuaishou.com/rest/v/profile/get` 返回 HTTP 200、`result=50`，`GET /rest/v/profile` 返回 404。沿用 `baseuser`，设备登录后的字段仍待扫码确认。[匿名探测](../../03-test/logs/codex-0.1.20-profile-anonymous.txt)
- JDK 17 下执行 `.\gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble :app:testDebugUnitTest :player:testDebugUnitTest`。最终输出 `BUILD SUCCESSFUL in 24s`，36 项测试全过。新增测试覆盖有效的单一资料字段、异账号、匿名占位、脱敏日志及资料请求失败时保留 UID 和历史。`aapt` 确认 `versionCode=21` 和 `arm64-v8a`。签名验证通过，版本包与覆盖路径哈希一致。[构建日志](../../03-test/logs/codex-0.1.20-profile-build.txt) · [验证记录](../../03-test/logs/codex-0.1.20-profile-verification.txt) · [APK](../../02-apks/KuaishouTV-earthpanda_v0.1.20-debug.apk)
- **独立性声明**。二维码、网页登录、会话和资料请求均由设备上的 App 完成，安装后仅需联网。APK 的 179 项资产均为播放器许可证、证书或第三方依赖清单。

## 0.1.21 推荐深页熔断

- `HomeViewModel.kt` 在首批补齐与后续预取中共用连续空页判定。第 1 次空页后仅请求相邻下一页。连续两页无新增立即回拉第 1 页并按 `photo.id` 去重前插。回拉再次拿到空列表时保留现有卡片并暂停预取。`LanternActivity.kt` 显示「已是最新」，「刷新推荐」仍可用。
- `.\gradlew.bat --no-daemon --offline :app:assembleDebug :app:testDebugUnitTest` 返回 `BUILD SUCCESSFUL in 45s`。故障样本断言 `1 → 2 → 3 → 4 → 5 → 1`、保留 31 张卡且继续滑动不再请求，日志输出 `recommend reset from=5 reason=two-empty-or-duplicates`。`aapt` 核实 `0.1.21`、`versionCode=22` 和 `arm64-v8a`。[阶段 APK](../../02-apks/KuaishouTV-earthpanda_v0.1.21-debug.apk) · [构建记录](../../03-test/logs/codex-0.1.21-reco-build.txt)
- **独立性声明**。分页与回拉在设备内执行，网络请求由设备访问快手。

## 0.1.22 推荐磁盘缓存

- `KuaishouContentRepository.kt` 沿用私有磁盘快照，按 `visitor` 和 `account:<uid>` 键分别提交，不再清除其他桶或因满 30 分钟丢弃。每桶保存当前顺序前 240 张卡。`HomeViewModel.kt` 首屏读取旧快照后从第 1 页静默验证，并在分页批次完成时保存结果，同 ID 的网播地址随返回数据更新。
- `LanternActivity.kt` 在验证失败且有卡片时保留卡片，显示「内容可能不是最新 · 按 OK 重试」。系统清除应用数据会一并清掉私有磁盘缓存。
- `.\gradlew.bat --no-daemon --offline :app:assembleDebug :app:testDebugUnitTest` 返回 `BUILD SUCCESSFUL in 55s`。离线用例读取 31 张旧卡，首请求失败时仍保留，经手动重试追加新卡。分页用例断言共保存 60 张。`aapt` 核实 `0.1.22`、`versionCode=23` 和 `arm64-v8a`。[阶段 APK](../../02-apks/KuaishouTV-earthpanda_v0.1.22-debug.apk) · [构建记录](../../03-test/logs/codex-0.1.22-cache-build.txt)
- **独立性声明**。磁盘快照仅用 App 私有存储，刷新请求由设备访问快手。

## 0.1.24 修正直播站本人资料解析

- 用户提供的 0.1.22 字段日志确认响应已被解析成 JSON 对象，正确路径是 `data.ownerInfo`。旧代码能匹配 `id`、`name`、`avatar`，其中数字 ID 也能读成文本。确认存在的丢弃路径是解析后以 Cookie `userId` 和 `ownerInfo.id` 做字符串等值比较，不同便清空所有已解析字段。历史日志只含键名，无法复核盒子当时是否走了这条分支或字段值为空。
- `KuaishouLogin.kt` 以本人资料响应为准。快手号取 `id`，缺失或无效时取 `originUserId`，支持字符串与整数。昵称取 `name`，头像取 `avatar`，支持 HTTPS 字符串和含 `url` 的对象，兼容双重编码的 JSON。沿用有效 UID、昵称、头像任一可用的资料判据。Cookie UID 仅参与脱敏诊断，日志记录 JSON 解码阶段、路径、字段类型和可用性，以及 Cookie UID 的匹配情况。
- `LanternActivity.kt` 用资料 UID 显示快手号。资料缺失仍可扫码，保留本机历史。退出前先取消在途的账号资料刷新，再清除会话并重建匿名推荐状态。
- JDK 17 下执行 `.\gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble :app:testDebugUnitTest :player:testDebugUnitTest`。最终输出 `BUILD SUCCESSFUL in 22s`，应用 32 项、播放器 7 项通过。回归覆盖数值 ID、Cookie UID 与响应 ID 不同、备用 ID、双重编码、头像对象及错误类型。`aapt` 确认 `versionCode=25`、`arm64-v8a`，签名验证通过，版本包与覆盖路径哈希一致。盒子扫码成功后显示完整资料、退出、重启及匿名推荐仍待设备验收。[构建日志](../../03-test/logs/codex-0.1.24-owner-profile-build.txt) · [验证记录](../../03-test/logs/codex-0.1.24-owner-profile-verification.txt) · [APK](../../02-apks/KuaishouTV-earthpanda_v0.1.24-debug.apk)
- **独立性声明**。本人资料由设备向直播站请求，退出与匿名会话预热在 App 内完成。安装后仅需联网。

## 0.1.25 STS 换票与登录回退

- `KuaishouLogin.kt` 的 `completeSso()` 分别记录请求是否带票与响应是否含新票。历史日志中 `HTTP=200 result=1 authToken=false` 后已观察到 WWW 服务 Cookie。当前主路径失败最多重试两次，仍未取得本人资料时尝试身份站的 STS。两条路径的登录判据均是 `data.ownerInfo.id` 或 `originUserId` 有效。日志只记录布尔值、状态码、主机和 JSON 键。防止票据被重定向到非预期地址。[诊断记录](../../03-test/LOGIN-STS-DIAGNOSIS.md)
- `LoginActivity.kt` 与 `WebLoginActivity.kt` 在原生换票未验证 UID 时开始 App 内 WWW SSO，保留用遥控器操作网页登录和切换直播站的入口。自动回退未完成时，返回扫码页清理半会话并允许重新扫码。
- JDK 17 执行 `.\gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble :app:testDebugUnitTest :player:testDebugUnitTest`，输出 `BUILD SUCCESSFUL in 59s`。应用 40 项、播放器 7 项全过，Debug 和 Release AAR 均生成。APK 校验为 `versionCode=26`、`arm64-v8a`，签名通过，版本包与覆盖路径 SHA-256 一致。[构建日志](../../03-test/logs/codex-0.1.25-sts-build.txt) · [打包与单测记录](../../03-test/logs/codex-0.1.25-sts-verification.txt) · [APK](../../02-apks/KuaishouTV-earthpanda_v0.1.25-debug.apk)
- **本次需扫码验证**。从「我的 → 扫码登录」走一轮，手机确认后看 `KuaishouLogin ASSERT … profile=true` 和「我的」页头像、昵称及快手号。退出后应回「扫码登录」，重启仍为未登录且匿名推荐可用。身份站备用 STS、WWW WebView 回退、实机截图与日志待设备验收。
- **独立性声明**。扫码、换票、WebView 和资料验证都在设备上执行，只需联网。构建与打包检查使用本机工具。

## 0.1.26 直播滚动弹幕

- `KuaishouLiveFeed.kt` 的 `events()` 和 `DanmakuPoll.accept()` 用直播流 ID 立即拉取评论，兼容双层 JSON，按响应间隔和游标续拉。按评论 ID 去重，缺 ID 用时间、作者 ID 和内容的哈希。连续空响应照常轮询，连续失败最多八次，按 1、2、4、8 秒退避。日志使用 `KuaishouLive` 下的 `danmaku poll room=… feeds=… comments=… cursor=… watch=…`。
- `KuaishouPlayback.kt` 和 `PlaybackHost.kt` 把同一轮询交给播放器。`TvPlayerActivity.kt` 复用其中的在线人数更新胶囊，`LiveDanmakuOverlay.kt` 在画面内滚动显示多行评论。`PlaybackPreferences.kt` 保存开关、区域、透明度、字号与屏蔽词。关闭后立即清屏，同一轮询继续更新人数。[实现和测试说明](../../03-test/DANMAKU-IMPL.md)
- JDK 17 执行 `.\gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble :app:testDebugUnitTest :player:testDebugUnitTest`，输出 `BUILD SUCCESSFUL in 54s`。应用 40 项、播放器 7 项全过。APK 校验为 `versionCode=27`、`arm64-v8a`、44,083,940 字节，签名通过。版本包与覆盖路径 SHA-256 一致。[构建日志](../../03-test/logs/codex-0.1.26-danmaku-build.txt) · [打包与单测记录](../../03-test/logs/codex-0.1.26-danmaku-verification.txt) · [APK](../../02-apks/KuaishouTV-earthpanda_v0.1.26-debug.apk)
- **设备验收**。在高人气房间用实机确认滚动弹幕、在线人数、屏蔽词、遥控设置和重启持久化。室内弹幕截图与 `comments>0` 的设备日志待采集。
- **独立性声明**。弹幕由设备访问快手的直播评论端点，按域使用设备会话，设置保存在 App 私有存储。播放沿用 App 进程内的媒体代理，进程内自闭环，无需 PC。

## 0.1.27 本人头像与公开资料回退

- `KuaishouLogin.kt` 的 `profile()` 在本人接口缺头像或昵称时，依次读取直播站资料页、WWW 资料页、直播首页房间中的匹配作者。`KuaishouPublicProfile.kt` 从网页状态解析 `ownerInfo.avatar` 或 `userInfo.headurl`，按账号标识匹配，跳过推荐列表中的其他作者。显示的快手号优先取 `ownerInfo.id`，内部数字 ID 用于查找和匹配。
- `LoginActivity.kt` 在手机确认且扫码回调成功后保存账号查找标识。SSO 回退结束时清除半会话，同时保留该标识供公开资料查询。显式退出同时清除标识与 Cookie。`LanternActivity.kt` 支持展示头像和昵称，同时保留「扫码登录」及「登录待验证」状态。公开资料不参与 `hasSession()` 判定。
- `AccountAvatarLoader.kt` 用直播站 Referer 和现有桌面 UA 加载头像，缺图或失败时使用圆形占位。失败日志为 `KuaishouLogin: avatar url=… http=… error=…`，只打印主机名。STS 401 增加请求票据、sid 匹配、回跳参数与重定向数量诊断。WebView SSO 超时增加站点、网页就绪、校验次数和票据状态。
- JDK 17 执行 `.\gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble :app:testDebugUnitTest :player:testDebugUnitTest`，输出 `BUILD SUCCESSFUL in 1m 22s`。应用 44 项、播放器 7 项通过。新增四项离线测试覆盖两站资料解析、直播列表作者匹配和快手号选择。APK 仅含 `arm64-v8a`，签名及两个交付路径的 SHA-256 校验通过。[构建日志](../../03-test/logs/codex-0.1.27-profile-build.txt) · [验证记录](../../03-test/logs/codex-0.1.27-profile-verification.txt) · [APK](../../02-apks/KuaishouTV-earthpanda_v0.1.27-debug.apk)
- **设备验收**。安装后进「我的」，确认真实灰白头像、昵称与快手号。必要时在设备内重新扫码。实际账号页面、头像 CDN、STS 401 和 WebView 超时日志待联网验收。
- **独立性声明**。账号标识由设备扫码流程取得，公开资料与头像由设备联网获取。只使用 App 私有存储，无需电脑或外部会话文件。

## 0.1.28 从 WWW WebView 读取本人资料

- `WebLoginActivity.kt` 默认打开 WWW，并在该 HTTPS 同源页面同时观察站点会话 Cookie 和已渲染的本人账号区。读到昵称与头像后立即离开等待扫码状态，写入资料并返回。兼容现场日志中已出现的 `kuaishou.server.webday7_st`。显式切到直播站仍可按直播票和本人接口验证。WWW 分支独立完成。
- `KuaishouWebProfile.kt` 从侧栏账号区读取昵称和头像。快手号优先取账号区的标签或资料链接，其次匹配网页状态，最后在同一 WebView 内单次请求 `GET /rest/wd/user/info`。快手号短时未读到时仍会保存昵称和头像并返回。脱敏日志为 `WebView wwwLogin=true feed=false profile=true source=… nickname=true avatar=true publicId=… userInfoHttp=…`。
- `KuaishouLogin.kt` 把 WWW 资料写入私有缓存，并在同账号 WWW 会话存续时于重启后读取。退出清 Cookie 和资料缓存。`AccountAvatarLoader.kt` 使用 WWW Referer 和现有桌面 UA，保留圆形占位及失败时的主机和 HTTP 状态日志。
- JDK 17 执行 `.\gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble :app:testDebugUnitTest :player:testDebugUnitTest`，输出 `BUILD SUCCESSFUL in 26s`，应用 47 项、播放器 7 项单测通过。Chrome 隔离测试拦截全部网页请求，用四组样本验证本人 DOM、未登录页面、初始状态和单次同源回退。APK 为 `versionCode=29`、仅 `arm64-v8a`，签名与两个交付路径的 SHA-256 核验通过。[构建日志](../../03-test/logs/codex-0.1.28-web-profile-build.txt) · [DOM 测试](../../03-test/logs/codex-0.1.28-web-profile-dom.txt) · [打包验证](../../03-test/logs/codex-0.1.28-web-profile-verification.txt) · [APK](../../02-apks/KuaishouTV-earthpanda_v0.1.28-debug.apk)
- **设备验收**。实机一轮扫码后确认 10 秒内返回「我的」，核对头像、昵称和快手号，重启确认保留，退出后确认回到「扫码登录」。本轮无新设备截图或 logcat，同源接口状态及实机页面结构待验收。[0.1.27 现场截图](../../03-test/verify-codex/0.1.27_weblogin.png)
- **独立性声明**。设备内 WebView 建立会话与读取资料，资料保存在 App 私有存储。安装后仅需联网。

## 0.1.29 修正 WWW 账号昵称、快手号与头像

- `KuaishouWebProfile.kt` 优先取侧栏头像最近的文本，过滤「更多」「发现」「设置」等菜单项。优先从账号区及其相邻的本人 `/profile/…` 链接取快手号，再查匹配的 `__INITIAL_STATE__` 或 `__NUXT__`。移除已返回 404 的 `/rest/wd/user/info`，最后只尝试一次同源 `/rest/wd/user/profile`。该候选仅用模拟响应验证。`KuaishouLogin.kt` 读取缓存时拒绝旧版本误存的菜单标签。`WebLoginActivity.kt` 记录 `publicId=` 和 `userProfileHttp=`。
- `KuaishouPublicProfile.kt` 与网页脚本将裸 CDN 域名、协议相对 URL 和页面相对路径归一化为 HTTPS。`AccountAvatarLoader.kt` 用 WWW Referer 和现有桌面 UA 下载，再由 Glide 解码和裁剪。成功记录 `avatar url=https://… http=200`，失败保留占位并分别记录收到的 HTTP 状态与异常类型。未收到响应时记录 `http=unavailable`。日志省略 URL 的查询参数和片段。
- JDK 17 执行 `.\gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble :app:testDebugUnitTest :player:testDebugUnitTest`，输出 `BUILD SUCCESSFUL in 2m 1s`，应用 48 项、播放器 7 项通过。隔离浏览器四组样本通过，覆盖「更多」误命中、相邻资料链接、访客、Nuxt 状态和模拟接口回退。APK `versionCode=30`、仅含 `arm64-v8a`，签名与两份交付文件的哈希通过。[构建日志](../../03-test/logs/codex-0.1.29-profile-build.txt) · [浏览器样本](../../03-test/logs/codex-0.1.29-profile-dom.txt) · [打包校验](../../03-test/logs/codex-0.1.29-profile-verification.txt) · [APK](../../02-apks/KuaishouTV-earthpanda_v0.1.29-debug.apk)
- **设备验收**。从「我的 → 扫码登录」确认昵称、快手号和真实头像，核对 `publicId=true`、头像 HTTP 200，重启确认缓存，退出回扫码入口。本轮仅离线验证，实际页面与 CDN 结果待盒子验收。
- **独立性声明**。账号资料和头像由设备联网读取，资料缓存在 App 私有区，无需 PC 或外部会话文件。

## 0.1.30 移除推荐页底栏并稳定网页资料回读

- `activity_lantern.xml` 与 `LanternActivity.kt` 删除底部刷新按钮、常驻状态栏和对应焦点逻辑。列表占满可用高度，R8 到底后静默停页。MENU 和长按 OK 仍刷新，成功用短提示反馈。加载更多和失败时在列表上叠加提示，已有内容时仍可按 OK 重试。
- `KuaishouWebProfile.kt` 从侧栏底部本人 `/profile/…` 链接读取快手号，支持链接与头像处于不同容器。`WebLoginActivity.kt` 用 `WebProfileCapture` 保留第一次有效昵称和头像，后续结果只补缺失的快手号，空结果不能清除已读资料。登录态持久化按用户要求暂缓。
- JDK 17 执行 `.\gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble :app:testDebugUnitTest :player:testDebugUnitTest`，输出 `BUILD SUCCESSFUL in 44s`。应用 49 项、播放器 7 项单测及 5 项隔离浏览器样本通过。APK 版本码 31，仅含 `arm64-v8a`，签名和两份交付文件的 SHA-256 校验通过。底部布局、遥控刷新及扫码后本人资料仍待上机验收。[构建日志](../../03-test/logs/codex-0.1.30-reco-profile-build.txt) · [浏览器样本](../../03-test/logs/codex-0.1.30-profile-dom.txt) · [打包校验](../../03-test/logs/codex-0.1.30-reco-profile-verification.txt) · [APK](../../02-apks/KuaishouTV-earthpanda_v0.1.30-debug.apk)
- **独立性声明**。刷新与网页资料读取都在设备内执行，安装后仅需联网。

## 0.1.31 点播控件、关注导航与扫码过渡

| 项目 | 文件与关键改动 | 离线核验 |
| --- | --- | --- |
| U1 点播弹幕 | `TvPlayerActivity.kt`、`activity_tv_player.xml` 删除点播弹幕按钮、字幕层和播放进度监听中的弹幕渲染。直播叠加层、在线人数、开关和设置沿用直播逻辑。 | 从 APK 检查资源，点播弹幕控件已移除，直播叠加层和设置入口仍在。 |
| U2 关注导航 | `LanternActivity.kt`、`LocalFollowPanel.kt`、`activity_lantern.xml` 把本地关注嵌入首页。`selectFollow()` 在聚焦或触摸点击时立即显示当前列表或空态。下键进入列表，OK 打开直播或最近可播放作品，打不开时提示。播放返回时聚焦顶部「关注」，下键可回到原条目。清理原独立关注页的 Manifest 声明。 | APK 含内嵌关注列表，原独立页面入口已移除。遥控与真实播放待上机。 |
| U3 关注空态 | `LocalFollowPanel.kt` 改为「还没有关注，去推荐页或直播间点关注」。 | 源码扫描没有发现「长按视频」引导。 |
| U4 扫码过渡 | `LoginActivity.kt` 在手机确认并完成回调后隐藏二维码，显示「扫码成功，正在加载…」。自动 WWW 回退在加载网页前即显示全屏不透明原生遮罩，保留网页尺寸供本人资料解析。手动网页登录检测到本人资料后也进入同一遮罩。原生换票阶段 30 秒超时进入回退，自动网页资料加载阶段 20 秒超时回扫码页，提示并保留重试入口。 | 离线构建通过。网页无闪现、超时提示和「我的」实际资料待扫码验收。 |

- JDK 17 执行 `.\gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble :app:testDebugUnitTest :player:testDebugUnitTest`，输出 `BUILD SUCCESSFUL in 1m 4s`，应用 49 项、播放器 7 项通过。APK 版本码 32、仅含 `arm64-v8a`，签名与两份交付文件的 SHA-256 校验通过。[构建日志](../../03-test/logs/codex-0.1.31-ux-build.txt) · [打包校验](../../03-test/logs/codex-0.1.31-ux-verification.txt) · [APK](../../02-apks/KuaishouTV-earthpanda_v0.1.31-debug.apk)
- **独立性声明**。关注来自 App 私有存储，扫码和资料读取在设备上完成。播放器媒体代理在 App 进程内自闭环，无需 PC。

## 0.1.32 直播移除倍速

- `activity_tv_player.xml` 删除直播倍速按钮，`TvPlayerActivity.kt` 删除相应面板与遥控焦点项，并为点播倍速入口增加直播场景检查。切换播放类型时关闭旧面板。直播沿用播放器的正常速率，若复用的播放器报告其他速率，则设回 1.0x。点播仍读取和保存自己的倍速设置。
- 检查确认直播进度条已隐藏，左右键由直播换台与选项导航处理。保留画面比例，用户仍可在原比例与裁切铺满之间选择。
- JDK 17 执行 `.\gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble :app:testDebugUnitTest :player:testDebugUnitTest`，输出 `BUILD SUCCESSFUL in 50s`。应用 49 项、播放器 7 项单测通过。APK 版本码 33，仅含 `arm64-v8a`，签名和两份产物哈希一致。打包检查确认直播倍速资源已移除，点播播放设置、进度条和直播比例资源均存在。遥控连按与实际播放速率待设备验收。[构建日志](../../03-test/logs/codex-0.1.32-live-speed-build.txt) · [打包验证](../../03-test/logs/codex-0.1.32-live-speed-verification.txt) · [APK](../../02-apks/KuaishouTV-earthpanda_v0.1.32-debug.apk)
- **独立性声明**。播放控件和速率由设备内播放器管理。媒体代理在 App 进程内自闭环，无需 PC。

## 0.1.33 完整直播分类与弹幕队列

- `LanternActivity.kt` 移除分类条的数量上限，按 `home/category` 返回的分类生成全部 chip，并保留「热门」、横向滚动、焦点循环与按 ID 加载。日志 `live categories total=… rendered=…` 统计接口分类，额外的「热门」单独显示。现有接口记录为一次返回分组，无分页参数。`KuaishouLive.kt` 对非游戏分类首批使用 `page=1`，后续沿用服务端 cursor。服务器无在播房间时显示现有空态。
- `KuaishouLiveFeed.kt` 保留首批和增量中的全部非空评论。有 ID 按 ID 去重，缺 ID 沿用原有回退键。下一次请求按响应周期调度，计入当前请求耗时。`LiveDanmakuOverlay.kt` 按顺序排队，移除超过 64 条就淘汰的逻辑，按显示空间排出至少八条轨道。保留用户配置的屏蔽词。高峰时加快滚动以消化积压。`TvPlayerActivity.kt` 在每个批次实际绘制后记录 `danmaku poll room=… feeds=… comments=… shown=… cursor=…`，附唯一评论数和在线人数。
- JDK 17 执行 `.\gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble :app:testDebugUnitTest :player:testDebugUnitTest`，输出 `BUILD SUCCESSFUL in 1m`。应用 51 项、播放器 7 项单测通过，新增 24 个分类和两批同用户同文字异 ID 的样本。APK 版本码 34，仅含 `arm64-v8a`，签名通过，版本包和覆盖路径哈希一致。各分类真实房间与弹幕上屏统计由用户验收。[构建日志](../../03-test/logs/codex-0.1.33-live-build.txt) · [打包验证](../../03-test/logs/codex-0.1.33-live-verification.txt) · [APK](../../02-apks/KuaishouTV-earthpanda_v0.1.33-debug.apk)
- **独立性声明**。分类、房间和评论由设备向快手获取，弹幕在设备上绘制。播放器媒体代理在 App 进程内自闭环，无需 PC。

## 0.1.34 直播分类条跟随焦点

- `LanternActivity.kt` 的 `scheduleLiveCategoryScroll()` 在每帧绘制前读取最新焦点，按 chip 位置计算居中偏移并约束在滚动端点。无分类焦点时定位到记忆的选中项。通过父容器立即请求显示目标矩形，避免旧动画覆盖新位置。长按左右到端点时停住，单次按键沿用分类循环。
- `lantern_live_category_background.xml` 为选中项增加描边。焦点仍用亮底区分。日志 `KuaishouLive: live categories focus=… index=… scrolled=true|false` 中的 `scrolled` 依据实际横向偏移变化。
- JDK 17 执行 `.\gradlew.bat --no-daemon --offline :app:assembleDebug :player:assemble :app:testDebugUnitTest :player:testDebugUnitTest`，输出 `BUILD SUCCESSFUL in 1m 22s`。应用 53 项、播放器 7 项单测通过，新增居中、两端截取与无需滚动用例。APK 版本码 35，仅含 `arm64-v8a`，选中描边资源、签名和两份交付文件的哈希通过校验。设备遥控连按与重进定位待用户验收。[构建日志](../../03-test/logs/codex-0.1.34-category-focus-build.txt) · [打包验证](../../03-test/logs/codex-0.1.34-category-focus-verification.txt) · [APK](../../02-apks/KuaishouTV-earthpanda_v0.1.34-debug.apk)
- **独立性声明**。分类焦点、滚动和选中记忆在设备内处理，无需 PC 或外部文件。
