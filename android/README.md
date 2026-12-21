# CarWithin Android

**简体中文** · [English](README.en.md) · [CarWithin 项目首页](../README.md)

CarWithin 在同一台 Android 手机上接收系统 CarLife 画面，支持手机预览、触控回传和 Wi-Fi Direct 仪表投屏。

> 本页沿用上游 CarWithin 的 Android 说明，版本号可能滞后。本仓库的 RC401 修改、v3 变更和下载说明请看[项目首页](../README.md)。

## 下载与安装

当前公开版本为 **1.1.0（构建 7）**。下载 APK 后在手机上打开并按系统提示安装。最低安装目标为 Android 8.0（API 26）。同机 CarLife 可使用 OPPO Car+、小米 CarWith、vivo Jovi InCar 或独立百度 CarLife+。本次在 Redmi K30 5G（Android 13）搭配独立百度 CarLife+ 8.9.5 和普通九号五寸仪表验证出画、音乐有声和停止后恢复。其他宿主与机型组合请按实际设备验证。 [下载 APK](https://github.com/xmz28/CarWithin/releases/download/android-v1.1.0/CarWithin-Android-1.1.0.apk) · [发布说明](https://github.com/xmz28/CarWithin/releases/tag/android-v1.1.0)

已安装公开版的用户可从「设置 → 关于 → 检查更新」升级，也可以下载本页 APK 覆盖安装。应用支持检查独立 Android Release 和含 Android 清单的双端 Release。点「下载 APK」会打开浏览器，再由 Android 确认安装。

改善 vivo Jovi InCar 和小米 CarWith 的音频回放、九号断线恢复及 ANT 重连，并新增六个仪表实验档。

## 开始使用

1. 打开手机 Wi-Fi，让仪表进入其投屏或导航互联模式。
2. 在 CarWithin 首页打开「当前输出」，选择仪表类型，扫描并连接自己的仪表。首次扫描按系统提示授予附近设备或位置权限。
3. 回首页点「启动本机 CarLife」。可在「设置 → CarLife → 本机车联组件」保留自动识别或手动选择已安装的组件。按所选组件的提示开始连接，然后返回 CarWithin 查看界面或切换全屏。应用会向已连接的仪表发送画面，后续启动也会尝试重连上次成功连接的仪表。
4. 无画面时，从「当前输出」先测试动态测试图。使用结束后，在首页停止 CarLife。

「设置 → 画面帧率」可选 20、30 或 60 FPS，用于本机 CarLife。实际帧率取决于手机和仪表。其他仪表沿用各自的投屏预设。

在「输出设置 → 显示区域」可以按仪表型号调整四边留白、预览并恢复默认。

### Android 1.0.11 新增实验档

- 本田 NWG150 七寸、极核 AE3／AE3i 五寸（1600×770）、春风 800MT-X 竖屏。
- 凯越 450RR 曼岛一代（亿连 BLE）和凯越 450R 曼岛一代（ThinkerRide）。请按具体车型和仪表协议选择，两个档位分别保留。

高德完整地图位于「设置 → CarLife」，按需开启。仪表出画和触控表现取决于手机车联组件和仪表固件。

### Android 1.0.10 新增实验档

- 本田 NS150LA、NS150GX（25 款）、NS125LA 5 寸 TFT，赛科龙 RT150E。
- 凯越 800X 硬汉、450RR 高性能版，首驱 5 寸 JPEG。首驱 5 寸 H.264 另有独立入口。
- 春风 5 寸、6.2 寸、700MT-ADV、800MT、675SRR、500SR，贝纳利 TRK 502／702／702X。
- 无极 DS800X、SR150C，升仕 368E、368G、703RR，钱江 SRT550。

先选对应仪表档位。使用车机热点的车型，在手机 Wi-Fi 设置加入本车热点后，回到输出设置选择「使用当前 Wi-Fi 热点（AP）」。使用 WLAN 直连的车型，在仪表开启互联后扫描后从列表核对名称和 MAC。画面是否可用取决于仪表固件和实际连接方式。

BMS 继续仅读取数据。1.0.10 完善部分设备的保护、告警及 MOS 状态，补充旧款嘉佰达读取兼容，并支持从骑行记录导出电压 CSV。

### 九号 4.3 寸蓝牙配对

1. 在「连接设置 → 输出设置」选择「九号 4.3 寸」，在「九号车辆配对」中扫描并选择自己的车辆。
2. 等到 App 提示「车机已就绪」，再短按一次 P 键。
3. 回首页启动本机 CarLife。仪表进入导航后，首次需要扫描并选择本车的 Wi-Fi 仪表。后续启动会尝试自动唤醒并使用已关联的仪表。若仪表已经连接，可在停止 CarLife 后手动关联。
4. 若切回九号出行后车辆密钥失效，可使用「重新配对（按 P 键）」。

九号 4.3 寸在收到本次会话的有效心跳后才开始发送画面。已建立的会话连续 4 秒无有效回应时结束投屏。

## 局域网浏览器与 BMS

选择「局域网浏览器」输出，启动 CarLife，用同一局域网的设备打开首页显示的地址。需要接收端播放声音时，在「声音」中选择「随画面传输（Wi-Fi）」。

在「设置 → 电池与 BMS」扫描设备、配置电池卡片或手动记录骑行。新增极核、首驱、凯越和摩托莫里尼档位均为实验档，新增 BMS 设备需真机验证。

## 兼容性

| 设备或功能 | 验证范围 |
|---|---|
| OPPO PHB110，Android 16 | 已验证本机 CarLife 出画与触控 |
| 荣耀 PPG-AN00，Android 17 + 独立百度 CarLife+ 8.6.7 | 已验证本机 CarLife 出画；荣耀内置 `com.baidu.carlife.honor` 是无线转换盒端，不能作为同机宿主 |
| 九号 KZ110 5 寸 | 已验证 OPPO 同机 CarLife 到仪表出画 |
| 九号 4.3 寸 | Redmi K30 5G（Android 13）与一台实车已验证配对、自动唤醒与投屏 |
| 九号 7 寸 | 实验模式，待对应仪表验证 |
| 台铃 4.3 寸、极核 6.2 寸 | 已接入协议预设，待 CarWithin 真机验证 |

## 从源码构建

复现公开 APK 时，从 `android-v1.1.0` 标签取得源码，再用 Android Studio 打开其中的 `android/`。需要 JDK 21 和 Android SDK 37。首次构建由 Gradle Wrapper 下载对应版本和依赖。 [对应源码](https://github.com/xmz28/CarWithin/tree/android-v1.1.0/android) · [源码 ZIP](https://github.com/xmz28/CarWithin/releases/download/android-v1.1.0/CarWithin-Android-1.1.0-source.zip)

```powershell
.\gradlew.bat testDebugUnitTest lintDebug assembleDebug
```

Linux 或 macOS 使用 ./gradlew，参数相同。Debug APK 位于 app/build/outputs/apk/debug/。正式发行包使用发布者自己的发行签名；应用版本和构建号定义在 app/build.gradle.kts。

代码按仓库的 [AGPL-3.0](../LICENSE) 发布。复用模块和第三方文本见 [Android 第三方声明](https://github.com/xmz28/CarWithin/blob/android-v1.1.0/android/THIRD_PARTY_NOTICES.md)。
