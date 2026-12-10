# 朝生暮死 · Reader Android

Reader 的手机试装版。应用打开线上书架，使用现有 Reader 账号、私人书库和阅读同步。

## 安装

- 系统要求 Android 8.0 或以上，有可用的 Android System WebView。
- 把 Reader-0.1.0-debug.apk 传到手机，用系统文件管理器打开。若系统要求授权安装，按手机的安装提示完成。
- 或在已授权 USB 调试的设备上运行 adb install -r Reader-0.1.0-debug.apk。覆盖试装版需要保留原签名。

首次打开后，使用 Reader 邮箱账号登录。书架使用站内页面的 EPUB 导入，订阅管理使用 OPML 导入。Android 文件选择器只向应用提供选中的文件。原文链接交给系统处理。首版需要联网，文件导出可在浏览器使用。

## 构建

安装 JDK 17 和 Android SDK。SDK 需要 platforms;android-36 与 build-tools;35.0.0。在 shell 中设置 JAVA_HOME 与 ANDROID_HOME，或者在 Android Studio 配置 JDK 并打开本项目。

    .\gradlew.bat assembleDebug

Gradle 输出 app/build/outputs/apk/debug/app-debug.apk。试装交付文件为 artifacts/android/Reader-0.1.0-debug.apk。应用 ID 为 top.yuxingyizhou.reader.debug。

## 验收

在手机或模拟器安装并打开应用。检查书架、邮箱登录、重新打开后的会话、选取 EPUB 和 OPML、阅读全屏和续读、返回键以及打开 RSS 原文。关闭网络时应显示重试，连接恢复后重试可进入书架。
