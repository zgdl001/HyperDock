# HyperDock

面向澎湃 OS（HyperOS）的底部快切与拖拽分屏/小窗工具。无需 LSPosed，零第三方依赖。

## 功能

- **底角斜滑呼出**：从左右下角（小白条两侧）向上或斜上滑呼出最近应用 Dock，内核层拦截角区手势，不触发系统回桌面。
- **动态 1–3 行网格**：每行 5 个图标，按后台应用数自动展示 1–3 行，超过 15 个可上下滑动；监听窗口切换静默预刷新，呼出不二次闪烁。
- **单手快捷操作**：
  - **轻点图标**：全屏秒切。
  - **长按拖出**：上区（0–35%）放入上半屏、中区（35–68%）开启澎湃原生小窗、下区（68–100%）放入下半屏；拖回原 Dock 区域内松手取消。
- **双唤醒模式**：默认使用内置底层手势（空闲 0% CPU 唤醒）；也可在设置页关闭内置手势，改用 EdgeX 等第三方手势直接唤起透明入口 `SummonActivity`。

## 适用设备与测试情况

- **环境要求**：已 Root（Magisk / KernelSU / APatch），且需授予悬浮窗权限与无障碍权限。
- **真机实测**：目前**仅在一台真机上测试通过**：
  - **Redmi K60（`mondrian`）** · HyperOS 4.0.2.0 / Android 17（API 37）
- **兼容性说明**：
  - 其他澎湃 OS 机型或版本未实测，不保证直接可用（小窗调用 `activity_task` 事务号 `138`，不同系统版本事务号可能变动；分屏依赖 `ActivityManager.startIntentInSplitScreen`）。
  - 暂不支持横屏模式。

## 使用方法

1. 从 [Releases](../../releases) 下载安装 APK。
2. 打开「HyperDock 设置」（或长按桌面图标进入设置）：
   - 授予 **Root 权限**；
   - 授予 **悬浮窗权限**；
   - 开启无障碍服务 **「HyperDock 悬浮窗口」**（设置页提供 Root 一键写入）；
   - 点击 **启动悬浮层**，并在系统电池设置中允许后台运行。
3. 从屏幕左下角或右下角斜上滑即可呼出 Dock。

## 权限、原理与安全说明

本软件**无联网权限**，不包含任何统计、广告或后台上传逻辑，全部源码公开：

- **Root 权限**：用于读取最近任务（`dumpsys activity recents`）、秒切应用（`am start`）、调用原生小窗（`service call activity_task 138`），以及运行底角触控守护进程 `hd_touchd`。
- **`hd_touchd` 原生守护进程**：通过 `EVIOCGRAB` 独占物理触摸节点并经 `/dev/uinput` 透传非角区事件。C 源码位于 `app/src/main/jniLibs/hd_touchd.c`，仓库内 `app/src/main/assets/hd_touchd` 为静态编译产物；如不放心预编译文件，可用 Zig 自行重编覆盖：
  ```bash
  zig cc -target aarch64-linux-musl -O2 -static -o app/src/main/assets/hd_touchd app/src/main/jniLibs/hd_touchd.c
  ```
- **无障碍服务**：仅用于获取 `TYPE_ACCESSIBILITY_OVERLAY` 窗口层（绕过澎湃 OS 隐藏第三方悬浮窗的限制）及监听 `TYPE_WINDOW_STATE_CHANGED` 预刷新列表。**不读取屏幕内容，不模拟任何点击操作。**

## 免责声明与协议

- 本项目涉及 Root 权限、内核输入设备接管及系统隐藏接口，使用前请自行评估风险。如因使用本软件导致触摸异常（重启手机或强杀本应用即可自动释放接管）、系统不稳定或数据损失，作者不承担任何责任。
- 本项目基于 **GPL-3.0** 协议开源，**完全免费，严禁任何形式的倒卖、二次打包收费或商业售卖**。

<!-- 
## 赞赏支持
如果这个小工具帮到了你，可以请作者喝杯咖啡：
- 爱发电：[待补充链接]
-->