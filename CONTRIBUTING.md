# 开发与测试

## 代码入口

Kotlin 源码位于 [app/src/main/java/local/s20/smsdispatch](app/src/main/java/local/s20/smsdispatch)。命名空间沿用早期原型，正式版应用 ID 为 `app.castorice.smsgateway`。

| 要修改的行为 | 从这里开始 |
| --- | --- |
| 侧栏、返回、主题和窗口适配 | `GatewayScreen.kt`、`GatewayDesign.kt` 和各个 `*Page.kt` |
| 绑定、权限和模板 | `GatewayViewModel.kt`、`ProfileStore.kt`、`GatewayOptions.kt`、`TemplateEditor.kt` |
| 收信、排队和 Telegram 转发 | `IncomingSmsReceiver.kt`、`Inbox.kt`、`BotApi.kt` |
| 指令校验、发送和回执 | `SenderService.kt`、`SmsCommand.kt`、`SmsDispatch.kt`、`Journal.kt` |
| 敏感短信、本机白名单、条数和预算 | `Protection.kt`、`ProtectionPanel.kt`、`QueuePanel.kt` |
| Telegram 回执语言、状态与心跳 | `Monitoring.kt`、`MonitoringPanel.kt` 和两套 `protection.xml` |
| 启停、恢复和运行记录 | `GatewayApp.kt`、`GatewayHistory.kt`、`HistoryPage.kt` |

## 验证修改

安装 JDK 17、Android SDK Platform 36、Build Tools 35.0.0 和 Platform Tools，设置 `ANDROID_HOME` 或本机的 `local.properties`。首次构建及 Robolectric 测试需要联网。Windows PowerShell 将下方的 `./gradlew` 换成 `.\gradlew.bat`。

```shell
./gradlew :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

默认兼容性测试模拟 Android 6 和 9。另装 JDK 21 后，可在 JDK 17 启动的 Gradle 中选择 Android 16 测试。

```shell
./gradlew :app:testDebugUnitTest -PtestAndroid16
```

连接测试设备或启动模拟器后，运行仪器测试。使用空白调试包，套件包含模拟 Telegram 请求、合成短信、队列与界面测试。无需填写真实令牌或授权真实发信。

```shell
./gradlew :app:connectedDebugAndroidTest
```

调试包使用 `.debug` 后缀，与正式版数据隔离。`-PlegacyInstall=true` 仅供维护者使用原型的证书验证旧部署迁移，常规开发及公开发行均使用默认应用 ID。

v1.2 的本地测试包含合成短信、模拟 Android 进程重建、旧队列迁移、数据库并发与限额、回执语言以及窄屏大字体 Compose 界面。不要求连接设备。正式包必须保持 `RETAIN_ACTIVE_FORWARDING=false`。构建前后都要核对所选应用 ID、版本和签名，禁止将私有升级配置混入公开制品。

## 界面与文案

- 让用户先看到当前状态和下一步操作。含义明确的开关只留名称，有前置条件时就近说明如何解锁。
- 涉及费用、隐私、清空队列或重复发送风险时，在决定前说清影响。步骤、原理和少见故障放入帮助页，避免在各页重复。
- 用中英文、窄屏和大字号检查布局。检验按钮能否点到、错误能否改正、返回与旋转能否保留操作。预览只用模拟数据。

## 提交前

- 将同一项行为、回归测试和对应说明放在一起。界面文案同步维护默认资源和 `values-zh`。
- 关注暂停、换绑、断网、进程重启和迟到回调。结果不明时不得自动重发短信。排队内容不得转给新绑定。
- 只提交合成示例，检查截图、日志、文件名和提交邮箱。建议使用 [GitHub 隐私邮箱](https://docs.github.com/en/account-and-profile/how-tos/email-preferences/setting-your-commit-email-address)。不要上传个人配置、签名文件、原始日志或设备导出。
- 提交 PR 时说明改动范围、实际测试过的 Android 版本和仍需验证的情况。发布前执行[发布检查](docs/releasing.md)。敏感问题使用[私密报告](SECURITY.md)。
