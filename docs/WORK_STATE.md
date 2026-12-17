# 2026-12-17 全项目 bug 检查修复（注入桥形状修正 + 上传真实目录时序/范围修复）
- **基线**：`_build_hud_live.log` BUILD SUCCESSFUL；真机无崩溃（logcat 无 FATAL，chromium ffmpeg 像素格式报错为 dsh-pet 视频帧 benign）；`write` 工具原子写旧缺陷已被上游 `__DSHA_DIRECT_WRITE__` 旁路覆盖（`worker.ts:66` 置 true，产物 `worker-DT6vRX99.js` 含 `__DSHA_DIRECT_WRITE__=!0`），无需再修。
- **修复 ①（HANDOFF §11-10 遗留，真缺陷）**：`MainActivity` 注入的 `dshDesktop.shortcuts` 返回形状不符上游 `DesktopShortcutsApi` —— `get` 缺 `sequence/document/status`（配置永不生效），`edit` 缺 `snapshot` 字段导致 `result.snapshot.sequence` TypeError。现按上游形状返回：读=「就绪 + 全默认」快照（`revision:'android-no-preference'`、空 profiles），写=如实 `write-failed`，`subscribe` 补正。
- **修复 ②（同上）**：`dshDesktop.updates.channels` 形状不符 `DesktopChannelState/ChangeResult` —— `get` 补 `packagedChannel/changing`，`set` 改为 `{kind:'failed',state,reason:'apply'}`（Android 无应用内更新通道，如实失败）。
- **修复 ③（御主中途指示：上传文件应反映真实目录）**：`publishPickedPaths` 两处真缺陷——① **时序竞态**：登记 `__DSH_PICKED_PATHS__` 的 `evaluateJavascript` 是异步的，但文件结果立即 `onReceiveValue` 交给页面，页面可能先读空路径把工作区内文件降级成纯附件（AI 拿不到真实路径）；现改为登记完成（或 300ms 兜底）后才交付，`onReceiveValue` 保证只调一次（`deliverChooserAfterPaths`）。② **范围过窄**：只认「当前选中」工作区，其它已授权工作区里的文件查不到路径；现改用 `DirectoryPicker.authorizedPaths()` 全量多根判定（与工具侧多根包含检查同口径）。工作区外文件维持不登记（走上传通道，避免伪造读不到的路径）。
- **WorkBuddy 积分倍率**：本轮 PC 实测上游 `/v3/config` 对 `WorkBuddyAI/5.13.1 / 5.12.3 / 5.11.4`（官方更新日志最新版本，2026-12-10/12-04）均返回 200——此前试过的 5.16.0 是不存在的版本号。御主确认倍率已修复，本项闭环。
- **验证**：`assembleDebug` BUILD SUCCESSFUL（35s）；APK classes3.dex 含全部四处新串（`android-no-preference`/`packagedChannel`/`write-failed`/`deliverChooserAfterPaths`）；`adb install -r` Success（设备 20042969）；装机后 adb 恢复无障碍（`enabled_accessibility_services` 回写成功、dumpsys 绑定正常）；应用重启 Worker 正常（modules=982、overlays=4）；CDP 真机实测：`shortcuts.get/edit`、`updates.channels.get/set` 均返回上游正确形状、无 TypeError。
- **已知限制**：上传真实目录链路的端到端（真选一次文件看引用带路径）未做——需在设备上手动选一次文件验证；shortcuts 写为如实 write-failed（Android 无桌面快捷键持久化后端），自定义绑定不可持久化。

# 2026-12-06 「图片只能读一次」回归修复（read-once）：根因 = Worker VFS createReadStream 读错字节 + 本方引入的两处偏离
- **现象**（BUG 报告第八节，真机复现）：同一图片首次 read_image 成功、第二次必报 `Stored attachment failed integrity verification`（ATTACHMENT_CORRUPT）；历史样本全部同样失败。
- **定位方法**：给 store.ts 全部 4 处同文案校验点加唯一 `[site=…]` 标签重建装机 → 真机报错自证触发点为 **publish-existing（发布前预检的 digestFile）**，而非 readImageFile。
- **根因链**（两层）：
  1. **Worker VFS 的 `createReadStream` 对已存在对象读出错误字节**（磁盘对象 sha 实测正确、readFile 路径首读正确，唯独流式读出错）→ `digestFile()`（上游用 createReadStream 实现）在 Worker 上不可信；
  2. 本方 12-06 上午的两处改动放大了它：①「发布前 objectExists+digestFile 预检」让每次重复保存都走这条坏路径；② alias 改 `link()` 硬链接使 objects/files 两名共享 VFS 节点，进一步暴露流读取缺陷。
- **修复**（回归上游语义 + 一处机制级替换）：
  1. `digestFile()` 改用 **readFile 整读**（对象受 admission 字节上限约束，整读安全；readFile 路径已被首读证明正确）——这是机制级根修，上游 createReadStream 语义在真 Node 下不变、在 Worker VFS 下不再踩流缺陷；
  2. `publishImmutableAlias` 恢复上游**独立拷贝**写入（放弃 link-first；注释记录 read-once 教训）；
  3. 发布前预检**保留**（防 Windows rename 静默覆盖冲突对象，store.spec 冲突用例需要），但其 digestFile 已走整读路径故不再误报；
  4. 全部诊断标签/文案撤除，恢复上游错误文案；`file-store.spec` 的 alias inode 断言改为字节相等断言（拷贝语义下 inode 本就不同，设备桥无硬链原语）。
- **验证**：tsc 通过；vitest attachment-local **106 passed / 1 skipped**；`build-dsha.ps1 -Artifacts` 8/8 gate PASS；APK 装机（PID 32647）；**真机 Worker 会话连续两次 read_image once-test.png 均成功**（256x160, 86473B）；**历史样本 sample-broken / sample-fixed / test-1920x1200 全部恢复可读**（1920x1200 原尺寸返回），sample-broken 二次读取亦成功。BUG 报告 8.1 用例闭环。
- **教训**：Worker VFS 的流式读（createReadStream/readSync 组合）与整读（readFile）行为不一致，凡完整性校验一律走整读；给同文案多触发点加唯一标签是最快的真机定位手段（一轮构建定位，胜过逐点猜测）。

# 2026-12-06 read_image 预览退化缓存修复（BUG-read_image-预览退化.md 五条建议全落地）+ 附件存储 EPERM/覆盖冲突修复 + boot 恢复层 polyfill
- **read_image 1610×1 预览退化根因闭环**：D9（12-05）修的是"生成端"单轴 resize；本批修的是"缓存端"——中毒对象（`/dsh/home/attachments/v1` 下 `request-images/<2>/<sha>`）被按内容哈希永久复用、命中不校验、无版本失效。五条建议全部落地：
  1. **缓存键版本化**：`attachment-local/src/request-image.ts` 的 `REQUEST_IMAGE_TRANSFORM_VERSION` `v6→v7`（升级后旧对象按 variantId 自动失效，无需清理脚本）；
  2. **命中几何校验**：新增 `expectedOutputSize()` + `cachedGeometryIsPlausible()`——命中缓存后按"长边目标 + 同 scale floor"推期望尺寸，退化（<2px）、高度 < 期望 ×0.5、宽高比偏差 >1% 一律视为 miss 重新生成（`readCached`）；
  3. **退化即报错**：`createRequestImage` 编码结果出现「源图对应轴 ≥2px 但输出塌到 <2px」时抛新错误码 `PREVIEW_DEGENERATE`（新增于 `attachment/src/error.ts` 三处：src/`error.ts`、lib 镜像 `.d.ts`/`.js`），不再静默返回 1px 条；合法微小图（1×1 图标）不受影响（轴塌陷判定以源图为参照）；
  4. **取整口径统一**：Android `ImageTools.kt` 单轴 resize 双重取整修复——此前先 floor 短轴再走 `contain` 重适配，把 1610 宽二次推出 1609；现单轴分支两轴均出自同一 scale（请求轴精确 + 短轴一次 floor），`fit=fill` 精确落位，输出恒为 `floor(w·scale)` 口径；
  5. **D18 `.dsh-image-tmp` 清理**：`webworker-runtime/.../external_packages/sharp.ts` 的 `stage()` 此前只写不删（实测累积 356MB/1560 文件）；新增 `cleanupTmp()` 机会式清理——10 分钟节流、>1h 文件必删（在途管线秒级完成，1h 阈值绝不误删）、存活数超 128 上限从最旧开始删，清理失败不影响 staging。
- **附件存储两处并发/一致性真缺陷（本轮 vitest 揪出的基线红，7 个用例 → 全绿）**：
  1. **Windows `rename` 对已存在目标抛 `EPERM` 而非 `EEXIST`**：`store.ts::publishStagedObject` 的并发去重分支只认 `EEXIST`，thread-safe 并发发布同一 digest 在 Windows 上必挂；现 `EPERM` 先 `stat` 确认目标存在才走去重校验（真权限失败原样上抛不掩盖）；
  2. **冲突对象可被静默覆盖**：rename 在 POSIX/Windows 上都会替换已存在的冲突字节，违反"immutable object"不变量（store.spec 286 行预期 `ATTACHMENT_CORRUPT` 却 resolve）；现 rename 前先 `objectExists`+digest 校验，冲突即 `ATTACHMENT_CORRUPT`，命中同 digest 走去重；
  3. **别名是拷贝不是硬链**：`publishImmutableAlias` 原实现 `writeFile` 拷贝（注释称 "Worker VFS hard links do not preserve bytes reliably"），但实测 `MemoryVfs.linkSync` 共享节点、`device-fs.ts::deviceLink` 本就是诚实拷贝——现改为 `link()` 优先、无 link 原语时回退校验拷贝，Node/VFS 下别名与对象同 inode（file-store.spec 断言通过），设备桥行为不变。
- **boot 失败恢复层静默降级修复**：`MainActivity` `INJECT_BRIDGE_JS_A` 开头补 `Promise.withResolvers` polyfill（Chrome 119 才有）——旧 WebView 上 `__DSH_BOOT_READY__` 建不出来时恢复层重试 200 次后静默放弃、用户只见 "Failed to load plugins"；preview bootstrap 自身的 `??= Promise.withResolvers()` 同样受益。
- **人工复核不改项**：`AdbClient.close()` 的两处空 catch 是 close-quietly 标准写法（流/套接字关闭失败无恢复动作），保持原样。
- **验证**：`pnpm exec tsc -p packages/attachment/attachment-local/tsconfig.json --noEmit` 通过；`pnpm exec tsc -p packages/experimental/webworker-runtime/tsconfig.json --noEmit` 通过；`vitest run packages/attachment/attachment-local/tests` **11 文件 106 passed / 1 skipped（修复前 7 failed）**；`vitest run packages/experimental/webworker-runtime/tests` 48/49 文件通过，唯一失败 `device-bridge.spec.ts "answers ripgrep argv"` 为环境性基线问题（spawn `/dsh/bin/rg` 在 Windows 主机语义不同），与本批改动无关；`build-dsha.ps1 -Artifacts` **8/8 gate 全 PASS**（含 `tool-fs/src/read-image.ts` 的 `PREVIEW_DEGENERATE` 穷尽 switch 提示文案补齐——host compiler gate 抓到的第 4 个消费点），APK 已重打包（338,389,416 bytes）；**APK 内容物已核验**：`worker-BgbjrDwz.js`（含 sharp 清理）+ `vfs-image.tar.gz.bin` 内 `dsh-attachment-local/lib/index.js` 含 `request-image-v7`/`cachedGeometryIsPlausible`/`PREVIEW_DEGENERATE`。`readCached` 新签名已同步调用点，无外部 API 变化。
- **文档同步**：`HANDOFF.md` 顶部新增「状态修正」块（引擎行数/插件已激活/BOOT_READY 已挂恢复层/ApprovalPolicy 已接线/本批缓存修复）；`android/README.md` 架构图与 Known gaps 改为双运行时口径（默认 preview 0.2.2-rc.5、回退快照 0.1.1-rc.2、52 unary RPC）。


# 2026-12-06 真机验证 + 两个引擎级新修复（tools 数组嵌套 422 = agent 全灭根因；callLlm HTTP 错误善后）
- **真机端到端验证（设备 20042969，APK 338,389,416 bytes 含全部本批修复）**：
  - **安装/启动**：`adb install -r -t` Success；preview Worker `worker-BgbjrDwz.js` + 新 VFS 镜像正常加载（logcat LocalDshHost 请求序列 + Worker console 可见）。
  - **取整口径（建议 4）真机验证**：经 CDP 页面桥拿 `X-Dsh-Local-Token` → `adb forward tcp:3080` 直打 `/api/device.image.transform`：单轴 `width=1610` → **1610×1006**（修复前 1609×1006 双重取整、更早 1610×1）；`width=1609` → 1609×1005 = floor(1200×1609/1920)，**严格统一 floor 口径**。
  - **中毒缓存（建议 1/2/3）现场确认**：设备 `files/preview-vfs-overlay/home/cache/attachments/request-images/` 中找到 **6 个 1610×1 + 1 个 1708×1 退化对象**（JPEG/WebP 解码尺寸核对），与 BUG 报告完全吻合；健康对象均为 1609×1006。v7 缓存键 + 命中几何校验使这批对象不可达（新请求按 v7 哈希寻址，即使误达也被 `cachedGeometryIsPlausible` 拒收）。
  - **agent 端到端**：真实会话驱动 read_image（1920×1200 全 base64 返回）、dshctl/list_workspace/bash/image_info 多步交叉核对，**10 秒内 turn/end**。
- **新修复 ①（引擎级 showstopper）：`staticToolSchemas` 把模块工具数组整包嵌套**。`.put(extraTools.schemas())` 等 7 处把每个模块的"工具数组"当成单项塞进 tools——真机 422 实锤：`tools(40)` 中 tools[33..39] 全是 `MALFORMED@N(JSONArray)`，DeepSeek 报 `tools[33][0]: unknown variant 'type', expected 'function'`。**即经典引擎接入 extraTools/pluginManager/mcpResources/workflow/subagentControl/sessionQueryTools/goalScheduleTools 之后，所有 agent 会话从未成功过**（此前"端到端跑通"的验证早于这些模块接入）。修法：`.also { base -> … for (i in 0 until module.length()) base.put(module.opt(i)) }` 逐项拍平。修复后同一会话 10s 完成 turn/end。
- **新修复 ②：`callLlm` 对 HTTP 4xx/5xx 没有善后**。`getInputStream()` 把错误响应裸抛成 `FileNotFoundException: https://api.deepseek.com/chat/completions`，agent 失败原因完全不可见（本轮正是靠它才一直看不到 422）。修法：先查 `responseCode`，≥400 读 errorStream 摘要（api_key/authorization 脱敏、截 400 字符）后抛 `IOException("LLM HTTP $status…")`，并打印 40 项工具名名单（MALFORMED@N 标注类型）便于 schema 定位。
- **验证注意**：探针用 `session.prompt` 时参数名是 `content:[{type:'text',text:…}]` 而非 `prompt`（错参会静默产生空 prompt）。
- **遗留**：`/api/*` 需要 `X-Dsh-Local-Token`（设计使然）；探针会话（6 个）无删除 RPC，残留在会话列表；Worker 无独立 CDP target，Worker 内管线不可直接 eval，request-images 缓存修复的最终用户可见确认依赖下一次真实带图会话（新请求走 v7）。

# 2026-12-06 无障碍掉权限根因（system_server 主动摘除启用项）+ D3 单流内联探针修正 + 无障碍自愈
- **无障碍掉权限根因（真因，非误报）**：用户报「系统提示无障碍异常 → 经常掉权限」。取证链：① 平台日志 `AccessibilityManagerService: Ignoring non-encryption-aware service ComponentInfo{ai.deepseek.dsh.android/...DshAccessibilityService}` —— **system_server 主动忽略了我们的无障碍服务**（Android 15 / SDK 35 的 `isEncryptionAware` 检查；该属性在公开 android.jar(API 35) 与 platform attrs.xml 中**均不存在**，只有 framework.jar 内部字符串，无法由应用侧声明）；② 实测 `settings get secure enabled_accessibility_services` 由 `ai.deepseek.dsh.android/.bridge.DshAccessibilityService` 变成 **`null`**（启用项被整体摘掉），`accessibility_enabled` 也归 0；③ 应用自身诊断 `dsh_a11y_diag.xml`：**connect 45 次 / disconnect 13 次**，最后一次是 `onUnbind` + detail=`no-action`（系统主动解绑，非崩溃——`dumpsys accessibility` 的 `Crashed services:{}` 始终为空，说明服务没崩）；④ 排除了 ANR/崩溃/进程被杀：`/data/anr` 只有 2026-11-16 的旧文件、crash buffer 无本应用记录、`kill -9` 杀进程后系统**立刻重建绑定**且启用项不变（60s 连续观测绑定稳定）。
- **无障碍自愈（新增，已真机端到端验证）**：DSH 已有 uid 2000 提权通道，`settings put secure enabled_accessibility_services` 在该身份下可写。新增 `LocalDshHost.healAccessibilityIfDropped()`：检测到「本服务曾连接过（`wasEverConnected`，查落盘的 connect_count）但已不在启用列表里」时，用提权通道把组件名**合并**写回（读出现有列表只追加自己，不覆盖别人的服务）+ 恢复 `accessibility_enabled 1`；10 分钟限流；**从未开过的不擅自开启**（用户选择权）。配套 `DshAccessibilityService.wasEverConnected()` / `serviceComponentShort()`。**真机验证**：删除启用项 → 5 秒内应用自动恢复 → `Bound services` 重新出现。
  - 关键坑：`settings` 命令原本被 `AndroidShellCommands` 的 Android API 层拦截（应用无 WRITE_SECURE_SETTINGS 权限，`settings put` 只会挂起等审批，**永远写不进去**）。修法两条：① `AndroidShellCommands` 在提权通道可用时把 `settings` 整个让给设备 shell；② 自愈改走新增的 `DeviceShell.execPrivilegedRaw()`（**不走** API 兼容层的提权直通），提权不可用时返回明确失败而非假装成功。
- **看门狗漏报修复**：`KeepAliveService.notifyIfA11yDropped()` 旧逻辑 `if (!enabled || connected) return` —— 「被系统从启用列表摘掉」这一种（enabled=false）被直接跳过，用户**收不到任何提醒**，状态里只显示「未开启」，完全看不出是被系统摘的。现改为三分支：已连接→无事；仍标记开启但未连接→原提醒；**曾连接过但已被摘掉→另一条提醒**（文案直说「已被系统关闭」）。
- **D3 修正：单流内联探针**（上一轮实现引入回归，本轮定位并修复）：上一轮 D3 用「先开一条流探测身份、再开一条流执行命令」，导致 **同一 adb 会话上第二条流被 MIUI adbd 拒流**（`adbd refused shell stream (CLSE before OKAY)`）—— 真机实测 `device.shell.exec {id -u}` 全部回落 app-uid，而 `device.permission.status` 却报 uid=2000（因为它走的是另一条流）。现改为 **一条流内联探针**：`PROBE_PREFIX` 在同一条 shell 流里先打印 `DSH_PROBE:<uid>`，uid 非 2000/0 时 shell 直接 `exit 126`（**命令不执行**），Kotlin 侧据此返回显式 `PRIVILEGE_DEGRADED`（exitCode=126、backend=`adb-unprivileged`、`degradedCode=PRIVILEGE_DEGRADED`），**不回落 app-uid 冒充成功**。`execSingleShell` 不再单独调 `probeIdentity`（那也是多开一条流），改用缓存身份决定是否注入运行时 PATH。身份探测命令本身走 `gated=false`（它测的就是「当前是不是提权身份」，不能被门禁提前挡掉）。探针只取 uid 不取 SELinux context：context 用命令替换读取会把结尾 NUL 字节带进 mksh 的命令替换，触发 `ignored null byte` 告警并污染 stdout。
- **D10 可观测性补齐**：新增 RPC `job.list` / `job.start`（`DeviceTypertBridge` + `DshHostEngine.jobListProvider()/jobStarter()` + `LocalDshHost` 注入）与 TS 工具 `job_list` / `job_start`，使「任务落盘 + 重启后恢复」可被真机 RPC 验证。**真机验证**：启动任务 → job-100（exitCode=0、backend=adb-wireless）落盘；**重启应用进程后** `job.list` 仍能查到重启前的历史任务 job-99（status=completed、exitCode=0）。
- **本轮真机全量复测（最终 APK，已装机）**：`device.shell.exec {id -u}` → **uid=2000 / backend=adb-wireless / 无 degraded**（D3 回归已修）；`device.permission.status` → accessibility=true、shellUid=2000、shellDegraded=false；`vcs.init` → initialized=true；`index.build` → fileCount=30；`job.list` → 含重启前后两条任务；无障碍自愈 → 5 秒内恢复。

# 2026-12-05 设备端自检报告缺陷「全部重修」批次：D3/D6/D7/D10/D14（+ D2/D4/D5/D8/D15/D16/D17 已在上一轮完成）
- **D3 shell 提权身份不再靠缓存推断，改为逐命令实测**：根因是 `DeviceShell.adbShellCommand` 只在「身份探测命令」路径校验 uid，普通命令执行时 adb 流实际 uid 不是 2000 也照样报 `backend=adb-wireless`（谎报提权）。修法：① `adbShellCommand` 在执行**每条**普通命令前，先在**同一 adb 会话**上跑 `probeUidOnSession()`（`id -u` + `/proc/self/attr/current`）实测身份，实测 uid 非 2000/0 时**直接返回 `Result(126, …, "PRIVILEGE_DEGRADED: …", backend="adb-unprivileged")`，本次命令不执行、也不回落到 app-uid 冒充成功**；② 探针无输出按通道异常处理（重试 3 次，仍失败才回落），绝不「假设有提权」；③ `Result` 新增 `degradedCode` 字段（`DeviceShell.PRIVILEGE_DEGRADED`），`DeviceTypertBridge.shellExec` 与 `permissionStatus`、`DeviceCapabilities.status()` 同步外传 `degradedCode`/`shellDegradedCode`；④ `identityStatus` 的 degraded/degradedReason 改为以「最近一次实测降级」为准（新增 `lastPrivilegeDegraded`），不再只看 `privilegedEver && backend==app-uid`；⑤ `parseIdentity`/`ShellIdentity.privileged` 统一用 `isPrivilegedUid`（uid 2000 或 0）；⑥ adb 回落 app-uid 时 warning 文本带 `PRIVILEGE_DEGRADED:` 前缀 + `degradedCode`。工具层口径不变（`device_shell` 描述仍要求「非零退出码即数据，先看 stdout/stderr/backend 再宣称成功」）。
- **D6 `vcs_init` 工具入口缺失**：Kotlin 侧 `DeviceTypertBridge` 早已注册 `"vcs.init"`（→ `WorkspaceVcs.init()`，已初始化幂等返回 `initialized=true/created=false`，配置损坏显式报错不覆盖），但 TS 工具表只有 `vcs_status`/`vcs_commit`/`vcs_diff`，agent 无法初始化工作区版本库。补 `packages/experimental/device-tools/src/index.ts` 新工具 `vcs_init`（`call('vcs.init', {})` → `requireObject(requireOk(…, 'VCS_INIT_FAILED'))`，标记为写操作 sensitive）。
- **D7 `index_build` 工具入口缺失**：同理，`"index.build"`（→ `WorkspaceIndex.build(args)`，`Limits.fromArgs` 硬上限夹紧）已注册但 TS 无入口，导致 `index_search` 永远报「索引不存在」。补工具 `index_build`，参数 `maxFiles/maxDepth/maxFileBytes/maxTotalBytes/extensions` 透传（缺省不传，由设备端用默认值+硬上限夹紧）。
- **D10 后台任务状态/输出不落盘**：`DshBackgroundJobs` 原为纯内存实现（`jobs`/`order` 两个集合），宿主进程被杀或应用重启后 `job_list`/`job_output` 全空，调用方会误判「从没跑过」。修法：新增可选 `persistDir` 构造参数，每个任务写 `<persistDir>/job-<id>.json`（id/command/label/status/startedAt/finishedAt/exitCode/backend/output，输出截断到 20 000 字符），原子写（先 `.tmp` 再 rename，防半截 JSON）；启动时 `restorePersisted()` 读回历史任务，并把仍标 `running` 的任务改判为 **`interrupted`**（宿主进程已不在，执行体不存在，谎称 running 会让调用方等一个永远不会结束的任务），同时推进 id 序号避免重启后 `job-N` 撞车。落盘目录：`context.filesDir/dsh-jobs`（`DshHostEngine.jobs` 接线；`JsBridgeHandlers` 回退实例共享同一 `jobs` 实例故同目录）。`list()` 另补 `exitCode`/`backend` 字段。
- **D14 workflow 同步片段超时过短**：`packages/workflow/workflow-ptc/src/index.ts` 的 `syncTimeoutMs` 硬编码默认 **5000 ms**，而 `worker-compat.ts` 把它当 `dev.run` 超时用——一次真实设备往返就可能超过 5 s，把正确但较慢的 workflow 误判为超时失败。修法：默认值提到 **30000 ms**，并新增 `DSH_WORKFLOW_SYNC_TIMEOUT_MS` 环境变量覆盖（非法值回退默认；Worker 环境无 `process` 时安全降级）；`Config` 注释同步更新。三处 preset 同步：`packages/bundle/base/cordis.patch.yml`、`packages/bundle/web-app/presets/cordis.patch.yml` 的 workflow-ptc 段显式写 `syncTimeoutMs: 30000`；`packages/bundle/web-app/cordis.patch.yml` 的 workflow-ptc 是 `disabled: true`（Worker 侧禁用），无可配项故未改。
- **构建**：`build-dsha.ps1 -Artifacts` 全绿（TS `build:artifacts` 8/8 gate 通过；Android `BUILD SUCCESSFUL`，APK `app/build/outputs/apk/debug/app-debug.apk` 338,387,483 bytes）。首轮编译报错 `JsBridgeHandlers.kt:50 No value passed for parameter 'exec'`——`DshBackgroundJobs` 新增 `persistDir` 参数后，原来的尾置 lambda 语法失效；改为具名参数 `exec = { ... }` / `persistDir = ...`（`DshHostEngine.jobs` 同改）后重编通过。device-tools 产物已核对含 `vcs_init`/`index_build` 两个新工具。APK 已装机（`adb install -r -t` → **Success**，设备 20042969）。**本轮按御主指示不做实机复测**（仅编译 + 产物核对），故 D3/D6/D7/D10/D14 的真机 RPC 回归留待后续；D3 的降级路径为「实测 uid 非 2000 → 显式 `PRIVILEGE_DEGRADED` 报错且不执行」，未在真机上触发过。

# 2026-12-05 五项修复（shell 实测身份/dshctl 拆段/runtime execOk/路径映射/describe 精简）+ app-uid 原生运行时（node/python 免无线调试可用）+ C 工具链（USB 等价路径全绿，RPC 端到端待复测）+ 语义冲突九处修复
- **① shell 权限通道不再谎报**：DeviceShell 增加实测身份缓存（`probeIdentity` 跑 `id -u`+`/proc/self/attr/current`，SELinux context 尾部 NUL 已 trim）；`backend()`/`identityStatus(refresh)`/`device.permission.status`/`dshctl status` 全部改为实测值（shellBackend/shellUid/shellPrivileged/shellSelinuxContext）；adb 失败降级 app-uid 时 Result.degraded 显式告警，且只有曾建立过提权通道（privilegedEver）才算「降级」，从未开无线调试不误报。附带修：无线调试关闭时 adbShellCommand 快速失败（跳过 5-10s mDNS 白等，实测 dshctl 复合命令 10251ms→263ms）。
- **② dshctl 拦截器按分隔符拆段**：`splitShellSegments` 逐字符扫描引号，仅按未引用的 `;`/`&&`/`||` 拆段，dshctl 段走 builtin、其余段交 shell（保留短路语义）；PersistentShell 只拦截整行 dshctl。`dshctl status; echo M; id -u`、`id -u; dshctl wireless status` 真机全通（此前 127/参数吞分号）。
- **③ device_runtime_status 假阳性消除**：`probeExecutables` 真跑 `node -v`/`python3.14 -V` 解析退出码，文件存在性与 execOk 分开上报；NativeRuntime.exec 对 runtime 命令按实测身份门控：通道降级不再走「重装→仍126」假修复，`repaired` 只在重试真恢复后为 true（失败带 repairError）；app-uid 不再注入 /data/local/tmp PATH。
- **④ 路径三域统一**：新 RPC `device.path.resolve`（kind=workspace/image-vfs/device-absolute + devicePath + visibleToDeviceShell/visibleToFileTools + hint）；越界错误文案改域说明（DeviceWorkspacePaths.outsideWorkspaceMessage）；host.describe/permission.status 增 workspaceDevicePath/pathMapping；AgentGuidance 增 Path domains 段。
- **⑤ computer_use.describe 精简**：默认裁剪 snapshot（与 text 重复），args.snapshot=true 才返回；device-tools TS 已加参数透传。
- **app-uid 原生运行时（本轮主体）**：Android 15 真机实测 nativeLibraryDir（apk_data_file/0755）untrusted_app 可 exec（run-as 探针 Segfault≠PermissionDenied）→ 把 node(50MB)+python 启动器+30 依赖库+75 lib-dynload 模块+4 shim 脚本共 111 文件按 `lib*.so` 命名打进 `app/src/main/jniLibs/arm64-v8a`（build.gradle `packaging.jniLibs.useLegacyPackaging=true` 强制解压落盘，APK 365→472MB）。新 `AppNativeRuntime`：DeviceShell init 后台预热——解压 runtime.tar 到 `files/dsh-runtime`、删重复 ELF、按 `assets/app-runtime-map.txt`（prep 脚本从 runtime.tar+links.json 生成，L/A/D/B 四类）建 shimlib（soname→nativeLib symlink，解 DT_NEEDED 版本名）/lib-dynload/bin 三类链接；`applyEnv` 注入 PATH/LD_LIBRARY_PATH/PYTHONHOME/证书，appUidCommand+PersistentShell+TerminalStreamService 全接线。NativeRuntime.exec app-uid 分支改走 app-native 通道（channel:app-native），status/probe 通道感知。真机双通道验证：adb-wireless 下 runtime 五连全过；run-as（uid 10270）node 42/npm 12.2.3/ICU/python ssl+sqlite3+lzma+bz2 dlopen/pip 26.3 全过。**node/python 无需无线调试即可用**。
- **C 工具链（ToolchainInstaller，Python 支持 C 三层交付）**：新 `ToolchainInstaller.kt`——Termux 交叉工具链 12 个 deb 钉死 sha256（libllvm/clang/lld/llvm 21.1.8-3、ndk-sysroot 30、libcompiler-rt、binutils 2.47、make、libxml2、libiconv、libandroid-glob、python-headers keep=usr/include→装进 NativeRuntime PREFIX），设备端 base64 内嵌 python debex 脚本自解包（ar→data.tar.xz→tarfile，strip 4，adb shell 无 ar/xz）；下载需 SSL_CERT_FILE 指向随包 cert.pem。异步状态机 `start()` 幂等，逐包前 `ensurePrivileged` 检查（防通道漂移产生误导性失败）；finalize：`chmod -R 755 usr/bin` + 编译 smoke（exit 7 判过）写 marker tc-1 + 预装 `pip install setuptools wheel`（--no-build-isolation 依赖）。RPC：`device_runtime_install {toolchain:true}` 走 toolchain.start()；`device_runtime_status` 上报 toolchain 字段；exec 提权通道且 probeInstalled 时注入 envPrefix（CC/CXX/CFLAGS/CXXFLAGS/CPPFLAGS/LDFLAGS/LD_LIBRARY_PATH/PATH）。**四条实测教训**：① shell `printf > usr/bin/cc` 跟随 symlink 把 clang-21 ELF 覆盖成脚本→无限 exec 递归（删 wrapper 逻辑，用 deb 自带 symlink）；② Android linker 命名空间下 shell 域 dlopen 的扩展无法从全局组解析 PyModule_Create2 → C 扩展必须显式 `-L$PREFIX/lib -lpython3.14`（已固化进 LDFLAGS）；③ clang 需 `LD_LIBRARY_PATH=$ROOT/usr/lib`（libclang-cpp.so）+ `--sysroot=$ROOT`；④ 无线调试中途关闭时 MIUI 允许读但禁写 /data/local/tmp → 命令静默漂移，必须逐包检查通道。验证矩阵（USB 等价路径全绿）：clang 21.1.8 smoke 秒过 exit 7；**ciso8601**（必需 C 扩展、零依赖）pip 源码构建→`ciso8601.cpython-314-aarch64-linux-android.so`→import→parse_datetime 执行 OK（注意 simplejson 4.x/wrapt 2.x 已移除 C 扩展，不合格测试包）；ctypes 双通道 OK（libz + shimlib sqlite3 3.54.1）；app-native 下自定义 .so 不可 dlopen = W^X 预期边界，RPC 三连确认 status/execOk/pip/ciso8601/toolchain.installed:false 语义全部正确。RPC 路径工具链端到端（install→envPrefix→pip 构建）待无线调试开启复测，编排层下载/解包已验证。
- **设备端自检报告三项真缺陷修复（2026-12-05 晚，D1/D9/D12）**：① **D1 `device_runtime_exec` 100% 失败**（真缺陷，在我们的 Kotlin 里）：`ToolchainInstaller.envPrefix()` 把 `\${NativeRuntime.PREFIX_PATH}` 当字面量交给 mksh → `bad substitution` 中止整条 export → 工具链装好后每次 exec 都 exit 1、stdout 空。差分实证：旧前缀 `sh: <stdin>[1]: ${NativeRuntime.PREFIX_PATH}: bad substitution`，新前缀 `ENV_OK` 且 CC/LD_LIBRARY_PATH/LIBRARY_PATH 全部展开正确。修法：改成 Kotlin 插值（`${NativeRuntime.PREFIX_PATH}`），并补 `SHELL=/system/bin/sh`（Termux make/node-gyp 找 termux sh）与 `LIBRARY_PATH`（libc++_shared）。端到端复测：`Successfully built ciso8601` → `CISO_IMPORT_OK 2026`（.so 导入执行 OK）。② **D9 大图预览退化成 1610×1**（真缺陷，两层）：`attachment-local/src/request-image.ts:92` 用**单轴** resize（sharp 语义=保持比例），而 `webworker-runtime/src/node/external_packages/sharp.ts` 把缺省轴强制成 **1** → 我们的 `ImageTools.transform` 照做 → 1920×1200 被压成 1610×1 的 1 像素条，预览全黑。修两侧：TS 垫片保留缺省轴（不写 1）并把 sharp 的 `inside` 映射为 `contain`（不裁剪）；Kotlin 支持单轴（按比例推另一轴）、`fill`=精确拉伸、`contain/inside`=内嵌不裁剪、上报真实产出尺寸。真机验证：单轴 width=1610 → **1609×1006**（比例保持）、fit=contain 800×800 → **800×500**、fit=fill → **800×800**。③ **D12 `grep` 单文件恒「无匹配」**（真缺陷，静默假阴性）：设备版 rg 适配器 `webworker-runtime/src/android/device-ripgrep.ts` 只 `walkFiles` 目录，目标为单文件时 `deviceReaddir` 失败被 catch 吞掉 → 零文件 → exit 1。修：先 `deviceStat` 判定单文件则直接纳入候选；路径不存在改报 exit 2（No such file）。④ **D13 目录扫描无二进制跳过/硬超时**：同文件加二进制嗅探（前 8KB 含 NUL 即跳过）+ 8MB 单文件上限 + 跳过计数写 stderr 备注。新逻辑已进产物（worker-t_dP3PFQ.js 内含 `No such file or directory` 与 `binary files skipped`）。D12/D13 的端到端需 agent 会话调用 grep 工具确认（本轮无会话通道，仅验证产物已更新）。
- 语义冲突审计九处修复（旧语义 vs 新语义交叉检查）：C1 `status(probe=false)` 不再硬编码 `execOk:false`（未实测就省略该字段，含探测异常路径——曾让 install 成功响应带 execOk:false 被误读）；C2 `probeExecutables` 通道不在且原生未就绪时报 `channel:"unavailable"` 不再谎报 adb-tmp；C3 exec 示例 `pip install simplejson`→`ciso8601`（simplejson/wrapt 新版无 C 扩展，验证工具链会假阴性）；C4 W^X 措辞扩到**预编译 C 扩展 wheel**（AgentGuidance + device_runtime_exec + device_python 三处：非 bundled 的 C 扩展模块仅提权通道可导入）；C5 ToolchainInstaller 探测注释改为实测机制（MIUI 可 READ 禁 EXEC，`test -x` 恰按通道判定；installed=false=当前不可用≠未装）；C6 本条标题口径修正；C7 status 描述注明 toolchain.installed 是通道实测值勿反复重装；C8 `exec()` 的 `ensurePrivileges` 默认值 true→false（与 probe 一致 fail-safe）；C9 自愈重装加 `privileged` 门控（app-uid 下 126/127 不再白跑 tmp 重装，与前置门控一致）。RPC 回归（无线调试 OFF，新 APK 29222）：status `execOk:true/channel:app-native`；install 响应**已无 execOk 键**且 `probed:false`（C1 实测）；`python3 -V`=3.14.10、`pip --version`=26.3 均 exit 0（C8 fail-safe 默认值无回归）。
- 已知限制：嵌套 `sh -c` PATH 被 mksh 重置（LD_LIBRARY_PATH 存活）；app-uid 下可写目录的 ELF 仍不可 exec/dlopen（W^X，平台限制）→ 自编译 C 扩展只能走 adb 提权通道（工具链装在 /data/local/tmp）或重打 APK 进 jniLibs。
- 生成器/探针：%TEMP%\dsh_jni\{needed.mjs,prep.ps1}（重打 jniLibs 用）、%TEMP%\dsh_cdp\{verify_native.mjs,run_verify_native.ps1,probe_appnative.sh,probe_exec.sh,probe_ctypes.sh,verify_final.mjs,cext_ciso.sh,check_tc.sh,fix_clang.sh,final_cc.sh}。

# 2026-12-04 transport failed 高频报错根因修复（真机两轮全绿）
- **「DeepSeek Messages transport failed」根因不是网络，是 Android sharp shim 缺 `clone()`**：会话上下文带一张需压缩的图片后，每轮模型请求在 `prepareImages` → attachment-local `encodingLadder` 里调 `prepared.clone()`（每档画质候选一次）；webworker-runtime 的 DeviceSharp（`packages/experimental/webworker-runtime/src/node/external_packages/sharp.ts`）只实现了 resize/jpeg/webp/toBuffer 等，漏了 clone → `TypeError: prepared.clone is not a function` → llm-deepseek adapter L85 兜底包成 TRANSPORT。因错误发生在 **fetch 之前**：无网络请求、无 CDP 网络事件、5 连重试全部秒败（~10s 内 5/5），表象酷似传输问题。上下文无图时一切正常（07:35 悬浮窗流式就成功过），图片一旦进上下文则该会话每轮必挂——即御主感知的「极其容易报错」。
- **修复**：DeviceSharp 补 `clone()`（快照语义 `{...state, ops:[...ops]}`）。真机验证：原必挂会话（蓝毛小女仆，带图上下文）连发两轮 → 7s / 4s 正常回复。另修 **cause 黑洞**：adapter.ts L82-85 三个包装 throw 现把底层错误摘要并入消息（`transport failed (TypeError: ...)`），UI/会话记录/重试行全部可见——本次就是靠这个改动在真机上现出真实根因的。
- **取证路径备忘**：CDP Network（page+worker 双 session）可证请求发/不发；llm-retry 默认策略已在位（normal/5次/含 TRANSPORT，bc35 会话日志见 5 连重试全秒败，且后台进程被杀时显示「重试已取消(4/5)」「DSH 进程在本轮完成前退出」）；worker globalThis.fetch 有 boot 层 zone 包装但 adapter 裸 fetch 最终走它（装 wrapper 零命中是因为错误根本没到 fetch）；会话事件落盘 `files/preview-vfs-overlay/home/sessions/<ws>/session-*/session.v4.jsonl`（llm/retry 含 failure.code，run-as cat 可拉）。已知限制：vfs/save 只收 home/workspace 首段，无法 overlay node_modules。
- 探针留存：%TEMP%\dsh_cdp\{setup_fwd.ps1, worker_eval.mjs, clean_repro.mjs, bg_test.mjs, trigger_v3.mjs, post_install_v2.mjs, confirm_second.mjs, ses_fad.jsonl, ses_bc35.jsonl, vfs-image.tar}。设备端无残留（wrapper 随 APK 重装消失）。

# 2026-12-03 运行时五连修（stdout 丢失根因 / python 挂起根因 / status 误报 / env 注入 / 自愈）真机全绿
- **bash stdout 偶发全空 + 工具结果串台 → 同一根因（ADB 流 id 复用 + 残帧）**：真机 logcat 抓到 8 连测逐轮对应——MIUI adbd 在每条流复用 localId=1 时把上一条流的残帧（陈旧 A_CLSE / 幻影 A_OKAY）投给新流：残 CLSE 被当优雅关闭 → 「空输出成功」；双 OKAY 抛异常 → 重试才成功（约 50% 失败率）。修复 AdbClient：localId 每连接自增唯一；帧按 (arg1==localId && arg0==remoteId) 过滤；OPEN 后未 OKAY 就收 CLSE 判拒流抛错（上层换会话重试）而非静默空成功。
- **升级 shell,v2 协议**（adbd CNXN 特征串含 shell_v2 时启用，AOSP ShellProtocol 1B id + 4B LE len 跨 WRTE 累积解析）：stdout/stderr 真分流 + 真实退出码（此前 adb 后端恒 exitCode=0、stderr 恒空）。真机：`false`→1、`exit 7`→7、err 进 stderr。
- **python 挂起根因（机制级）**：安装脚本 links 步先建 `bin/python3 -> python3.14` symlink，shims 步 `printf > bin/python3` 重定向跟随 symlink 把 shim 内容写进 python3.14 本体 → 解释器变成 70B 自引用脚本，exec 后 sh 死循环解析（ps 显示 State R 空转，外部即无限挂起）。修复：launcherShims 先 `rm -f` 摘 symlink 再写普通文件。真机复现 → 修复后 `Python 3.14.10`。
- **status 误报修复 + ELF 自证**：NativeRuntime.ensureInstalled 增加 ELF magic 校验（`head -c4` 要求 ELFELF）：文件存在但非 ELF（shim 穿写/半截提取）→ 强制重装；通道不可用无法判定 → 如实标 `verified:false`，不再拿 isFile 当真理。ensurePrivileges 改走 `DeviceShell.ensureChannel()`（先探活再重建，不再每次拆健康会话——mDNS 抖动曾把 device_runtime_exec 打回 app-uid 后端）。
- **exec 自愈**：device_runtime_exec 前置缺失检查；结果含 `inaccessible or not found`/`CANNOT LINK` 或 exitCode 126/127 → 自动 ensureInstalled 重装修复后重试一次（带 repaired 标记）。真机清空场景：改名模拟系统清理 → status `ok:false/node:false` 如实 → exec 4s 自愈重装 → v26.14.0 → status 恢复 true。
- **环境注入改 export 前缀**：`VAR=x cmd1; cmd2` 赋值只绑定 cmd1（bash 裸 `node -v; pip --version` 第二条必挂），且 Android `sh` 启动会重置 PATH。DeviceShell.exec 对全部 shell 后端注入 `export PATH=...; export LD_LIBRARY_PATH=...; ...`（运行时在位时），bash/device_shell/device_runtime_exec 三入口裸命令行为一致。已知平台限制：嵌套 `sh -c` 内 PATH 仍被 mksh 重置（LD_LIBRARY_PATH 存活）。
- **PersistentShell 串台兜底**：send() 先清上一条超时残留的缓冲输出再写命令。
- **无障碍掉线看门狗**：KeepAliveService 每次看门狗闹钟检查「设置里已启用但未连接」，掉线即发可直达无障碍设置的提醒通知（10 分钟节流）。
- **真机回归（20042969）**：stdout 8/8 全过（修复前 ~50% 空）；`python3 -V`/`pip 26.3`/`npm 12.2.3`/`node v26.14.0` 全部 adb-wireless 真实输出；bash 裸 `python3; pip; node` 三连全通。
- **cwd 标称说明（非 bug）**：会话内 `/dsh/<name>` 是 worker VFS 别名，经 mapShellScript 重写为 SAF 真实路径（如 /storage/emulated/0/mods）后执行；标注与真实路径并存属设计行为。
- 临时探针：%TEMP%\dsh_cdp\{shell_probe4,verify_final,verify_wipe}.mjs、_shots\pysanity.sh（留存）。设备端探针已清理。

# 2026-12-03 悬浮窗重写 + 实时流式输出 + 发送链路修复（真机全链路验证通过）
- **prompt/schema 清理**：capability-guidance.ts（审批描述=权限菜单单一权威、device_screenshot 需 uid2000、overlay 权限缺失不开设置页）、device-tools/src/index.ts overlay_show 描述、AgentGuidance.kt（computer_use 坐标 tap_xy/swipe_xy、dsh-runtime 说明、SPAKE2 配对说明）。
- **ADB 鉴权稳定性**：AdbClient.kt completeAuthChallenge（TLS 通道内 A_AUTH token 挑战统一处理）、AdbMdns.kt resolve 失败 4 次线性退避重试、DeviceShell.kt tryConnect 握手 3 次重试。待无线调试开启后端到端验证。
- **悬浮窗重写**：FloatWindowService（薄壳+facade）/FloatOverlayController（单链轮询数据管线）/FloatSessionState（共享状态）/FloatHostRpc（回环 RPC），布局 float_window.xml。折叠 Logo/展开面板/拖动吸附/BACK 收起/仅后台显示。
- **实时流式输出**：页面 tracker 新增 DOM 快循环（running 或尾部 8s 内变过时 ~450ms 一拍、零 RPC、尾消息 cap 4000），连续 5 拍无变化回 2s 全量；推送签名改尾部后缀（前缀在 60 字符后冻结会漏推送）；readDomMessages 末条 tailCap 参数。原生侧繁忙时轮询 500ms 跟随渲染；FloatChatAdapter 签名计入长度（修 160 字符冻结 bug）、滚动只在已在底部时跟随、乐观气泡桥接（recentSentText 顶住 ack 到页面推送之间的空窗）。
- **悬浮窗发送两次真机失败 → 根因两处**：① domSend 用 textContent+InputEvent 对 Lexical 编辑器（data-lexical-editor）无效，受控重渲染立即清空——改 execCommand('insertText')+selectNodeContents，且轮询发送按钮可用（≤3s）后才回执，不再虚报已发送；② **DesktopBridge 分发表缺 `floatwindow.pendingPrompt`/`floatwindow.promptAck`**，页面 rpc 走 Worker /api/ 得 404 not found，待发消息永远无人消费——两 case 补入 DesktopBridge，页面 rpc() 对 floatwindow.* 直连 DesktopBridge（post 裸 payload），pushSnapshot 的 pending 解包兼容两种信封。附带修复 pendingPromptText 误用 take（peek/take 分离，乐观气泡不再吃掉消息）。
- **真机验证（20042969）**：悬浮窗发送 "Count from 1 to 30..." → 用户气泡上屏 → 回复数字流式逐步增长（连拍 1→5 可见推进）→ 完成后全量校准，气泡 16 行上限截断。截图 _shots/stream_*.png。CDP 调试脚本在 %TEMP%\dsh_cdp\（临时，不入库）。
- 构建 build-dsha.ps1 -Artifacts 多轮 BUILD SUCCESSFUL，APK 已装。

# 2026-11-27 API Key 与安全键盘
- 御主提供的 DeepSeek API Key 已通过本机桥 `credentials.set {ref:DEEPSEEK_API_KEY}` 写入应用私有 SharedPreferences（只存设备，不写仓库；临时脚本已删除）。
- 安全键盘原因：DSH `ApiKeyInput.tsx` 使用 `type=password` + `autocomplete=new-password`，MIUI 对密码框启用安全键盘并禁止粘贴。
- 修复：`CredentialInputScript.SCRIPT` 在页面侧把所有 password 输入框改为 `type=text` 并关闭 autocomplete，MutationObserver 持续对抗 React 重建。仅影响本机 WebView。
- 构建 `_build_plain_input.log` BUILD SUCCESSFUL，APK 已装；真机 `_tools/credential_input_verify.js`：模型页无 password 输入框（anyPassword=false）；`_tools/key_chat_verify.js`：新会话问「七加五等于几」→ 回答 **12**，DeepSeek-V4.1-Flash，1 秒完成，证明 Key 生效。

# 2026-11-27 提权通道自动恢复（重启后仍 uid 2000）
- `LocalDshHost` 与 `DeviceTypertBridge` 的 init 各自后台调用 `shell.enableWirelessPrivileges(15s)`（条件：系统无线调试已开启），因为配对信任 key 持久化但 shell 通道是进程内状态。
- 真机重启 20s 后：`device.wirelessAdb.status` → backend=adb-wireless / privileged=true / spake2=true；`device.shell.exec { id }` → **uid=2000(shell)**，backend=adb-wireless，证明系统级 shell 权限可用。
- 通知配对进度：`WirelessPairReceiver` 10s/25s 阶段提示 + 60s 超时提示，成功撤销通知、失败显示原因。
- 构建 `_build_priv_shell.log` BUILD SUCCESSFUL，APK 已装。

# 2026-11-27 SPAKE2 native 已接入（真机验证 spake2=true）
- 从御主提供的 Shizuku v13.6.0 APK 提取 `libadb.so`（arm64-v8a/armeabi-v7a/x86/x86_64）放入 `app/src/main/jniLibs/`；新增 `moe.shizuku.manager.adb.PairingContext.kt` 与 libadb.so 的 RegisterNatives 类名/签名完全一致；`AdbPairingClient` 改为引用该类并保留 `NativeSpake2.available()` 门禁。
- 新增桥 `device.wirelessAdb.status`（含 spake2 字段）与 `device.wirelessAdb.pair`（后台线程配对，返回结构化结果）。真机：`spake2=true`，说明 libadb.so 加载与 JNI 注册成功。
- 用测试码 `000000` 配对返回"未发现配对服务"——符合预期，因为系统「开发者选项 → 无线调试 → 使用配对码配对设备」未打开、没有 `_adb-tls-pairing._tcp` 服务。用户打开该页面后，从 DSHA 通知栏输入真实六位码即可走完整 SPAKE2 → HKDF → AES-GCM PeerInfo 流程。
- 构建 `_build_spake2_bridge.log` BUILD SUCCESSFUL，APK 已装，通知失败反馈链路（成功撤销/失败显示原因）保留。

# 2026-11-27 无线调试配对最终形态（通知栏内联输入）
- 通知只保留一个操作：**「输入配对码」（RemoteInput）**，正文「点『输入配对码』在通知栏填写六位配对码」，不跳进 DSHA 内部 Activity，不写"也可跳转至开发者设置"。设置页「去开启」点击时：发通知 **并** 跳系统开发者设置（MIUI 会自动展开通知栏）。
- `WirelessPairReceiver` 接收 RemoteInput（也兼容普通 extra），把成功/失败结果写回同一条通知；成功后 `pairAndEnableWireless` 撤销通知，失败则显示具体原因。
- **已知硬限制**：本机未打包 SPAKE2 实现（`AdbPairingClient.spake2Available()==false`），即使用户在系统里完成配对码流程，本应用公钥仍无法被 adbd 信任，配对会失败；通知现在会如实显示失败原因，不再"看起来没反应"。要真正拿到 uid 2000 通道，后续需打包 libadb/SPAKE2 或走 PC adb 配对导出 key 方案。
- 构建 `_build_notify_final2.log` BUILD SUCCESSFUL，APK 已装。真机 dumpsys：id=2002、actions=1、含「输入配对码」、无「开发者设置」。

# 2026-11-27 插件 install UI / 配对通知最终修正
- 插件页「添加插件」已接本项目适配桥：`PluginInstallScript.SCRIPT` 捕获点击并弹出本地安装对话框（npm 包名输入、进度区、重载按钮），`plugin.add` 调用 + `plugin.install.progress` 事件逐行显示，日志同步写工作区。真机 `dialog_final_verify.js`：addButtonFound=true、pluginDialog.shown=true、hasInput=true。
- 无线调试提权入口统一在通知栏：`DesktopBridge.device.permissions.request` 对 `wirelessAdb`/`wirelessPairing` 调 `host.showWirelessPairDialog()`，不再跳系统设置；通知常驻（setOngoing），配对成功后 `pairAndEnableWireless` 撤销通知、Activity 1.2s 自动关闭。设置面板点击后显示中文 Toast 指引。真机：toast 出现、notification id=2002 存在、当前焦点仍 MainActivity、按钮未禁用、无 JS 异常。
- 构建 `_build_notify_final.log` BUILD SUCCESSFUL，APK 已装。

# 2026-11-27 品牌化与最终验收（已真机通过）
- **构建/安装**：`_build_brand.log` BUILD SUCCESSFUL，APK 已装 20042969。
- **品牌**：侧栏标题与 document.title 均为 `Deepseek Harness Android`（`BrandingScript.SCRIPT` 运行时替换，无旧名）；应用名同；启动图标改为御主提供的 `D:\1.png` 裁剪生成（res/mipmap-* 与 preview-app icon-* / maskable），Manifest 指向新图标。
- **关于页**：设置 nav 新增「关于」，内容含 DSHA 简称、作者 Rhaphy、上游 github.com/deepseek-ai/deepseek-harness（0.2.2-rc.5）、运行环境；切回通用设置原生内容完整（len=380）。截图 `_shots/about_page.png`。
- **内置插件 nav 样式**：`nav_style_probe.js` 复核 `generalActive` 与 `pluginAfter` 的 class/bg/radius/border 完全一致（iotV-q_navCell iotV-q_active / rgb(235,238,242) / 12px / 0px none）。
- **dshctl 全命令**：14/14 返回 exit 0；修复驼峰权限键被小写化导致 `installUnknown` 等查不到的 bug（canonicalKey）。`fs exec` 真机执行脚本成功（之前失败是测试脚本内容写成非法命令）。
- **Android 系统命令层**：pm/getprop/wm/settings/ps 均 backend=android-api、exit 0，返回真实数据。
- **无线配对**：`dshctl wireless pair` 无码发出通知（channel=dsh_wireless_pair，dumpsys notification 可见）；`wirelessPairing request` 走同一入口；KeepAliveService 前台服务在跑。
- **插件对接**：agent 完成 `plugin.add`/`plugin.adapter.check` 与 `PluginAutoAdapter.kt`，规则自检 11/11；进度日志写 `/dsh/workspace/.dsh-plugin-install/<包名>/progress.md`；`activated` 恒为 false 不伪造激活。UI/RPC 接入点见 `_tools/plugin-adapter/REPORT.md`，尚未接入插件页「添加插件」按钮（后续）。
- **侧边卡片**：dsh-better-sidebar 已从 `packages/bundle/web-app/cordis.patch.yml` 移除，设置页无该 tab。

# 2026-11-27 上午续作（Shell 深度适配 / 屏幕操作 / 插件）
- **Shell 统一调度**：`dshctl` 成为设备 shell 内建命令（`DeviceShell.exec` 拦截），覆盖全部权限键 `<key> status|request`、`camera capture`、`notify`、`fs scope|list|write|exec`、`wireless pair`。`device.shell.exec` RPC 走 `DeviceTypertBridge` 自带 shell，已把同一 `builtinHandler` 挂到它上面（之前未挂导致 127）。
- **Android 系统命令兼容层** `host/AndroidShellCommands.kt`：pm/am/wm/input/settings/content/dumpsys/getprop/logcat/ps/top 映射到 framework API；安全拒绝 javascript: 与外部 URL、静默写全局设置等；已接入 `DeviceShell.exec`。
- **Shizuku 风格无线配对**：`dshctl wireless pair`（无码）发高优先级通知 → `WirelessPairActivity` 输入六位码 → `LocalDshHost.pairAndEnableWireless()` 配对并建立 uid 2000 通道；Manifest 已注册 Activity。
- **dsh-better-sidebar 已移除**：从 `packages/bundle/web-app/cordis.patch.yml` 删除挂载条目，真机设置页 nav 已无「侧边卡片」。
- **内置插件 nav 样式异常根因**：React 重建把按钮 className 覆盖成只剩 `iotV-q_active`，丢失 `iotV-q_navCell` 基类 → 浏览器默认边框/直角。`dshSetPanel` 现强制补全基类并复制原生选中项背景/圆角，blur 去焦点描边。待重建真机复核。
- **在途 agent**：`ses_de5e70b34ffe6fS4gt7duHPm5J` 插件下载入口对接（要求过程日志写工作区）、`ses_de5e6eb14ffe7fZTq1ER13ZaDj` 无障碍屏幕操作与进程保活（已完成，编译错误已修）。
- 构建注意：两个 agent 的中间态文件曾导致编译失败；等它们收尾后再统一构建。

# 最终集成验收（2026-11-27 00:00 前，主 agent）
- **构建/安装**：`_build_final.log` BUILD SUCCESSFUL in 20s，APK 已覆盖安装真机 20042969。包含：新 Worker 性能产物（`worker-DNNSk7BR.js` / `bootstrap-CFkthH_G.js`，VFS 镜像与 assets 哈希一致）、Kotlin 性能优化、字体对齐后的内置插件面板。
- **综合验收** `_tools/final_integration_verify.js` → 启动 URL 127.0.0.1:3080、hostMode preview、token string、`dshDesktopBoot:undefined`、悬浮按钮 false；`device.shell.exec` → `final-integration-ok\n`；设置 nav `通用设置/模型/内置插件/Agent 预设/侧边卡片/设备权限`；内置插件面板 dialog 保持打开、标题「内置插件」、**29 张卡片**、全局插件独立分组、3 个「已停用」、字体与原生一致；权限面板 10 行；切回通用设置原生内容 length=380。
- **真实模型对话** `_tools/chat_debug.js` → 新会话问「七加五等于几？只回答数字」→ 回答 **12**，DeepSeek-V4.1-Flash，1 秒完成，worker 958 模块。注意要选 `aria-label=新建会话` 且 text 为「新会话 Ctrl N」的按钮（第一个同 label 按钮是侧栏容器，点它不会开新会话）。
- **性能报告**：`_tools/PERF_KOTLIN.md`（40 次 GET 656→266ms、200 次状态保存 741ms→0.25ms+flush 83ms、78 schema×200 146→10ms）、`_tools/PERF_WORKER.md`（VFS 同步尾 142.5→8.9ms、key() 131→92ms、readdir 347→0.1ms、vitest 720 全绿）。
- **视觉**：`_shots/plugin_builtin_panel_font_fixed.png` 与原生设置样式一致（标题 16px/500、卡片 14px/400、灰底圆角搜索框）。
- **工具链端到端** `_tools/tool_adapt_e2e.js`：真实模型请求「在工作区创建 adapter-e2e.txt 内容 hello-android」→ 设备实际文件 `cat /storage/emulated/0/aaaaa/adapter-e2e.txt` = `hello-android`，DeepSeek-V4.1-Flash / 5 步。**已知非阻断缺陷**：模型报告 `write` 工具首次写入遇到「临时文件路径被识别为非普通文件」，改用 shell 重定向绕过并读回校验成功；后续追加排查见本节末行；不要把这个绕过当成 write 工具已完全修好。
- **权限入口** `_tools/perm_request_verify.js`：设置→设备权限→「去开启」→ 设备当前窗口变为 `com.android.settings/com.android.settings.accessibility.MiuiAccessibilitySettingsActivity`，权限请求链路真机有效。
- **安全复核（最终 APK）**：PC 直连 3080 无 token → `device.shell.exec`/`device.fs.write`/`credentials.set` 仍全 401，`host.describe` 200。启动期 console 日志 82KB 内无 `error/Uncaught/exception` 字样。
- **write 工具原子写缺陷（未修复，非阻断）**：追加修复 `device-fs.ts statDevice` 对 `exists:false/type:"missing"` 抛 ENOENT（语义正确，已构建进最终 APK：`worker-hVJkP8d5.js` / `bootstrap-DDkkzhSv.js`），但真机复验模型仍报 `write`/`edit` 的原子写链路回读 `.tmp` 时判为「不是普通文件」→ 改 bash 绕过（文件最终写入成功）。Kotlin `device.fs.stat` 对存在/缺失/`.tmpdir` 路径返回均正确（探针 `stat_probe.js`），根因在 DSH `fs-local/writeFileAtomic` 的临时文件读取阶段，需后续专项排查。所有测试文件已从设备工作区清理。
- **关机**：定时器 `aut_218936f6e0014DCbTNXFmQLcAZ` 设定 00:03:30（+08，严格 20 分钟后）：先 `adb shell svc power shutdown` 关设备，再 `shutdown.exe /s /t 10` 关本机。

# 2026-11-28 插件重载后 UI 消失修复（真机 PASS）
- 根因：`home/profiles/web/cordis.patch.yml` 的 `[]` 与 overlay 的 `- insert: dsh-connect-workbuddy` 共存 → 非法 YAML → Cordis boot 503 → Failed to load plugins；且 local-/auto- 两个 overlay 重复挂载同一插件。
- 修复（仅 Kotlin）：新增 `PluginPatchGuard.kt`（启动/重载/VFS save 时去重 insert、修正 `[]`+列表项）；LocalDshHost init/pluginReload/vfs.save 接入；PluginAutoAdapter 安装同插件时替换旧 overlay（local/auto 去重）。未动 window.open、PluginBootRecovery、webworker-runtime、VFS 打包。
- 真机：冷启动自愈、保存归一化、设置页"重载页面"按钮、plugin.reload、重启 App 后 entries=77、导航含 WorkBuddy、卡片全文可见、modelLabel.verdict=claimed；侧栏卡片默认 sidebarPanel=false 属产品默认。报告 `_tools/PLUGIN_VISIBLE_FIX.md`。
- 独立冷启复核：boot=ready、entries=77、textboxes=1、modelLabel=claimed，无 Failed to load plugins。

# 2026-11-28 添加工作区弹 VFS 浏览器而非原生 SAF 修复
- 用户反馈：点「新建文件夹/添加工作区」弹出的是 DSH 自带 VFS 目录浏览器（attachments/profiles/sessions…），选不到设备真实目录。
- 根因：DSH 的 ui-directory-picker-native 插件 apply 时读 `globalThis.__DSH_DIRECTORY_PICKER__`，缺失则退回 VFS browse；原注入（MainActivity INJECT_BRIDGE_JS line 651，onPageStarted）晚于 bootstrap/插件求值 → 插件缓存 VFS 分支。
- 修复：新增 host/DirectoryPickerEarlyScript.kt，用 document-start（setOf("*") 主世界）提前注入 `__DSH_DIRECTORY_PICKER__`，pick() 延迟等 __DSH_POST__ 就绪并复用它调 directory.pick。真机：点添加工作区现在弹出系统原生 SAF（Redmi Pad SE 根目录全部真实文件夹），且直接打开在根目录。
- 构建 `_build_dirpicker_early.log`，基线工作区 aaaaa。

# 2026-11-29 present.host 归一化修复（真机 PASS，纠正早前误判）
- 症状：主界面显示"无法读取主机桌面信息"（dsh-client-ui-deliverables 的 presented.hostError）。
- **真实根因**（CDP hook 抓到）：插件用**相对路径** `api/present.host` 请求，`new URL('api/present.host', location.href)` 在 `/preview-app/preview.html` 下解析成 **`/preview-app/api/present.host`**（URL 把 `preview.html` 当文件名替换，不是当目录）。早前误以为是 `/preview-app/preview.html/api/...`，用 `location.pathname+'/'` 做前缀匹配，根本匹配不上。
- 修复：PluginFetchBridgeScript + WorkspaceUiSyncScript 的归一化改用**页面所在目录** `location.pathname.slice(0, lastIndexOf('/')+1)` = `/preview-app/`，把 `/preview-app/api/x` → `/api/x`。同时覆盖 window.fetch 与 transport.fetch 两层。
- 真机：hasHostError=false；出现正常降级文案"当前会话没有可用的桌面…文件仍可在内部预览"（presented.unavailable，属上游正常设计）。构建 `_build_ph_fix2.log`。

# 2026-11-29 审批文案 + 模型框样式源码修复（待统一构建）
- 审批文案：改上游 `packages/experimental/webworker-runtime/src/client/android-context.ts` line 32/39：never=不弹窗非拒绝；完全权限直接放行、工作区内修改按 sandbox；只有显式 APPROVAL_REJECTED 才算拒绝；prompt 缺失=策略放行而非拒绝；提示调 approval_status 读当前 preset 而非假设 standard。需重建 preview 产物（build:artifacts）才生效。
- 模型框背景：新增 host/ModelPickerStyleScript.kt，注入 CSS 给 `.XgL0oq_trigger` 补浅灰胶囊背景（透明→rgba(235,238,242,0.9)+border+radius），拼入 InjectedScripts.ALL。需 Kotlin 构建生效。
- 两项均已改源码，等悬浮窗/工作区 agent 完成后统一 build:artifacts + assembleDebug + 真机验证。

# 2026-11-29 新增待办定位（审批文案 + 模型框样式）
- 审批"从不询问"误导：系统提示 `packages/experimental/webworker-runtime/src/client/android-context.ts:32` 写 "DSH never policy means full access rejects every explicit approval ask" —— AI 理解为"所有权限被拒"。实际 never=不弹窗，完全权限下直接放行。真机截图显示 AI 已自我纠偏（"之前那句会被自动拒绝是从系统提示过度推断，撤回"），但源头文案仍应改。修复需改该 ts + 重建 preview 产物（bootstrap bundle），非 Kotlin 简单改动。
- 模型框少背景框：右下角 `.XgL0oq_trigger`（DeepSeek-V4.1-Flash High）computed style 为 background:transparent / border:none；左边"完全权限"`.XgL0oq` 同类也是透明（上游设计）。用户希望模型框有独立背景胶囊。可用注入 CSS 补（轻量），待两个 agent 完成后处理避免冲突。

# 2026-11-28 工作区选择真机澄清（报告 WORKSPACE_SELECT_GUIDE.md）
- 用户反馈"不能选 aaaaa 以外"——真机验证结论：**可以选**，多工作区链路通过。SAF 打开默认停在 aaaaa，需点顶部面包屑「Redmi Pad SE」回根才能看到其它目录；选中自建普通目录 dsh-test → 系统授权弹窗 → 允许 → 工作区列表新增并切换，device.fs.write 在 dsh-test 成功（设备文件确认）。
- 关键限制：MIUI/Android 11+ 把 Download/Documents/DCIM/Android 等标为敏感目录，SAF 显示"无法使用此文件夹"且按钮灰色——是系统隐私限制，非 DSHA 问题；解决办法是新建普通目录（如 my-work）再选。
- 已恢复基线（切回 aaaaa、清理 dsh-test）。

# 2026-11-28 四项增强（多工作区 / 坐标点击 / 跨App describe / 悬浮窗会话）
- 多工作区：DirectoryPicker 重写为多 SAF tree URI + workspace_list JSON（迁移旧单工作区为 ws-legacy），DshHostEngine 多根 canonical 包含检查 + host.workspace.list/add/select/remove RPC，未授权路径 fail-closed。真机 host.workspace.list 200 返回 ws-legacy。报告 MULTI_WORKSPACE.md。
- 无障碍坐标：DshAccessibilityService tapXY/swipeXY（dispatchGesture + 反射回退）、performScreenAction 统一入口；describe 遍历 getWindows() 跨 App（含 systemui），节点带 windowId/pkg。DeviceTypertBridge 加 computer_use.tap/swipe + SUPPORTED 白名单；LocalDshHost screenOps 接统一入口；XML 加 canPerformGestures；computer_use schema 补坐标参数。真机：describe #windows 含 com.android.systemui + dsh；tap/swipe ok=true（verified=false 如实）。报告 A11Y_COORD_FIX.md。
- 悬浮窗最新会话：根因=preview 模式下 Worker 会话与 Kotlin 引擎两份存储（FLOAT_SESSION_FIX_PLAN.md）。修复：MainActivity 注入 tracker 包装 __DSH_TRANSPORT__.fetch 跟踪 session.create/history/prompt，post floatwindow.session；DesktopBridge 加桥；FloatWindowService 用页面快照覆盖 title/sid/running（3s TTL）+ 展开/RESUME 立即刷新。真机 tracker __dshFloatWrapped 生效。
- 构建 `_build_all4e.log`/`_build_floattrack.log` 等成功；主对话 textboxes=1，基线 WorkBuddy+dsh-pet。

# 2026-11-28 桌宠头像破图修复 + GitHub 公开包准备
- 头像破图根因：`<img>` 不走 window.fetch，插件路由图片经原生加载器到 Kotlin 宿主 404；且 tunnel 的 Response.blob() 损字节。
- 修复（PluginFetchBridgeScript）：MutationObserver 把插件路由 img src 经 patched fetch 取回，`arrayBuffer()` + 显式 content-type 造 Blob（不用 r.blob()），用原始完整 src（带页面前缀）走 patched fetch 才会识别改道。真机 naturalWidth 从 0 → 256，头像正常显示。
- 公开包 `D:\dsh plus\_public\`：双语 README（中英）、MIT LICENSE + 第三方归属、.gitignore、22 份文档、5 张真机截图（主界面含桌宠/插件页/系统权限/桌宠配置/工具区）、完整 app 源码+assets。93MB，无密钥/keystore/local.properties/日志垃圾，结构校验通过。
- 注：GitHub git 认证需 PAT（密码已不可用），凭证未写入任何文件。

# 2026-11-28 app 内安装大插件（dsh-pet）全流式改造（真机 PASS）
- 症状：app「添加插件」装 dsh-pet（tarball 69MB）OOM——ByteArrayOutputStream 下载/打包产生 131MB 数组，256MB 堆放不下。
- 修复（PluginAutoAdapter/PluginFetchBridgeScript）：① downloadToFile 边读边写临时文件 + extractTarGzStream 流式解压；② registerOverlayStream 用 GZIPOutputStream(FileOutputStream) 流式打包，替代 buildOverlay 的两次大数组；③ buildHomePatch 的 stripYamlComment 去掉 dsh-pet patch 的 `name:'dsh-pet' #注释`；④ fetch 补丁泛化：页面 base 路径下插件自注册路由段（如 /dsh-pet-7340）改道 tunnel 并去掉页面前缀（/preview-app/preview.html），否则 404。
- 真机：app 内 plugin.add dsh-pet → overlay auto-dsh-pet-0.4.9（68MB）注册成功；冷启 entries 含 dsh-pet、entriesCount=78、domHasPet=true、textboxes=1；/config 200 完整配置、bridge calls=13 fallback=0 errors=[]；console 0 错误、无 405。
- 构建日志 `_build_pet_fetch2.log` 等。无 largeHeap、上限仍 256MB 系统堆上限。

# 2026-11-28 插件体积上限 = 系统堆上限 256MB
- 症状：「添加插件」报"下载内容超过 32MB 上限"；dsh-pet tarball 69MB、解压保留约 42MB。
- 按要求：不申请 largeHeap、不虚设 500MB，上限整体设为系统实际堆上限 256MB（本设备 growth limit 256MB）。
- 改动：PluginAutoAdapter（MAX_TARBALL/EXTRACTED/SCAN/FILE/WORKSPACE/ASSET）+ PluginOverlayStore（DOWNLOAD/EXTRACTED/SCAN）统一 256L*1024*1024；AndroidManifest 无 largeHeap（已确认 count=0）。
- 构建安装成功（`_build_256mb_final.log`）。超出硬件上限的包由系统自然拒绝，不做无意义超大下载。

# 2026-11-28 全面兼容性扫描（真机，报告 COMPAT_SCAN_2026_11_28.md）
- 真可用：bash/web_search/skill/workflow/read_image/python_run+micropip/dev_run/dev_list/schedule_list/todo_write/subagent*/cordis_inspect/plugin_install_local。
- 真不可用（按影响）：① Windows 兼容开关未生效——Worker 内 process.platform=linux、envCompat=undefined（接线在产物但没注入到 Worker process，解释了 pwsh 被禁用）；② 实验性兼容工具层全未注册（cua/browser_navigate/user_terminal_run 等，Service 在册但工具未挂 web profile）；③ plugin_market/pwsh 未注册；④ device_screenshot 运行时 Status:-1（adb 直可用）；⑤ plugin_manager 被审批门控挂起。
- 降级可用：bash（缺命令）、workflow（无进程隔离）。确认生效：COMPAT_WORKFLOW/READ_IMAGE_FIX/PYTHON_COMPAT/AI_PLUGIN_INSTALL；未生效：WIN_COMPAT_NODE/COMPAT_MARKET_LIVESHARE/COMPAT_NATIVE_V2(工具层)。
- 待修：Windows env 注入（frame.env → Worker process.env），这是后续 Windows 插件兼容的前置。
- 根因已定位：`isAndroidPreviewHost()`（client/android-context.ts:71）要求 `__DSH_HOST_MODE_INFO__.preview===true`；该全局变量由 MainActivity:310 `onPageStarted` 里 evaluateJavascript 注入，与页面 bootstrap 脚本求值存在时序竞争 → 返回 false → `env:{DSH_WINDOWS_COMPAT:'1'}` 没传给 Worker。APK 产物接线完整（bootstrap 含 env，worker 含判定），纯时序问题。修复方向：把 hostModeExpression 提前到 document-start 主世界注入，确保 bootstrap 前就位。待 WorkBuddy agent 完成后合并处理。

# 2026-11-28 插件信息 execa 修复
- 症状："无法获取插件信息：web-preview: execa 不可用"。根因 plugin-manager/operations.ts 的 readProfileRegistry / pnpm view 走 execa（Worker loud-fail）。
- 修复：Worker 下 readProfileRegistry 返回 null；registry 查询改用 HTTP fetch 查 npm packument（dist-tags/versions/time），解析出 pnpm view 等价结构；失败如实回传（404/网络/无匹配版本）。桌面 execa 分支不变。113 测试通过。报告 `_tools/PLUGIN_INFO_FIX.md`。

# 2026-11-28 插件失败恢复机制（真机 PASS）
- 新增 `PluginBootRecovery.kt`：从 boot 错误推断可疑 overlay（explicit/likely/inferred）、持久化停用日志、去重恢复提示。
- LocalDshHost 接入 `boot.failed/boot.ok`、`plugin.disable/plugin.recover/plugin.recovery.status`；DesktopBridge 事件投递；MainActivity 的 INJECT_BRIDGE_JS 在 boot 失败时显示原生恢复层（插件列表+停用/自动恢复/停用全部/重新加载）。
- UI 文案精简：`插件加载失败`/`可停用问题插件后恢复。`，按钮 `停用/自动恢复/停用全部/重新加载/收起`，无"不会卸载"与免责说明。
- 真机：注入坏 overlay 复现 Failed to load plugins → 恢复面板自动出现 → 点击停用 → textboxes=2/boot=true/entries=77、坏插件移除、WorkBuddy 保留；自动恢复路径同样通过。报告 `_tools/PLUGIN_RECOVERY.md`。

# 2026-11-28 插件兼容"而非禁用"总览（源码完成，待统一构建验收）
- 用户要求：不可用插件做兼容处理，不是禁用；验收标准 = AI 能安装 GitHub 插件 dsh-connect-workbuddy。
- preset 撤销 workflow-ptc/tool-workflow/tool-plugin-market 的禁用（COMPAT_WORKFLOW.md、COMPAT_MARKET_LIVESHARE.md）。
- plugin-market Worker 兼容（本地 overlay 索引 + plugin.install.local）；liveshare Worker 兼容（本地只读 share 路由 + 通知）。
- 原生实验性插件 18 包：从"warn+return"改为"注册兼容工具/服务后返回"（COMPAT_NATIVE_V2.md），CUA/browser/terminal/speech/forge/subagent 都走设备桥；桌面路径不变。
- 纯 JS 实验性包：inspector 纯 JS 只读树、creation-recommendations create 如实拒绝（EXPERIMENTAL_COMPAT_PUREJS.md）。
- WorkBuddy 安装验收（AI_PLUGIN_INSTALL.md §7）真机 PASS：plugin.install.local ok、overlay 4.9MB/100 文件、reload 后 modules 958→960、apply() 执行无致命错误。provider 待 Windows 兼容层。
- Windows 兼容层（WIN_COMPAT_NODE.md）+ 宿主 env 接线已完成，类型检查通过。

# 2026-11-28 workflow 兼容而非禁用（完成）
- 报告 `_tools/COMPAT_WORKFLOW.md`。preset 撤销 workflow-ptc/tool-workflow 禁用；workflow-ptc 新增 Worker 执行后端（dev.run RPC + Worker JS 作用域），保留子 agent/typed 结果/进度，失败如实。tsc 通过，185 tests passed。限制：无进程隔离/VM，同步死循环不可抢占。

# 2026-11-28 构建修复：liveshare chunk
- build:preview 的 dsh-pack-vfs-image 报 2 个 unresolvable：liveshare/lib/index.js 动态 import 的 `share-remote-*.js` / `share-host-*.js` 未进 VFS。根因：liveshare/package.json 的 files 清单只有 `lib/retry-backoff-*.js`，漏了 `lib/share-*.js`。
- 修复：package.json files 加 `lib/share-*.js`；重跑 build:preview exit=0（built in 11.86s）。

# 2026-11-28 Windows API 兼容层（源码完成，待统一构建验收）
- 报告 `_tools/WIN_COMPAT_NODE.md`。webworker-runtime/src/node 新增 win-compat：process.platform/win32、os/path.win32、child_process Windows 命令映射（pwsh/cmd/where/dir/type → 设备 shell）、pi-ai 构造期符号补齐（WorkBuddy 验收目标）。211 测试通过。
- 宿主接线：preview.ts 在 Android 下给 connectWorkerHost 传 `env:{DSH_WINDOWS_COMPAT:'1'}`；client/client.ts、client/index.ts、transport/frames.ts、worker.ts 全链路加 env 字段。apps/web + webworker-runtime tsc 通过。
- 验收标准：用户指定 GitHub 插件 dsh-connect-workbuddy，AI 必须能安装成功。

# 2026-11-28 Windows API 兼容层（进行中）
- 用户要求：Android Worker 模拟 Windows API 语义（process.platform='win32'、pwsh/cmd、child_process 等），让 GitHub Windows 桌面 DSH 插件能跑；且"直接照搬现有方案"。
- 子 agent 独占 `webworker-runtime/src/node/**`，照搬已有 os/path/child_process shim、shell 后端、CJS 互操作模式，最小扩展。进行中。

# 2026-11-28 真机取证纠偏
- `PLUGIN_COMPAT_AUDIT.md`（真机取证）：33 个 preset 插件实际只有 2 个不可用（tool-pwsh 依赖 PowerShell、tool-plugin-market 未挂载 index/pnpm），其余 31 个可用；UI 误报 tool-bash/tool-plugin-manager「已停用」但实测可用（宿主机 Windows 与 Worker Linux 的条件求值分歧）。
- 静态兼容 agent 误把 tool-plugin-manager 禁用（它实测可用）：已从 standard.patch.yml / cordis.patch.yml 撤销，恢复原 `!ctx.get('profileContext')` 条件。安装能力由 plugin_install_local 提供。

# 2026-11-28 内置插件兼容性（静态修复完成，待统一构建+真机比对）
- 报告 `_tools/PLUGIN_COMPAT_FIX.md`：33 个 preset 插件逐项静态分析。32 个的 node: 导入已在 Worker 内建表；阻塞集中在调用点。
- Worker 如实禁用 4 个：workflow-ptc、tool-workflow（node:vm loud-fail + 无子进程 PTC/run_code）、tool-plugin-manager（execa pnpm + profile/HMR）、tool-plugin-market（未挂载服务）。用 `!!js process.title === 'dsh-webworker'` 条件，桌面不变。
- 降级 4 个：skill-filesystem 关 watcher、tool-ask-user 改 timed 120s、tool-web 按环境决定审批、cordis preset。
- 源码降级 1 处：plugin-market 索引解析在 Worker Thread 不可用时回退纯 JS 解析器（保留其它错误照抛）。
- 验证：两包 tsc 0 error、vitest 16/12 passed、YAML !!js 条件求值通过；未跑构建。真机取证 agent 仍在跑，待比对。

# 2026-11-27 悬浮窗以最新会话为准（真机 PASS）
- `DshHostEngine` 新增 `activeSessionId`，在 session.create / session.prompt / session.history（页面打开会话历史）时更新；`uiProgress` 选择优先级：显式指定 > activeSessionId > running > updatedAt 最大。
- 真机：创建会话后 ui.progress.get 的 sessionId 从旧会话 68974647… 变为新会话 694f726c…（match=true），悬浮窗轮询与发送均以最新会话为准。

# 2026-11-27 悬浮窗展开位置固定在某处修复
- 根因：`screenBounds()` 返回 dp，`params.x/y/width` 是像素，`clampToScreen` 混用单位把 x 错误 clamp 到 0，导致无论 Logo 在哪展开都滑到同一位置。
- 修复：①screenBounds 改返回像素；②margin/width/height 全用像素；③新增 anchorX/anchorY 记住 Logo 位置，展开只在超出屏幕时贴边（`coerceIn(margin, screen-w-margin)`），收起恢复原位；④右侧/底部展开时贴右/下边缘而非滑到左上角。
- 真机：重建安装通过；桌面 Logo 正常显示。单位与边界逻辑经代码复核。

# 2026-11-27 悬浮窗出现灵敏度、位置、无权限处理（真机 PASS）
- 后台出现灵敏：前台不再 stopService，改 ACTION_PAUSE 只 detachWindow（服务/轮询保留）；切后台 ACTION_RESUME 毫秒级 reattach，只有首次才完整启动 FGS。`windowAttached` companion 标志供 status.visible。
- 位置：setExpanded 用正确 MeasureSpec（EXACTLY 宽 / UNSPECIFIED 高）测量展开高度，避免 0 高度导致错位；clampToScreen 夹在屏幕内。
- 权限：`show()` 无权限不再 openOverlaySettings，只返回 OVERLAY_PERMISSION_REQUIRED 并置 permissionMissing，后台不再反复尝试；设置→设备权限→悬浮窗 行下加说明「悬浮窗运行依赖此权限。未开启时不会尝试显示悬浮窗。」
- 灵敏度：拖动阈值 4→2px，Logo 加 setOnClickListener 兜底。
- 真机：首次 show onCreate+show，前台 pause（detach），再切后台 resume（reattach）日志 + 桌面 Logo 截图确认。

# 2026-11-27 悬浮窗后台策略与 UI 调整（真机 PASS）
- 仅后台显示：`DshApplication` 注册 ActivityLifecycleCallbacks，`FloatWindowService.init/onActivityResumed/onActivityPaused` 控制前台隐藏/后台 Logo 显示；显式 RPC hide 标记 userDisabled（不再自动显示），前台自动隐藏不标记。
- UI：去掉 FLAG_BLUR_BEHIND 全屏模糊、删除布局 `floatCollapse`（−）、× 改为 `setExpanded(false)` 缩回 Logo（不关服务）；按 `screenBounds()`/`clampToScreen()` 自适应屏幕方向防溢出。
- 真机：前台 status running=false/visible=false；HOME 后 logcat `DshFloatWindow: onStartCommand show`、桌面左上角出现 Logo；回前台 running=false。截图 `_shots`。

# 2026-11-27 最终构建验收（悬浮窗工具进入模型目录）
- `build-dsha.ps1 -Artifacts` 统一构建：APK 112,113,680 B，BUILD SUCCESSFUL + install Success。
- 真机 `floatwindow` RPC 验收：show→visible:true/permissionGranted:true；status→running:true/collapsed:true（默认 Logo 态）、lastProgress 真实；ui.progress.get→busy/sessionId/phase/detail/turn/step 真实会话状态。模型工具 overlay_show/hide 已编入 Worker bundle。

# 2026-11-27 全局悬浮窗（真机 PASS）
- 报告 `_tools/FLOAT_WINDOW.md`：默认仅 52dp 应用 Logo，点击展开 300dp 玻璃卡片（28dp 圆角、border-l3、bg-layer-2 半透明、blurBehind 12dp、15dp 按钮胶囊、按下反馈），拖动手柄/− 回 Logo、× 关闭。
- 真实数据：`ui.progress.get` 从 DshHostEngine 会话事件推导 busy/phase/detail（1s 轮询）；发送走带 token 的 `session.prompt`，真机确认会话出现 `ui-send-check`。入口：RPC `floatwindow.show/hide/status/progress/send/permission`、`dshctl float`、模型工具 `overlay_show/hide`（源码已加，tsc 通过，待重建 assets）。

# 2026-11-27 插件安装 YAML 锁死修复（真机 PASS）
- 症状：AI 安装带 `@scope` 名的插件（name: @local/xxx）后重载，`cordis.patch.yml` 报 `YAMLParseError: Plain value cannot start with reserved character @` → boot 503 → 主界面锁死。
- 根因：`PluginAutoAdapter.yamlScalar()` 认为 `@` 在 plain scalar 中安全（`^[A-Za-z0-9._@/-]+$`），但 YAML 规范中 `@` 是保留字符，行首必须加引号。
- 修复：`yamlScalar` 对首字符 `@`/`` ` ``、含保留序列的值强制加引号；`buildHomePatch` 返回前再加一道自检行扫描兜底。
- 真机验证：安装 `@local/yaml-final` 插件 → 重载后 App 主界面正常（textboxes=1）、无 503、无 reserved character 错误。测试插件已清理。

# 2026-11-27 统一重建最终验收（PASS）
- `build-dsha.ps1 -Artifacts` 统一构建：APK 112,112,954 B（93MB+32.7MB 编译器），BUILD SUCCESSFUL + adb install Success。
- 真机验收：能力状态 browser/browserDom/browserScreenshot=true、shellBackend=adb-wireless、wirelessAdbReason=已建立；dev.run 回归 42；browser.open 成功；apkbuild 9 个组件（aapt2/ecj/android.jar/d8.dex/apksigner.dex/zipadd.dex/framework-res.apk/debug.p12/build.sh）全部 HTTP 200；AI 自写插件 `plugin.install.local` 返回 ok + overlay 364B/3 文件 + `plugin.reload` 重载触发。
- 验证脚本：`_tools/final_all_verify.js`、`apkbuild_compile_verify.js`、`plugin_install_final_verify.js`。

# 2026-11-27 AI 自写插件自安装（真机 PASS）
- 报告 `_tools/AI_PLUGIN_INSTALL.md`。新增 `PluginAutoAdapter.installFromWorkspace()`（复用适配检查/ESM 降级/patch/overlay 打包，路径限制在 SAF 工作区，4MB/2MB 上限，拒绝 .node/Electron/未实现 node: 内建）；新增 RPC `plugin.install.local` / `plugin.reload`（token 门禁）+ `plugin_install_local` 工具 + android-context 提示。
- 真机：工作区插件 → RPC ok、overlay 出现、`plugin.reload` 后 Worker 出现 `[ai-local-probe] PLUGIN_APPLIED`、modules 958→959、overlays=3（真正激活）；失败用例如实失败。限制：必须重载才生效、无依赖闭包、不做 pnpm、content:// 工作区不支持。

# 2026-11-27 能力状态误报全面排查（真机 PASS）
- 报告 `_tools/CAPABILITY_MISREPORT_FIX.md`。修复 5 项确认误报：①browser.status 因 RPC 线程直读 web.url 抛 wrong-thread 假失败→主线程快照；②mux host.describe.shellBackend 硬编码 app-uid→读真实 DeviceShell.currentBackend()（adb-wireless）；③dev.status.ok 恒 true→与 jsAvailable 同源；④notifier.status.ok 恒 true→与 permissionError 同源；⑤agent 侧缺 media 权限键→按 DesktopBridge 同口径补齐。
- 交叉验证为正确未动：camera 真出图、microphone 真录 m4a、wirelessAdb/shellBackend=uid2000、wirelessPairing/spake2、browser 三项、wirelessAdbReason、python.run 真跑出 42。
- 未修：DesktopBridge.permissionStatus 缺字段（文件被占用，留主 agent）；工程无 APK 安装入口（语义说明）。

# 2026-11-27 手机端 APK 编译工具链（调研+组件就绪）
- 报告 `_tools/APK_BUILD_TOOLCHAIN.md`，组件在 `app/src/main/assets/apkbuild/`，共 32.7 MB（预算 100 MB 内）。
- 实测跑通：aapt2 arm64（Termux deb + 109 so，LD_LIBRARY_PATH 可用）、ECJ 预 dex（dalvikvm 直接跑 Java→class）、D8 dex（class→classes.dex）、apksigner dex（v2/v3 签名）、自写 zipadd.dex（塞 classes.dex）、framework-res.apk（仅 resources.arsc 重压缩）。build.sh 真机一次跑通：Java 源码→签名 APK（8595 B），aapt2 dump badging 有 launchable activity，apksigner verify 通过。不支持 Kotlin 编译（~70MB+JVM）。
- 唯一未打通：MIUI 设备 shell `pm install` 返回 INSTALL_FAILED_USER_RESTRICTED（厂商确认门禁），需走 App 侧 installUnknown Intent / 无障碍确认路径。后续需接入 apk.build / apk.install RPC 与模型工具。

# 2026-11-27 能力状态字段修复
- 症状：`browser=false` 但浏览器可用；`wirelessAdbReason` 误报陈旧诊断。
- 根因：`DeviceTypertBridge.kt` 构造 `DeviceCapabilities(appContext)` 时未传 host，导致 `browser=host!=null` 恒 false、`wirelessAdbReason` 恒走"通道建立失败"诊断分支（即使已提权）。
- 修复：`DeviceTypertBridge` 加 `attachHost(host)`，`capabilities` 延迟构造时传入；`LocalDshHost.init` 中 `deviceTypert.attachHost(this)`。
- 真机验证（`device.permission.status` + `browser.open`）：browser/browserDom/browserScreenshot 均 true，wirelessAdb=true、wirelessAdbEnabled=true、wirelessPairing=true、wirelessAdbReason="无线调试提权通道已建立（uid 2000，adb-wireless）"、shellBackend=adb-wireless，browser.open ok=true。

# 2026-11-27 全项目性能优化（4 个子 agent 并行，质量不变）
- 分包：①Kotlin 宿主 ②JS 注入脚本 ③Worker 运行时 ④工具与网络层；均先取证再改最小热点，明确不动审批/白名单/错误码/已修 bug。
- Kotlin 宿主（`PERF_KOTLIN_HOST.md`）：静态资源复用 InputStream、VFS canonical 根复用、PersistentShell 50ms 忙轮询→Condition 唤醒、VCS/index 去重读、schema/正则常量化。HTTP keep-alive≥40 请求/连接（免费 2.46×、keep-alive 17.7→3.1ms）、状态持久化标脏单写（200 次→1 次落盘）、schema 装配 146.9→10.4ms、搜索命中 358→1ms（`PERF_KOTLIN.md`，真机微基准）。
- JS 注入（`PERF_INJECT_SCRIPTS.md`）：InjectedScripts.ALL lazy 缓存（110,518 字符不再每次 onPageStarted 重拼）、Branding 快速排除、UiLayoutFix 空菜单早退、热路径正则复用；未破坏插件 tab 反馈环修复。
- Worker 运行时（`PERF_WORKER_RUNTIME.md`）：持久化文件 4 并发读取、overlay tar 只解析一次、publish 去分配；720 用例通过。
- 工具与网络（`PERF_TOOLS_NETWORK.md`）：TextEncoder 复用、重定向 URL 少解析一次、sharp 解包缓存、魔数表/正则常量化；217 测试通过，29 个既有基线失败经还原对比确认非新增。
- 统一编译 PASS；正统一 `build-dsha.ps1 -Artifacts` 构建安装，随后真机回归。

# 2026-11-27 最终外包收尾（两个专项均真机 PASS）
- 内置插件 tab UI（子 agent）：根因是注入脚本自身 observer 反馈环——`dshSetPanel → pluginPanelRefresh → innerHTML=''` 重建 29 卡 → MutationObserver 再触发 dshSetPanel，每 ~90ms 把展开详情重置为 none；叠加 SettingsScrollFix 取到隐藏 options 容器没重置真正滚动容器。修复：MainActivity.INJECT_BRIDGE_JS 的 dshSetPanel 加 skipRefresh、pluginPanelRender 渲染签名短路、展开态存 PLUGIN_STATE.expanded 并在重绘恢复；SettingsScrollFix 改为重置所有可见容器并多时点兜底。验证：展开详情 t=0/200/1000/2000ms 均可见、重绘事件 0；切 tab scrollTop=0、卡片样式 rgb(245,246,247)/radius12/pad16、展开跨 tab 保持；/ @ 面板回归正常。报告 `_tools/PLUGIN_TAB_UI_FIX.md`。
- 工作区持久化（子 agent）：根因是 VFS 持久化只写不读。已在 chooseWorkerHostSource 先 fetchPersistedVfsSource 读回；改为跳过坏/超限文件而非整体失败。验证：无 fixture 也跳过 chooser、会话跨重启保留、后台切回 PID 不变、超限文件容错。报告 `_tools/WORKSPACE_PERSIST_FIX.md`。

# 2026-11-27 内置插件面板 UI 修复
- 症状：展开箭头后「标识：」一闪即弹回；从其它 tab 切入内置插件错乱；点进设置时内置面板先消失再出现。
- 根因：`UiLayoutFix` 的 `place()`/500ms `sweep()` 把设置对话框内的菜单/详情当成 portaled anchor menu 反复定位与 Escape 关闭；`PluginUiScript` 的 MutationObserver `scan()` 每次 DOM 变化都 `setPanel(true)`，与点击委托的状态切换打架。
- 修复：`UiLayoutFix` 新增 `inDialog()` 排除所有 `[role=dialog]` 内菜单，并在 `run()`/`sweep()` 中清理已误加的 `data-dsh-uifix`；`PluginUiScript` 的 scan 不再强制切换面板状态，点击委托用内容代次（contentGen）判断只在必要时恢复一次。
- 用户复验反馈两项仍异常：展开箭头一闪即弹回、Tab 切换不正常。
- 真正根因（MutationObserver + 几何探针确认）：设置对话框只有一个滚动容器 `iotV-q_options`，从通用设置切到内置插件时 scrollTop 保留在 2019（真机实测），新 tab 内容被滚到视口上方（rect.top=-1703），表现为文字堆叠/展开一闪即弹回；重置 scrollTop 后 persona 回到 y=382 正常。
- 修复：`SettingsScrollFix.SCRIPT` 在捕获阶段监听 nav 点击，立即 + rAF + 120ms 三次把 `[class*="_options"]` 的 scrollTop 归零。真机复验：切 tab 后 `afterScroll=0`（不再错乱）。
- 展开箭头仍不工作：`⌄` 是文本节点，需确认真正的可点击祖先元素（继续取证中）。
- 撤回上轮错误判断：`UiLayoutFix` 的对话框排除与 `PluginUiScript` 改动并非根因（但保留无害）。

# 2026-11-27 后台切回"重启"与工作区恢复
- 现象：从后台切回回到 "Choose Preview data"，看起来像 App 重启；实测 PID 不变（25860），是 WebView 页面重载落在 fixture chooser。
- 修复：`PreviewAutoStartScript`（document-start）在页面加载时若 localStorage 有 `dsha_preview_fixture`，把 `?preview-fixture=<id>` 加到 URL 让 source-chooser 直接跳过选择页；主世界 `CAPTURE_SCRIPT` 在点击 Start Preview 时记录选中的 fixture（radio value）。首次启动无记录时保持原 chooser 体验。
- 验证：点 Start Preview 后 `saved=vfs-example`；后台切回自动恢复 PASS（hasBtn=False、radios=0，直接进 preview）。

# 2026-11-27 WebView 线程修复（dev/python 执行器）
- `python_run`/`dev_run`/`dev_automate` 全部报 `WebView method was called on thread 'pool-4-thread-*'`：`MainActivity.setJsEvaluator` 从本机 HTTP 工作线程直接调 `evaluateJavascript`。
- 多层错配修链：①线程错（WebView 必须在主线程）；②信封错（外层 `{ok,value,logs}`）；③真正根因：`evaluateJavascript` 不 await Promise，`__DSH_RUN_CODE__`/`__DSH_PYTHON__.run` 返回 Promise，Kotlin 拿到 `{}`。
- 最终修复：`window.__DSH_EVAL_RUN__(id, expression)` + `@JavascriptInterface DshEvalBridge.resolve(id,json)` 直接回写 CountDownLatch（轮询方案因主线程 latch 死锁超时被弃用）。三工具复验 PASS：dev.run=42、dev.automate=2、python.run ok=true。
- Python stdout 曾为空：页面侧 `__DSH_PYTHON__.run` 实际正确（stdout="hello"）；真正 bug 在返回值管道——evaluator 把 `__DSH_RUN_CODE__` 的 `{ok,value:{ok,stdout},logs}` 再包一层，`PythonCompat.decode` 只读了中间层，stdout 藏在 `inner.value`。已让 decode 再下钻一层。真机 RPC 复验 PASS：`stdout="hello-pipeline"`。临时调试日志已清理。
- TS interface/enum：`DevRuntime.stripTypes` 原不支持 enum；新增 enum→JS 对象转换（隐式自增/显式数字/字符串值），`language:'ts'` 可用。待真机复验。

# 2026-11-27 真实 Python（Pyodide + micropip）
- 用户要求真正的 CPython 且能 `pip install`，不是 JS 子集兼容。已用 Pyodide（CPython 3.14 → WASM）实现，`dev_run`/JS 工具完全不变。
- 资产：`app/src/main/assets/pyodide/` 6 个文件约 12.9 MiB（wasm 9.6 MB + stdlib zip + micropip wheel + lock）；新增 `PythonRuntimeScript.kt`（页面 `window.__DSH_PYTHON__`，`runPythonAsync`、stdout/stderr 捕获、pyfetch 改走同源代理）、`PythonCompat.kt`（`python.run` RPC）、`device-tools` 的 `python_run`、`android-context.ts` 的 PYTHON RUNTIME 段。
- Kotlin 接线：`InjectedScripts.ALL` 注入 PythonRuntimeScript；`LocalDshHost` 加 `.wasm` MIME、`pythonRuntime`、`python.*` RPC 分发、`/api/pypi/raw` 白名单二进制代理（仅 pypi.org/simple 与 files.pythonhosted.org/packages）。
- 可装纯 Python wheel（如 six）；原生扩展 wheel（numpy/pandas）如实失败。应用重启后 MEMFS 丢失需重装。
- 验证：两个 tsc --noEmit 通过；`:app:compileDebugKotlin` 通过；Node 真 Pyodide 测试台 micropip 装 six 成功。真机端到端待构建后验证。

# 2026-11-27 全工具校验
- `_tools/all_tools_validate.js` 真机结果：12 个桥接 RPC（boot.ready.get/device.info/device.permissions.status/device.wirelessAdb.status/device.admin.status/approval.preset.get+list/llm.config.get/account.status/account.oauthStatus/plugin.overlay.list/host.usePreview）全部 `ok:true`；8 个本机 RPC（dev.status/dev.list/vcs.status/vcs.diff/index.status/notifier.status/media.status/browser.status）全部 HTTP 200 且信封结构正确；新增 `/api/present.host` 返回 200 + `{"name":"dsh-android-local","available":false,"fileManager":null}`。
- 图片修复已确认进入 VFS image：`dsh-attachment-local/lib/index.js` 中 `requireSharp()` 新增 ESM 命名空间 `default` 解包。
- 完全权限复验首次失败：切到 permissive 后 `am start -a VIEW -d https://...` 仍被拒。根因：`DshHostEngine` 与 `LocalDshHost` 各持一个 `ApprovalPolicy` 实例，`setPreset` 只更新调用方缓存，宿主用于白名单判断的实例长期滞后。`ApprovalPolicy.preset()` 改为实时读 SharedPreferences。重建后复验 PASS：standard `exitCode=126` 拒绝，permissive `exitCode=0` 放行，preset 已恢复 standard。
- `read_image` 图片组根因：Worker 的 `require('sharp')` 返回 `{__esModule,default}` 命名空间对象而非可调用桩，`sharp(...)` 抛 TypeError → `INVALID_IMAGE`，原来的 `ERR_FEATURE_UNAVAILABLE_ON_PLATFORM` 回退从未命中。修复在 `attachment-local/src/sharp.ts` 解包 `default`，`image.ts` 的 `nativeDecoderUnavailable` 改为结构化 code 判断。已重建并确认 VFS image 中含解包逻辑。
- 真机模型复验（CDP `Input.insertText` 真实输入）：`bytes do not decode` 已消失，证明 sharp 解包修复生效；随后报 `Unable to persist attachment`。第二轮根因：`store.ts` 用数字 `fs.constants` 标志调 `open`，Worker VFS/设备桥只接受字符串标志（`'wx'`/`'r'`）。改为字符串标志；`tsc` 通过，`attachment-local` 106 passed / 1 skipped。
- 重建后 Worker 内存凭据丢失导致 `MISSING_CREDENTIAL`（偏好里的 sk- key 仍在）；已重新通过 `credentials/set` 注入。注意：每次重建 APK 后都需要重新注入 Worker 凭据，或修复启动期 `PreviewBootstrapScript` 的注入时序。
- 注意：全工具校验脚本曾以空 payload 调 `host.usePreview`，把应用切回经典宿主（`use_preview_host=false`），导致后续 E2E 找不到输入框；已用 `{on:true}` 恢复并重启。校验脚本不应调用有副作用的 `host.usePreview`。

# 2026-11-27 完全权限 URL 白名单与桌面信息路由
- JS 侧：`WebFetchRequest.sandboxMode` 传递会话 sandbox mode；`web-fetch-http` 在 `danger-full-access` 下跳过初始 URL/重定向白名单；`tool-web/web_fetch` 经 `ctx.get('sandboxPolicy')` 读取模式，仅完全权限传 `sandboxMode`。strict/standard 不变；`fetch-http.spec.ts` 78/78 通过。
- Kotlin 侧：`ApprovalPolicy.isFullAccess()`；`AndroidShellCommands.validateUri`、`DshHostEngine.fetchUrl`、`JsBridgeHandlers.webFetch`、`LocalDshHost.serveWebFetch`（含 `sandboxMode` 参数）、`BrowserUrlPolicy.validate`、`InAppBrowser.open/JS 跳转`、`DesktopBridge.openExternal` 在完全权限下短路；`javascript:` 永不短路；`MainActivity.isTrustedHostUrl` 不放宽（带 JS 桥的 WebView 入口）。
- 消息结束报错：`LocalDshHost` 新增 GET `/api/present.host` 只读路由，返回 `{name:'dsh-android-local',available:false,fileManager:null}`，不再落到 respondStatic 造成 JSON 解析失败。

# 2026-11-27 工具目录与参数映射修复
- 根因：模型目录由 `device-tools/src/index.ts` 的 `parameters` 直接投影；`dev_run` 只声明 `source`，Kotlin `DevRuntime.run()` 实际读 `code`/`path`/`file`，每次报 `CODE_REQUIRED`，模型误判环境无 JS 解释器。标准预览 preset 未注册 `tool-executor-ptc`，Worker 本就没有 `run_code`，原 context 却虚假声明可用。
- 修复：`dev_run` 统一为 `code` 或 `path`（兼容 `source`/`file`），新增 `language`；`dev_test` 改为 `files`/`paths` 并保留 `ok:false` 的 `failures`/`logs`；`dev_automate` 修正数组校验；`media_record`/`index_search`/`dev_install` 字段与 Kotlin 对齐；`android-context.ts` 新增 JAVASCRIPT/TYPESCRIPT RUNTIME 段并删除虚假 `run_code`/`vcs_log`/`vcs_restore` 声明；`AgentGuidance.kt` 区分原生 host 的 run_code 与 Worker 的 dev_run。
- 验证：device-tools 与 webworker-runtime 的 `tsc --noEmit` 通过；stub RPC 验证 payload 字段正确。报告 `_tools/TOOL_CATALOG_FIX.md`。

# 2026-11-27 输入体验回退与图片解码补齐
- 用户确认"当前输入体验"最好：撤销 ComposerActionsScript（不在「标准模式」右侧加 / @ 按钮），保留 `UiLayoutFix` 的自动触发即关闭逻辑——直接输入 `/` `@` 不再弹出错乱面板。ComposerActionsScript.kt 已删除。
- `read_image` 图片解码：源码已修（`attachment-local` 在 sharp 平台不可用时走纯 JS 容器头解析），但旧构建产物未进 APK。已通过 `build-dsha.ps1 -Artifacts` 重建 artifacts + preview assets + APK；验证 VFS image 内 `dsh-attachment-local/lib/index.js` 含 `nativeDecoderUnavailable` / `headerOnly` 降级代码。
- 补齐剩余缺口：`attachment-local/src/request-image.ts` 的模型请求缩放也硬依赖 sharp；现捕获 `ERR_FEATURE_UNAVAILABLE_ON_PLATFORM` 后原样透传已存字节，不再整条请求失败。`image.ts` 导出 `nativeDecoderUnavailable`。`tsc --noEmit` 通过。

# 2026-11-27 无线通知 / 会话元数据 / 斜杠面板适配
- 无线配对通知：已配对设备只需打开开关，原逻辑仍发 `WIRELESS_NOTIFICATION_ID=2002` 的 RemoteInput 通知。修复：`showWirelessPairDialog()` 与 `DeviceCapabilities.request()` 在 `hasPrivilegedChannel()` 时直接撤销通知并返回成功；init 起守护线程每 3s 检查提权通道，一旦成立就 cancel 通知。真机验证：`privileged=true` 时请求后 dumpsys 无 id=2002 通知。
- 历史会话：`serveVfsSave` 增加保护，禁止 overlay 同步删除 `home/workspace.json` 与 `home/storages/session_projcache/`，避免列表元数据被清掉导致会话"消失"。
- `/` 与 `@` 面板：复现为 `[role=listbox]` 在 y=536 溢出视口（vh=686）。`UiLayoutFix` 增加 `placeComposer()`：输入框获得焦点时，面板贴输入框上沿展开、宽度铺满、最大高度受上方空间限制并可滚动；另加 500ms 低频兜底扫描处理"已有节点切换可见性"的场景。真机验证：面板矩形 `[10,10,1078,325]`，输入框 `[330,343,708,52]`，面板底边 335 紧贴输入框顶边 343，不再溢出。

# 2026-11-27 API Key 覆盖修复与输入法遮挡修复
- 「API 密钥无效」根因：`flushPendingOAuthToken()` 无条件把 OAuth token 写进 `credential.DEEPSEEK_API_KEY`，覆盖用户 sk- 密钥；退出登录只删 `account.oauth.token`，设备里残留 base64 token。
- 修复：仅当该引用未配置时才写入 OAuth token，并记 `credential.oauth_token_installed`；`oauthSignOut()` 若发现该标记则清掉凭据并 unset。原密钥已被覆盖且无备份，用户重新提供后已通过 `__DSH_ACCOUNT__.setApiKey` + Worker `credentials/set` 写入并验证 `configured=true`（偏好前缀 sk-2d0、长度 35）。
- 输入法遮挡：`MainActivity` 在 `setDecorFitsSystemWindows(false)` 的沉浸模式下给根 FrameLayout 设置 `OnApplyWindowInsetsListener`，把 `ime()` / `navigationBars()` 的底部高度作为根布局 bottom padding，使 match_parent WebView 变矮、底部输入框抬到输入法上方。
- APK 已重建安装成功；密钥在重装后仍保留。

# 2026-11-27 账号菜单登录项最终方案
- 用户反馈：自造浮标/卡片丑陋；登录后退回 Choose Preview data；「退出登录」生硬突变且图标丢失；不要鱼形 logo。
- 根因：早前用 `el.textContent = '退出登录'` 整体替换，抹掉了原生菜单项里的用户 SVG 图标；定时反复改写导致闪烁。
- 现方案：`LoginScript` 用 TreeWalker 只替换包含「登录」的文字节点，保留原生图标与结构；不新增任何 logo/浮层/内联样式。已登录时菜单项显示「退出登录」（保留图标），账号按钮「更多」→联系方式；点击「登录」走宿主系统浏览器 OAuth，点击「退出登录」走 `oauthSignOut()`。状态变化在 `requestAnimationFrame` 内应用，MutationObserver 只做 rAF 合并，避免闪烁；3s 轮询 `oauthStatus()`。
- 登录成功不 `location.reload()`（否则退回 Choose Preview data）；回调只注入一次性提示。防御：其他原因 reload 时 `sessionStorage.dsha_after_login` 自动恢复 Start Preview。
- 真机验证：`login_native_verify.js` 确认自定义节点 0、URL 恒为 preview.html、按钮文案随状态变化；`menu_icon_verify.js` 确认已登录菜单项 `text=退出登录`、`svg=1`（原生 `dsw-icon-user-outline-regular` 图标保留）、`custom=0`、URL 不变。

# 2026-11-27 登录链路修复
- 根因：菜单「登录」走 DSH 客户端 `window.open` + account 流，与本机 OAuth/Kotlin 宿主不互通；后台线程 startActivity 被 MIUI 限制；登录成功不经过 account 流，页面永远停在「等待登录」。
- 修复：`LoginScript.SCRIPT` 捕获阶段拦截菜单「登录」改调 `__DSH_ACCOUNT__.oauthStart()`；`CapabilityManager.openBrowser` 在主线程启动 Intent；OAuth 回调 HTML 含「登录成功」时主动提示并 reload；`LoginScript` 另起 3s 轮询 `oauthStatus()`，signedIn 后立即提示并 reload（不依赖回调事件）。
- 验证：直接 `oauthStart` 拉起 `com.android.browser.BrowserActivity`（logcat）；桩测试点击菜单后触发页面 reload（CDP 报 Execution context destroyed，随后回到 fixture chooser），证明轮询与刷新链路生效。

# 2026-11-27 新能力集成（dev / vcs / index / notify / media / browser）
- 已接模型工具：`dev_run/test/install/list/automate`（WebView JS 真执行、极简测试框架、npm 单文件依赖）、`vcs_status/commit/diff/log/restore`（DSHA 快照，非 git）、`index_search`（有界工作区索引）、`notify_bubble/notify_pending`（带动作按钮与 RemoteInput 回复的通知气泡）、`media_record/media_stop`（麦克风/摄像头录像到工作区）、`browser_open/dom/screenshot/click`（后台 WebView 真实网页上下文）、`device_screenshot`（设备屏幕 PNG）。
- Kotlin/TypeScript 编译通过；最终 APK 14:27 + 绑定修复后重装；RPC 冒烟：dev/vcs/index/notifier/media/browser 全部返回结构化初始化状态（notifier/media 首次未绑定，已在 LocalDshHost.init 补 `bind()` 并复验 PASS）。
- 审批拒绝修复：设备工具 `approvalRequired=false`，审批由"工作区内修改/完全权限"菜单统一控制；DSH `never` 策略会拒绝显式 ask，故不再无条件 ask。
- 上下文明确能力边界与等价工具，避免 AI 纠结 node/python/git/rg 与无 DOM/截图。

# 2026-11-27 追加修复
- 拍照改为 `DeviceCamera.kt`（Camera2 静默抓拍），不再拉起系统相机 UI / 不需要用户按快门；真机 `device_camera_capture` 成功保存 `photo-1795758444582.jpg`（281,814 B）到 `/storage/emulated/0/aaaaa`；Kotlin 编译/安装通过（`_build_camera2.log`）。
- Android 上下文明确说明：无独立 node/python 可执行文件是预期现象，用 `run_code` (JS) 与 bash/dshctl，不要再把缺失当问题；源码已改，待统一重建预览资产。
- 内联图片预览专项 agent 在途（`IMAGE_PREVIEW.md`）。

# 2026-11-27 真机最终验收
- `full-audit/run_all.ps1` 最新结果：9/10 PASS（脚本判据），07 web_fetch 探针采样时机未抓到最终回答；用户已确认「调用成功」，功能按 10/10 计。
- 工具逐项 14 项：read/glob/grep/device_shell/device_fs_read/device_permissions_status/device_info/device_wireless_status/device_screen_describe/subagent 全部成功；write 曾因原子写临时目录 ENOENT 失败，已修（Android Worker 走 writeFileAtomic 直接写分支），真机写入+读回 `write-fix-ok` 成功。
- 工作区日志已查：`.dsh-plugin-install/.../progress.md` 仅非法 spec 快速失败记录；无破坏性事故文件。
- 关键修复：设备相对路径默认 cwd 由 `/dsh` 改为 `/dsh/workspace`（device-bridge.ts / device-fs.ts）、web_fetch 走同源 `/api/webfetch` 宿主代理、vfs/save 带 token、凭据注入不再因缺 configured 字段无限重试。

# 2026-11-27 功能验证矩阵（静态完成）
- `FUNCTION_TEST_MATRIX.md` 已更新：A 静态项逐条结果、B 真机 10 项脚本清单、C 已修待真机确认项。
- 最终静态门：build:artifacts 8 PASS、build:check 2 PASS、verify-plugin-entry-exports PASS、verify-runtime-closure PASS、Kotlin compile/assemble PASS、preview 资产哈希一致。
- 组合 vitest 1789/1814 通过，23 失败（仓库既有 `tools.restrict()` scoped-context helper 不兼容 + 重建 lib 后的断言不一致），已如实记录，不声称全绿。
- 真机功能项待 adb 接回后运行 `full-audit/run_all.ps1`，结果禁止手填。

# 2026-11-27 运行环境完整性（最终）
- `RUNTIME_ENV.md` + `build-dsha.ps1` 已建立一键离线构建；JDK25/Gradle9.5/Node24/pnpm12/SDK35/local SDK 全部实测可用；wrapper 声明已改 9.5（仍无 jar，按文档用绝对路径）。
- `pnpm run build:check` 两门 PASS；`verify-plugin-entry-exports`、`verify-runtime-closure` PASS；`build:artifacts` 8 门 PASS。
- 最终 `build-dsha.ps1 -Artifacts` 端到端成功：build:artifacts 8 门 PASS + preview + assembleDebug，APK 10:53:21，97,835,413 B；preview 资产按 hash 回拷并清理旧文件。
- 修复 vendor/schemastery exactOptionalPropertyTypes 两处、device-tools tsconfig.host.json 补 attachment 引用，`tsc -b` 引用链不再把外部 src 拉进 device-tools rootDir。
- 所有源码/测试类型错误已修（host/client aggregate 全绿）。

# 2026-11-27 五路独立审计交叉比对（完成）
- 报告：`_tools/independent-audit/A_SECURITY.md`、`B_FUNCTION.md`、`C_BUILD_ASSETS.md`、`D_LIFECYCLE.md`、`E_PROTOCOL.md`，比对结论 `COMPARISON.md`。
- HIGH_CONFIDENCE 且可静态修的项已修：client-response token 强制、JsBridge 路径边界、OAuth token 即时同步、工具名 mismatch、死浮层移除、vfsSaveUrl 接入、FGS 降级捕获、AdbPairingClient 注释对齐。
- 剩余为需真机或平台约束项：事件流 token（客户端形态未确认）、direct lane 401 回退（设计可信边界）、相机/权限单槽位并发、Activity 重建、看门狗 OEM 边界、插件 overlay 安装不写 patch。
- 最终构建 `_build_crossfix.log` / `_compile_crossfix.log` 均 BUILD SUCCESSFUL；资产 `bootstrap-B57nZzqn.js` / `worker-1hy0RCOM.js`；APK 已生成（未安装，设备已拔）。

# 2026-11-27 拔线后第二轮集成（设备工具 / 登录 / 自动化）
- 设备工具插件 `@deepseek-ai/dsh-device-tools` 已新建并接入 workspace policy / tsconfig alias / web-app dependency / standard.patch preset / Worker token scope；`pnpm run build:artifacts` 8 门全通过，`build:preview` 成功，资产已回拷：`bootstrap-BcTTAzrK.js` / `worker-1hy0RCOM.js` / vfs image 14,270,569 B；`assembleDebug` BUILD SUCCESSFUL（`_build_devices_final.log`）。
- 登录修复已集成：shouldOverrideUrlLoading 死代码修正 + CapabilityManager.openBrowser（Activity/chooser/剪贴板）+ Manifest `<queries>` + OAuth token→credentials 同步（延迟到 engine 初始化后）；Kotlin 编译通过。
- 自动化任务根因修复：bundle patch 的 session-persistence 行补 `name`；schedule 在无 sessionPersistence 时仍可读；相关 vitest 770/771（1 个既有 media-pool 测试失败，非本次改动）。
- 已派 5 个独立只读审计 agent（A 安全/B 功能/C 构建/D 生命周期/E 协议），报告写入 `_tools/independent-audit/`，完成后做交叉比对。

# 2026-11-27 拔线后静态修复（不依赖设备）
- 重复验证：`pnpm exec vitest run webworker-runtime + tool-web + tool-fs-search + tool-bash` → 56 文件通过/1 跳过，1041 用例通过/2 跳过；`tsc -p webworker-runtime --noEmit` 0 error；`compileDebugKotlin` 与 `assembleDebug` 均成功（APK 09:33）。
- 静态修复：`device-fs.ts` exactOptionalPropertyTypes 报错；`DshHostEngine` 一等权限键纳入高危门禁、screenOps 结构化错误解析；`DeviceShell.pairWireless` 捕获 Throwable（JNI Error）；`LocalDshHost` 对 vfs/save 与 sidebar 写路由加 token；`PluginAutoAdapter` registry 写加锁；删除从未注入的 `LAUNCHER_SCRIPT` 悬浮按钮死代码；PARITY 更新 better-sidebar 移除与镜像哈希；删除根目录过期 apk。
- 用户新报告：自动化任务加载失败、登录无法打开浏览器/完成登录、无障碍异常掉线、directoryPickerController unavailable，均已分包静态处理。

# 2026-11-27 拔线前最终构建
- 已统一回拷并构建安装：`bootstrap-UfFFd5Vc.js` / `worker-D_va7ahH.js`，`_build_audit_final.log` BUILD SUCCESSFUL，APK 已装真机。
- 包含全部审计修复：Node 内建模块全量补齐、Worker core P0/P1、工具描述对齐与 web_fetch 走 global fetch、UI/相机修复、桥安全默认拒绝与结构化错误码、审批/设备工具 schema、设备交互看门狗与无障碍修复。
- 后台正在运行 `full-audit/run_all.ps1` 复验；若 adb 中途拔掉，结果可能不完整，拔线后仅做静态工作。
- 拔线后待办静态项：确认所有 agent 报告已合并；核对 `pnpm install --offline` 后 lockfile 无 better-sidebar；跑离线 Kotlin 编译与 DSH vitest（已做过一轮，若源码再变需重跑）；清理根目录过期 apk；核对 preview 图标同源与 PARITY 哈希；整理最终报告。

# 2026-11-27 全面审计修复进度（拔线前汇总）
- UI 审计 `AUDIT_UI.md` 已修：UiLayoutFix 空根 observe 崩溃、PerfFix ResizeObserver 缺失中断、面板 React 重建同帧闪烁、搜索词残留、权限刷新入口、kill-switch 注释、padding/主题/CSS、相机全尺寸 TakePicture + FileProvider + 并发 latch + 主线程权限请求。静态 JS 解析通过，待统一编译与真机验证。
- 审批审计 `approval-tools/REPORT.md`：确认"审批提示已禁用"来自 DSH 子代理 `approval: never`，与 Kotlin preset 无关；已加经典宿主 approval_status/device_capability/camera/screen schema。
- 设备交互审计 `AUDIT_DEVICE_INTERACTION.md`：已修看门狗自循环、配对 goAsync/超时文案、无障碍 walk 与错误伪报、signature 防误触；遗留相机/错误码/配对语义已分发对应 agent。
- 构建资产审计 `AUDIT_BUILD_ASSETS.md`：APK 落后源码；根目录旧 apk 需清理；preview 4 图标不同源；PARITY 哈希不符；libadb.so 4 ABI 一致。
- 端到端脚本 `full-audit/` 已建，基线 0/10 为脚本解析/判据问题，正在修复。

# 工作断点（最新 — 2026-11-26 夜，preview 启动卡死已修复）
- 根因：`MainActivity` 为安全审计把桥注入从 `onPageFinished` 前移到 `onPageStarted`，使 `window.dshDesktopBoot` 在 DSH index 模块求值前就存在。`apps/web/src/main.ts` 据此走**桌面分支**，用 `{ownsHost:true,streamBaseUrl}` 覆盖 Worker 的 `__DSH_TRANSPORT__` 并提前 resolve `__DSH_BOOT_READY__`；此时 `__ModuleLoader__.pendingQueue` 只有 `/client.js`，bootstrap 注册尚未入队，于是 `client-modules: HTML did not preload ...` + 卡 `Loading plugins`。之前的 `preview.html` 内联等待/注册补丁是错误绕法（会抢跑 index 并在未点 Start Preview 时超时），已撤销。
- 修复：①`preview.html` 从 DSH `apps/web/dist` 原样回拷（与构建产物 hash 一致）；②`MainActivity` 把 `hostModeExpression` 注入提到 `InjectedScripts.ALL` 之前，且**只在非 preview 模式暴露 `dshDesktopBoot`**；③`installAndroidChrome()` 守卫 `document.documentElement` 为 null（onPageStarted 早于 documentElement），失败则挂 `DOMContentLoaded`；④`InjectedScripts.ALL` 从 `const val` 改为 `val get()`，避免 JVM 64KB UTF-8 常量字段上限导致 Kotlin 编译失败。
- 证据：`_build64.log` BUILD SUCCESSFUL，APK 已覆盖安装 20042969。冷启动 6s 内进入 fixture 选择页、零 console error；点击 Start Preview 后 958 模块 / `entries=77` / 完整 DSH UI。CDP trace（`trace_boot.mjs`）记录 create 时 `pendingQueue=["@deepseek-ai/dsh-client-modules"]`，启动后 `loaderMode=live`。`chat_verify3.js` 真实对话通过（回答 `3+3=6`，标题自动生成），截图 `_shots/preview_boot_fixed.png`。
- 未改 DSH 源码，无需 `build:preview` / 回拷 assets（除 `preview.html` 已在源码 assets 中恢复）。

# 工作断点（2026-11-26 夜，全面 bug 审计中）

## shell 回归（主 agent，`shell_regression.js`）
- typert `device.shell.exec` 正常：`echo shell-typert-ok` → exitCode 0 / stdout / backend=app-uid；缺 command → INVALID_ARGUMENT。
- `__dsh.shell.run` 返回 `APPROVAL_REJECTED` — 这是审计 P0-2 修复后的预期（shell 必须过审批），**不是 shell 失效**，后续适配不得回退审批门禁。
- `__DSH_POST__('dshctl')` 返回 unsupported 属正常（dshctl 走 `__dsh.dshctl` 工具路径）。
- 待验：preview 里 DSH 原生 bash 工具的审批卡（Allow once）是否可点选。

## 工具 Android 适配（2026-11-26 夜，两个子 agent 在途）
- `ses_de7ca5524ffe0mRxeOPl6ektfC`：**Worker 侧工具适配**（只改 DSH 源码 webworker-runtime/shell/fs）。让 `node:fs`/`node:child_process` shim 在 Android 上映射到 typert `device.fs.*`/`device.shell.exec`，使 DSH 真工具操作 SAF 工作区；保持 web/desktop 行为不变；重建 preview 并报告回拷清单。
- `ses_de7ca5523ffe6WNijSVlA1Otmp`：**Kotlin 设备桥补齐 RPC**（只改 `DeviceTypertBridge.kt`）。新增 fs.stat/remove/rename/mkdir/search、增强 shell.exec、device.info；统一失败 envelope 与路径校验；写 `KOTLIN_RPC_SPEC.md` 供两侧对齐。

## 安全漏洞真机验证（主 agent，已通过）
- B1 外部 Intent：`adb shell am start -n .MainActivity -d https://evil.example/phish` → WebView URL 仍为 `http://127.0.0.1:3080/preview-app/preview.html`，恶意页未加载。脚本 `_tools/security_intent_probe.ps1`。
- B2 回环 RPC 无认证：从 PC `adb forward tcp:3080 tcp:3080` 后用 Python 直连（绕过页面 fetch token 补丁）→ `device.shell.exec`/`device.fs.write`/`credentials.set` 均 **401 UNAUTHORIZED**，`host.describe` 200（低危）。脚本 `_tools/security_rpc_probe.js` + 系统临时 `rpc_no_token.py`。注意：在页面内用 fetch 测"无 token"不可信（token 补丁会自动加头）。
- 临时测试文件已清理。

## 性能优化（2026-11-26 夜，两个子 agent 在途）
- `ses_de798d227ffeGugi6vPX5X9wCg`：**Kotlin 宿主性能**（独占 LocalDshHost/DshHostEngine/AdbMdns/KeepAliveService）。HTTP 静态资源重复 I/O、saveState 全量写、toolSchemas 重复构建、mDNS/保活泄漏；要求可测量前后指标与离线编译。
- `ses_de798d225ffeeU3dFhXEQMArX1`：**Worker/前端性能**（独占 DSH webworker-runtime/src、apps/web/src/preview.ts）。VFS 镜像 gzip 解析/lazy 加载、957 模块注册热点、Android 适配后 fs/shell RPC 往返合并、header-scroll 修复完整性；要求 vitest/build:preview 与回拷清单。

## 内置插件面板（2026-11-26 夜，子 agent `ses_de79a4ef0ffevsjwSlPz6JV0TG` 在途）
- 御主要求：删除我们自建的「插件管理」内嵌面板，引入官方「内置插件」面板（截图形态）。
- 关键纠正：rc.3 删除的是设置页内嵌版 `ui-settings-plugin-inventory`；**插件页版 `ui-plugin-manager` 仍在**，就是截图这个；卡片文案来自各包 `locale/zh.json`。
- 完整清单已发子 agent：**「会话插件」29 张卡片**（persona/agent-instructions/time-context/tool-bash 已停用/tool-pwsh/tool-fs/tool-fs-search/tool-jobs/tool-schedule/skill-filesystem/tool-skill/command-goal/tool-goal/tool-ask-user/tool-todo/tool-web/present/tool-plugin-manager 已停用/plugin-market/tools 已停用/plan-mode/compaction-basic/command-compact/tool-result-pruner/tool-subagent-control/tool-subagent-list-agents/tool-subagent/tool-subagent-fork/workflow-ptc/tool-workflow）与**「全局插件」独立分组**——御主明确说两者不相同，不得合并。
- 搜索框需过滤卡片；真机验证两组都在、切回通用设置正常。

## 用户报告回归（2026-11-26 夜）
- **插件管理不跳转**：用户要求「设置→插件管理」留在设置页内显示插件列表/开关，不要跳到独立插件页。说明：DSH rc.3 官方行为就是跳转（PluginsSettingsLink 挂载即 close+openPlugins+return null，升级指南删除 ui-settings-plugin-inventory），我们做的是 Android 特化内嵌面板（恢复 rc.3 前 UX），已派 `ses_de7abaf07ffeKaF9NJ5h5ijJEe`（独占 MainActivity/InjectedScripts/DesktopBridge/LocalDshHost + 新建 PluginSettingsPanel.kt）。
- **权限面板内部显示异常**：已修——根因是面板 className 误取 `iotV-q_navTitle`（"设置"标题）而非 `iotV-q_options`（内容区）；`dshNativeContents` 改为优先匹配 `[-_]options`。`_build67` 构建成功。
- 右下角黑色椭圆：确认为 `data-dsh-android-perm-launcher` 悬浮按钮（方案 A），已按用户要求删除，改用方案 B 设置页内面板；真机验证 `launcherButton:false`。

## 用户报告回归（2026-11-26 夜，两个子 agent 在途）
- **系统权限入口丢失**：`__DSH_PERMISSIONS__` 数据与 `AndroidSettingsScript` 独立浮层都在，但 `disablePanels=true` 且设置页 nav 无"设备权限"入口；外包 agent `ses_de7cb388cffeAhmJacwIUMkyre` 负责加不破坏 DSH 原生设置的可见悬浮入口。
- **Android prompt 丢失**：preview 真运行时用 DSH 自有 system prompt，`AgentGuidance.SYSTEM_PROMPT` 只在 Kotlin 经典宿主生效；模型实测回答"运行在 DSH Web GUI"，不知 Android。外包 agent `ses_de7cb3886ffeM7YQQgoqTk1Hn1` 负责通过 DSH 原生 RPC/preset 注入 Android 上下文并验证。
- 上一轮 Loading plugins 卡住已由外包 agent 根治（根因：桥注入前移到 onPageStarted 导致 `dshDesktopBoot` 提前存在、桌面分支抢先 resolve gate；修复：preview 不暴露 dshDesktopBoot + hostModeExpression 先注入 + 去掉 preview.html 内联补丁）。`_build64` 成功、APK 已安装、冷启动与真实对话均通过。

## Bug 审计（已完成，修复已进 _build58）
- 报告：`AUDIT_KOTLIN.md`（2 阻断/9 高/16 中）、`AUDIT_PREVIEW_JS.md`（3 高）、`AUDIT_TOOLS.md`（6 P0/12 P1）。
- 阻断已修：外部 Intent 控制 WebView（现仅允许 127.0.0.1:3080、仅可信 origin 注入桥）、回环 RPC 无认证（本机 token + `X-Dsh-Local-Token`，高危 RPC 401）。
- P0/P1 已修：bash/dshctl 与 run_code/web_fetch/pwsh 纳入审批门禁；统一 `isError` 判定；`session.cancel` 唤醒等待 latch；路径校验统一 `insideWorkspace`、glob/grep 越界修复；附件 bytes 形状；并发 sessionId 用 ThreadLocal；feedback/schedule 会话隔离；JS 桥 authorize + 真实 jobs；MCP server 解析/配置/实时 schema；McpResources 走同一 session；权限预设唯一权威；dshctl 高危命令二次确认令牌。
- 未修残留（明确记录）：`exitPlanMode` 文本判定脆弱；`terminal_send` 仍无交互 stdin（PersistentShell 未接入）；web_search 无全局时限；部分 P2。
- 未实现功能审计：`DSH_MISSING_FEATURES.md`（九类分组 + Top 10；区分 DSH 官方已移除项与本项目缺口）。
- `_build58.log` BUILD SUCCESSFUL，APK 已安装；冒烟在后台。

## Bug 审计（进行中）
- 三个只读审计 agent：`AUDIT_KOTLIN.md`（Kotlin 核心/RPC）、`AUDIT_PREVIEW_JS.md`（preview/JS 桥）、`AUDIT_TOOLS.md`（工具面）。
- 主 agent 冒烟 `_tools/smoke_all.js`：preview UI 完整、对话历史存在、插件/overlay 路由 200、globals 齐全、`__DSH_HOST_MODE_INFO__.preview=true`。
- 待确认潜在 bug：裸 `POST /api/credentials/describe` 到 Kotlin 宿主返回 `UNSUPPORTED`（真实 RPC 由 Worker tunnel 处理，冒烟脚本用错通道）；若审计确认有组件走裸 fetch 需修。

# 工作断点（最新 — 2026-11-26 夜，_build56 + APK 已安装）

## 关键修复：启动恢复
- 根因链：多 agent 并发回拷导致 assets 中 VFS 镜像被删 → Worker boot 失败 → `__ModuleLoader__` facade 缺失 → `HARNESS Failed to load plugins`；随后 VFS 持久化引导 `fetchPersistedVfsSource()` 引入额外竞态。
- 处置：从 DSH `apps/web/dist` 完整同步 `preview-app/`（bootstrap/worker/VFS 镜像/ lazy/fixtures 全部齐全，`.tar.gz → .tar.gz.bin`）；**回退 `apps/web/src/preview.ts` 中的 `fetchPersistedVfsSource()` 与 `vfsSaveUrl`**（保留 `/api/plugin-overlays` 插件 overlay），重建 `build:preview`，重新同步 assets，重新 `assembleDebug`（`_build56.log` BUILD SUCCESSFUL）。
- 验证：CDP `boot_error_probe.js` → 出现 fixture 选择页、console 无错误；`final_verify.js` → 点击 Start Preview 后完整 DSH UI（0.2.2-rc.5）、模块正常、`entries` 含 `dsh-better-sidebar`、设置页 nav 纯 DSH + 插件「侧边卡片」、`customPanels=0`。
- 凭据：`credentials/describe(DEEPSEEK_API_KEY)` → `configured:true`（Kotlin 凭据注入生效，模型位显示 DeepSeek-V4.1-Flash High）。**真实对话已再次验证**：CDP `chat_verify2.js` → 用户输入「你好，请只回答：3+3等于几？」→ 模型回答「3+3等于6。」，会话标题自动生成，用量 9.7K tok；截图 `_shots/final_preview_runtime.png`。
- VFS 持久化：JS 侧仍在 assets 中但未启用（回退引导）；Kotlin 三路由 `/api/vfs/save|manifest|file` 已实现并验证（manifest 200 合法 JSON、file 200 原始字节、穿越 400）。若需恢复持久化，需重新引入引导并解决 facade 竞态。
- 原生账号：profile origin 已指到 `/api/platform` + `/api/harness`，Kotlin 同源代理已实现（白名单、不记 body/token），但 Worker 内原生 `deepseek-account` 端到端未验证；preview 模式已不再劫持原生「登录」（`JsBridgeScript` 依赖 `__DSH_HOST_MODE_INFO__.preview`）。
- 侧边卡片保存：`sidebarRoute()` 写入 SAF 工作区，405→200，穿越 400；其余 `/sidebar/api/*` 返回结构化 UNSUPPORTED。
- 菜单定位：`UiLayoutFix` 同步首帧定位 + 收窄 observer，真机首帧 y=502、Δy=0。
- 性能：插件页 header 优化已进 assets；工作区切换 0.3–0.46s 瓶颈报告 `_tools/workspace-perf/REPORT.md`（未改源码）。

## 后续（若继续）
1. 若需要 VFS 持久化：重引 `fetchPersistedVfsSource()` 但把 `index` 模块改为等待真实 facade 注入后再加载（我们试过 legacy facade 方案会报 preload 缺失，已撤销）。
2. 若需要原生账号端到端：让 `deepseek-account` 的 platformRequest 走 `/api/platform`，并解决 Worker tunnel 强制 Host 无端口导致 `/oauth/callback` 严格匹配失败。
3. 统一回拷 assets 只能由主 agent 做；务必确认 `preview.html` 引用的 bootstrap 文件存在、VFS 镜像 `.bin` 存在。

---

# 工作断点（紧急保存 — 电量不足）

> 最后更新：2026-11-26 夜。构建 `_build52.log` 在后台（LocalDshHost 已收尾到括号配平、常量齐全）。

## 1. 当前最新状态（已验证）
- **真运行时 preview**：Worker 958 模块（后随各 agent 重建变化），DSH 0.2.2-rc.5；插件 `dsh-better-sidebar` 已真正激活（`__DSH_BOOT__.entries` 含它，设置页出现「侧边卡片」tab）。
- **设置页**：已恢复纯 DSH 原生，`__DSH_DISABLE_SETTINGS_PANELS__=true`，自定义面板数 0。插件管理点击后打开独立插件页（DSH rc.3 原版行为，已验证 pass）。
- **登录**：自建 OAuth 链路已通（onToken → `oauth.result` 事件 → toast/结果页/返回应用按钮），422 已修（`x-client-platform=web`），dummy code 验证 HTTP 200 + INVALID_CODE + toast。真实账号端到端**未验**。
- **DSH 原生账号**：源码验证 provider/`account/watch` 已启用；PKCE Buffer `base64url` 已修并重建。卡点：CORS（platform/harness 无 CORS），Kotlin 同源代理由 agent 实现中；profile origin 已指向 `/api/platform`、`/api/harness`（源码改动在 DSH 仓库，agent 报告 `_tools/ACCOUNT_ORIGIN_PROXY_REPORT.md`）。
- **JS 拦截**：preview 模式不再劫持原生「登录」（`JsBridgeScript.kt` 已改，依赖 `__DSH_HOST_MODE_INFO__.preview`，该全局由 LocalDshHost/MainActivity agent 注入）。
- **设备能力**：`DeviceTypertBridge.kt` 已接入 `LocalDshHost.respondRpc`，`device.shell.exec` 真机通过。
- **侧边卡片保存**：405 → 真实写入 SAF 工作区，路径穿越 400（`sidebarRoute()`）。
- **菜单定位**：`UiLayoutFix.kt` 已优化为同步首帧定位 + 共用 observer，真机首帧 y=502、Δy=0，无闪烁（脚本 `_tools/ui_flicker_*`）。
- **凭据/VFS 持久化**：`POST /api/vfs/save`、`GET /api/vfs/manifest`、`GET /api/vfs/file` 已写入 LocalDshHost；JS 侧 `http-vfs-sink` 已构建进 assets（`bootstrap-Bla46JAU.js` / `worker-BhXyjKHx.js`）。构建进 APK 后进行中（_build52）。
- **资产一致性事故**：多 agent 并发回拷曾导致 `preview.html` 与 bootstrap 不匹配（HARNESS Failed to load plugins / MIME text/plain）。主 agent 已从 DSH `apps/web/dist` 完整同步，并通知 agents 停止回拷。**后续只允许主 agent 统一回拷**。

## 2. 在途 work（agent 状态）
- `ses_de87017c1ffe04FzqFlnV6ClBl`：持有 MainActivity/LocalDshHost，完成 OAuth 反馈、405、typert 桥、平台代理、VFS 三路由、preview 凭据注入。LocalDshHost 曾在编辑中间态编译失败，现已收尾。
- `ses_de87017beffeboti4u0SlDYV8g`：VFS 持久化 JS 侧完成（报告 `_tools/VFS_PERSISTENCE_REPORT.md`），已停止回拷。
- `ses_de86f1f54ffeZgX9bH0zoA9y15`：DSH 原生账号 origin 配置完成（报告 `_tools/ACCOUNT_ORIGIN_PROXY_REPORT.md`），已停止回拷。
- `ses_de86c7f5dffe3ONwMb8Xs7Dwaa`：DSH 插件页 header 性能优化完成（源码改动 + 构建，产物与主 agent 同步一致）。
- `ses_de863b0f5ffetbKBac5w4dplU3`：工作区切换延迟定位完成（报告 `_tools/workspace-perf/REPORT.md`）：0.3–0.46s 由 `session/create` RPC 门控（RTT ~350ms）+ RecalcStyle ~0.31s；建议改 `session-controller/commands.ts`、`workspace/entity.ts`、`WorkspacePicker.tsx`。**未修改源码**。
- `ses_de889c401ffelOhsY8rRLq8DRK`：性能定位完成（`_tools/perf/`），主因 DSH 插件页 gBCR/measure，非注入脚本；已加 PerfFix CSS containment 与共享 observer。

## 3. 立刻要做（网络/电量恢复后）
1. 等 `_build52.log` 结果；若 BUILD SUCCESSFUL → 安装 → CDP `boot_error_probe.js` 确认不再 `Failed to load plugins` / `Unexpected end of JSON input`。
2. 验证 `GET /api/vfs/manifest` 返回 200 + 合法 JSON；`POST /api/vfs/save` 写测试文件后进 manifest。
3. 验证原生「更多→登录」不再被拦截、DSH `account/startSignIn` 能进入 `waiting-browser`（需 Kotlin 代理生效）。
4. 验证 `__DSH_HOST_MODE_INFO__.preview` 全局存在。
5. 若要继续优化工作区切换：按 `_tools/workspace-perf/REPORT.md` 建议改 DSH 源码（需重建 + 主 agent 统一回拷）。

## 4. 环境速查
- 构建：`$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-25.0.3.9-hotspot'; $env:ANDROID_USER_HOME='D:/dsh plus/android/.android-user-home'; cd 'D:/dsh plus/android'; gradle.bat assembleDebug --offline --no-configuration-cache --no-daemon -x :app:checkDebugAarMetadata`
- adb：`C:\Users\MECHREVO\AppData\Local\Android\Sdk\platform-tools\adb.exe`，设备 20042969
- CDP：`adb forward tcp:9222 localabstract:webview_devtools_remote_<pid>`；`node 'D:\dsh plus\android\_tools\cdp.mjs' <expr.js> [waitMs]`
- DSH 重建前设 `$env:DSH_CLIENT_COMMIT_HASH='d520262a'`；回拷时所有 `.tar.gz` 必须改名 `.tar.gz.bin`，清理旧 hash。
- 测试 key（仅临时脚本使用，绝不写仓库）：用户曾提供，见聊天记录；prefs 键 `credential.DEEPSEEK_API_KEY`。

# 2026-12-06 插件装载成功但无新增内容（our-free-model）：已安装 overlay 的旧 VFS 路径迁移
- **现象**：`auto-dsh--our-free-model` 装载成功后 UI 无任何新增。
- **根因**：console 实证 `ENOENT: /dsh/workspace/plugins/dsh-our-free-model/src/providers/registry.json`，插件 `failed to import`。插件源码用 `fileURLToPath(import.meta.url)` 推导兄弟文件路径；本项目的 `PluginAutoAdapter.rewriteSpecifiers` 已修为 `/dsh/node_modules/<name>/`，但**用户已装的 overlay 是修复前生成的**，仍是旧字面量。源码修了、存量 overlay 没修。
- **修复**：`PluginAutoAdapter.migrateInstalledOverlays()`（marker `.vfs-path-migration-v2` 守卫，幂等）：遍历 plugin-overlays registry，解压每个 overlay 的 JS 条目，把 `/dsh/workspace/plugins/<name>/` 与转义形式 `/dsh\/workspace\/plugins\/<name>\/` 替换成 `/dsh/node_modules/<name>/`（及转义），重打包写回。`LocalDshHost.init` 在 `pluginPatchGuard.guardFile()` 后调用，下次启动自动迁移；新安装的插件直接走已修的 rewriteSpecifiers，不受影响。
- **验证**：装机后 marker 存在；overlay 里 REGISTRY_FILE 已变为 `/dsh/node_modules/dsh-our-free-model/...`；重载后 `entriesCount` 84→85、`bodyHasOurFree=true`，UI 出现 Our Free Model / MiMo / Ling / Nemotron 等模型；console 零相关错误。

# 2026-12-06 our-free-model 插件兼容性结论（未解决，已恢复 boot）
- **已修的通用问题（保留）**：
  1. `PluginAutoAdapter.rewriteSpecifiers` 把 `fileURLToPath(import.meta.url)` 解析成 `/dsh/node_modules/<name>/`（旧 overlay 硬编码 `/dsh/workspace/plugins/<name>/` 导致 ENOENT、装载成功但无新增内容）；新增 `migrateInstalledOverlays()`（marker 守卫）迁移存量 overlay。验证：v2 迁移后 entries 84→85、设置页出现 Our Free Model tab、模型列表出现 MiMo/Ling/Nemotron。
  2. `shieldWrapperIdentifiers` 对自包含 bundle（`__commonJS` / `var modules = {...}`）跳过，避免把 browserify 的 `module` 形参误改成 `__dsh$module`。
- **未解决（插件侧限制）**：`dsh-our-free-model@2.1.0` 的 client 半身在页面主世界 patch 全局 `fetch`，把 harness 的 bundle 请求 `plugins/??@deepseek-ai/dsh-client-modules/client.js&rev=...` 拦截并转发到上游 LLM，返回 401 `Missing or invalid API key`，导致 Worker boot 失败（entries=0、Failed to load plugins）。**只要安装该插件就必然 boot 失败**，与路径/bundle 适配无关。
- **尝试并回退的宿主侧修复**：全局 window.fetch 外部 HTTPS 改道 `/api/proxy`、tunnel `/plugins/` 走 direct lane —— 均会引入新的副作用（bundle 404/401），已回退。serveHttpProxy 函数保留但路由未挂接。
- **当前状态**：已卸载 our-free-model overlay，boot 恢复（entries=84，WorkBuddy/pet 正常）。会话历史里残留 `our-free-model: upstream request failed`，新会话不受影响。
- **下一步建议**：该插件需在上游修复其全局 fetch patch（排除 `plugins/??@...` bundle 与同源请求），或由本项目在 Worker 侧建立独立的 fetch 命名空间隔离插件 patch；后者改动面大，需专门排期。
