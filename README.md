# 月度记账本 Pro v2.6.2（支持 App 内一键检查更新与无损覆盖升级）

面向**大学生、上班族、自由职业者**的纯本地离线安卓记账软件，支持**微信、支付宝、银行短信**收支双向自动记账，并内置**像正规手机软件一样的 App 内在线检测与下载更新功能**。

---

## 一、首次配置固定签名（只需做一次，以后永远无损覆盖更新不丢账单）
在电脑终端（或安装 Java 后）运行这一行命令生成专属签名钥匙 `release.jks`：
```bash
keytool -genkey -v -keystore release.jks -keyalg RSA -keysize 2048 -validity 10000 -alias mykey
```
然后把 `release.jks` 转成 Base64 文本（Windows PowerShell：`[Convert]::ToBase64String([IO.File]::ReadAllBytes("release.jks")) | Set-Clipboard`；Mac：`base64 -i release.jks | pbcopy`），在你的 GitHub 仓库里打开 **Settings → Secrets and variables → Actions → New repository secret**，添加以下 4 个机密变量：
- `KEYSTORE_BASE64`：刚才复制的 Base64 文本
- `KEYSTORE_PASSWORD`：你设置的密钥库密码
- `KEY_ALIAS`：`mykey`
- `KEY_PASSWORD`：你设置的密钥密码

*(注意：如果想让别人手机直接免登录检查更新，仓库需要设为 **Public**，因为里面只有空壳程序代码，不包含任何人的账单数据；账单全部只存在每个人的手机本地。)*

---

## 二、以后怎么像正常 App 一样给大家推送更新？
1. 在 `app/build.gradle.kts` 里把 `versionCode` 加 1、`versionName` 改成新版本号（如 `"2.1.0"`），上传改好的代码。
2. 在 GitHub 仓库右侧点 **Releases → Draft a new release**，新建标签 `v2.1.0`（或推送 tag `v2.1.0`），点发布。
3. GitHub Actions 会自动编出带同一把固定签名的 `MonthlyExpenseTracker.apk` 并挂到该 Release 下。
4. 大家手机上打开「月度记账本」→「设置」填一次你的仓库名（如 `你的用户名/my-budget`），以后每次打开 App 都会**自动弹窗提示发现新版本 → 点“立即下载并安装”直接无损覆盖升级，原有账单全部保留！**
