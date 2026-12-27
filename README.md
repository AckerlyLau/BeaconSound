# 声桥 PadEar

把 Windows 10 / 11（x64）的系统声音传给 Android 8.0 及以上的平板或手机，再由安卓设备播放到蓝牙耳机、音箱、有线耳机或 USB 声卡。

推荐路径为 **Windows → 局域网 → 安卓平板或手机 → 蓝牙耳机**。只需要耳机与安卓设备配对。电脑可以通过网线连接同一个路由器。

## 第一次使用

1. 解压安装包，在手机或平板上安装 `PadEar.apk`。将蓝牙耳机连接到安卓设备，先播放一段本地音乐，确认媒体声音能到达耳机，然后暂停音乐。
2. 打开「声桥 PadEar」，选「局域网」和「低延迟」。在「播放到」点「更改」，选耳机。选「跟随系统」时可能外放。
3. 点「开始接收」。若系统询问本地网络权限，请允许。允许通知后，可以从通知栏停止接收。
4. 在 Windows 运行 `PadEar.exe`，填入安卓端显示的本机 IPv4 地址和 12 位连接码，点「开始发送」。连接码可以带空格。无需安装 Python、Java 或额外的运行库。
5. 先调低耳机音量。点电脑端「发送测试音」，听到两个不同音高的短音后，正常播放电脑音乐或视频。安卓端会显示实际播放设备和音量波形。
6. 电脑停止发送或连接超时后，安卓端会回到等待状态。在同一次接收期间，可用原码再次发送。点安卓端「停止接收」即可作废连接码。请勿把连接码公开给其他人。

## 后台使用

- Windows 最小化或默认点「×」会隐藏到系统托盘，发送继续。单击托盘图标或再次打开程序可恢复窗口。右键图标可开始或停止发送，选「退出」可关闭程序。取消「关闭时最小化到托盘」后，点「×」也会退出。
- 「开机自启（后台运行）」默认关闭。开启后，当前用户登录 Windows 时程序会在托盘待机，点击「开始发送」后才采集声音。程序只记住上次成功连接的 IP 和偏好设置，不保存连接码。
- 安卓端等待连接也会耗电。锁屏易断连时，点「后台保活」按系统提示允许后台运行。用完请在应用或通知栏点「停止接收」，也可以点系统媒体卡片的暂停或停止按钮。

## 如果只想让耳机出声

默认会复制电脑当前默认播放设备的混音，电脑也会出声。软件不会自动更改电脑的音量、默认设备或安装驱动。独占输出、受保护内容以及指定到其他声卡的程序可能无法采集。

- 外接有源音箱可以把音箱本身的实体音量旋钮调到最低，保留 Windows 媒体音量。
- 需要独立的 Windows 输出选项时，可以自行安装 [VB-Audio 官方 VB-CABLE](https://vb-audio.com/Cable/)，按官方说明重启。先在 Windows「设置 → 系统 → 声音 → 输出」选 **CABLE Input**，再打开声桥发送。让播放器使用默认输出。用完将 Windows 输出改回原扬声器。此驱动未随包提供，未在本机做实测。

## 蓝牙直连备用模式

1. 在 Windows 与安卓系统设置中将电脑和安卓设备配对，另将耳机连到安卓设备。
2. 安卓端选「蓝牙直连」并开始接收，允许附近设备权限，从列表中选电脑。
3. Windows 端选「蓝牙直连」，刷新并选中安卓设备，点「开始发送」。

两种模式均需要电脑端程序。蓝牙直连通过 [Android 公开 RFCOMM 接口](https://developer.android.com/develop/connectivity/bluetooth/connect-bluetooth-devices)传数据，只接受选定的已配对电脑。它不会在 Windows 声音设置里新增蓝牙音箱。Android 的 [A2DP 接收控制接口](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/57b823f4f7/framework/java/android/bluetooth/BluetoothA2dpSink.java)受系统权限限制。双蓝牙链路的并发能力取决于设备和固件。

## 常见问题

| 现象 | 可以尝试的操作 |
| --- | --- |
| 找不到接收端 | 确认两端在同一局域网，地址无误。访客 Wi-Fi 可能隔离设备。确认允许本地网络及设备间 UDP 42868 通信。无需公网端口映射。 |
| 能听见测试音，听不到播放器 | 检查 Windows 默认输出、应用音量混合器和独占模式。切换电脑默认设备后，停止并重新连接。 |
| 耳机无声或输出不符 | 先在安卓系统切换媒体输出。停止接收后重新选择耳机，检查安卓媒体音量和应用音量。指定的设备未生效时应用会先静音，持续不匹配时停止播放。 |
| 声音断续 | 优先用 5 GHz 或 6 GHz Wi-Fi，电脑可改用网线。停止接收后选「稳定」。这会增加缓冲时间。 |
| 锁屏后断开 | 已忽略电池优化时，再点「后台保活」进入应用详情，检查厂商的后台运行或自启动限制。耳机断开或永久失去音频焦点后需重新开始接收。 |
| 看视频有声画差 | 5 毫秒是局域网每包的时长。总延迟还包括 Windows 采集、网络、安卓缓冲和耳机的蓝牙编解码。可对比有线耳机判断哪一段影响最大。 |

## 数据和权限

- 电脑端用 [WASAPI 回环采集](https://learn.microsoft.com/en-us/windows/win32/coreaudio/loopback-recording)，不打开麦克风。默认设备上的通知、通话等声音也可能随混音发送。请只连接自己信任的设备。
- 局域网模式在 Wi-Fi 或以太网的 IPv4 地址监听 UDP 42868。每次开始接收时生成随机连接码，每次断开后更换随机盐，用系统库通过 PBKDF2-HMAC-SHA256 重新派生密钥，用 AES-GCM 验证和加密音频。应用不会把音频存入文件或上传服务器。
- 安卓接收期间使用前台服务、媒体会话和 CPU 唤醒锁。局域网模式从等待连接起尝试持有 Wi-Fi 锁，播放结束会释放音频焦点。Android 17 及以上会请求[本地网络访问权限](https://developer.android.com/privacy-and-security/local-network-permission)。蓝牙直连使用系统已配对列表，无需定位或扫描权限。
- 局域网发送 48 kHz、16 位、双声道 PCM，每包 240 个采样帧。蓝牙使用 [Opus](https://opus-codec.org/downloads/) 128 kbps，每包 20 毫秒。Windows 版内含静态链接的 libopus 1.6.1，许可见 `Opus-LICENSE.txt`。

## 从源码构建

安卓工程使用 JDK 21、Android SDK 37.1、Gradle Wrapper 9.6.0。设置 `JAVA_HOME` 和 `ANDROID_HOME` 后在项目根目录执行。

```sh
./gradlew :app:assembleDebug :app:lintDebug :app:testDebugUnitTest
```

调试 APK 在 `app/build/outputs/apk/debug/`。执行 `./gradlew :app:assembleRelease` 可生成经 R8 优化的未签名包，再用 Android Build Tools 中的 `apksigner` 签名。随附的 APK 采用本机开发证书签名，供个人试用。Windows EXE 未做 Authenticode 签名。

Windows 发送端可在 Ubuntu 上交叉编译。需要 MinGW-w64 POSIX 线程版 C++ 工具链、binutils、make、curl、tar 和 sha256sum。

```sh
./windows/build.sh
```

脚本校验并编译 libopus，输出 `dist/PadEar.exe` 和 `windows/build/probe.exe`。可用环境变量 `OPUS_DIR` 指向已为 Windows x64 编译的 libopus 1.6.1 源码目录。测试程序先校验 44.1 kHz 采样率转换，再生成 4 秒测试音。设置 `PADEAR_PROBE` 为该程序的绝对路径，或指向能传递两个命令行参数的 Wine 启动脚本，运行下列命令可启用跨端测试。

```sh
./gradlew :app:testDebugUnitTest --rerun
```

测试覆盖收包、错误数据、重复包、短缺口补静音、队列长度、蓝牙分帧、模拟 AudioTrack、前台服务无网络退出与手机和平板界面。本次还在 Wine 11 和独立虚拟声卡上运行成品 EXE，验证左右声道、测试音和停止操作。没有连接安卓真机，实际蓝牙耳机路由、双蓝牙并发、Windows 真机兼容性和端到端延迟仍需实测。
