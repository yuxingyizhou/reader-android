# 朝生暮死 · Reader Android

Reader 0.7.0 使用原生 Kotlin 和 Compose 界面。首页按最近阅读时间排列有进度且未读完的图书，可横滑切换和续读。书架包含图书和 RSS 收藏，图书内可以查看离线下载。

## 连接自托管 Reader

此仓库的 main 面向自托管 Reader。原 Cloudflare 客户端保留在 cf 分支。新版需要服务端提供 GET /api/instance，返回 product=reader、apiVersion=1、auth=email-password-cookie、规范 origin、稳定的 instanceId、transport、warning、setupRequired 和 registrationEnabled。旧站没有发现接口时请继续用 cf 版。安装新版不会自动迁移旧站的本机缓存或待同步进度，升级前请先在旧版完成同步并保留本地原文件。

- 首次填写 HTTPS 域名，或局域网地址如 http://192.168.1.20:17840。裸域名默认 HTTPS，数字 IPv4 加端口按 HTTP 提示确认。地址必须与服务器 APP_ORIGIN 一致。手机上的 localhost 指向手机自身。
- 公网推荐 HTTPS。公网数字 IP 使用 HTTP 需要站长显式设置 READER_ALLOW_PUBLIC_HTTP=1，客户端还需勾选明文风险提示。HTTP 下密码、会话和阅读内容可能被读取或篡改。不要在不可信网络使用。
- 在设置退出登录后，选择切换服务器。账户目录按站点地址、实例 ID 和用户 ID 隔离。切回原站需重新登录。管理员允许注册时才显示注册按钮。
- 设置可更改应用主题、单页讲义宽度、默认缩放和播放倍速。阅读中调整排版可预览，点完成保存，取消恢复原设置。专栏进度在登录、联网和回到前台时尝试同步，冲突按讲义和音频分别处理。

## 安装与使用

适用 Android 8.0 及以上。把 `Reader-0.7.0-debug.apk` 传到手机后，用系统文件管理器安装。覆盖旧试装版需要两个 APK 的签名一致。

1. 输入服务器地址，点「测试并连接」，使用该站的邮箱账户登录。
2. 在「我的书架」打开一本书，选择云端 EPUB 后点「在线阅读」。App 打开时会临时获取并校验 EPUB，退出阅读后清理临时文件。需要断网阅读时点「下载到本机」，也可以点书架右上角的「＋」导入 EPUB。
3. 到「书架」→「图书」→「离线下载」打开缓存的书籍。阅读页轻点正文中央可切换工具栏，点击两侧、横滑或用按钮可仿真翻页，排版设置可关闭翻页效果。重开应用后可以从首页「继续阅读」恢复。
4. 导入的 EPUB 可在详情中手动点「上传到 Reader」。个人文件和书架缓存按账户区分，退出登录会锁定之前的缓存。

在线和离线 EPUB 均保留本机阅读位置。网页 CFI 与 Android 位置的段落级往返是开启跨端写入的验收条件。

## 订阅

底栏进入「订阅」，可切换全部、未读和收藏，也可按订阅源筛选。阅读页底部可收藏、调排版、分享和打开原文。正文来自订阅源，有些来源只提供摘要。

点右上角「＋」可添加单个 RSS 或 Atom 地址，也可选择 OPML 文件。导入预览会显示可导入的条目及重复和无效数量。可选择是否保留原分组，确认后由 Reader 合并到当前账户。

## 专栏

在底栏点「专栏」打开当前账户已有的专栏。用章节编号或标题搜索目录。点击章节打开讲义或音频页，点击目录右侧的播放按钮可直接听。本机的「继续读听」记住最后打开的一讲，PDF 页码、音频秒数和完成状态与网页端同步。

讲义按宽度连续滚动。轻点正文可收起或唤回工具栏，超长页的宽度切换使用工具栏图标。PDF 页码和页内位置分别记住。加载超时后可在原处重试，本机与云端的位置差异通过「核对进度」查看。

音频支持锁屏播放、系统媒体控制和接续下一讲。点迷你播放器的标题可打开时间轴，离开专栏阅读页也可调整可定位音频的进度。点击播放器的关闭按钮、播完整个队列或从最近任务划掉 Reader 时，播放器会结束系统媒体会话。

网页配置一次 OpenList 目录后，网页和 Android 的专栏刷新共用同一索引。站点启用 Android 直连后，在章节内配置本机 OpenList 只读账号，再打开或下载讲义与音频。下载文件可离线打开，同步冲突时可选择使用本机或云端的位置。

## 构建

安装 JDK 17、Android SDK 平台 36 和 Build Tools 35.0.0。在 shell 设置 `JAVA_HOME` 和 `ANDROID_HOME`，或使用 Android Studio。

```powershell
.\gradlew.bat assembleDebug assembleDebugAndroidTest
.\gradlew.bat lintDebug
```

调试 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`，包名为 `top.yuxingyizhou.reader.debug`。GitHub Actions 的 **Reader Android APK** 工作流可生成签名 APK 并运行离线验收。

## 模拟器验收

使用独立的 Android 35 模拟器，安装应用 APK 和 `app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk`。打开飞行模式并关闭 Wi-Fi 后，运行：

```text
adb shell am instrument -w top.yuxingyizhou.reader.debug.test/androidx.test.runner.AndroidJUnitRunner
```

测试使用生成的 EPUB、PDF 和音频、42 个模拟订阅源以及隔离账户，覆盖书架与下载、续读、设置、仿真翻页、临时文件清理、RSS 收藏与 OPML、专栏搜索和独立进度。
