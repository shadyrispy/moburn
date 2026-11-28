# 移刻 / MOBURN 隐私政策

生效日期：2026-11-28

本应用（移刻 / MOBURN，应用 ID `com.uyatame.cdripper.data`）在处理数据光盘时只在你的设备本地运行。

- **不收集、不上传个人数据**：应用没有 `INTERNET` 权限，不包含广告或分析 SDK，不建立账号。
- **USB 光驱与光盘**：通过 Android USB Host 访问外接光驱，用于识别光盘、读取和刻录；这些信息只在本机处理。
- **文件**：你通过 Android 系统文件选择器选择的文件/文件夹只用于待刻录队列和复制；应用不申请存储权限，也不上传文件。
- **通知与前台服务**：刻录/擦除时显示进度通知并使用前台服务、唤醒锁，防止操作中断；不读取通知内容。
- **权限**：USB Host、通知、前台服务（dataSync）、唤醒锁；文件访问通过系统 SAF。
- **第三方组件**：AndroidX、Jetpack Compose、Kotlin、kotlinx.coroutines、DocumentFile（Apache-2.0）；数据盘引擎（UCRT，GPL-3.0）。详见 `THIRD_PARTY_NOTICES.md`。
- **联系**：https://github.com/shadyrispy/moburn/issues
- 本政策更新时会在仓库中修改本文件并更新生效日期。

如果你对隐私有疑问，请通过上面的链接联系。
