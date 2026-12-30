# MuseHand 配对助手

## 无线中继（实验性）

1. 仅在可信、允许设备互访的局域网使用。主手机和助手需要同网，助手需支持 BLE 外设模式。无需 USB 调试。Windows 蓝牙名称如无法发现，请参考下方首次配对第一步。
2. Windows 解压成品包，双击 pair.cmd 并选 2。也可在另一台 Android 手机打开 MuseHand，进入配对页选择「作为备用手机」。
3. 主手机选择「USB、无线中继、蓝牙或配对文件」→「使用无线中继」，仅在主手机输入 SDK 令牌。备用手机扫描主手机的临时码，Windows 则手动输入完整 MH1 连接码（含冒号）。不要发送、截图或保存该码。
4. 主手机打开官方 Muse 的 Devices，允许社区设备并添加助手广播的蓝牙设备。仅确认本人刚发起的配对。提示联网时选择使用当前连接。返回 MuseHand 核对结果。
5. 主手机的配对服务最长运行 150 秒。失败后请检查两端网络、蓝牙名称与权限。取消后重新生成一次性码。访客网络隔离、VPN 或没有私有 IPv4 时可改用 USB。
6. 两端通过临时 TLS 证书指纹和一次性随机值校验连接。蓝牙中继在可信助手上运行，只转发原有 MD01 协议。未验证所有厂商的 BLE 发现兼容性。

## Windows USB 同机配对

适用于 Windows 10/11 x64、支持 BLE 外设模式的蓝牙适配器、Android SDK Platform Tools（adb.exe 在 PATH 或 Android SDK 中）和 USB 数据线。USB 负责连接 MuseHand，蓝牙负责让同一手机上的 Muse 发现电脑。配对完成后电脑可以断开。

## 启动

成品包解压后双击 pair.cmd。源码用户需先安装 Visual Studio Build Tools 的 Roslyn 编译器和 Windows 10/11 SDK，在本目录用 64 位 PowerShell 运行：

    .\build.ps1 -Test

也可用 -Compiler 和 -WinMD 指定 Roslyn csc.exe 和 SDK UnionMetadata 目录中的 Windows.winmd。测试使用模拟设备与本地回环，不需要手机。请勿将令牌输入电脑。

## 首次配对

1. 在私密环境操作。记下设备管理器 → 蓝牙 → 蓝牙适配器 → 属性 → 高级中的原蓝牙名称，临时改为 MuseGadget 加六位十六进制字符，例如 MuseGadgetA1B2C3。关闭再打开电脑蓝牙。无需修改计算机名。
2. 可先运行 .\bin\MuseHandRelay.exe --discover，在 Muse → Devices 开启 Allow community devices，确认能看到该名称，先不要点连接。按 Ctrl+C 结束发现测试。
3. 只接一部手机，开启 USB 调试并仅授权可信电脑。双击 pair.cmd 选择 1。若失败，用 .\bin\MuseHandRelay.exe --usb-check 检查 ADB，用 --check-gatt 检查蓝牙外设支持。
4. 手机 MuseHand → Pair with Muse → USB, Bluetooth or pairing file → Use Muse on this phone。旧版 0.1.2 显示 Mac 也可使用。仅在手机粘贴 SDK token，点 Paste and start。请勿选择 Muse Pair 的二维码入口。
5. 等待广播就绪，在官方 Muse → Devices 添加刚才设置的蓝牙名称。若询问网络，选 Use current connection。不要在系统蓝牙设置中配对。遇到陌生连接立即按 Ctrl+C 取消。切换应用后卡住可将 MuseHand 保持在悬浮小窗。
6. 返回 MuseHand 确认已保存，再拔线。无论成功或失败，都请恢复电脑原蓝牙名并重开蓝牙，关闭 USB 调试，按需撤销调试授权。

## 来源

Windows 中继和测试来自 [eurus0919/musedive-windows-relay](https://github.com/eurus0919/musedive-windows-relay/tree/a8bd37b727de3c9f19ee3258632dec5a197b86a3)，保留 Apache-2.0 许可和声明。本项目新增 PowerShell 构建、启动脚本和 Android 引导。当前集成尚未完成真机配对验证。
