# 批量插件兼容性测试计划（2026-11-28）

用户要求依次测试并确保完美兼容的 6 个插件。本文件是静态调研 + 计划，真机结果 later 补齐。

## 插件清单与来源（已确认）

| 顺序 | 插件 | 来源 | npm 包 / 版本 | 安装方式 |
|---|---|---|---|---|
| 1 | dsh-cost-meter | github.com/Han-1413141/dsh-cost-meter | `dsh-cost-meter@1.9.94` (npm 也有 `@beckchiang/dsh-cost-meter@2.0.0`，目录里提到) | plugin.add(npm spec) |
| 2 | billion-context | github.com/ranxianglei/billion-context | `billion-context@0.1.216` | plugin.add(npm spec) |
| 3 | dsh-web-ui | github.com/DamonKoy/dsh-web-ui（子包 dsh-aionui-panel 等）/ @neystan/dsh-web-ui-all | 无单一 npm 包（目录为 GitHub 源码） | 需克隆 → local install，或聚合包 |
| 4 | ouroboros | github.com/Q00/ouroboros/integrations/dsh-plugin | npm `ouroboros` 是 Python 库（同名非本插件）；config-only bundle | 需克隆 dsh-plugin 子目录 → local install |
| 5 | dsh-pet | github.com/PC2005-cloud/dsh-pet | `dsh-pet@0.4.9`（另有 @linxin666/dsh-pet） | plugin.add(npm spec) |
| 6 | surfcore | github.com/Mieksido/surfcore.git | private，version 0.8.9 | 克隆 → local install |

## 静态兼容性风险

| 插件 | 依赖信号 | 风险 | 关注点 |
|---|---|---|---|
| dsh-cost-meter | zod, acorn；patch 单行 `- insert: cost-meter` | 低 | 价格目录同步走 web_fetch；插件页 token 读数 slot |
| billion-context | mysql2（原生）、jimp（opt）、49MB；patch 含 bili-native + bili-compaction-gate，改 compaction 预设 | 高 | mysql2 原生加载失败；compaction gate 若让预设永久 pending 会锁死会话创建——必须验证不破坏主对话 |
| dsh-web-ui | 多个 React 子包、皮肤/aionui-panel/git-graph | 中高 | 纯前端 UI 依赖 dsh design token 与 slot；可能与已移除的 better-sidebar 互斥逻辑冲突 |
| ouroboros | config-only，经 MCP client 挂 36 工具；@snowluma/sdk | 高 | 强依赖 MCP 子进程/stdio（Worker 无真实子进程），工具大概率不可用；需降级或如实报告 |
| dsh-pet | zod, openai, @electron/get, edge-tts, extract-zip；79MB；electron helper | 中 | electron 二进制按需下载（可失败降级）；主逻辑若是 canvas 桌宠则可跑；TTS 走 API |
| surfcore | @snowluma/sdk, MCP SDK, dsh-host-apiproxy, postinstall patch 脚本；Node>=22 | 最高 | QQ/B站桥接需外部网络/协议、MCP stdio、postinstall 改文件；Android Worker 无真实 socket/子进程 |

## 测试编排（每个插件）

1. **安装**：npm spec 走 plugin.add（UI"添加插件"同路径），GitHub 源码克隆到 `/dsh/workspace/plugins/<name>/` 走 plugin.install.local
2. **挂载**：plugin.reload，确认 boot entries 增加、无 Failed to load plugins
3. **能力实测**：逐个调用插件暴露的工具/路由/UI slot，区分 真可用 / 降级可用 / 真不可用（如实）
4. **回归**：确认主对话仍可用（textboxes>=1、真实问答）、WorkBuddy 仍挂载、write/python/read_image 不受影响
5. **不兼容处理**：做兼容适配（不是禁用），失败如实报告；每个插件单独记录

## 源码克隆与深层分析（已完成）

克隆到 `C:\Users\MECHREVO\AppData\Local\Temp\opencode\plugsrc\`：
- **ouroboros**：DSH 插件是 `integrations/dsh-plugin/`，包名 `dsh-ouroboros@0.1.0`，纯 config bundle（仅 cordis.patch.yml + README）。patch 插入 `@deepseek-ai/dsh-mcp-client`，transport=**stdio**、command=`uvx`、args=`--from ouroboros-ai[mcp] ... ouroboros mcp serve`，需 Python>=3.12 + uv；有 `failOnStartupError: false` 故不锁死启动。Android Worker 无真实 stdio 子进程 → 36 个 mcp__ouroboros__* 工具大概率不可用，需兼容降级/如实报告，不能禁用。
- **dsh-pet**：克隆成功；GitHub 主仓 `PC2005-cloud/dsh-pet`；npm `dsh-pet@0.4.9`（79MB，含 electron helper opt）。
- **dsh-web-ui**：大仓，用 `git clone --filter=blob:none --no-checkout` + `sparse-checkout set packages` 克隆成功。是 `@linxin666` scope 多包 monorepo，核心聚合包 `@linxin666/dsh-web-ui-all`（deps 含 11 子包）；README 明示首次安装因 pnpm 忽略构建脚本（cloudflared/cpu-features/ssh2 原生包）报错，需 Node>=22。Android Worker 上这些原生包硬不兼容。
- **surfcore**：克隆成功；DSH 插件在 `plugins/surfcore/`，包名 `surfcore@0.8.9`(private)，3 个 patch 层（cordis + qq-chat + qq-chat-v2），依赖 @snowluma/sdk + MCP SDK + dsh-host-apiproxy，有 postinstall 改 SDK 脚本，QQ/B站外部桥接——风险最高。

## 当前阻塞

- 另外两个 agent 正在操作设备（WorkBuddy 405 修复、全面工具扫描），本轮先做静态分析，待设备空闲再依次真机测试。
- 包名歧义已基本厘清：dsh-cost-meter/billion-context/dsh-pet 用 npm 包；dsh-web-ui 用聚合包 `@linxin666/dsh-web-ui-all` 或子包；ouroboros 用克隆的 `dsh-ouroboros` config bundle；surfcore 用克隆的 `plugins/surfcore/`。
