# 朝生暮死 · Reader Android

Reader 0.2.0 使用原生 Kotlin 和 Compose 界面。使用现有 Reader 邮箱账号登录，书架会缓存到本机，已下载或导入的 EPUB 可离线阅读。

## 安装与使用

适用 Android 8.0 及以上。把 `Reader-0.2.0-debug.apk` 传到手机后，用系统文件管理器安装。覆盖旧试装版需要两个 APK 的签名一致。

1. 连接网络并登录 Reader 邮箱账户。
2. 在「我的书架」打开一本书，点「查找云端 EPUB」和「下载」。也可以点书架右上角的「＋」选择本地 EPUB。
3. 到「只看已下载」打开书籍。阅读器支持滑动翻页，以及目录、进度和排版。重开应用后可以从「继续阅读」恢复。
4. 导入的 EPUB 可在详情中手动点「上传到 Reader」。个人文件和书架缓存按账户区分，退出登录会锁定之前的缓存。

阅读位置目前显示为「仅本机」。Readium 记录本地位置。网页 CFI 与 Android 位置的段落级往返是开启跨端写入的验收条件。订阅和笔记是后续范围。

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

测试使用生成的中文 EPUB 和隔离账户，检查分页接口的请求格式、会话凭证隔离、文件完整性、目录、离线翻页、重开续读与切换账户。
