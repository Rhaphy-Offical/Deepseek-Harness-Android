package ai.deepseek.dsh.android.host

/**
 * 启动期 WebView 注入脚本的单一入口（单次 evaluateJavascript）。
 *
 * 设置页导航沿用 DSH 原生实现，PluginUiScript / AccountUiScript **不再拼接进来**；
 * 两个内嵌面板（设备权限 / 内置插件 / 关于）由 INJECT_BRIDGE_JS 自己注入到 [role=dialog]。
 * __DSH_DISABLE_SETTINGS_PANELS__ === true 是全局 kill switch；这里不写该标记，
 * 也不注入旧脚本，避免重复 section / nav 与覆盖外部设置。
 *
 * 保留的脚本：
 * - PluginFetchBridgeScript.SCRIPT：把插件的 `/plugins/dsh-connect-workbuddy/...`
 *   同源请求转给 Worker tunnel；必须在插件 client bundle 之前进入主世界。
 * - INJECT_BRIDGE_JS：__DSH_POST__ / __DSH_NATIVE_DISPATCH__ / __DSH_ACCOUNT__ /
 *   __DSH_PERMISSIONS__ 等桥能力；设置页内「设备权限」与「内置插件」两个面板共用
 *   同一套 dialog 委托和原生内容显示/恢复逻辑。内置插件面板按官方卡片形态复刻
 *   （会话插件 29 项 / 全局插件独立分组），不再走 plugin.manager.* 桥。
 * - JsBridgeScript.SCRIPT：__dsh 运行时（网络/文件/命令），与设置页 UI 无关。
 * - FileActionsScript.SCRIPT：交接文件的三个系统动作入口（右侧栏文件行 + 交付物 chip 兜底）。
 * - PerfFix.SCRIPT：CSS containment + 显式共享节流 observer API（rAF + debounce + Set 去重），
 *   不改动任何既有 observer 的行为，UiLayoutFix 的同步菜单定位保持不变。
 * - UiLayoutFix.SCRIPT：仅修正 portaled 菜单定位，不改设置页内容。
 * - LatestReminderUiScript.SCRIPT：在「设备权限」面板追加 latest_reminder 可选开关；
 *   独立注入，不修改 INJECT_BRIDGE_JS 主体，避免与悬浮窗脚本冲突。
 * - SwipeSidebarScript.SCRIPT：主界面左边缘右滑呼出侧栏、侧栏右边缘左滑收起；
 *   只触发上游自己的 toggle，passive 监听，不改 DOM/CSS。
 * - TouchContextMenuScript.SCRIPT：触摸长按 → 合成 contextmenu（文件树行/tab/链接的右键菜单
 *   在触摸下可达），一次性抑制随后 click；与侧栏 swipe 按起始区域分流，两者都 passive。
 * - TouchFeelScript.SCRIPT：仅 coarse-pointer 下的通用按下反馈、命中区扩框、内层滚动链
 *   收敛与小字下限；不改通用弹层选择器，不改模型菜单定位。侧栏动画优化以独立
 *   style 节点注入，可用 window.__DSH_DISABLE_TOUCH_ANIM_OPT__ 关闭。
 * - DeviceTerminalScript.SCRIPT：Android 上接管右侧栏「新建终端」按钮，打开基于开源
 *   xterm.js + device.shell.exec 的 device-backed 终端浮层（非真 PTY：无 stdin/信号/交互程序）。
 *
 * LoadingUiScript.SCRIPT 不在这里拼接：它必须在 document-start 注入才能覆盖启动黑屏，
 * 由 MainActivity 单独通过 addDocumentStartJavaScript 注册（与设置页无关）。
 */
object InjectedScripts {

    /**
     * 单次注入脚本：外层只做分组，内部 IIFE 依次同步执行。
     * 外层没有声明任何变量，不会与内部脚本的 const/let 作用域冲突。
     */
    // 运行时拼接：常量折叠会生成超过 JVM 64KB UTF-8 上限的字符串常量字段。
    // 所有片段都是不可变字符串，lazy 缓存只复用同一个拼接结果；内容、顺序与
    // 注入点（MainActivity.onPageStarted 的 evaluateJavascript）完全不变。
    val ALL: String by lazy {
        "(function(){\n" +
            // 必须先于插件 client bundle：把 /plugins/* 同源请求转给 Worker tunnel。
            PluginFetchBridgeScript.SCRIPT + "\n" +
            ai.deepseek.dsh.android.MainActivity.INJECT_BRIDGE_JS + "\n" +
            BrandingScript.SCRIPT + "\n" +
            ModelPickerStyleScript.SCRIPT + "\n" +
            LoginScript.SCRIPT + "\n" +
            PreviewAutoStartScript.CAPTURE_SCRIPT + "\n" +
            PluginInstallScript.SCRIPT + "\n" +
            CredentialInputScript.SCRIPT + "\n" +
            JsBridgeScript.SCRIPT + "\n" +
            // 交接文件：右侧栏文件行 / 交付物 chip 的 show in folder / 默认应用打开 / 另存为入口。
            FileActionsScript.SCRIPT + "\n" +
            ai.deepseek.dsh.android.host.PerfFix.SCRIPT + "\n" +
            UiLayoutFix.SCRIPT + "\n" +
            SwipeSidebarScript.SCRIPT + "\n" +
            TouchContextMenuScript.SCRIPT + "\n" +
            TouchFeelScript.SCRIPT + "\n" +
            DeviceTerminalScript.SCRIPT + "\n" +
            SettingsScrollFix.SCRIPT + "\n" +
            LatestReminderUiScript.SCRIPT + "\n" +
            PythonRuntimeScript.SCRIPT + "\n" +
            "})();"
    }
}
