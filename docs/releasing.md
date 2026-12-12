# 发布流程

## 构建与验证

1. 在用于发布的提交上构建独立包，运行 `./gradlew :app:assembleRelease :app:lintRelease`，并在 Android 设备上完成仪器测试和应用内自检。发生设备或配置迁移时，记录覆盖安装、后台恢复和回退验证的结果。涉及实际短信的验证使用有授权的号码。
2. 核对版本名称、递增的 Android 版本号和应用 ID `app.castorice.smsgateway`。使用独立发行证书签名，运行 `apksigner verify --verbose --print-certs`，比对维护记录中的发行证书指纹。保管签名密钥和口令时使用本机受保护存储。
3. 计算签名 APK 的 SHA‑256。发布资产清单为独立签名 APK 和同名的 `.apk.sha256` 文件。更新说明记录版本变化、支持的 Android 版本和适用的平台限制。

## 发布前隐私检查

- 检查拟发布分支和标签可达的全部提交及文件，包括提交说明、作者、提交者和签标签身份。使用 GitHub 提供的 noreply 地址保护作者邮箱。核对远端实际将公开的分支和标签。
- 检查源码、资源、示例、文档、更新说明和 APK。APK 检查包含解压后的 DEX、资源和打包元数据，以及签名证书公开字段。扫描 API 密钥、Bot 令牌、私钥、密码、个人邮箱、真实号码、账户标识和机器路径，并人工核对匹配项。
- 核对 GitHub 仓库资料及可能随公开而可见的 Issue、PR、讨论、Wiki、Actions 日志与制品、部署和历史 Release。私有部署 APK、回退测试包、设备记录和审计细节存放在本地 Git 忽略目录。
- 若发现凭据泄露，先保护或轮换该凭据，再修复对应的历史或制品，重新检查后才公开。同样的规则适用于源码压缩包、Release 说明和 GitHub 上传的附件。

## 上传与复核

1. 推送已经审查的分支与版本标签。用 `gh release create --draft --verify-tag --notes-file` 起草 Release，明确传入本次审核通过的两个资产文件。
2. 核对草稿指向的标签和提交、更新说明、附件文件名及 SHA‑256。初次公开时，在这一步完成后再变更仓库可见性并发布草稿。 [GitHub 可见性设置](https://docs.github.com/en/repositories/managing-your-repositorys-settings-and-features/managing-repository-settings/setting-repository-visibility) · [GitHub CLI Release](https://cli.github.com/manual/gh_release_create)
3. 发布后通过公开链接验证 Release 和下载权限。下载 APK 和校验文件，重新计算 SHA‑256，并记录标签、提交、证书指纹、资产摘要、验证结果和发布链接。每次发布的详细检查记录保存在本地项目档案中。
