# 安全问题与隐私

如发现非预期发信、短信发往错误的私聊、敏感内容出现在日志中，或怀疑有权限、绑定和签名方面的问题，请使用 [GitHub 私密安全报告](https://github.com/Kokomi-maomeng/Castorice-TG-SMS-Gateway/security/advisories/new)。不要在公开 Issue、PR 或讨论中提交这些细节。

## 提交报告

- 说明应用版本、安装来源、Android 版本、受影响的通道和可能造成的影响。
- 使用模拟数据描述发生前的设置、实际现象和预期结果。区分收信、发信和回执，说明是否换卡、换绑、断网或重启过。
- 请勿发送真实 Token、绑定短码、Telegram 数字 ID、手机号、验证码、短信正文、签名文件、数据库或未处理的设备日志。即使是私密报告，也请将这些信息替换成占位符。

## 怀疑机器人被他人使用时

1. 在网关手机上暂停远程发信。若收信目标可疑，也请关闭收信。关闭会清空待转发队列，已经交给系统或 Telegram 的请求无法由网关撤回。
2. 在认证的 [@BotFather](https://t.me/BotFather) 中撤销旧 Token。核对 Telegram 账号的登录设备和绑定目标，确认安全后再重新绑定。
3. 使用普通测试短信验证目标私聊。对结果不明的发信，先核对手机发送记录和运营商账单，避免重复发送。

## 版本和安装来源

请优先使用 [最新正式版](https://github.com/Kokomi-maomeng/Castorice-TG-SMS-Gateway/releases/latest)。旧版本问题请注明版本号。维护者会核对当前正式版和开发分支，确认影响范围后安排修复。

建议通过正式发布页获取 APK 和校验文件。核对文件摘要可发现下载损坏。核对发行者时请同时使用 Android SDK 的 `apksigner verify --verbose --print-certs` 检查签名。v1.0、v1.1 和 v1.2 的标准版使用同一发行证书，SHA‑256 如下。

```text
e01ac9049a12ea58df747f2663b227ad6e2eb0597f4a98b88fdb53fcb7d91127
```

如只需使用帮助，参见 [常见问题](README.md#遇到问题时)。
