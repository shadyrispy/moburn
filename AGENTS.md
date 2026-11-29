# AGENTS.md

本仓库是独立的数据光盘 App「移刻 / MOBURN」。面向用户的说明见 README.md，变更记录见 CHANGELOG.md。

## 结构

- `app/`：数据光盘 App。Jetpack Compose，minSdk 23，targetSdk 37，包 `com.uyatame.moburn`，
  应用 ID `com.esc.moburn`（新应用；不要改）。
- `ucrt-disc-core/`：数据盘引擎（ISO/UDF/HFS+/USB/SCSI/刻录），包 `com.uyatame.ucrt`。
  来自 UCRT core 的数据盘部分；App 通过 `implementation(project(":ucrt-disc-core"))` 依赖。
- `design/`：标识、图标和品牌设计（商店素材不入库）。
- `LICENSE` = GPL-3.0；`NOTICE` / `THIRD_PARTY_NOTICES.md`；`PRIVACY.md`。

## 构建与测试

```bash
mise install
mise run test    # :app + :ucrt-disc-core 单元测试
mise run lint    # :app + :ucrt-disc-core Android Lint
mise run build   # :app:assembleDebug
```

release 需要 `keystore.properties`（不入库）；上架清单和商店素材只在本地维护。

## 必须遵守

- **许可证**：整个 App（含 `ucrt-disc-core`）是 UCRT 的衍生作品，保持 **GPL-3.0**；发布时源码必须公开/可取，
  保留 LICENSE/NOTICE/第三方声明；App 内“关于与开源许可”不能删。
- **第三方**：AndroidX/Compose/Kotlin/coroutines/DocumentFile 为 Apache-2.0；UDF 测试镜像为
  palantir/isofilereader（Apache-2.0）；HFS 测试镜像为本项目生成；测试素材不进 APK。
- **不要改应用 ID**：`com.esc.moburn`；改了会被当成另一个 App。
- **文案**：界面与引擎文案只保留中文和英文；数据盘字符串在 `ucrt-disc-core/src/main/res/`，
  App 自身在 `app/src/main/res/`。只有 `values/`（英文）和 `values-zh-rCN/`（中文），不要新增日文资源。
  `ChineseResourcesTest` 检查 data_disc 的中/英是否齐全、占位符是否一致。
- **注释、commit message、CHANGELOG、项目文档用中文**；代码标识符、日志键用英文。
- **许可证正文**（LICENSE、第三方许可证全文）保留英文法律文本，不要擅自翻译。
- **App 只依赖库**：不要在 `app/` 里重新引入 core 源码；数据引擎改动去 `ucrt-disc-core/`。
- **签名/密钥**：`keystore.properties`、`*.jks`/`*.keystore`、`local.properties` 不提交。
- **发布**：versionCode/versionName 递增；tag 对应源码；release 不用 debug 签名。

## 修改之后

1. `mise run test`
2. `mise run lint`
3. `mise run build`
3. 面向用户的变更写 CHANGELOG.md（中文）；上架材料不要提交到 Git
