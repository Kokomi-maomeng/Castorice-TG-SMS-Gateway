# Castorice-TG SMS Gateway

用一台支持 SMS 的 Android 手机，在自己的 Telegram 机器人私聊里收发短信。手机负责收发与转发，无需电脑常驻。支持 Android 6.0 及以上，按窗口宽度、折叠区域和系统字体调整布局。

**v1.1 正式版** · [下载 Android 安装包](https://github.com/Kokomi-maomeng/Castorice-TG-SMS-Gateway/releases/download/v1.1/Castorice-TG-SMS-Gateway-v1.1.apk) · [SHA‑256 校验文件](https://github.com/Kokomi-maomeng/Castorice-TG-SMS-Gateway/releases/download/v1.1/Castorice-TG-SMS-Gateway-v1.1.apk.sha256) · [更新说明](https://github.com/Kokomi-maomeng/Castorice-TG-SMS-Gateway/releases/tag/v1.1)

已安装 v1.0 正式版的用户可以直接覆盖安装，保留原有绑定和发信设置。升级后收信默认关闭。如需转发新短信，请在「收信」确认目标机器人和 SIM 卡，再授权开启。

## 第一次使用

1. 在 Telegram 打开认证的 **@BotFather**，发送 `/newbot` 创建专用机器人，保存 Token。在新机器人的私聊点「开始」。
2. 打开「设置 → 绑定机器人」，粘贴 Token。把应用显示的 `/bind` 短码发到该私聊，5 分钟内验证保存。也可以输入本人数字用户 ID。用于发信的机器人需独占轮询，不能同时启用 Webhook。
3. 在「收信」选择所有 SIM 或指定一张卡，检查模板并授权开启。默认使用主机器人，也可单独绑定收信机器人。用普通测试短信确认转发后，停掉原来的 Automate 流程以免重复。
4. 在「发信」选卡并授权开启。也可以先运行只读连接检查，它不会确认待处理更新或发短信。发送时按下方示例替换占位字样，保留标签和换行。
5. 在「设置」检查通知、后台活动、自启动与电池限制。主页显示当前连接、收发通道和绑定。「运行记录」可按异常、收信、发信或服务筛选。「帮助」内有分步说明。

在「收信」或「发信」点模板旁的「编辑」。点击字段可插入光标所在位置，预览使用示例数据。收信的「使用详细格式」会插入发送时间、订阅 ID 和分段号。需要兼容原有转发流程时，可在标题前加设备名。`{SIM}` 显示卡槽标签，`{订阅ID}` 显示系统订阅号，`{分段}` 按每 1500 个字符从 1 开始计数。修改转发模板仅影响之后收到的短信。

```text
【号码】填入手机号【/号码】
【正文】
填入短信内容
【/正文】
```

「发信」中另可启用 `/sms 手机号 短信内容`。只处理启用后发出、10 分钟内的本人私聊指令。支持大陆手机号及其 +86 写法，不接受群消息、转发和编辑。套用正文模板后仍限系统判定的一段 SMS，可能产生运营商费用。选定的卡不可用时不会自动改用其他卡。修改发信正文模板或短指令开关前，请先暂停发信。

## 如何理解回执

- 系统确认提交后回复发送成功。对方是否收到需另行确认。移动网络无服务、飞行模式、权限限制、SIM 不可用、系统取消和网络拒绝会提示排查步骤。仅凭通用失败码无法判断是否欠费。
- 某些手机首次或后台发信会再次询问。约 15 秒未收到结果时网关提醒查看手机，约 90 秒仍无结果时提示未知。网络或休眠可能延迟回执。若 Android 随后补报结果，网关会更新回执。
- 提交前先持久化机器人、用户和指令对应的去重记录。同一条指令最多提交一次，失败和结果不明时不自动重发。暂停不会撤销已交给 Android 的请求。再次操作前先核实手机上的发送记录。 [Android SmsManager](https://developer.android.com/reference/android/telephony/SmsManager)

## 收信、权限与隐私

- 仅处理 Android 交给本应用的新 SMS，不读取历史短信、MMS 或 RCS。接收权限与发送权限按需申请，系统可能归在同一组。「电话」权限用于列出订阅和卡槽。拒绝时仍可接收所有卡及使用系统默认短信卡。指定卡时跳过无法识别所属卡的来信。 [短信广播](https://developer.android.com/reference/android/provider/Telephony.Sms.Intents) · [订阅与卡槽](https://developer.android.com/reference/android/telephony/SubscriptionManager)
- 转发会把模板里的短信内容交给 [Telegram Bot API](https://core.telegram.org/bots/api#sendmessage)。机器人私聊由云端处理，没有端到端加密。只使用本人控制的机器人和私聊，保护好令牌。转发使用纯文本并禁用链接预览。
- 令牌及待转发内容由 Android Keystore 密钥加密。最多排队 200 条，待转发消息超过 24 小时后在下次清理时删除。已确认的正文立即从队列移除，保留短期去重摘要。网络中断导致 Telegram 的确认丢失时，重试可能产生重复转发。关闭收信会清空队列，更换绑定不会把旧内容发给新私聊。
- 运行记录只保留最近 60 条固定状态和时间。发信去重库保留指令 ID、时间及状态。系统短信应用仍可能保存已发内容。部分安装来源、系统或厂商会限制短信权限及敏感短信广播，例如 [Android 17 的短信保护](https://developer.android.com/about/versions/17/behavior-changes-all)。

## 后台运行

收信使用系统短信广播和持久化任务。发信使用前台服务长轮询。网络切换、系统回收、解锁后的开机广播、升级和回到前台都可触发检查。默认在插电充电或满电接电时，对每次发信轮询短时保持 CPU 唤醒，单次最长 45 秒，可在设置关闭。拔电后只在连接首轮短时唤醒。 [唤醒锁指南](https://developer.android.com/develop/background-work/background-tasks/awake/wakelock/best-practices)

自动恢复开启时，WorkManager 使用 15 分钟周期补偿检查。插电监听开启且正在充电时，熄屏后另设约两分钟的停顿检查，成功轮询会推迟检查。实际调度由 Android 决定。强行停止后请重新打开应用，主动停止或手动暂停后按主页提示重新启用。系统休眠、厂商后台限制、权限撤销或未解锁可能延迟甚至阻止收发。 [后台启动限制](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start) · [周期任务](https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started/define-work) · [用户停止操作](https://developer.android.com/develop/background-work/services/fgs/handle-user-stopping)

## 构建与验证

使用 JDK 17、Android SDK Platform 36、Build Tools 35.0.0 和 Platform Tools。首次运行兼容性测试需联网下载模拟系统依赖。默认模拟 Android 6 和 9，如已安装 JDK 21，可另行运行 `./gradlew :app:testDebugUnitTest -PtestAndroid16` 模拟 Android 16。

```shell
./gradlew :app:assembleRelease :app:lintRelease :app:testDebugUnitTest
./gradlew :app:connectedDebugAndroidTest
```

Windows PowerShell 使用 `.\gradlew.bat`。未签名 APK 位于 `app/build/outputs/apk/release/`。兼容性测试和真机仪器测试使用隔离数据、模拟请求和合成短信。应用内「本地自检」不会提交真实短信。

发行包 ID 为 `app.castorice.smsgateway`。维护者用 `-PlegacyInstall=true` 构建原型的同签名升级包时，沿用 `local.s20.smsdispatch` 以保留绑定、SIM、暂停状态和去重记录。新收信功能默认关闭。 [签名与更新](https://developer.android.com/studio/publish/app-signing) · [发布流程](docs/releasing.md)

## 许可证

源码采用 [Apache License 2.0](LICENSE)。
