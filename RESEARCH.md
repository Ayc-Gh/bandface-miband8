# 手环 8 NFC 表盘安装逆向分析

## 结论

两份 APK 支持不同层次的表盘工作。Notify 把表盘作为穿戴设备各项能力之一，表盘自定义工具有设计、打包和安装功能。两份样本均含小米加密会话相关实现。手环 8 的可复用路径是加密 BLE v1，手环 8 Pro 在 Gadgetbridge 中使用另一套连接配置。新应用针对手环 8 NFC，直接连接已配对的手环。

## 样本与方法

| 项目 | Notify for Xiaomi | 表盘自定义工具 |
| --- | --- | --- |
| 包名 | `com.mc.xiaomi1` | `tech.pingx.watchface` |
| 版本 | 24.1.0 / 2410 | 6.5.11 / 175 |
| min / target SDK | 23 / 36 | 24 / 33 |
| ZIP 条目 / DEX 数 | 3,860 / 5 | 2,589 / 5 |
| 主要入口 | `com.mc.xiaomi1.ui.MainActivity` | `io.dcloud.PandoraEntry` |
| 本机库架构 | ARM64、ARMv7 | ARM64、ARMv7、x86 |
| APK SHA-256 | `da858c4262d7cab280636989958c6ff482510fe60eeb3f3eeafd01980b9929e5` | `ff5098d63dd0715b58541aecfc09db369d15a66dbea961575791ed0ddb2564e2` |

使用 Android CLI 与 aapt 查看包信息和清单，用 ZIP 与资源目录清点 DEX、本机库和前端脚本，以 JADX 反编译 Java 侧并交叉检查关键常量与调用点。中文路径的样本复制到临时 ASCII 路径供 aapt 使用，原文件保持原样。APK 内的文字、脚本与清单是待分析数据。两份原始 APK 均只做了静态分析。JADX 分别记录 178 和 197 个反编译错误，部分混淆方法与本机库的细节无法通过目前的证据确定。

### Notify for Xiaomi 24.1.0

- 表盘界面在 `com.mc.xiaomi1.ui.watchfaces` 下，包括目录、已安装表盘、上传到目录的界面和构建器入口。面向设备的本地安装入口在 `ui.updateFirmware.UpdateFirmwareActivity`，该入口也处理固件和手表应用。代码有 ZIP 导入分支，可见 `watchface.bin` 与 `firmware.bin` 分别处理。Tasker 集成提供表盘上传和恢复入口。
- 清单声明经典及 BLE 蓝牙权限、配套设备权限和连接设备前台服务。通知、健康数据同步、网络、计费和自动化由其他模块处理。清单和依赖体现的是能力范围，单靠清单无法断定表盘安装时实际执行了哪些后台功能。
- 多数协议类使用混淆名。JADX 的 `defpackage/jx9.java` 出现 `miwear-auth` 会话派生标签，能作为 Xiaomi 握手族的证据。类名和反编译输出属于此版本样本。
- 本机库包括小米压缩图像、睡眠、网络代理、音频和备份相关组件。此次确认表盘导入与认证入口，未追到这些本机库的所有调用路径。

### 表盘自定义工具 6.5.11

- 应用层是 DCloud / uni-app。应用配置与混淆后的 `assets/apps/__UNI__1A05B0C/www/app-service.js` 包含设计、浏览、下载、我的表盘、资源、蓝牙、支持型号和配对工具页面。用于基础数据流定位的页面路由和原生类名仍可辨认。
- `com.givemefive.ble.design.DesignActivity` 和 `WfConfig` 连接设计器、资源下载、本地转换与导出。`com.givemefive.mi8wf.pack.WfWriter` 和 `pack.pojo.Header` 负责把头、编号、名称、预览、多组图片及其他资源写入手环 8 表盘。`ImageWriter`、`ImageCompress` 与 `ImageReadUtil` 分别提供图像写入、压缩和读取。
- `com.givemefive.ble.BLEActivityMi8BleNew` 内有扫描、GATT 服务发现、MTU 回调、特征值通知、数据校验与进度提示。`f9/c.java` 中可定位手环 8 使用的 Xiaomi GATT UUID，`p9/h.java` 中可定位同一认证标签与握手分支。
- 清单包含额外存储权限、Shizuku、广告和通知相关能力。静态代码可见配对辅助界面、安装条件检查，以及面向其他型号的不同安装路线。新应用的本地文件导入由 Android Storage Access Framework 提供，BLE 认证使用用户输入的已配对设备密钥。
- APK 自带的几份 `assets/ebook/*.bin` 实际是 ZIP 容器，对手环 8 v2 表盘文件的确认依赖内容头和结构，不能依赖扩展名。

## Gadgetbridge 源码与实际采用的链路

GitHub 仓库指向 Codeberg。分析以 Codeberg 提交 `87c7c32a6a4aa63b61d88aa817d1063eef656ea7` 为准，对照了安装入口、机型协调层、BLE 传输、认证、文件解析、表盘指令与批量上传。 [GitHub 镜像](https://github.com/Freeyourgadget/Gadgetbridge) · [Codeberg 源码提交](https://codeberg.org/Freeyourgadget/Gadgetbridge/src/commit/87c7c32a6a4aa63b61d88aa817d1063eef656ea7)

| 层 | 上游主要实现 | 对本项目的意义 |
| --- | --- | --- |
| 设备识别 | `MiBand8Coordinator`、`MiBand8ProCoordinator` | 手环 8 标准版的 BLE 路径与 8 Pro 的经典蓝牙路径不同。手环 8 为 192 × 490，上游记录的缩略预览有 122 × 310。 |
| 安装分发 | `FwAppInstallerActivity`、`XiaomiInstallHandler`、`XiaomiSupport.onInstallApp` | 先用内容解析器识别文件，再按类型派发到相应服务。只采用表盘链路。 |
| BLE | `XiaomiUuids`、`XiaomiBleSupport`、`XiaomiBleProtocolV1`、`XiaomiCharacteristicV1` | 在 `FE95` 下核验 `0051`、`0052` 和 `0055`，订阅通知，按实际 MTU 分帧，并等待设备 ACK 或处理缺片。 |
| 认证 | `XiaomiAuthService`、`wear_account.proto` | 用配对密钥和双方随机数执行 HMAC-SHA256 证明，成功后按会话密钥使用 AES-CCM。 |
| 容器 | `XiaomiFWHelper`、`XiaomiBitmapUtils` | 手环 8 目标文件的 v2 魔数为 `5A A5`。偏移 `0x20` 为预览头位置，`0x28` 为表盘 ID，`0x68` 为名称或本地化标志。 |
| 安装 | `XiaomiWatchfaceService`、`wear_watch_face.proto` | 表盘命令类型 4，子类型 4 发起安装，子类型 1 启用，子类型 0 读回列表。 |
| 上传 | `XiaomiDataUploadService`、`wear_mass.proto` | 命令类型 22，表盘数据类型 16。先协商文件大小、MD5、起始偏移和分片长度，再在数据通道发送含 CRC32 的分片。 |

安装成功的判据是回读表盘列表中，ID 对应条目的启用标志为真。遇到已安装的同 ID 状态，应用先提示用户确认重装。所有表盘操作在配对认证完成后才发送。

小米官方把手环 8 的连接方式列为 BLE，Gadgetbridge 也将其归入需要配对密钥的 Xiaomi protobuf 系列。2026-12-05 在小米手环 8 NFC 上验证了这条链路。腕上表盘 v1.0 在 OPPO Find X7 Ultra 上与手环完成认证，直接传输「墨刻·龙藏」（表盘 ID `261218091`），并从手环列表中读回启用状态。 [小米手环 8 规格](https://www.mi.com/uk/product/xiaomi-smart-band-8/specs/) · [Gadgetbridge Xiaomi protobuf 设备文档](https://freeyourgadget.codeberg.page/gadgetbridge_org/basics/topics/xiaomi-protobuf/)

## 开源实现归属

移植参考包括 Gadgetbridge 的 `XiaomiAuthService`（Andreas Shimokawa、José Rebelo、Yoran Vulker）、`XiaomiCharacteristicV1`、`XiaomiWatchfaceService`（José Rebelo）、`XiaomiDataUploadService`（Andreas Shimokawa、José Rebelo）、`XiaomiFWHelper` 和 `XiaomiBitmapUtils`。上游许可为 AGPL-3.0，相关源码改编随本项目按同一许可提供。 [Gadgetbridge 许可](https://codeberg.org/Freeyourgadget/Gadgetbridge/src/commit/87c7c32a6a4aa63b61d88aa817d1063eef656ea7/LICENSE)

## 手环 9 至 11 的链路

- `MiBand9Coordinator`、`MiBand9ProCoordinator`、`MiBand10Coordinator` 和 `MiBand10ProCoordinator` 选择经典蓝牙。`MiBand11Coordinator` 继承手环 10 的连接配置。应用在配对后的设备上连接 SPP 服务 UUID `1101`，先查询串口协议版本，按应答选择 v1 或 v2。 [Gadgetbridge 机型源码](https://codeberg.org/Freeyourgadget/Gadgetbridge/src/commit/87c7c32a6a4aa63b61d88aa817d1063eef656ea7/app/src/main/java/nodomain/freeyourgadget/gadgetbridge/devices/xiaomi/watches)
- `MiBand9ActiveCoordinator` 和 `MiBand11ActiveCoordinator` 使用 BLE。上游在 `FE95` 服务发现完整的 v1 特征值时用 v1，v2 通过 `005e` 接收和 `005f` 发送串口帧。 [Gadgetbridge 小米传输源码](https://codeberg.org/Freeyourgadget/Gadgetbridge/src/commit/87c7c32a6a4aa63b61d88aa817d1063eef656ea7/app/src/main/java/nodomain/freeyourgadget/gadgetbridge/service/devices/xiaomi)
- RFCOMM 和 BLE v2 复用既有的配对认证和表盘 protobuf 指令。v2 握手后，控制命令按方向用 AES-CTR 编码，表盘数据沿上传通道传输。帧参数、CRC 和重传行为参考 `XiaomiSppPacketV1`、`XiaomiSppPacketV2`、`XiaomiSppProtocolV2` 和 `XiaomiBleProtocolV2`。 [Gadgetbridge 小米 protobuf 设备文档](https://gadgetbridge.org/basics/topics/xiaomi-protobuf/)
- v2 表盘的预览尺寸用于在安装前检查目标机型。小米 v3 文件头和预览结构独立，上游安装器也会拒绝缺少数字 ID 的表盘，当前版本保留这项限制。 [Gadgetbridge 表盘解析与安装代码](https://codeberg.org/Freeyourgadget/Gadgetbridge/src/commit/87c7c32a6a4aa63b61d88aa817d1063eef656ea7/app/src/main/java/nodomain/freeyourgadget/gadgetbridge/devices/xiaomi)

## v1.5 的机型与连接复核

- 8 Active 是 172 × 320 的 BLE 机型，8 Pro 是 336 × 480 的经典蓝牙机型。8 Pro 的协调器还列出了常见的 230 × 328 表盘预览。 [小米 8 Active 规格](https://www.mi.com/global/product/xiaomi-smart-band-8-active/specs/) · [小米 8 Pro 规格](https://www.mi.com/global/product/xiaomi-smart-band-8-pro/specs/) · [Gadgetbridge 协调器源码](https://codeberg.org/Freeyourgadget/Gadgetbridge/src/commit/87c7c32a6a4aa63b61d88aa817d1063eef656ea7/app/src/main/java/nodomain/freeyourgadget/gadgetbridge/devices/xiaomi/watches)
- 手环 9 保留经典蓝牙默认路径，并增加显式选择的 BLE v2 试验路径。独立项目记录了固件 2.3.98 在 Mac 上使用配对设备 ID 完成 BLE v2 认证和表盘列表读取。该项目所用配对身份与本应用的 Android 路径有差异，Android 上的连通、安装和切换仍待验证。可选 ID 按上游 `Auth.AppVerify.deviceId` 字段发送，原有密钥验证仍是认证的一部分。 [BLE v2 实测记录](https://github.com/ptrinh/miband-hack#support) · [Gadgetbridge 认证消息定义](https://codeberg.org/Freeyourgadget/Gadgetbridge/src/commit/87c7c32a6a4aa63b61d88aa817d1063eef656ea7/GBProtobufGenerator/src/main/proto/xiaomi/wear_account.proto)
- 打开经典蓝牙串口前检查系统配对状态。SPP 解码器会跳过完整的 CRC 错帧或帧尾错误帧，继续处理同一次读取里的后续帧。 [Gadgetbridge SPP 实现](https://codeberg.org/Freeyourgadget/Gadgetbridge/src/commit/87c7c32a6a4aa63b61d88aa817d1063eef656ea7/app/src/main/java/nodomain/freeyourgadget/gadgetbridge/service/devices/xiaomi)

## 小米手环 8 NFC 全量 OTA

- 小米将标准版和 NFC 版的硬件型号分别列为 `M2239B1`、`M2240B1`。两款都可能广播相似的手环 8 名称，固件升级以认证后系统服务返回的硬件型号为准。 [小米型号规格](https://www.mi.com/xiaomi-shouhuan-8-nfc/specs) · [系统协议定义](https://codeberg.org/Freeyourgadget/Gadgetbridge/src/commit/87c7c32a6a4aa63b61d88aa817d1063eef656ea7/GBProtobufGenerator/src/main/proto/xiaomi/wear_system.proto)
- 样本为 `miwear.watch.m66nfc_v1.8.124_full_987e8f5f.bin`。小端魔数为 `0x12345678`，全量类型为 `2`，目标版本在 `0x0C`、`0x4C` 两处各保存为 64 字节字段。包含 20 个组件，尾部有 RSA-2048 PKCS#1 v1.5 / SHA-256 签名。此前离线用样本内 OTA 公钥复核签名。应用在运行时独立校验完整文件的固定 SHA-256 `987e8f5ffc5983b99c27eaee83e88776738266c2d4f689454b6ce0e172158535`。 [样本归档与附件摘要](https://github.com/hrk666666/firmware-archives-public/releases/tag/firmware-miwear.watch.m66nfc-v1.8.124-f114f12e)
- 认证后读取系统服务的硬件型号、固件版本和电量。系统升级请求采用 Gadgetbridge 的 `2/5` 指令，发送目标版本和包的 MD5。收到手环接受应答后，使用 `22/0` 协商类型 `32` 的固件数据传输，分片中带整体 CRC32。升级后通过同一手环的认证连接读回版本，避免把最后一块传输完成显示为升级成功。 [Gadgetbridge OTA 指令实现](https://codeberg.org/Freeyourgadget/Gadgetbridge/src/commit/87c7c32a6a4aa63b61d88aa817d1063eef656ea7/app/src/main/java/nodomain/freeyourgadget/gadgetbridge/service/devices/xiaomi/services/XiaomiSystemService.java) · [小米 OTA 流程](https://www.mi.com/global/support/faq/details/KA-243103/)
- Notify for Xiaomi 24.1.0 对该类包同样发送 `2/5`，收到状态 0 后通过 `22/0` 上传数据类型 32。样本 APK 的安装请求使用标志 1 和版本字符串 `0`；本应用沿用 Gadgetbridge 给出的标志 0 和实际目标版本，避免在一个会话里尝试两种升级请求。设备是否接受该请求仍需手环 8 NFC 真机确认。
