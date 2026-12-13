# Castorice-TG SMS Gateway

用一台 Android 手机，在自己的 Telegram 机器人私聊里收发短信。手机通过 SIM 卡收发 SMS，通过网络连接 Telegram，无需电脑常驻或自建服务器。收信和发信可以单独开启。

**[下载 v1.1 正式版 APK](https://github.com/Kokomi-maomeng/Castorice-TG-SMS-Gateway/releases/download/v1.1/Castorice-TG-SMS-Gateway-v1.1.apk)** · [SHA‑256 校验文件](https://github.com/Kokomi-maomeng/Castorice-TG-SMS-Gateway/releases/download/v1.1/Castorice-TG-SMS-Gateway-v1.1.apk.sha256) · [更新说明](https://github.com/Kokomi-maomeng/Castorice-TG-SMS-Gateway/releases/tag/v1.1) · [所有版本](https://github.com/Kokomi-maomeng/Castorice-TG-SMS-Gateway/releases)

需要 Android 6.0 或更高版本、可用的短信服务和能连接 Telegram 的网络。发信目前支持中国大陆手机号及其 `+86` 写法，每条指令限一段 SMS。运营商可能收取短信费用。

> **隐私提醒**　开启收信后，选中 SIM 卡的新短信会按模板发给绑定的机器人私聊，可能包含验证码和账户通知。机器人私聊没有端到端加密。请只使用自己控制的机器人和账号，先用普通短信测试。

## 快速开始

| 主页 | 收信 | 发信 |
|:---:|:---:|:---:|
| <img src="docs/images/home.png" width="240" alt="主页显示网关连接、收发开关和绑定信息"> | <img src="docs/images/inbox.png" width="240" alt="收信页可选机器人、SIM 卡和转发模板"> | <img src="docs/images/send.png" width="240" alt="发信页可选短信卡和复制指令模板"> |

上图使用模拟绑定和示例短信。请自行创建机器人，不要向图中的示例账号发送消息。

### 1. 安装并绑定

1. 在手机上下载安装 APK。已安装 v1.0 正式版可直接覆盖升级，保留原有绑定和发信设置。新增的收信功能默认关闭。
2. 在 Telegram 打开认证的 [@BotFather](https://t.me/BotFather)，发送 `/newbot`，按提示创建专用机器人，保存 Token。打开刚创建的机器人私聊，点「开始」。
3. 在应用左上角打开侧栏，选择「设置 → 绑定机器人」，粘贴 Token。把应用显示的整行 `/bind` 短码发到刚才的机器人私聊，5 分钟内返回，点「验证并保存」。也可以填写**自己的 Telegram 数字用户 ID**，请勿填写手机号、机器人 ID 或群 ID。
4. 回到主页，核对机器人名称和私聊 ID 尾号。按需要开启下面一个或两个通道。

### 2. 开启收信

在「收信」选择所有 SIM 或指定一张卡，检查转发模板，打开「短信转发」并授权。默认沿用主机器人，也可以点「单独绑定收信机器人」。

请用另一台手机发一条普通 SMS。看到机器人私聊收到转发后，检查「运行记录 → 收信」。如果原来使用 Automate 或其他转发程序，请在确认新流程可用后暂停旧流程，避免两边同时转发。

### 3. 开启发信

在「发信」选好 SIM 卡，打开「远程发信」并授权。第一次测试时请留意手机上的系统确认弹窗。只想检查 Telegram 连接时可选「只检查连接」，它会保留待处理指令，不发短信或回执。结束检查后再启用发信。

复制下方模板，把号码、正文两处占位文字换成实际内容，保留标签和换行，发到绑定的机器人私聊。

```text
【号码】填入手机号【/号码】
【正文】
填入短信内容
【/正文】
```

也可以在「发信」开启 `/sms 手机号 短信内容` 短指令。只处理启用后收到、发送时间在最近 10 分钟内的本人私聊新指令，跳过群消息、转发和编辑。选定的卡不可用时不会换卡。发信机器人需要独占轮询，不能同时启用 Webhook。

## 遇到问题时

先看主页最近连接时间，再到「运行记录」筛选异常、收信、发信或服务。可在「设置」运行本地自检，不会发出真实短信。

| 现象 | 可以怎么做 |
| --- | --- |
| 找不到绑定短码 | 确认发给了正确的机器人，手机时间准确。关闭弹窗重新绑定。若有大量积压消息或其他程序在轮询，可用本人数字 ID。 |
| 收到 TG 指令却发不出短信 | Wi‑Fi 能联网时，SIM 仍可能没有信号。检查飞行模式、所选短信卡、运营商服务及短信权限。通用失败码不能单独证明欠费。 |
| 机器人提示等待确认或结果未知 | 约 15 秒无结果会提醒检查手机，约 90 秒仍无结果会提示未知。请先查手机发送记录，避免重复收费。Android 后续补报结果时网关会更新回执。 |
| 回执显示发送成功 | 表示 Android 已确认发送。仍需另行确认对方是否收到。每条指令最多提交一次，失败或结果未知不会自动重发。暂停不会撤销已交给系统的请求。 |
| 收不到转发 | 确认是新 SMS，核对目标机器人、选卡及接收权限。若有排队，先恢复网络并在「设置」点「检查并重连」。**关闭收信会清空待转发队列。** |
| 收到重复转发 | 检查旧转发流程和其他设备。若 Telegram 已接收消息但手机未收到确认，网络重试也可能产生重复。 |
| 熄屏后延迟或停止 | 检查通知、自启动、电池和厂商后台限制。重启后先解锁一次，强行停止后重新打开应用，按主页提示恢复已暂停的通道。 |

<details>
<summary>消息模板和双卡设置</summary>

在「收信」或「发信」点模板旁的「编辑」。点字段可插入光标位置。收信模板只影响之后收到的短信。修改发信正文模板、短指令开关或切换发信卡前，请先暂停发信。

| 模板 | 必填一次 | 可选字段 |
| --- | --- | --- |
| 收信消息 | `{正文}` | `{发件人}`、`{SIM}`、`{时间}`、`{完整时间}`、`{订阅ID}`、`{分段}` |
| 短信正文 | `{正文}` | 可添加固定文字，套用后仍限一段 SMS |
| TG 回执 | `{结果}` | `{时间}` |

「使用详细格式」会插入完整时间、订阅 ID 和分段号。`{SIM}` 显示卡槽标签，`{订阅ID}` 是系统订阅号，两者可能不同。启用 `{分段}` 后每 1500 个字符一段，从 1 开始编号。

需要指定卡时点「授权并显示 SIM 卡」。未授予电话权限时，可接收全部卡及使用系统默认短信卡。指定收信卡后，无法识别所属卡的短信会被跳过。

</details>

<details>
<summary>权限、存储与后台运行</summary>

- 按需申请接收、发送和电话权限，系统可能将短信权限归为同组。仅处理 Android 交给本应用的新 SMS，不读取历史短信、彩信或 RCS。安装来源、厂商策略和短信保护机制可能限制权限或敏感短信广播。[短信广播](https://developer.android.com/reference/android/provider/Telephony.Sms.Intents) · [Android 17 行为变化](https://developer.android.com/about/versions/17/behavior-changes-all)
- 转发使用 [Telegram Bot API](https://core.telegram.org/bots/api#sendmessage)，按纯文本发送，关闭链接预览。令牌与排队内容使用 Android Keystore 管理的密钥加密。队列上限为 200 条，超过 24 小时的消息在清理时移除。确认完成后移除队列正文并短期保留去重摘要，旧队列不会转给新绑定。
- 运行记录仅保留最近 60 条状态和时间。发信去重库另存指令标识、时间和状态。系统短信应用仍可能保存已发内容。清空运行记录不会清除发信去重数据。
- 收信使用系统短信广播和持久化任务，发信使用前台服务长轮询。启用自动恢复时，WorkManager 按 15 分钟周期安排补偿检查。接电、正在充电或满电且启用插电监听时，发信轮询短时保持 CPU 唤醒，单次最长 45 秒，熄屏另有约两分钟的停顿检查。拔电后只在连接首轮短时唤醒。实际运行时机由系统决定。[后台服务限制](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start) · [后台任务调度](https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started/define-work)

</details>

## 构建与反馈

`main` 包含尚未发布的修改。复核 v1.1 正式版请使用 [v1.1 标签](https://github.com/Kokomi-maomeng/Castorice-TG-SMS-Gateway/tree/v1.1)。使用 JDK 17、Android SDK Platform 36、Build Tools 35.0.0 和 Platform Tools。

```shell
./gradlew :app:assembleRelease :app:lintRelease :app:testDebugUnitTest
```

Windows 使用 `.\gradlew.bat`。未签名 APK 位于 `app/build/outputs/apk/release/`。正式版应用 ID 为 `app.castorice.smsgateway`。自行构建的签名与正式版不同，不能直接覆盖正式版。

[开发与测试](CONTRIBUTING.md) · [发布与隐私检查](docs/releasing.md) · [提交问题](https://github.com/Kokomi-maomeng/Castorice-TG-SMS-Gateway/issues/new/choose) · [私密报告安全问题](SECURITY.md) · [Apache License 2.0](LICENSE)
