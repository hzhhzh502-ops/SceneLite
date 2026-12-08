# Scene Lite（v0.2）

面向 Redmi K80 Pro（骁龙 8 Elite / Adreno 830）+ HyperOS 的 Scene 风格性能工具。
Kotlin 原生，**零第三方依赖**；Root 通过常驻 `su` 会话，兼容 KernelSU / APatch / Magisk。

## 功能

- **通知显示功耗**：常驻通知标题为「当前应用 · 实时功耗 W」，正文含电流、电压、电池温度，展开后显示 CPU/GPU/FPS/电量。
- **点击通知 → 悬浮菜单**：选择 1.芯片/温度　2.帧率　3.CPU/GPU 占用，对应监控小窗出现在屏幕上，可拖动，右上角 ✕ 关闭，可同时开多个，重启服务后自动恢复。
- **芯片/温度**：读取 `thermal_zone*`，按 CPU / GPU / NPU·DSP / DDR / 电池 / 机身 / 充电 / 基带 / 相机 分组取最高温；App 内可展开全部温区。
- **帧率**：Root 下用 `dumpsys SurfaceFlinger --latency` 估算前台应用 FPS。
- **CPU / GPU 占用**：`/proc/stat` 差分（总占用 + 每核占用与频率）；GPU 读取 Adreno `kgsl-3d0`（占用 + 频率）。
- **后台进程**：Root 列出全部进程（内存、CPU），点击可「强制停止应用 / kill -9 / 应用详情 / 复制进程名」，另有「清理后台」。
  系统关键进程、桌面、输入法、本应用自动保护；系统应用与前台应用需二次确认。
- **设置页**：权限状态、Root 检测、开机自启、**一键诊断**。

## 构建

1. Android Studio（Ladybug 以上）打开本目录，JDK 17，SDK 35。
2. Sync 后直接 Run，或 `Build > Build APK`。release 默认用 debug 签名，可直接安装。
3. 首次打开：授予悬浮窗、通知权限，并在 KernelSU / APatch / Magisk 里允许 Scene Lite 使用 Root。

## ⚠ 尚未实机验证

这份代码是在没有 Java 编译器、Android SDK 的环境里写的，**没有编译过，也没有在真机上跑过**。
首次构建可能出现小的编译错误，把报错贴出来即可快速修。

以下读数依赖 ROM 和内核节点，可能需要适配：

| 项目 | 依赖 | 读不到时 |
|---|---|---|
| GPU 占用/频率 | `/sys/class/kgsl/kgsl-3d0/*` | 显示「—」 |
| 温度分组 | `thermal_zone*/type` 命名 | 未归类的只出现在「全部温区」 |
| 帧率 | `SurfaceFlinger --latency`，图层名按包名匹配 | 显示「—」 |
| 当前应用 | `dumpsys activity activities` | 通知标题只显示 Scene Lite |
| 功耗 | `BatteryManager.CURRENT_NOW × 电压`（无需 Root） | 反映整机电池功率，不是单个应用功耗 |

**排查方法**：设置 → 运行诊断 → 复制，把结果发出来，就能按你机器的真实节点修正。

## 安全

- 所有 Root 命令都是固定模板；包名经正则校验、PID 为整数后才拼接。
- 不读取其他应用私有数据；不做网络请求。
- 「强制停止」会让对应应用立刻退出，请谨慎对系统应用使用。
