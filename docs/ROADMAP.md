# 数据光盘开发计划 / UDF 写入路线图

最后更新: 2026-11-28  
状态: 草稿（读取已验证，物理写入待追加验证）

## 0. 本文档的定位

关于「移刻 / MOBURN」的数据光盘功能，汇总现状差距、UDF 写入的设计方针、
阶段划分、任务、测试与风险。README 与 CHANGELOG 面向使用者，
本文档作为面向开发者的计划笔记。

## 1. 2026-11-28 的小规模验证结果

### 1.1 读取（已完成）

仅用 App 的 `UdfReader` 读取了由 macOS 标准工具生成的镜像。

| 镜像 | 生成方法 | UDF 版本 | 结果 |
|---|---|---|---|
| `udf102.img` | `newfs_udf -b 2048 -r 1.02`、64 MB 的纯 UDF | 1.02 | 成功。读取了 `test.txt`、`dir/second.txt` |
| `udf201.img` | `newfs_udf -b 2048 -r 2.01`、64 MB 的纯 UDF | 2.01 | 成功 |
| `udf-bridge.iso` | `hdiutil makehybrid -udf -iso -joliet` | 1.50 bridge | 成功 |

`udf-bridge.iso` 已作为 `ucrt-disc-core/src/test/resources/udf/desktop_bridge_udf150.iso`
加入回归测试（`UdfBridgeImageTest`）。结合已有的 1.02 / 2.60 测试，
确认读取侧可以处理「desktop 生成的代表性 UDF」。

### 1.2 物理写入（未完成）

完全擦除了 DVD-RW（已用过 6 个 session 的盘片），用 `DataBurner.burnRawImage`（调试用）
写入了原始 UDF bridge 镜像。

- 539 个扇区（2048 字节）的数据传输本身已完成。
- 但擦除后驱动器仍保留旧的 track/session 结构，
  `RESERVE TRACK` 创建的新 track 从 **LBA 560 开始**。
- 由于写入侧的起始位置估算回退到 LBA 0，镜像被写到了旧 track 一侧，
  新 session 保持为空。
- 尝试关闭 session 时以 `5/72/04 (empty session)` 失败。

因此，**作为物理介质上 UDF 的读回尚未确认**。需要在空 CD-R、全新 DVD-RW、
DVD+RW 等从一开始 track 0 就可用的介质上重新测试。

### 1.3 结论

- UDF 的**读取兼容性**已验证。可以进入写入引擎的设计。
- UDF 的**物理写入**仍保留为 P0 的完成条件。特别是「session 开始 LBA 不为 0 时
  不写入而中止」的安全阀已实现。
- 旧 DVD-RW 的 track 结构很可能是介质相关的。不仅复用盘片要测，
  还必须在新品介质上确认。

### 1.4 自制 UDF 1.02 镜像（已完成）

用 `UdfImageBuilder` 从 Kotlin 生成了 UDF 1.02 的最小镜像，确认了以下事项。

- `UdfReader` 将其识别为 UDF 1.02，并能读取根目录的文件。
- macOS 以 `UDF` 挂载，并能读取 `test.txt` 的内容。
- Unicode 名称（`中文名.txt`）和 0 字节文件在 macOS 上也能正确显示。

至此，UDF 1.02 的 VDS / FSD / FE / FID / Allocation Descriptor 布局已在
实现层面得到验证。下一步是目录树与 ISO9660 的 bridge。

### 1.5 自制 UDF 1.02 的目录树（已完成）

用 `UdfImageBuilder.writeTree` 生成了根目录 + 子目录 + 空目录，确认了以下内容。

- `UdfReader` 能读取嵌套的树。
- macOS 以 UDF 挂载，能读取 `dir/second.txt`、`empty/`、`root.txt`。
- macOS 的 `fsck_udf -n` 返回 **clean**。

P0-4a / P0-4b 已完成。bridge 已支持到目录树。

## 2. 现状功能与差距

| 项目 | 现状 | 差距 / 备注 |
|---|---|---|
| ISO9660 写入 | Level 3 + Joliet + Rock Ridge、multi-session、multi-extent | macOS 不合并 multi-extent；超过 4 GB 请用 UDF |
| UDF 读取 | 1.02 / 1.50 / 2.00 / 2.01 / 2.50 / 2.60 | 仅读取。VAT 的旧格式已测试 |
| HFS+ 读取 | APM/GPT、HFS+/HFSX、Extents Overflow、symlink/hardlink、资源叉 | decmpfs 压缩文件未支持 |
| UDF 写入 | UDF 1.02/2.01/2.50/2.60、VAT、ISO+UDF bridge、目录树 | 实际介质写入未支持 |
| UDF bridge | ISO9660 + Joliet + Rock Ridge + UDF 1.02，共享 extent | 大树的 ISO 元数据放在 UDF 数据之后 |
| CD-R / CD-RW | 支持写入 | 剩余实机 CD-RW 重新测试 |
| DVD-R | 支持 0x11 / 0x0B | 按 32 KiB 数据包写入 |
| DVD-RW | 0x14 sequential / 0x13 restricted overwrite | 完全擦除耗时 17 分钟。快速擦除容易以 5/64 失败 |
| DVD+RW | 支持 0x1A | 剩余实机测试 |
| DVD+R / +DL | 支持 0x1B / 0x2B | 剩余实机测试 |
| DVD-RAM / BD-R / BD-RE | 支持 0x12 / 0x41 / 0x42 / 0x43 | 剩余实机测试 |
| 追加写入 | ISO9660；可覆写盘走原地增长 | UDF 的 in-place / 多会话追加仍在 P3 |
| 写入 UI | ISO9660 / UDF bridge / UDF 1.02 / 2.01 / 2.50 / 2.60 / VAT | 空白可覆写盘也能选择 UDF；已有内容时锁定 ISO |

## 3. 目标与非目标

### 3.1 目标

1. 使 **UDF bridge（ISO9660 + UDF 1.02）** 能够作为默认兼容模式写入。
   目标是 Windows / macOS / Linux / 本应用全部可读。
2. 写入**纯 UDF 2.01**，以避开超过 4 GB 的文件或 ISO 名称限制。
3. 准备用于写入原始镜像的**通用 raw 写入路径**，使 UDF 写入器和既有 ISO 写入器
   双方都能使用。
4. 写入前验证介质与 session 起始位置，防止误写入旧 track。
5. 不破坏已验证的 UDF / HFS+ 读取，既有 ISO 写入不出现回归。

### 3.2 非目标（当前）

- HFS+ 的写入。相对于需求，规格与实现负担过重。
- 数据版中的音乐 CD / CD-Text。这是音乐版的职责。
- DVD-Video / BDMV authoring。
- 将 DVD-RW 快速擦除转为正式支持（驱动器的 5/64 问题）。
- 在 P0/P1 实现 BD-R/BD-RE 的 UDF 2.50/2.60 Metadata。
- 将既有的 ISO9660 multi-session 原样套用到 UDF（VAT 设计需另行准备）。

## 4. 设计方针

### 4.1 UDF 写入器用 Kotlin 实现

调研过的复用候选:

| 候选 | 用途 | 许可证 | 判断 |
|---|---|---|---|
| [udftools](https://github.com/pali/udftools) | `mkudffs` / `wrudf` | GPL-2.0（是否 or-later 待确认） | 不作为运行时依赖。用于规格参考和测试镜像生成 |
| [udfclient](https://github.com/kan19810606/udfclient) | UDF 读写 | Clarified Artistic（与 GPL 兼容） | 陈旧。用作参考实现、fixture 生成 |
| [libisofs](https://github.com/aosp-mirror-neo/platform_external_libburnia_libisofs) | ISO9660/Joliet/RR | GPL-2.0-or-later | 不支持 UDF。仅参考既有 ISO 部分的思路 |
| [libburn](https://github.com/aosp-mirror-neo/platform_external_libburnia_libburn) | 光盘介质写入 | GPL-2.0-or-later | Android 上无法使用 `/dev`，需要面向 USB SCSI 的移植。P1 之后的介质扩展时参考 |
| [libfshfs](https://github.com/libyal/libfshfs) | HFS+ 读取 | LGPL-3.0-or-later | 读取的参考。不用于写入 |
| [udfread](https://github.com/qemus/udfread) | UDF 读取 | MIT | 读取参考。无写入 |

理由:

- `mkudffs` 只能创建空的 UDF，添加文件以内核 UDF 驱动或 `wrudf` 为前提。
  给 Android 普通应用引入外部二进制和 NDK，体积、ABI、GPL 的确认成本都很大。
- `udfclient` 能在 userspace 写入但已陈旧，API 也不面向终端设备。用作参考实现。
- UDF 1.02 bridge 的描述符生成用 Kotlin 完全可以实现。由于能在 JVM 测试中与
  golden 镜像做字节比较，对调试和回归测试的好处很大。
- 许可证上也能避免把 GPL-2.0-only 代码链接进 GPL-3.0 应用的事故。

### 4.2 UDF bridge 的布局

目标的最小 bridge 布局（相对 LBA、2048 字节扇区）:

```
0..15      system area (zero)
16..18     ISO9660 PVD / Joliet SVD / terminator
19..21     UDF VRS (BEA01 / NSR02 / TEA01)
22..       ISO path tables, ISO/Joliet directory data
256        UDF AVDP
257..      UDF VDS, partition descriptor, LVD, USD, LVID, TD
...        UDF FSD, root FE, child FE, directory FIDs
...        file data (ISO 与 UDF 共享相同 extent)
N-256      AVDP (reserve)
N-1        AVDP (reserve)
```

- ISO9660 与 UDF 指向**相同的文件数据 extent**。数据不做双份。
- UDF 的 metadata 放在镜像末尾一侧，不大幅破坏 ISO 的布局。
- 但 sector 256 和末尾 2 个块要为 UDF 保留。让 ISO planner 能接收
  「UDF 保留范围」。
- bridge 中 UDF VRS 从 19 开始（16..18 由 ISO 使用）。读取侧从 16 开始
  扫描 VRS，因此能跳过 CD001 找到 BEA01。
- UDF 1.02 使用 Physical Partition，不使用 VAT。由于是已 mastering 的
  1 session 镜像，用 golden 确认在 CD-R/DVD-R 上也能无 VAT 读取。
- 文件名 ISO 侧为 8.3 / Joliet / Rock Ridge，UDF 侧为 d-string（Unicode）。
  把同一文件集合登记到两棵树中。

### 4.3 UDF 2.01（纯 UDF）

- 不需要 bridge 且想处理超过 4 GB 时的模式。
- 使用 Extended File Entry（EFE）而非 File Entry，处理 64 位信息长度和
  多个 extent。
- UDF 2.01 不使用 Metadata Partition。2.50/2.60 的 Metadata 面向 BD，归入 P2。
- 最初限定为「目录 + 普通文件 + 空文件」，symlink / hardlink / sparse 延后处理。

### 4.4 写入路径

以 `DataBurner.burnRawImage` 的调试实现为基础，制作产品用的 `RawImageBurner`。

- 输入: 已生成的镜像（文件或流）、`SectorDevice`、介质状态。
- 写入前必须满足:
  - 介质为空（status=0）。
  - 新 session 的开始 LBA 为 0。不为 0 时**不写入直接中止**。
  - DVD-RW sequential 已完全擦除。
  - profile 在支持列表中。
- 写入:
  - CD-R/DVD-R: `RESERVE TRACK` → 对齐 packet 边界 WRITE → CLOSE SESSION。
  - DVD-RW sequential: 完全擦除 → RESERVE TRACK → WRITE → CLOSE SESSION。
  - DVD-RW restricted overwrite / DVD+RW: format/擦除 → 从 LBA 0 开始 WRITE → sync。
  - 写入后用 READ(10) 校验开头、结尾、任意块。
- 失败时:
  - 数据未写到最后时不关闭 session。
  - 数据已全部写入时尝试 CLOSE。
  - 留下空 track 时，持有先关 track 再关 session 的诊断路径。
- 进度、取消、WakeLock、前台服务与既有数据写入同等对待。

### 4.5 介质与 session 的前提

- UDF bridge 的首个发布只以 **1 session 的 mastering** 为对象。
- 追加写入（UDF 的 multi-session / VAT）是 P2。不把 ISO9660 的追加写入实现挪用到 UDF。
- 复用的 DVD-RW 擦除后可能仍残留 track 结构。开始 LBA 不为 0 时不在该盘上
  写入，并提示使用者「请使用新盘」。
- 物理测试优先「全新 CD-R」「全新 DVD-RW」「DVD+RW」。

## 5. 阶段计划

| 阶段 | 内容 | 完成条件 | 预估 |
|---|---|---|---|
| P0-1 | 物理写入的再验证 | 在空 CD-R 或全新 DVD-RW 上写入 bridge 镜像，能用本应用和 macOS 读取 | 0.5 天（等介质） |
| P0-2 | raw 写入路径的产品化 | 整理调试入口，加入开始 LBA 0 安全阀、READ 校验、错误处理、测试 | 3-5 天 |
| P0-3 | UDF 1.02 描述符核心 | 能在 JVM 测试中生成 tag/CRC、时间、d-string、VDS/FSD/FE/FID | 1 周 |
| P0-4 | UDF bridge 写入器 MVP | 用 ISO+UDF 写入目录 + 小于 4 GB 的普通文件，两个 reader 都能读取 | 1.5-2 周 |
| P0-5 | App 集成 | 格式选择、进度、结果、失败时的提示、README/CHANGELOG | 3-5 天 |
| P0-6 | DVD-R 0x0B 修复 | 将 0x0B 加入支持的 profile，补上容量/状态判定测试 | 0.5 天 |
| P1-1 | UDF 2.01 纯 UDF | EFE、超过 4 GB、文件数多的目录 | 部分完成（multi-extent 已实现，超大实文件待测） |
| P1-2 | ISO9660 超过 4 GB | multi-extent 的规划、写入、读回 | 软件完成；macOS 不合并，App 对 >4 GB ISO 阻止并建议 UDF |
| P1-3 | HFS+ decmpfs 读取 | 压缩文件的展开；symlink/hardlink 已支持 | decmpfs 待实现 |
| P1-4 | DVD+R 单层 | 添加 profile、实机写入、更新 README | 3-5 天 |
| P2-1 | UDF 追加写入 / VAT | Virtual Partition/VAT、读取既有树的 append（整体重写） | 已完成（in-place 延期到 P3） |
| P2-2 | BD / DVD-RAM / +DL | 2.50/2.60 Metadata（Mirror/Bitmap/32 块分配单元）、BD-RE/DVD-RAM 格式化、profile | 已完成（软件层面，实机跳过） |
| P2-3 | HFS classic 读取 | 裸 HFS / APM、Catalog、Extents Overflow、resource fork sidecar | 已完成（软件层面） |

※ 工时为 1 人 + AI 辅助的预估。不包含物理介质的等待时间和驱动器兼容性。

## 5.1 实施状况（2026-11-28）

- **P0-2**: 已实现到 `RawImagePlanner`、开始 LBA 0 安全阀、开头/结尾的 READ 校验。
  驱动器抽象化、调试入口的分离、实机上的再确认未完成。
- **P0-3**: 已完成。macOS 将 Kotlin 生成的 UDF 1.02 镜像以 UDF 挂载，
  确认能读取根目录的 `test.txt`（`UdfImageBuilderTest`）。
- **P0-6**: 已完成到 0x0B 支持 profile 的添加和名称/容量测试。实机 DVD-R 未确认。
- **P0-4a**: 已完成。用 `UdfImageBuilder.writeTree` 生成了目录树、空目录、Unicode 名称，
  确认 macOS 挂载和 `fsck_udf -n` clean。
- **P0-4b**: 用 `UdfBridgeWriter` 以 ISO+UDF 1.02 共享目录树和多个文件。确认 `UdfReader`/`IsoReader` 和 macOS mount。
- **P0-5**: 在 App 中加入 ISO9660 / UDF bridge / UDF 1.02 / 2.01 / 2.50 / 2.60 / VAT 的选择，并接通 UDF 镜像生成→raw 写入路径。默认为 ISO+UDF bridge。
- **P1-1（UDF 2.01）**: EFE、64 位尺寸和多 extent 已实现；用 1 MiB 切分测试了 3 MiB 文件的多 extent 读写。实际超过 4 GB 的单文件尚未做长时间读写测试。
- **P2-2（介质/revision）**: 已实现到 DVD+R / DVD+R DL / DVD-RAM / BD-R / BD-RE 的 profile 与容量、
  BD-RE Quick Reformat / DVD-RAM Full Format 的 SCSI Format List、纯 UDF 2.50/2.60、
  `UdfMetadataWriter` 的 Metadata Partition（已确认 macOS mount）。
  实机 BD-RE / DVD-RAM / +DL 本次跳过。
- **P2-1**: 用 `UdfVatWriter` 实现了 Virtual Partition/VAT 镜像生成，以及读取既有树后
  整体重写的 append（`appendFiles`）。VAT ICB 放在分区末端，大 VAT 用 extent 保存；
  macOS 已能挂载。in-place / 多 session 追加写入由于需要 reader 的
  session-offset 支持和物理块重新映射，**延期到 P3**（经用户确认的范围决定）。
- **P2-3**: 已完成。`HfsClassicReader` 读取裸 HFS / Apple Partition Map、Catalog B-tree、
  Extents Overflow B-tree、resource fork（`._<name>` sidecar）和完整的 MacRoman 高位字符。
  HFS classic 没有 symlink/hardlink，特殊文件不再作为缺口；实机介质本次跳过。
- **HFS+**: Catalog B-tree 的 multi-leaf 链、Extents Overflow、symlink 目标、硬链接
  （`iNode<n>`）和资源叉（`._<name>` sidecar）已支持；decmpfs 压缩仍未支持。

## 6. P0 的任务分解

### P0-1 物理写入的再验证

- [ ] 准备空 CD-R，raw 写入 `udf-bridge.iso`。
- [ ] 写入后用本应用读取 `test.txt` 和 `dir/second.txt`。
- [ ] 在 macOS / Windows / Linux 任一系统上挂载读取。
- [ ] 在全新 DVD-RW 上做同样确认。
- [ ] 把结果追记到本文档的「验证结果」中。

### P0-2 raw 写入路径的产品化

- [ ] 将 `DataBurner.burnRawImage` 整理为 `RawImageBurner`（暂定名）。
- [ ] 去除 `File` 依赖，改为接收 `SectorSource` / `ImageSource`。
- [ ] 将写入前检查函数化:
  - [ ] status=0、空白、支持的 profile、容量。
  - [ ] reserve 后的新 track NWA 为 0。
  - [ ] 不为 0 时不写入旧 track 而抛出异常。
- [ ] 测试 `writeData10` 的 packet 边界、末尾零填充、CLOSE 重试。
- [ ] 加入 READ(10) 校验（开头 16、结尾 16、任意中间）。
- [ ] 将空 track 诊断（`debugCloseEmptyTrackAndSession`）从产品代码中分离。
- [ ] 为能在没有实机驱动器的情况下测试，研究将 `UsbScsiDrive` 做成薄接口。

### P0-3 UDF 1.02 描述符核心

- [x] `UdfTag`: descriptor tag、checksum、CRC-16/CCITT、location、serial。
- [x] `UdfTimestamp`: ECMA-167 的 12 字节时间、时区。
- [x] `UdfCharspec` / `d-string`: OSTA Compressed Unicode、8 位/16 位。
- [x] `EntityId`: `*OSTA UDF Compliant`、`*UDF LV Info` 等。
- [x] 与 golden 镜像（`newfs_udf` / `hdiutil` / `mkudffs`）的描述符做字节比较的测试。
- [x] 1.02 的最小 VDS: PVD、PD、LVD、USD、LVID、TD。
- [x] FSD、根 FE、子 FE、FID、Allocation Descriptor。
- [x] 空文件、Unicode 名称的追加测试（0 字节目录在 P0-4 中确认）。
- [x] 确认 macOS 将生成镜像以 UDF 挂载并能读取文件。

### P0-4 UDF bridge 写入器 MVP

- [x] 用 `UdfBridgeWriter` 以 ISO+UDF 1.02 共享根目录下的多个文件。
- [ ] 向 `IsoWriter.plan` 传入 UDF 保留范围（VRS、AVDP、VDS、末尾 AVDP）。
- [ ] 共享 ISO 的 `PlacedFile.lba` 与 UDF 的 FE extent。
- [x] 从同一文件集合生成 ISO 的 PVD/Joliet 与 UDF 的 FID（仅 root 直下）。
- [ ] 用 `UdfReader` 和 `IsoReader` 双方读取同一树的往返测试。
- [x] 在 macOS 上挂载 bridge 镜像读取。
- [ ] 用 Windows 10/11 和 Linux 的 `udffsck` 读取（如可行则加入 CI）。
- [x] 深层目录、多个文件（ISO/UDF 共享 extent）。
- [x] bridge 的目录树支持。
- [ ] 失败时的回滚（不写入、不关闭 session）。

### P0-5 App 集成

- [x] 在写入选项中加入 ISO9660 / ISO+UDF bridge / UDF 1.02 / 2.01 / 2.50 / VAT。
- [x] 默认设为 ISO+UDF bridge。
- [ ] 将既有的「UDF 为只读」文案更新为支持写入后的状态。
- [x] 文案覆盖中文 / 英文两种语言。
- [x] 更新 `README.md` 的支持表和 `CHANGELOG.md`。
- [ ] 加入失败示例（旧 track、容量不足、不支持的介质）的提示。

### P0-6 DVD-R 0x0B

- [x] 在 `isSupportedProfile` 中加入 0x0B。
- [x] `isDvdProfile` / `chooseCapacity` / `profileName` 的测试。
- [ ] 实机 DVD-R 上的写入确认。

## 7. P1 / P2 的要点

### P1-1 UDF 2.01

- [x] EFE（Extended File Entry）、64 位信息长度、多个 extent。
- [x] multi-extent 规划、写入与读回（3 MiB 文件按 1 MiB 切分验证）
- [ ] 实际超过 4 GB 单文件的完整写入/读回测试。
- 将 UDF 2.01 的 LVD / partition map 与 1.02 分开。
- 超过 4 GB 的文件以流方式写入，不载入内存。
- 与 `UdfReader` 的 2.01 测试镜像做往返验证。

### P1-2 ISO9660 超过 4 GB

- 在规划中添加 Level 3 的 multi-extent。
- 确认每个文件的 extent 数、ISO 尺寸字段（32 位）的处理。
- 在实机上确认 Windows / macOS / Linux 的读取差异。

### P1-3 HFS+ decmpfs

- 目前的 `HfsReader` 把压缩文件作为「不支持读取」处理。
- 加入 decmpfs 的 LZFSE / LZVN / zlib / raw 展开，或至少
  能读取 metadata 并给出提示。
- 整理 symlink / hardlink 的处理。

### P1-4 DVD+R

- 加入 0x1B 的 profile、容量、写入参数。
- 维持 `setWriteParameters` 在 DVD+R 上不发送的既有分支。
- 在实机上写入和读回。

### P2-1 UDF 追加写入 / VAT

- [x] UDF 1.50 的 Virtual Partition / VAT 镜像生成（`UdfVatWriter`）。
- [x] 读取 VAT 追加文件并整体重写的 append（`appendFiles`）。
- [x] **延期到 P3（范围已定）**: 活用既有 session 物理块的 in-place 追加写入 / 多 session。
  理由: 需要 reader 的 session-offset 支持、VAT 的物理块重新映射、AVDP/最后 session 的
  重构，会成为与 P2 其他项独立的大规模设计。
- [x] 实机 CD-R/DVD-R 上的追加写入确认本次跳过（用户指示）。

### P3（延期与剩余）

**从 P2 延期**
- UDF 的 in-place / 多 session 追加写入（reader 的 session-offset、VAT 重映射、AVDP 重构）。
- BD-RE / DVD-RAM / DVD+R DL / HFS classic 的实机验证。

**P1 的未完成部分**
- UDF 2.01 实际超过 4 GB 单文件的完整写入/读回测试（multi-extent 机制已实现）。
- ISO9660 Level 3 的超过 4 GB multi-extent 实文件测试（macOS 不合并，优先用 UDF）。
- HFS+ 的 decmpfs（LZFSE/LZVN/zlib）解压。
- DVD+R 单层的实机写入确认。

**P2 的软件层面限制**
- `UdfBridgeWriter`: ISO 元数据超过 38..255 时移到分区内的文件数据之后（Rock Ridge 已支持）。
- `UdfVatWriter`: append 仅支持整体重写。
- 原始的 `DataBurner.burnRawImage` 仍偏调试入口（驱动器抽象化、失败时 UI 的整理）。

### P2-2 BD / DVD-RAM / +DL

- [x] DVD+R / DVD+R DL / DVD-RAM / BD-R / BD-RE 的 profile 与容量。
- [x] BD-RE Quick Reformat / DVD-RAM Full Format 的 Format List。
- [x] 纯 UDF 2.50/2.60 的生成和 macOS mount / `fsck_udf` clean。
- [x] UDF 2.50/2.60 的 Metadata Partition（`UdfMetadataWriter`、UdfReader 的 2.50/2.60 测试）。
- [x] 实机 BD-RE / DVD-RAM / +DL 的写入确认本次跳过（用户指示）。

### P2-3 HFS classic 读取

- [x] 裸 HFS（MDB signature 0x4244）的检测与读取。
- [x] Apple Partition Map 的 Apple_HFS 分区。
- [x] Catalog B-tree 的文件夹/文件、开头 3 个 extent。
- [x] MacRoman 的高位字符（含 Apple logo 与不换行空格）。
- [x] Extents Overflow B-tree（4 个及以上 extent）和 resource fork（`._<name>` sidecar）。
- [x] HFS classic 没有 symlink/hardlink；特殊文件留给 HFS+ 与 decmpfs。
- [x] 实机 HFS classic 介质本次跳过（用户指示）。

## 8. 测试计划

### 8.1 JVM / golden

- 用 `newfs_udf`（1.02 / 2.01）、`mkudffs`（1.02 / 1.50 / 2.01 / 2.60）、
  `hdiutil makehybrid`（bridge 1.50）制作固定镜像。
- dump 生成镜像的 VRS、AVDP、VDS、FSD、FE，与实现的字节序列比较。
- 读取用 `UdfReader`，ISO 用 `IsoReader`，用双方确认同一树。
- golden 镜像只把许可可确认的放入仓库。
  把生成工具和版本记录到 `NOTICE.txt`。

### 8.2 往返验证

1. 创建 `IsoDir`。
2. 用 `UdfBridgeWriter.plan` / `write` 写入 `SparseDiscDevice`。
3. 用 `UdfReader.read` 和 `IsoReader.read` 读取。
4. 比较文件名、大小、内容、目录层级。
5. 确认失败时不关闭写入到一半的 session。

### 8.3 物理介质

| 介质 | 目的 | 优先 |
|---|---|---|
| 空 CD-R | bridge 1.02 的最小确认、无追加写入 | P0 |
| 全新 DVD-RW | sequential 的 reserve/close、再次擦除 | P0 |
| DVD-RW restricted overwrite | 确认覆写模式 | P0 |
| DVD+RW | 确认 format + write | P0/P1 |
| DVD-R | 确认 0x11 / 0x0B | P0/P1 |
| DVD+R | 确认 0x1B | P1 |

读取确认:

- 本应用的「浏览」界面。
- macOS 的 `hdiutil attach` / Finder。
- Windows 10/11 的资源管理器。
- Linux 的 `mount` / `udffsck`。

### 8.4 CI

- 在当前的 `mise run test` 中加入 UDF 1.02 bridge 的往返验证。
- 需要物理驱动器的测试不在 CI 中执行。把手动检查清单留在 `docs/`。
- 如可行，在 Linux 容器中安装 `udftools`，CI 中只做 `mkudffs` 的 golden 生成。

## 9. 风险与未解决事项

| 风险 | 影响 | 对策 |
|---|---|---|
| 复用 DVD-RW 的旧 track 结构 | 新 session 为空，close 以 72/04 失败 | 要求开始 LBA 为 0，不为 0 则不写入。用全新介质测试 |
| DVD-RW 完全擦除耗时 17 分钟 | 实机迭代慢 | 优先 CD-R / DVD+RW。擦除在后台显示进度 |
| UDF 1.02 描述符/CRC 的实现错误 | 外部 OS 读不了 | 与 golden 做字节比较、用多个 OS 读取 |
| write-once 介质上无 VAT 的 UDF 1.02 读不了 | CD-R / DVD-R 的兼容性受损 | 先用 hdiutil / mkisofs 的 bridge golden 确认。必要时把 VAT 提前到 P0 |
| bridge 的 ISO 与 UDF 共享 extent | 只有单边损坏 | 从同一 `IsoDir` 生成两棵树。做往返验证 |
| UDF 2.01 超过 4 GB | 32 位边界、内存、extent 数 | 用 `Long` 与流、多 extent 测试 |
| udftools 的许可证确认 | 可能无法与 GPL-3.0 链接 | 不作为运行时依赖。限定于参考、fixture 生成 |
| Windows 对 UDF 1.02 的解释差异 | bridge 读不了 | 尽早在 Windows 10/11 上实机确认 |
| 旧调试代码残留 | 产品路径混乱 | 整理 `burnRawImage` / `debugCloseEmptyTrackAndSession`，限定为 debug 构建 |
| 驱动器兼容性 | WRITE/CLOSE 失败 | 用多个驱动器、介质测试。保留失败时的日志 |

## 10. 近期工作

1. **在空 CD-R 上完成物理写入**（P0-1）。这是最后一个未验证项目。
2. 将 `burnRawImage` 整理为产品用的 raw 写入路径，测试开始 LBA 0 安全阀和
   READ 校验（P0-2）。
3. 实现 UDF 1.02 的 tag / CRC / timestamp / d-string 和最小 VDS（P0-3）。
4. 向 ISO planner 加入 UDF 保留范围，试作 bridge 布局（P0-4）。
5. 修复 0x0B DVD-R 的 profile 遗漏（P0-6）。可以小而独立地完成。

## 11. 参考

- ECMA-167: <https://ecma-international.org/publications-and-standards/standards/ecma-167/>
- OSTA UDF: <https://www.osta.org/specs/>
- udftools: <https://github.com/pali/udftools>
- udfclient: <https://github.com/kan19810606/udfclient>
- libisofs: <https://github.com/aosp-mirror-neo/platform_external_libburnia_libisofs>
- libburn: <https://github.com/aosp-mirror-neo/platform_external_libburnia_libburn>
- libfshfs: <https://github.com/libyal/libfshfs>
- libcdio: <https://github.com/libcdio/libcdio>
- udfread: <https://github.com/qemus/udfread>