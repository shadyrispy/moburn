# 移刻 / MOBURN

Android 上用外接 USB 光驱刻录和读取数据光盘的应用。

- 写入 CD-R / CD-RW / DVD-R / DVD-RW / DVD+R / DVD+RW / DVD+R DL / DVD-RAM / BD-R / BD-RE
- ISO9660 Level 3 + Joliet + Rock Ridge，多会话；DVD-RW 支持快速/完整擦除和追记
- 写入格式自动选择：普通内容使用 ISO9660 + Joliet + Rock Ridge；单文件超过 4 GB 时自动使用 UDF 1.02
- 大文件：ISO9660 不合并超过 4 GB 的单文件；App 会自动改用 UDF 1.02，用户无需选择格式
- 读取数据盘：ISO9660、UDF 1.02–2.60（含 Metadata 与 VAT）、HFS+/HFSX（extents overflow、symlink/hardlink、资源叉）和 HFS classic（APM/裸卷、extents overflow、资源叉 sidecar、完整 MacRoman）
- 与银河麒麟刻录（kylin-burner）互通：普通盘使用 ISO9660 Level 3 + Joliet + Rock Ridge；kylin-burner 对超过 2GB 文件生成的 ISO+UDF bridge 可读取，但 bridge 盘暂不作为追加目标
- 介质：CD-R / CD-RW / DVD-R / DVD-RW / DVD+R / DVD+RW / DVD+R DL / DVD-RAM / BD-R / BD-RE（BD/DVD-RAM/+DL 尚无实机验证）
- 刻录队列、写入选项、进度和结果；选择文件/文件夹通过系统文件选择器
- 深色界面、中文/英文

应用 ID 为 `com.esc.moburn`（这是新应用；旧的 UCRT 数据版不会覆盖更新，数据也不继承）。

## 构建

需要 JDK 17 和 Android SDK 37（cmdline-tools）。本仓库的 `mise.toml` 固定版本：

```bash
mise trust
mise install
./gradlew :app:assembleDebug        # 调试 APK
./gradlew :app:assembleRelease      # 上架用，需要 keystore.properties
mise run test                       # app + ucrt-disc-core 单元测试
```

`keystore.properties`、签名文件和上架材料不提交到 Git；release 构建需要本机签名配置。

## 代码结构

- `app/`：数据光盘 App（`com.uyatame.moburn`）
- `ucrt-disc-core/`：数据盘读写引擎（`com.uyatame.ucrt`，来自 UCRT core 的 ISO/UDF/HFS+/USB/刻录部分）
- `design/`：标识、应用图标和品牌设计
- 数据盘格式与 UDF 开发计划：[docs/ROADMAP.md](docs/ROADMAP.md)

## 许可证

本应用及其数据盘引擎是 [UCRT](https://github.com/shadyrispy/Uyatame-CD-Ripping-Tool-UCRT) 的衍生作品，以 **GNU General Public License v3.0** 发布，不提供担保。完整许可证见 [LICENSE](LICENSE)，第三方组件见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

对应源码：https://github.com/shadyrispy/moburn

## 隐私

不联网、不收集、不上传；详见 [PRIVACY.md](PRIVACY.md)。
