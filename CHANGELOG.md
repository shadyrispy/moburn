# 变更记录 / 更新履历

## 未发布

- DVD-RW sequential 快速擦除不再强制升级为完全擦除（仅无 feature 21h 的 DAO 驱动器保留完全擦除）；自擦除→自刻录闭环成立
- 修复快速擦除后 DVD-RW sequential 显示为 unformatted 时仍被拒绝写入的问题；该状态可直接增量写入（growisofs 同款）
- 快速擦除后的 DVD-RW sequential 直接增量写入，不再要求完全擦除；Quick Grow 仅用于 restricted overwrite 的中间态
- 新 DVD-R 空盘识别更耐心：START UNIT + TEST UNIT READY 重试约 20 秒，识别偶发 2/3A 抖动后再读一轮
- 快速擦除后的 DVD-RW 支持直接刻录：写入前自动执行 Quick Grow Last Border（growisofs 同款），只有无该描述符时才要求完全擦除
- 刻录/读取失败统一展示为「错误码 + 中文描述」（如 SCSI-2-04-08：光驱仍在写入，待重试），SCSI 技术细节只写日志
- 用 READ FORMAT CAPACITIES 检查 DVD-RW 真实格式状态：快速擦除（未格式化）的盘在写入前明确提示需要完全擦除，而不是报 SCSI 5/64
- 对齐 libburn：DVD/BD 限速改用 SET STREAMING（B6h）；关闭/失败后用 TEST UNIT READY 等待 UNIT ATTENTION 结束
- 参照 libburn 为 WRITE 命令增加 sense 重试（NOT READY/04h08h long write、UNIT ATTENTION、通信类），等待逐步加长
- 增加本地滚动日志 files/logs/moburn.log，方便无 adb 实时日志时排查历史问题
- 光驱探测前先发 START UNIT 并短重试，避免 stopped 的驱动器把有效盘误报为无介质
- 点击写入前检查省电模式，提示 USB 供电不足风险
- 光盘状态使用 GESN 5 秒轻量事件检查，并保留进入/恢复、USB 事件、手动刷新和操作结束刷新；不再做完整 probe 轮询
- 对齐 kylin-burner：Joliet 名称上限提升到 103 字符，ISO+UDF bridge 优先按 UDF 读取
- ISO+UDF bridge 标记为只读追加目标，避免只更新 ISO 侧导致 UDF 视图不同步
- 刻录、擦除、修复、读盘和复制期间保持屏幕常亮，避免息屏导致 USB 光驱供电/链路不稳定
- 无光盘时显示“无光盘/请放入光盘”，不再把 SCSI 错误码直接展示给用户
- 通过 SCSI GESN 自动感知托盘/换盘；不支持 GESN 的光驱回退到手动刷新和操作前 probe
- 可覆写介质写入完成后也关闭会话，避免麒麟/桌面系统把已写入的盘识别为空白
- 将空白盘/擦除后可覆写盘/已有 ISO/只读盘的写入规则集中到 DataBurnRules，并按全部介质 profile × status 组合做矩阵测试
- 修复擦除后可覆写盘使用 UDF raw 镜像时被误判为非空白的问题
- 空白盘强制从 LBA 0 写入，避免驱动器残留 NWA/轨道信息
- 修复擦除后的 DVD-RW 因仍报告非空状态而误读 ISO PVD、导致无法写入的问题
- 修复擦除后 DVD-RW 从 LBA 0 写入时误触发已有会话追加起始位置校验的问题
- 固定竖屏使用，避免旋转按钮和横屏重排
- 移除写入格式选择与格式摘要；普通内容自动使用 ISO9660+Joliet+Rock Ridge，超过 4 GB 自动使用 UDF 1.02
- 修复 ISO+UDF bridge 大目录中跨扇区 FID 的 tag location
- 统一 UDF Logical Volume Integrity Descriptor 布局，修正快速/完整擦除和 CD 的 READ DISC INFORMATION
- App 增加操作互斥、Android 13 通知权限请求、备份/迁移禁用规则；清理 DVD+RW 支持说明
- CI 增加 Android Lint；磁盘/应用层清理过时品牌名和文案
- 修复 ISO9660 大目录的目录记录跨越 2048 字节扇区的问题
- 修复 ISO/UDF multi-extent 在非扇区对齐切分时文件数据错位的问题
- 修复 DVD+R DL profile（0x2B）、BD-R RRM 容量、DVD-R/0x0B 数据包写入
- UDF VAT：VAT ICB 放在分区末端，大 VAT 改用 extent 存储；macOS 可挂载
- App 增加 UDF 2.60；空白可覆写盘可选择 UDF；去掉 4 GB 文件导入限制
- ISO9660 Level 3 支持 multi-extent 大文件（超过 4 GB 的文件按 extent 拆分；macOS 不合并，建议用 UDF）
- UDF 2.01/2.50 支持多 extent 文件布局，可写入超过单 extent 上限的大文件
- 写入格式可选择（ISO9660 / ISO+UDF bridge / UDF 1.02 / 2.01 / 2.50 / 2.60 / VAT）
- 支持 UDF 2.50/2.60 的 Metadata Partition，以及 BD-R/BD-RE、DVD-RAM、DVD+R DL 的 profile
- 支持读取 HFS classic（HFS Standard）：APM/裸卷、extents overflow；资源叉显示为 `._名称`
- UDF 读取支持 AED（Allocation Extent Descriptor）链式 allocation descriptor
- HFS+ 支持多叶 Catalog、extents overflow、symlink 目标、硬链接和资源叉
- UDF Metadata Partition 的 Mirror File 复制到独立 extent，生成 Metadata Bitmap File，并按 32 块分配单元布局
- ISO+UDF bridge 支持 Rock Ridge，大目录树把 ISO 元数据移到 UDF 数据之后，不再受 38..255 限制
- 生成 UDF VAT 映像，并向已有映像追加文件（整体重写方式）；大目录的跨块 VAT 登记已修复
- 注：BD-R/BD-RE、DVD-RAM、DVD+R DL、HFS classic 尚未做真机验证

## 0.1.0

- 数据光盘 App 独立为「移刻 / MOBURN」，应用 ID 为 `com.esc.moburn`（新应用）
- 新标识：螺旋轨道 + 琥珀刻线；新的应用图标
- 数据盘引擎拆为 `ucrt-disc-core` 库；App 只依赖库
- 新增“关于与开源许可”入口（GPL-3.0、源码、第三方许可、隐私）
- 写入选项栏固定高度；光盘框更紧凑；容量显示在光盘右侧
- 数据光盘：ISO9660 多会话、DVD-RW 擦除/追记、UDF/HFS+ 读取
