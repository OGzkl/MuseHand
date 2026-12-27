# MuseHand 分阶段实现和验证范围

日常设置位于详情页。兼容对应 BASELINE，标准对应 L1，智能对应 AUTO，高性能对应 L2。手动压测临时覆盖日常策略，自动记录沿用日常策略。自动延后弹窗、保存设置路径需要各自单独开启。现有设备默认保留兼容策略，更新不修改配对和用户授权。

## 逐项核对

| 编号 | 当前实现与限制 | 主要入口 |
|---|---|---|
| 01 | 区分最后回复、设备任务结束、订阅结束判断和输入恢复。输入恢复按应用状态推算，未测键盘真正显示时间。 | VoiceTurn、Evaluation、MuseLinkService |
| 02 | 当前请求收到明确终态且无在途调用时允许提前结束。其余继续使用约 4 秒静默窗，检测到工具仍在运行会延长等待，单次等候有上限。 | VoiceTurn |
| 03 | 同一个解析器处理 ACK 前缓冲、去重后的最终回复和明确绑定的独立完成事件。独立事件名 turn.complete 或 turn_complete 仍需布尔标志、匹配的 noteId、已完成回复。需实测生产端是否发送。 | MuseChatTurn、AdaptiveExecutionTest |
| 04 | 取消使当前及排队操作失效，恢复前先同步页面。现有工具消息没有可靠请求归属时，无法保证甄别同步之后才到达的旧云端指令。 | TalkController、CommandGate、PhoneDispatcher |
| 05 | 日常策略与自动日志独立，手动实验仍支持 SHADOW。 | MuseDiveApp.preparationMode |
| 06 | 四种日常策略持久化，和动作等待速度分别设置。 | AppPrefs、DetailsScreen |
| 07 | 语音时长、确认、首指令、回复、收尾、设备效应、输入恢复按任务归属写入。中断、未收到 ACK 或未恢复时可能缺少相应观测值。 | Evaluation |
| 08 | 参数请求数和实际观测字段分开汇总。复用次数不等于节省时长，收益需要配对测量。 | SessionMetrics.cjs |
| 09 | 智能和高性能模式下，仅在设备正在执行任务时监听过滤后的事件，150 ms 防抖，最多每 500 ms 启动一次预读。 | ObservationBuffer |
| 10 | 一个一次性快照，350 ms 内核验活动包、窗口、旋转、触摸、操作代际、可见包和事件时间。只用于普通读屏，写操作重新验证。 | ObservationBuffer、PhoneDispatcher |
| 11 | 分类窗口、结构、局部、整体及无变化。已有 DSL 差分和 ROI 支持增量返回。预读仍重建整棵树，未实现任意子树原地合并。 | ObservationBuffer、RegionHistory、DeltaHistory |
| 12 | API 34 起只对唯一、全屏、目标尺寸与显示一致的应用窗口使用窗口截图，其他布局走原采集路径。窗口变化丢弃结果，未启用非全屏坐标换算。 | Screenshotter |
| 13 | 保留原有语义树、图标、OCR、ROI 路由。智能模式下资源紧张时缩小普通无障碍截图编码尺寸，保持显式参数和图像预算。 | ScreenCommands、ShotRequest |
| 14 | 重名目标亦触发按需视觉复核，记录不足、冲突、精确或不确定。OCR 不可用时不能证明画面一致。 | ConsistencyAudit |
| 15 | 同容器唯一锚点一致位移给出方向、距离和新条目数。结合原始滚动事件及重叠率调节列表翻页。未形成持久化的分应用手势模型。 | Movement、CollectionReader |
| 16 | 疑似遗漏标记 partial，记录不确定重叠、滚动页数、反向搜索及停止原因。读取失败限一次只读恢复。 | CollectionReader |
| 17 | 区分可延后、未知和既有高风险页面。未知不自动确认。 | PopupPolicy、ScreenSafety |
| 18 | 仅普通应用启动、无显式结果断言、开关开启时，识别标准更新或评分对话框，复核后只尝试一次稍后按钮并验证消失。无自动同意、加购或付款。自绘营销弹窗及任意中途恢复未开放。 | ActionCommands、PopupPolicy |
| 19 | 原工具名不变，保留系统页别名、直接导航和控件路由，增加轻量读屏复用与来源记录。没有擅自拼接写操作。 | ScreenCommands、ActionCommands |
| 20 | 沿用 phone.run 和逐步验证，增加严格新鲜度复核、可信系统页落点及步骤诊断。需 Muse 下发计划，不自动把单步指令扩大成复合任务。 | PlanCommand、PlanExecutor |
| 21 | 跨屏读取中断允许限时再读，保留已采集部分。输入结果不明确时不重放写入。 | CollectionReader、Operations |
| 22 | 用户开启后只持久化系统设置中重复验证过的资源 ID 和结构摘要，限定版本、最多 96 条、保存时判断 7 日有效期，关闭清除磁盘历史。仅建议，需 navigation 请求。 | LocalNavigation、AccessibilityPhone |
| 23 | 增加 Google Play 游戏入口，系统页计划复用可信目标校验。具体路由需应用安装、可导出和匹配已有白名单。 | DirectRoute、AppLauncher |
| 24 | 连续未使用索引触发智能模式冷却，保留命中率反馈。预读耗时与索引年龄均不能直接当作节省耗时。 | Preparation |
| 25 | 智能和高性能模式录音时检查资源余量并异步准备本地 OCR，不启动应用或上传画面。没有新增实时音频协议。 | TalkController |
| 26 | 等待中改口、取消、停止与请求超时联动本地失效。实际设备执行期间仍保留明确停止操作，云端撤销依赖服务端。 | TalkController、MuseLinkService |
| 27 | 温度、低内存、灭屏、省电限制预备与预读，支持图像降级。尚无独立的系统级调度或功耗实测。 | NativeVision、ObservationBuffer |
| 28 | 启动记录批次时尝试获取最近一次进程退出原因、时间和重要性。记录服务断连和重连状态，未采集 ANR 堆栈，不主动修改系统授权。 | Evaluation、PilotAccessibilityService |
| 29 | 保留敏感窗口、敏感文字、密码和用户接管保护。弹窗白名单只支持延后。尚不能覆盖所有自定义交易界面。 | ScreenSafety、ControlGoal |
| 30 | 新任务重置进度通知去重状态，保留系统进度通知、悬浮球及接管机制。不同 ROM 的实际展示需另验。 | WorkNotifier、MuseCompanion |
| 31 | 新增 SDK、系统服务与调用权限探测，沿用发现接口，不执行未授权 AppFunctions。Android 14 不支持该路径。 | AppLauncher |
| 32 | 私有测试页交替顺序对照，DailyStressTest 支持 prep 参数和起止编号。未运行 150 场景各三轮、长期稳定性或全套旧版对照。 | AdaptiveDeviceTest、DailyStressTest |

## 验证记录

2026-12-26，Android 14 真机。核心 283 项、应用 86 项测试通过，无跳过。调试 APK SHA-256 为 e1204ec1593d2927c2fe4c714a23a0562856869471e63e083fac99030a161bf1。

真机使用应用私有测试页、UiAutomation 读取节点和原生节点动作，经过 PhoneDispatcher 处理，未经过生产 Muse 云端或实际 Shizuku 注入。独立数据库测试覆盖记录、脱敏、延迟回包归属与清空。三轮读取、点击第 2 号条目并查找第 42 号条目的计时包括固定 150 ms 等候。

| 轮次 | 兼容 ms | 智能 ms | 智能索引复用 | 结果 |
|---|---:|---:|---:|---|
| 1 | 3672 | 3363 | 1 | 两组均定位 |
| 2 | 3529 | 2899 | 1 | 两组均定位 |
| 3 | 3653 | 3686 | 1 | 两组均定位 |

另一次较高行高的单独列表试验三轮均滚动三次定位，两组都没有预备索引，不能把耗时差异归因于预备策略。两个不同试验不合并统计。

测试框架退出后系统曾出现服务启用但未绑定。经用户授权单独重绑原有服务，随后系统 Bound services 包含 MuseHand，Crashed services 为空，连接状态 Connected。运行设备测试前请结束现有任务，完成后核实真实服务状态。

## 本地汇总

在项目根目录运行 `node tools/SessionMetrics.cjs 导出记录.jsonl`，多个文件按参数顺序分别输出。保留重试，不将未标注任务当作业务成功。未结束的批次没有 stop 事件时，丢失计数只能反映已知部分。完整 JSONL 可能含私人信息，请仅本地保管。

设备对照测试使用 `-e rounds 3 -e class gg.neighbor.musedive.AdaptiveDeviceTest,gg.neighbor.musedive.EvaluationDeviceTest`。旧场景测试额外支持 `-e prep BASELINE` 或 `-e prep AUTO`。同一对照中应固定设备、应用版本、联网条件、初始页面、任务和授权配置，分别报告有效场景、重试、无法执行和人工接管。
