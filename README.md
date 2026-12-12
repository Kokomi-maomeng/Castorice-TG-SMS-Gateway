# Castorice-TG SMS Gateway

Castorice-TG SMS Gateway 在 Telegram 机器人私聊中接收指令，通过 Android 手机的 SIM 卡发短信。应用支持 Android 12 及以上版本，使用 Kotlin、Jetpack Compose 和 Material 3。

## 安装与使用

签名 APK 和 SHA‑256 校验文件在 [GitHub Releases](https://github.com/Kokomi-maomeng/Castorice-TG-SMS-Gateway/releases/latest)。

1. 安装签名 APK。在 Telegram 中打开专用机器人的私聊并点击「开始」，准备机器人的令牌和本人的数字用户 ID。已有 Webhook 或轮询客户端需要先解除占用。
2. 在应用中验证并保存绑定。可以先选择「只检查连接」。此模式检查 Telegram 轮询并保留待处理更新。
3. 在 Android 系统设置中选择默认短信 SIM。在应用中确认开启短信发送并授权。启用时会记住当时选择的 SIM。
4. 从已绑定的私聊发送下列格式的指令。将括号内的占位文字替换为一个大陆手机号和短信正文。

```text
【号码】（大陆手机号）【/号码】
【正文】
（短信正文）
【/正文】
```

只接受启用后发出且在 10 分钟内的本人私聊指令。支持大陆手机号及其 +86 写法，正文须符合手机系统对单段短信的长度判定。应用在提交短信前保存指令 ID，同一条指令最多提交一次。失败或未确认的尝试留在去重记录中。系统结果迟到时，网关会更新回执。回执「短信已提交运营商」表示系统短信接口确认提交，收件人的实际收件情况需另行核验。

部分手机会在发信时显示系统确认。看到对应网关和号码后，在手机上处理提示。暂停后，已交给 Android 的请求仍由系统处理。若提示还在且想停止该请求，可在系统弹窗点「取消」。

应用使用 Android Keystore 加密机器人令牌，通过 HTTPS 访问 Telegram 官方 Bot API。应用的去重库保留消息 ID、提交状态和时间。Android 可在系统短信中保留已发送的号码和正文。可在应用或前台通知中暂停，之后打开应用或重启手机仍保持暂停。 [Android SmsManager](https://developer.android.com/reference/android/telephony/SmsManager)

## 后台监听

- 开启后，应用在前台服务中轮询 Telegram，并显示最近成功轮询和连接错误。服务启动或网络恢复时为首轮请求短时保持 CPU 唤醒，其余请求按网络状态和退避间隔运行。 [Android Wake lock 指南](https://developer.android.com/develop/background-work/background-tasks/awake/wakelock/best-practices)
- 监听启用时，系统可以重启被回收的服务。手机重启并首次解锁后、应用覆盖更新后，系统广播可重新启动监听。WorkManager 以 15 分钟为最短周期补偿检查，在监听缺失或轮询停滞时尝试恢复。实际执行时间由 Android 决定。后台启动受限时可打开应用恢复，电池优化设置会影响后台恢复。 [Android 前台服务](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start) · [WorkManager 周期任务](https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started/define-work)
- 在系统设置强行停止后，需要重新打开应用。Android 记录到用户主动停止前台应用时，按应用界面提示重新启用。 [Android 前台任务停止行为](https://developer.android.com/develop/background-work/services/fgs/handle-user-stopping)

## 构建与自检

使用 JDK 17、Android SDK Platform 36、Build Tools 35.0.0 和 Platform Tools。通过 Android Studio 的 SDK Manager 安装组件并配置本机 SDK 路径。

```shell
./gradlew :app:assembleRelease :app:lintRelease
./gradlew :app:connectedDebugAndroidTest
```

Windows PowerShell 使用 `.\gradlew.bat` 执行同样的任务。Gradle 在 `app/build/outputs/apk/release/` 生成未签名 APK。连接 Android 设备可运行仪器测试。应用内的「运行本地自检」使用模拟提交和独立 SQLite 库，可验证格式、单段限制、去重和回执状态。

发行包使用独立应用 ID `app.castorice.smsgateway`。原型部署可由持有既有签名的维护者用 `-PlegacyInstall=true` 构建 `local.s20.smsdispatch` 的数据保留升级包。以同一证书签名并覆盖安装可保留原型的绑定、暂停、SIM 和去重记录。 [Android APK 签名与更新](https://developer.android.com/studio/publish/app-signing)

维护者可参照 [发布流程](docs/releasing.md) 完成构建、隐私检查与下载验签。

## 许可证

源码使用 [Apache License 2.0](LICENSE)。
