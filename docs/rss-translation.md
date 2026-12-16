# Reader Android 0.9.2 · RSS 双语阅读

## 使用方法

进入「设置 → 阅读偏好 → RSS 翻译服务」，点选服务并填写参数。测试连接会向该服务发送一次短文本 Hello，可能计费。保存后该项成为默认服务，也可以切换、编辑或删除。删除当前默认服务后请重新选择。配置保存在本设备，切换 Reader 账号时仍使用设备的默认服务。

| 服务 | 参数 | 说明 |
| --- | --- | --- |
| [Google Cloud Translation Basic v2](https://cloud.google.com/translate/docs/reference/rest/v2/translate) | API Key、目标语言 | 默认 `zh-CN`，启用 Cloud Translation API。请求为纯文本数组，省略源语言 |
| [Azure Translator v3](https://learn.microsoft.com/en-us/azure/ai-services/translator/text-translation/reference/v3/translate) | Subscription Key、Region、Endpoint、目标语言 | 默认全球翻译地址，目标语言 `zh-Hans`。按资源要求填区域，使用自定义 Endpoint 时填至 translate 路径，不带查询参数 |
| [DeepSeek](https://api-docs.deepseek.com/quick_start/pricing) | API Key、Base URL、Model | 默认 `https://api.deepseek.com` 和 `deepseek-flash`。支持更换模型 |
| OpenAI Compatible | 服务名称、Base URL、API Key、Model、API Path | 每次点加号可新增一项。示例 `https://api.example.org/v1` 与 `/chat/completions`。按供应商要求填写版本路径 |

打开 RSS 文章后点右上角「翻译」。标题和正文成功返回后一起显示，失败可重试。阅读器只能翻译已经取得的正文或摘要，不会因翻译访问原站。译文在退出或重建阅读页面后清除。再次翻译会重新请求，可能再次计费。请只使用可信的 HTTPS 服务。服务商可能按各自条款处理收到的文章文字。

## 接入审查

- 项目使用 Kotlin 2.1.21、Compose Material 3、OkHttp 4.12、Jsoup 1.18.1。图书的 ReaderStore 使用 Room 2.7.2，RSS 本机记录使用 LocalLibrary 的 SQLiteOpenHelper。
- RssApi.kt 定义 RssEntry、RssArticle 和 RssBody。RssController.open 打开文章，RssApi.detail 读取本机 LocalRss.open 或现有远端正文。原有抓取、解析、同步、已读和收藏流程保持独立。
- RssScreen.kt 的 articleBlocks 用 Jsoup 拆分 HTML，用空行拆分纯文本。RssReading 用 LazyColumn、AnnotatedString 和 Coil 渲染。译文使用独立 Text，原链接、图片和分享仍使用原文。表格按原生阅读器的行顺序展示，单元格间增加分隔符，不复刻网页 CSS 或合并单元格。
- ArticleTranslation.kt 按标题及段落索引生成片段，分离可识别的 URL、邮箱、代码和公式。每批最多 32 条、4000 个 UTF-16 单元，超长段落优先在标点或空格处切分。聊天模型只接收系统翻译说明与编号文本，拒绝缺项、重复编号和空译文。原文中的自然语言数学表达式无法保证全部识别。
- TranslationProviders.kt 使用独立 OkHttp 客户端，不带 Reader Cookie，不跟随重定向。页面退出时取消请求。TranslationSettings.kt 用 Android Keystore 的 AES-GCM 密钥加密配置，写入 noBackupFilesDir。LibraryPages.kt 只增加设置入口。没有翻译数据库、缓存、后台任务或同步字段。

## 修改文件

新增 ArticleTranslation.kt、TranslationProviders.kt、TranslationSettings.kt、TranslationTest.kt 和本文。修改 RssScreen.kt、LibraryPages.kt、RssReadingTest.kt、app/build.gradle.kts、.github/workflows/android-apk.yml 和 README.md。

## 验证结果

- 0.9.2 debug，versionCode 17。Gradle 编译应用及测试 APK、lintDebug、签名校验通过。
- 首轮模拟器测试 28 项通过，独立 Docker 登录及同步联调 1 项通过。调整标题层级、列表标记及响应校验后，最终包复测 TranslationTest 和 RssReadingTest 共 7 项通过。
- 用 OkHttp 拦截器核对四种请求与响应、地址拼接、乱序映射、错误状态和长文分批。用模拟器的 Android Keystore 检查配置加密、重读、切换、编辑与删除。用 UI Automator 验证 429 后原文保留、重试翻译、退出再打开及重新翻译。
- 未使用付费服务密钥发起真实翻译。供应商可达性、模型翻译质量、具体额度与真机表现仍需用实际配置验证。
