# 自动记账 (AutoLedger) — 安卓全自动防漏记账应用

原生 Android（Kotlin + Jetpack Compose + Material 3 + Room + KSP）全自动防漏记账应用。采用 **Warm Paper × Obsidian Ink（暖宣纸 × 墨黑 × 柿红 × 苔藓绿）** 极简编辑风设计，专为中国安卓支付生态（微信支付、支付宝、云闪付、美团、京东及主流银行卡）打造，并内置 **GitHub Releases + 国内加速镜像自动更新系统**。

---

## 核心特性

1. **四重防漏自动捕获 + 跨源去重合并**
   - 无障碍服务（微信/支付宝/云闪付/美团/京东付款成功页、转账与拆红包）
   - 通知监听服务（收款到账、免密扣款、余额宝收益、银行推送与系统短信通知）
   - 银行短信实时捕获（锁屏/网页扣款兜底，自动同步精确银行卡余额）
   - 官方账单 CSV 导入智能对账（支持微信/支付宝 UTF-8 & GB18030 自动识别）
2. **墨黑轻卡片悬浮确认窗**
   - 捕获瞬间先落盘 Room 本地数据库确保绝不丢单，顶部弹出墨黑轻卡片，支持一键改分类/账户/收支类型或撤销误记，倒计时结束自动收起。
3. **GitHub Releases 公网自动更新 + 国内镜像加速**
   - 使用长期固定正式签名证书（`signing/autoledger-release.jks`），后续版本覆盖升级完整保留账本数据。
   - 内置 `ghfast.top` / `gh-proxy.com` / 直连 GitHub / 自定义镜像前缀，优先拉取 Release 附件 `version.json`（零 API 限流，4G/5G 极速检测），并自动回退 GitHub REST API。
   - 下载完成后自动校验 `SHA-256` 哈希，通过 `FileProvider` 一键唤起系统覆盖安装。

---

## 如何配置 GitHub Releases 自动发版

### 方式 A：GitHub Actions 全自动构建发布（推荐）
1. 在 GitHub 创建一个**公开仓库**，将本项目推送上去（`signing/*.jks` 与 `keystore.properties` 已在 `.gitignore` 中自动忽略，不会泄露）。
2. 在电脑 PowerShell 中获取签名文件的 Base64：
   ```powershell
   [Convert]::ToBase64String([IO.File]::ReadAllBytes("D:\tools\money remember\signing\autoledger-release.jks")) | Set-Clipboard
   ```
3. 打开 GitHub 仓库 → **Settings → Secrets and variables → Actions → New repository secret**，添加 4 个 Secret（密码见本机 `keystore.properties`）：
   - `ANDROID_KEYSTORE_BASE64`（上一步复制的 Base64）
   - `KEYSTORE_PASSWORD`
   - `KEY_ALIAS`（`autoledger`）
   - `KEY_PASSWORD`
4. 在手机 App → **「中心 → 自动更新」** 中填入你的 `用户名/仓库名` 并保存。
5. 以后每次想发新版，只需执行：
   ```bash
   git tag v1.2.0
   git push --tags
   ```
   GitHub Actions（[.github/workflows/release.yml](.github/workflows/release.yml)）会自动运行单测、使用同一把正式密钥打包并发布 `AutoLedger-v1.2.0-release.apk` 和 `version.json`，手机端即自动收到更新提示并一键覆盖安装。

### 方式 B：本机一键构建发布包
运行 [scripts/build_release.ps1](scripts/build_release.ps1)：
```powershell
.\scripts\build_release.ps1 -VersionCode 3 -VersionName "1.2.0" -GitHubRepo "你的用户名/仓库名" -Changelog "更新说明"
```
将 `release-dist\v1.2.0\` 下的 `.apk` 和 `version.json` 上传到 GitHub Release 即可。
