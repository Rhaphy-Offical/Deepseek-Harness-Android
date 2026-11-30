# 悬浮窗：系统冲突排查 + 返回键 + 边缘吸附

日期：2026-11-30。范围：`bridge/FloatWindowService.kt`、`DshApplication.kt`、`AndroidManifest.xml` 静态分析 + 源码修改。
本次**未构建、未安装、未 adb、未真机操作**（按要求由主 agent 统一验证）。

---

## 0. 结论摘要（首要问题：与系统冲突）

**真正的冲突源是窗口可聚焦**：`attachWindow()` 原来只给了 `FLAG_NOT_TOUCH_MODAL | FLAG_LAYOUT_NO_LIMITS`，
没有 `FLAG_NOT_FOCUSABLE`。`TYPE_APPLICATION_OVERLAY` 窗口一旦可聚焦，就会从前台 Activity 手里抢走
**全局按键焦点**。因为 overlay 不是 Activity、View 里也没有任何 BACK 处理，系统把 BACK 派发给这个
窗口后就石沉大海——用户看到的就是"返回键被吞 / 悬浮窗与系统冲突"。这是唯一能在静态代码里确认的
根因（全文 grep 确认：服务里原本没有 `KEYCODE_BACK` / `dispatchKeyEvent` / `setOnKeyListener`）。

次要冲突源：`FLAG_LAYOUT_NO_LIMITS` + 拖动时无边界钳制，窗口可被拖到屏幕外或压到状态栏区域，
表现为"窗口消失 / 和系统栏打架"。

已按"最小系统干扰"原则修复：Logo 态窗口**永远不可聚焦**；只有用户主动展开聊天面板时才临时可聚焦
（这是 overlay 接收 BACK 的唯一途径），收起/销毁立即恢复。

---

## 1. 系统冲突逐项排查

| # | 方向 | 静态结论 | 处理 |
|---|---|---|---|
| 1 | 窗口 type | `TYPE_APPLICATION_OVERLAY`（O+ 正确）；`minSdk=28 / targetSdk=35`，不存在旧 `TYPE_PHONE` / `TYPE_SYSTEM_ALERT`，无 O+ 抛异常风险 | 保持 |
| 2 | flags：`FLAG_NOT_FOCUSABLE` | **缺失**：overlay 抢焦点 → BACK 被吞、其它 App 收不到按键 | **新增**；Logo 态常驻，展开态临时清除，收起恢复 |
| 3 | flags：`FLAG_LAYOUT_NO_LIMITS` | 允许窗口越界，拖动无钳制 → 可拖出屏幕/覆盖系统栏 | **移除**；拖动 `ACTION_MOVE` 里 `clampToScreen()` 全程钳制 x/y（留 12dp 边距） |
| 4 | flags：`FLAG_FULLSCREEN` / `FLAG_SHOW_WHEN_LOCKED` / `FLAG_WATCH_OUTSIDE_TOUCH` | 均未使用 → 不会全屏遮挡、不会在锁屏显示、不会滥用外部触摸 | 保持不加（`WATCH_OUTSIDE_TOUCH` 会把点输入法键盘也当成 outside，易误收起，故不加） |
| 5 | `FLAG_NOT_TOUCH_MODAL` | 已存在 → 窗口外的触摸透传给其它 App | 保持 |
| 6 | SYSTEM_ALERT_WINDOW 权限 | Manifest 已声明；`show()` 与 `onStartCommand(SHOW/RESUME)` 均在 `addView` 前用 `Settings.canDrawOverlays()` 复查；`addView` 有 try/catch，失败走 `lastError` + `stopSelf` | 静态无问题；权限运行中被撤销需真机 logcat（见 §4） |
| 7 | z-order / 系统栏 | `TYPE_APPLICATION_OVERLAY` 位于状态栏、导航栏、输入法、Keyguard 之下；配合移除越界 flag + 拖动钳制，不会主动盖住系统 UI | 已加固 |
| 8 | 输入法 | 原来 overlay 可聚焦且常驻，输入框获得焦点时系统焦点归属混乱；`SOFT_INPUT_ADJUST_PAN` 对无 Activity 归属的 overlay 可能平移窗口 | 收起时 `view.findFocus()?.clearFocus()` + 恢复 NOT_FOCUSABLE；`ADJUST_PAN` 暂保留，列为真机假设 |
| 9 | 前台服务（Android 15/16） | Manifest 有 `FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_SPECIAL_USE`、`foregroundServiceType="specialUse"` 及 `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`；`promoteToForeground()` typed 失败会 fallback 到旧 API | **加固**：`promoteToForeground()` 返回 Boolean，两次都失败则**不 addView** 并 `stopSelf()`，避免后台窗口被系统回收造成闪现/崩溃 |
| 10 | 生命周期：重复 addView | PAUSE/RESUME 只 detach/attach；`windowView == null` 守卫防重复；`detachWindow()`/`onDestroy()` 会取消吸附动画并清状态 | 静态无问题 |
| 11 | 生命周期：PAUSE/RESUME 异步竞态 | `onActivityPaused` 发 RESUME、`onActivityResumed` 发 PAUSE；若 RESUME 晚到，窗口会挂回**自己 App 前台界面/系统弹窗之上** | **修**：`ACTION_RESUME` 里 `foregroundCount > 0` 时直接跳过 attach |
| 12 | 生命周期：配置变更旋转 | Activity pause→resume 瞬间 `foregroundCount` 归零，悬浮窗闪一下并与自己界面抢焦点 | **修**：`onActivityPaused(activity)` 收到 Activity，`isChangingConfigurations` 时跳过这一轮显示；计数仍正常归零，不会卡死 |
| 13 | BACK 键分发 | 无原有 key listener；根因是 #2 的焦点抢占 | 见 §2 |

---

## 2. 返回键修复

- `attachWindow()` 给根 View 设置 `OnKeyListener`：**仅当 `!collapsed` 且 `ACTION_UP` 且 `KEYCODE_BACK`**
  时 `setExpanded(false)` 并返回 `true`；其余一律返回 `false`（不吞其它按键）。
- `setExpanded(true)`：清掉 `FLAG_NOT_FOCUSABLE`，`view.requestFocus()`，让根布局持有按键焦点以稳定接收 BACK。
- `setExpanded(false)`：恢复 `FLAG_NOT_FOCUSABLE`、`clearFocus()`，把 BACK 交还系统。
- Logo 态窗口从一开始就是 `FLAG_NOT_FOCUSABLE`，**根本收不到任何按键**，BACK 直达前台 Activity。

**权衡（交给主 agent 决策）**：展开面板时 overlay 必须临时接管按键焦点，这是非 Activity 窗口接收 BACK
的唯一方式。若实测认为"展开态抢焦点"仍属冲突，可一行回退：在 `setExpanded()` 里删除 flag 切换
（让 `FLAG_NOT_FOCUSABLE` 恒定），并移除 `OnKeyListener` —— 代价是 BACK 不再收起面板（改用 × / 拖手柄）。

---

## 3. 边缘吸附

- `attachDrag()` 的 `ACTION_UP`：`moved == true` 时调用 `snapToEdge()`；`ACTION_CANCEL` 同样吸附，
  避免手势被打断后窗口停在屏幕外。
- `snapToEdge()`：取 `margin = 12dp`、`leftX = margin`、`rightX = screenWidth - viewWidth - margin`；
  以两者中点为阈值，`params.x <= 中点` 吸左否则吸右。
- 动画：`ValueAnimator.ofInt(from, target)`，`220ms` + `DecelerateInterpolator`，每帧
  `windowManager.updateViewLayout()`；下一次 `ACTION_DOWN`、`detachWindow()`、`onDestroy()` 都会取消动画。
- 展开态拖动会把 `anchorX/anchorY` 更新为吸附落点，所以 × 或 BACK 收起后 Logo 仍停在吸附的边缘，
  不会跳回旧坐标；吸附后点击展开照常工作（宽度变化后 `clampToScreen()` 再夹一次）。
- 仅水平吸附；垂直位置保留用户松手位置（已在拖动时钳制在屏幕内）。

---

## 4. 验证方式（静态已做 / 真机待主 agent）

静态已完成：
- 全量 grep 确认无 `KEYCODE_BACK` / `dispatchKeyEvent` / `setOnKeyListener` 残留冲突处理，无旧窗口 type。
- 人工复核 Kotlin import、类型、lambda 接收者、companion 字段可见性。
- 确认 Manifest 权限/服务声明齐全；`DshApplication` 回调签名与 `onActivityPaused(activity)` 匹配。

建议主 agent 真机验证（本次未执行）：
1. Logo 态在其它 App 按 BACK → 前台 App 正常返回，不再被吞。
2. 点 Logo 展开 → 按 BACK 面板收起；再按一次 BACK → 前台 App 正常返回。
3. 把 Logo / 面板拖到屏幕中间松手 → 平滑吸附到最近左右边缘；反复拖动不丢窗口。
4. 吸附后点 Logo 展开 → 面板贴边显示，输入框可点击、键盘可弹出。
5. 后台切前台 / 旋转屏幕 → 悬浮窗不闪现在自己界面或系统弹窗之上。
6. logcat 过滤 `DshFloatWindow`：确认无 `BadTokenException`、无反复
   `startForeground(specialUse) failed`、无 `updateViewLayout(...) failed`。
7. 展开态弹出输入法 → 面板不被顶出屏幕/输入框不被遮挡。

---

## 5. 限制与需真机验证的假设

- 未真机验证（按时间盒与边界要求）。以上"修复"均为静态分析 + 源码改动。
- **展开态焦点接管**是 BACK 收起的前提；若仍被判定为冲突，按 §2 的回退方案处理。
- `screenBounds()` 使用 `DisplayMetrics`（整块屏幕），未考虑分屏窗口边界与输入法高度；
  横竖屏切换后吸附阈值会按新宽度重算（每次 ACTION_UP 实时取）。
- 未加 `FLAG_WATCH_OUTSIDE_TOUCH`：担心点击输入法键盘被当成 outside 触摸而误收起面板；
  若需要"点外部自动收起"可在真机确认后单独加。
- `SOFT_INPUT_ADJUST_PAN` 对 overlay 的实际行为需真机确认；若键盘顶飞面板，改为
  `SOFT_INPUT_ADJUST_NOTHING` 并自行上移 y。
- 运行期权限被撤销（用户关掉悬浮窗权限）后的窗口回收行为需 logcat 确认；当前代码路径会
  捕获 `addView` 异常并停止服务，不会伪造成功。

## 6. 改动文件

- `bridge/FloatWindowService.kt`：窗口 flags、`OnKeyListener`、`setExpanded` 焦点切换、
  `attachDrag` 钳制+吸附+动画、`snapToEdge()`、`promoteToForeground()` 返回值与守卫、
  `ACTION_RESUME` 前台守卫、`onActivityPaused(activity)` 配置变更守卫。
- `DshApplication.kt`：`onActivityPaused` 回调用把 Activity 传给悬浮窗服务。
