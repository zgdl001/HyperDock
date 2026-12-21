package com.hyperdock.app

import android.util.Log

/**
 * 澎湃 OS 4 原生小窗（毛玻璃圆角浮窗，411dp × 0.70 缩放的那种，不是 AOSP freeform 窄视图）。
 *
 * <p>为什么用 root 命令而不是反射：
 * API 37 上 `android.util.MiuiMultiWindowUtils` 的整个方法表被标成 `domain=platform, api=blocked`，
 * App 进程里 `declaredMethods` 直接返回 0，`VMRuntime.setHiddenApiExemptions` 本身也被 block。
 * 而 `IActivityTaskManager` 的事务 138（`launchMiniFreeFormWindowVersion2`）参数全是基础类型，
 * 正好能用 `service call` 直接喂 —— shell uid 调这个事务不会被拦，绕开整套 hiddenapi。
 *
 * <p>实测参数：`service call activity_task 138 i32 <taskId> i32 <corner> s16 from_recent`
 * 服务端日志：`ATMSImpl: launchMiniFreeFormWindowVersion2 taskId: N cornerPosition: 1 fromRect: null`
 * → `MiuiFreeFormManagerNotifier: action:1 windowState=1 freeFormScale=0.7`
 *
 * <p>两个硬条件（实测，不满足就一定失败）：
 * <ol>
 *   <li>目标 task 必须仍然存活，否则服务端打 `Failed to startMiniFreeformTask`；</li>
 *   <li>屏幕下层必须还有另一个全屏 task，否则小窗起来 20ms 后立刻退回全屏。</li>
 * </ol>
 */
object MiniWindow {

    private const val TAG = "HyperDock"

    const val TRANSACTION = 138

    /** cornerPosition：1 左上 2 右上 3 左下 4 右下 5 顶上中 -1 不贴靠 */
    const val CORNER_LEFT_TOP = 1

    /**
     * 把 taskId 对应的任务转成原生小窗。
     * @return 是否确认进了 freeform（用 dumpsys 后验，不信 service call 的返回值）
     */
    fun open(taskId: Int, corner: Int = CORNER_LEFT_TOP): Boolean {
        if (taskId < 0) {
            Log.w(TAG, "MiniWindow: taskId 无效")
            return false
        }
        val before = freeformTaskIds()
        transact(taskId, corner)
        if (waitFreeform(taskId, 700)) {
            Log.i(TAG, "MiniWindow ok: taskId=$taskId corner=$corner")
            return true
        }
        Log.w(TAG, "MiniWindow 首次未生效：taskId=$taskId before=$before now=${freeformTaskIds()}")
        return false
    }

    /**
     * 带自愈的版本：首次失败先把任务拉回前台（重新分配 taskId）再试一次。
     * @param onRebound 重新解析到新 taskId 时回调（用来更新上层记录）
     */
    fun openWithRetry(app: RootController.RecentApp, context: android.content.Context, onRebound: (Int) -> Unit = {}): Boolean {
        if (open(app.taskId)) return true

        // task 可能已死：用 component 重新拉起，再从 recents 里取回新的 taskId
        val comp = "${app.component.packageName}/${app.component.className}"
        Log.i(TAG, "MiniWindow 重试：重新拉起 $comp")
        RootShell.run("am start -n $comp --activity-reorder-to-front")
        Thread.sleep(420)

        val fresh = RootController.refresh(context).firstOrNull { it.pkg == app.pkg }
        val tid = fresh?.taskId ?: app.taskId
        if (tid != app.taskId) onRebound(tid)

        if (open(tid)) return true

        // 最后一次：把自己（Dock 宿主）也退到后台，确保下层一定有全屏 task
        Log.w(TAG, "MiniWindow 二次失败，放弃 taskId=$tid")
        return false
    }

    fun transact(taskId: Int, corner: Int) {
        val cmd = "service call activity_task $TRANSACTION i32 $taskId i32 $corner s16 from_recent"
        val out = RootShell.exec(cmd).trim()
        Log.i(TAG, "transact: $cmd\n  -> ${out.replace('\n', '|').take(160)}")
    }

    /** 当前处于 freeform 的任务号集合 */
    fun freeformTaskIds(): Set<Int> {
        val out = RootShell.execTimed(
            "dumpsys activity activities | grep -oE 'mode=freeform' -B0 >/dev/null; " +
                    "dumpsys activity activities | grep -E 'Task\\{.*mode=freeform'",
            1200L
        ) ?: return emptySet()
        val re = Regex("Task\\{[0-9a-fA-F]+ #(\\d+)")
        return out.lineSequence()
            .filter { it.contains("mode=freeform") }
            .mapNotNull { re.find(it)?.groupValues?.get(1)?.toIntOrNull() }
            .toSet()
    }

    fun isFreeform(taskId: Int): Boolean {
        val out = RootShell.execTimed(
            "dumpsys activity activities | grep -E 'Task\\{.*#$taskId '",
            1200L
        ) ?: return false
        return out.contains("mode=freeform")
    }

    private fun waitFreeform(taskId: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (isFreeform(taskId)) return true
            Thread.sleep(80)
        }
        return false
    }
}
