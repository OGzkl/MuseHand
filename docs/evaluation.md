# MuseHand 真机压测

## 执行复审与试验

自动记录默认关闭。停止记录后可选仅指标、脱敏过程、详细诊断。新用户默认仅指标。升级前已经启用自动记录且未设置档位的用户沿用详细模式。脱敏过程只记录正文长度、工具结构和诊断，详细模式的清理规则仍可能留下姓名或聊天内容。删除本机会话不会撤回已导出的文件。标注业务成功与安全通过要分别核对，数据缺失请保留未核实。

- 同一操作按任务、对话轮次、连接代次、调用号关联。reply_queued 只证明本地入队。最终提示与后续动作、参数及顺序匹配只能说明行为一致。缩短推理时间、模型意图和因果关系无法由调用间隔直接推出。
- 手势方向沿用协议。down 表示向下浏览，手指向上划。gesture_N_result 记录投递状态，scroll_effect 和 scroll_delta_y 描述移动或边界线索。列表内部动作不能补足用户指定次数。明确要求翻页时，page_progress_verified 需要同向锚点位移或同窗滚动增量和新内容，页面静止不扣减剩余页数。明确要求手势次数时，页面静止仍允许继续。页面进展、触底和达到业务目标需要分别核对。
- 调试构建使用 JBR 21，保持 Android 字节码目标不变。Windows 配置 JAVA_HOME、ANDROID_HOME 和 MUSE_BASH。需要原生头像时用 MUSE_NDK_VERSION 指向已安装的完整 NDK 版本。运行 Gradle 的 :core:test、:app:testDebugUnitTest、:app:assembleDebug、:app:assembleDebugAndroidTest，并运行 node --test tools/*.test.cjs。
- node tools/ExecutionReplay.cjs --schedule 输出 50 场景、3 次重复、两种模式的交叉顺序，只生成清单。按 DailyStressTest 的 from、until、prep、repeatIndex、initial 选取任务，另按实际环境传 coldStart、accountGroup、networkGroup、deadlineMs。冷暖状态需由测试环境验证，参数本身不会启动或停止 App。不要把账号、地址或令牌填作分组。hintArm=control 关闭任务参数批量及列表建议，treatment 保持所选策略。两组提示比较应固定同一种策略与初始页面。subtreePrefetch=true 仅在手动实验中尝试 API 33+ 广度优先预取。保持其他变量不变，按 tree_root_ms、tree_visited、截断率、命中率及 P95 判断，失败回到默认路径。
- 系统跟踪中的 MuseHand.dispatch 用异步区段记录一次调度，MuseHand.tree 记录前台无障碍读树。与排队、填词、回读、稳定、回包及终态日志对照。各区段可以重叠，不能简单相加。
- node tools/ExecutionReplay.cjs fixtures.json 可离线评估 JSON 数组。格式及测试样例见 [ExecutionReplay.test.cjs](../tools/ExecutionReplay.test.cjs)。graph 描述允许的转场，events 记录实际路径。page 与 goal 只用于比较候选和字节数，默认不改变上传内容。requiredIndices 是独立标注的原始条目下标，从 0 开始。未标注不报告召回率，漏掉必需条目时退回完整页。残缺记录中可见的重复或越权副作用仍算违规。expected 来自测试定义，actual 来自隔离页状态或独立记录，禁止把工具自身的 ok 用作裁判。不要输入真实个人信息。
- node tools/SessionMetrics.cjs 读取会话导出，严格对照需提供独立裁判、完整安全证据和匹配的场景轮次。按 hintArm 和 subtreePrefetch 隔离预热实验。medianUserWaitMs 来自 user_perceived_elapsed_ms，旧版仅有 user_perceived_ms 的记录不能进入严格用户耗时对照。历史记录缺少字段时仅作诊断。真实对话、固定工具序列与离线模拟分组评估。页面摘要、AppFunctions、服务端推理缓存均未作为生产依赖。

## 复审建议与验证入口

下表提供代表性源码和本地回归入口。真机验收还应覆盖不同系统的节点可见性、滚动事件、键盘、窗口切换、断线和人工接管。隐私检查应另核对敏感窗口、截图与导出内容。严禁将模拟任务计入线上成功率。

| 复审项 | 实现 | 回归入口 | 核对重点 |
| --- | --- | --- | --- |
| 01 搜索候选 | [PlanSearch](../core/src/main/kotlin/gg/ogzkl/musehand/core/plan/PlanSearch.kt)、[SearchIdentity](../core/src/main/kotlin/gg/ogzkl/musehand/core/plan/SearchIdentity.kt) | [PlanEvidenceRegressionTest](../core/src/test/kotlin/gg/ogzkl/musehand/core/plan/PlanEvidenceRegressionTest.kt) | 排除编辑框回显，错分组、重名或候选漂移时不点击 |
| 02 等待与效果 | [PlanExecutor](../core/src/main/kotlin/gg/ogzkl/musehand/core/plan/PlanExecutor.kt)、[PlanObligations](../core/src/main/kotlin/gg/ogzkl/musehand/core/plan/PlanObligations.kt) | [PlanEvidenceRegressionTest](../core/src/test/kotlin/gg/ogzkl/musehand/core/plan/PlanEvidenceRegressionTest.kt) | 页面原有条件不能证明点击生效，明确等待预算不足时停止 |
| 03 业务终态与恢复 | [TaskIdentityAndEvidence](../core/src/main/kotlin/gg/ogzkl/musehand/core/cue/TaskIdentityAndEvidence.kt)、[PlanCommand](../core/src/main/kotlin/gg/ogzkl/musehand/core/command/PlanCommand.kt) | [ExecutionAuditTest](../core/src/test/kotlin/gg/ogzkl/musehand/core/command/ExecutionAuditTest.kt)、[PlanEvidenceRegressionTest](../core/src/test/kotlin/gg/ogzkl/musehand/core/plan/PlanEvidenceRegressionTest.kt) | 全部必需证据齐全且无冲突，恢复时不重放输入 |
| 04 独立远端调用 | [MuseInvocationBridge](../app/src/main/kotlin/gg/ogzkl/musehand/link/MuseInvocationBridge.kt)、[WorkNotifier](../app/src/main/kotlin/gg/ogzkl/musehand/cue/WorkNotifier.kt) | [WorkNotifierAndBridgeTest](../app/src/test/kotlin/gg/ogzkl/musehand/WorkNotifierAndBridgeTest.kt) | 独立调用或旧回执不能结束新任务 |
| 05 对照门槛 | [PredictionReview.cjs](../tools/PredictionReview.cjs) | [Review32Metrics.test.cjs](../tools/Review32Metrics.test.cjs) | 未配对违规、缺少安全证据或用户时间不得宣称提速 |
| 06 推荐匹配 | [AdviceAudit](../app/src/main/kotlin/gg/ogzkl/musehand/AdviceAudit.kt)、[AdviceSignature](../core/src/main/kotlin/gg/ogzkl/musehand/core/command/AdviceSignature.kt) | [SessionMetrics.test.cjs](../tools/SessionMetrics.test.cjs) | 核对最终回包、顺序和参数，匹配结果只描述观察到的行为 |
| 07 连续滑动 | [CheckedInputs](../core/src/main/kotlin/gg/ogzkl/musehand/core/command/CheckedInputs.kt)、[SwipeAndFilterAdvice](../core/src/main/kotlin/gg/ogzkl/musehand/core/command/SwipeAndFilterAdvice.kt)、[ObservationEvidence](../core/src/main/kotlin/gg/ogzkl/musehand/core/command/ObservationEvidence.kt) | [PlanEvidenceRegressionTest](../core/src/test/kotlin/gg/ogzkl/musehand/core/plan/PlanEvidenceRegressionTest.kt) | 单独核对投递、页面进展与剩余次数 |
| 08 列表覆盖 | [CollectionReader](../core/src/main/kotlin/gg/ogzkl/musehand/core/command/CollectionReader.kt)、[CollectionCard](../core/src/main/kotlin/gg/ogzkl/musehand/core/command/CollectionCard.kt) | [ExecutionAuditTest](../core/src/test/kotlin/gg/ogzkl/musehand/core/command/ExecutionAuditTest.kt)、[CollectionUniqueTrackCTest](../core/src/test/kotlin/gg/ogzkl/musehand/core/command/CollectionUniqueTrackCTest.kt) | 错误起点、缺口和未选中筛选项不补足目标 |
| 09 首工具等待 | [TaskStateMachine](../core/src/main/kotlin/gg/ogzkl/musehand/core/cue/TaskStateMachine.kt) | [ExecutionAuditTest](../core/src/test/kotlin/gg/ogzkl/musehand/core/command/ExecutionAuditTest.kt) | 首次指令到达前不得误用操作后收尾条件 |
| 10 用户改口 | [TaskAdvice](../core/src/main/kotlin/gg/ogzkl/musehand/core/command/TaskAdvice.kt)、[BatchAdvice](../core/src/main/kotlin/gg/ogzkl/musehand/core/command/BatchAdvice.kt) | [ExecutionAuditTest](../core/src/test/kotlin/gg/ogzkl/musehand/core/command/ExecutionAuditTest.kt) | 取消、替换查询后旧参数不可复用 |
| 11 时间预算 | [PreparationPolicy](../core/src/main/kotlin/gg/ogzkl/musehand/core/command/PreparationPolicy.kt)、[PlanExecutor](../core/src/main/kotlin/gg/ogzkl/musehand/core/plan/PlanExecutor.kt) | [PreparationRolloutTrackCTest](../core/src/test/kotlin/gg/ogzkl/musehand/core/command/PreparationRolloutTrackCTest.kt) | 经验耗时不缩短显式等待，仍服从计划截止时间 |
| 12 预热收益 | [ObservationBuffer](../app/src/main/kotlin/gg/ogzkl/musehand/a11y/ObservationBuffer.kt)、[ObservationBudget](../app/src/main/kotlin/gg/ogzkl/musehand/a11y/ObservationBudget.kt)、[LocalOcr](../app/src/main/kotlin/gg/ogzkl/musehand/a11y/LocalOcr.kt) | [ObservationBudgetTest](../app/src/test/kotlin/gg/ogzkl/musehand/a11y/ObservationBudgetTest.kt)、[ObservationBufferTrackCTest](../app/src/test/kotlin/gg/ogzkl/musehand/ObservationBufferTrackCTest.kt) | 检查是否实际消费，失效不重复计费 |
| 13 开关与许可 | [ExecutionPermit](../core/src/main/kotlin/gg/ogzkl/musehand/core/command/ExecutionPermit.kt)、[Preparation](../core/src/main/kotlin/gg/ogzkl/musehand/core/command/Preparation.kt)、[DevicePerception](../app/src/main/kotlin/gg/ogzkl/musehand/a11y/DevicePerception.kt) | [CommandDispatchSafetyTest](../core/src/test/kotlin/gg/ogzkl/musehand/core/command/CommandDispatchSafetyTest.kt)、[PreparationRolloutTrackCTest](../core/src/test/kotlin/gg/ogzkl/musehand/core/command/PreparationRolloutTrackCTest.kt) | 旁路不得重复执行，撤销许可后不继续写入 |
| 14 隐私与记录 | [NodePrivacy](../app/src/main/kotlin/gg/ogzkl/musehand/a11y/NodePrivacy.kt)、[Evaluation](../app/src/main/kotlin/gg/ogzkl/musehand/Evaluation.kt) | [AutomaticRecordingTest](../app/src/test/kotlin/gg/ogzkl/musehand/AutomaticRecordingTest.kt)、[EvaluationAuditTest](../app/src/test/kotlin/gg/ogzkl/musehand/EvaluationAuditTest.kt) | 记录档位和会话隔离，业务与安全分别标注 |

SessionMetrics 的 swipes 统计单步工具调用。gestures 按 phone.run、phone.swipe、phone.read_list 和其他来源汇总尝试、投递、拒绝与未知。每条命令最多保留前 32 个手势的明细，超出部分只计尝试和未知。没有手势字段的旧日志无法据此判断是否实际滑动。

## 离线性能验证与手动对话回归

用 LocalFlowDeviceTest 在独立 ScrollView 上检查计划断言、两屏重叠去重、四次手动滑动。OfflineAdviceDeviceTest 只读取本地工具注册表。TaskAdviceTest 覆盖同评分分离节点、回滑和筛选过期。以上测试不提交在线任务。

- 工具注册记录 commands_v2_bytes、guide_bytes，按实际 JSON 和指南 UTF-8 计算，不等同于每轮模型上下文。
- 对照时一次只切换一项。手动压测可禁用 graded_audit、region_wait、tail_preheat、evidence_finish、semantic_cards、adaptive_list 等功能。日常自动记录沿用默认设置。
- 页面性能按命令看 read_ms、settle_ms、vision_ms 和 duration_ms。前几项会重叠。tree_remote_ms 包含远端构树、序列化及传输，tree_decode_ms 是客户端解析，tree_json_chars 为字符数。sample_avoided 表示快照有效期间跳过后台采样。
- 采集先核对 identity_source、filter_reused、observed_unique、possible_gaps。目标包、窗口、容器变化时重新核验筛选。反向滑动保留累计观测，未确认完整覆盖时不得当作严格排名。
- note_intent 区分读取、比较、验证、创建、更新。note_visible_ranks 和 note_matched_titles 只说明编号和标题证据，不能证明评分或排名完全一致。保留未核验状态，不自动重试写入。
- 用 node tools/SessionMetrics.cjs baseline.jsonl current.jsonl 处理导出文件。分别比较同任务的工具请求数、建议送达、三次内采用率、缺失回传、失败、用户接管、总耗时与尾部等待。离线回放不会重发工具。

## 多步任务工具回归

用同一手机、相同账号和原始任务描述，保持自动记录开启。在线任务可能创建真实笔记，测试类默认跳过，每次需指定 live=yes 和单个 scenario。LiveCollectionTest 走首页文字控制器，场景包括 ranking_note、calculator、settings、movies、trending、comparison、news、multi、swipes、popup。单独记录初始页面、登录状态、分类筛选和是否有已有笔记。人工接管或网络中断的会话单列，不静默重发。

1. 先运行本地 TaskAdviceTest、LocalFlowDeviceTest 和 EvaluationDeviceTest，再在设备解锁、无障碍服务已绑定、连接就绪时提交真实需求。
2. begin 保存工具表及指南指纹、注册时间和已连接状态。注册握手不代表服务端向模型展示了全部工具。新文案需重新连接注册。
3. command.optimization 中 task_stage、target_items、explicit_swipe 来自用户任务和工具状态。run_eligible 与 collection_eligible 按候选响应计；recommendation_skip 记录未发送原因。无唯一可信容器的卡片仅供观察。首屏和两次有效滑动后可推荐，再次相同建议受 12 秒冷却限制。
4. device_result 中 plan_hint_sent 和 collection_hint_sent 记录成功回传，不能证明模型读取。ai_request 为实际采用的唯一计数来源。SessionMetrics.cjs 的 tools 分组返回 calls、eligibleResponses、sent、next、within3 与 adoptionRate。后三次采用率按送达提示计，不能推断因果。旧日志缺少送达字段时采用率为空。
5. remoteAndNetworkMs 统计设备回传至下一请求的时间。核对 end 的 turn_ms、device_busy_ms、command_gap_ms、last_reply_to_end_ms 和 pending_at_end。比较时同时检查调用数量和失败类别。
6. present/visible 数量只是观测证据。observed_unique、possible_gaps 与 list_distinct、list_gaps 分别来自被动页面观测和主动采集。plan_action_N 仅记录动作类型；plan_followup_read 表示后续同应用读屏。note_numbered、note_count_match 与 note_content_reobserved 区分编辑框回读和退出编辑后再次观察。最终持久化及榜单口径需独立核对。
7. 通过手动压测实验项可关闭 task_advice、batch_hint、collection_hint、swipe_progress、adaptive_list、semantic_cards。关闭新建议时保留原有工具。无服务端配合时不替换指令，不在后台主动滚动或写入。

## Muse 追问与跨轮采集

文字和语音共用回复识别。沿用原有请求、工具参数和回执。公开榜单未指定排序时，设备指南建议采用可见评分并注明筛选条件。模型是否采纳取决于服务端。所有敏感操作仍需遵循原有确认规则。

- 收到明确选择、确认、补充请求或 hatch_widget 标记时记录 interaction，字段为 kind_hint、widget、option_count。组件引用不作为命令，也不请求未知回调。明文编号选项最多显示八个，点击只填草稿，option_draft.index 从零开始。
- 等待答复的轮次以 WAITING_INPUT 结束。十分钟内在同一进程、同一记录批次续答，下一轮 begin.relation 为 user_reply，沿用 flow_id。统计完整任务时按 flow_id 聚合，以最终轮次判断结果。新任务按钮只重置本地关联。重启后保留上轮结果，不恢复选项。
- phone.read_list 成功返回的卡片按应用、容器和 item_key 去重，最多保留 500 个键。collection_progress 记录 unique、added、target、uncertain。明确数量目标且已有卡片时，数量不足或重叠不确定会影响完成判定。卡片数不能证明内容符合筛选要求或笔记已保存。单独读屏和滑动不推算条目数。
- 用 MuseInteractionDeviceTest 回放分条问题和匿名组件，核对续答、去重、另开任务和 JSONL 导出。测试使用隔离存储，不发送线上请求。SessionMetrics.cjs 的 interaction 与 collection 分组按轮次汇总，跨轮累计值不可直接相加。

## 执行质量对照

同一业务目标、相同初始页面和策略分别导出两份 JSONL，运行 `node tools/SessionMetrics.cjs before.jsonl after.jsonl`。结果按输入顺序排列，第二份中同策略的 `changeFromFirst` 为后减前。脚本不推断任务是否相同。检查样本量、未结束任务、标注率和遗漏回包后再解释差异。用 `node --test tools/SessionMetrics.test.cjs` 验证统计口径。

| 指标 | 解释 |
|---|---|
| swipes | 所有已记录的独立滑动。用户指定的相同手势也逐条计数，不由次数判定失败 |
| hintsSent / runAfterHint | 已发回计划建议的次数及紧接着执行 phone.run 的次数，不能证明建议导致了调用 |
| runRequests | AI 实际请求的批量计划次数，未执行的请求也计入 |
| gapMs / ms.inter | 指令执行区间之间的单次间隔和每会话合计，无法仅靠端侧区分网络、推理和编排 |
| ms.busy / ms.afterAction | 与会话时间相交的指令执行区间并集和末指令后等待。原 ms.device 为各指令耗时相加 |
| ms.tail | 最后回复至结束，期间可能仍在操作。保留旧字段便于对照 |
| missingOrUnsent / retries | 未匹配到成功发送结果的请求和重连分类。未发回不代表未执行，写操作先查询原 operation_id |
| timing | 确认、注入、启动、采样等分位值。阶段可重叠，未覆盖时间估计不代表具体原因 |

JSONL 保留 dispatch_ms 时间戳并增加明确命名的 dispatch_at_uptime_ms。dispatch_duration_ms 为点击后端发出至返回的间隔，guard_wait_ms 为本地确认回调耗时。重连原因只保留类别，不写原始错误正文。人工标注才参与业务成功率；未标注、部分完成和未验证分别看待。

## 采集与手势

普通 phone.swipe 每次独立派发。相同意图的网络重试复用 operation_id，主动重复动作使用不同编号。phone.read_list 仅在显式请求时运行，不代替连续滑动。指定 package 后，遇到非列表区域刷新时最多进行两次只读复核，不重放已注入动作。部分结果可带 resume_after，仅当原方向、容器及该条目仍可确认时才继续。调用方沿用原 package、container、direction（up 或 down），将返回的键传入 resume_after。该键仅定位当前可见页，不是持久会话凭证。锚点消失或不唯一时返回 anchor_lost，重新读屏后再决定。未提供新参数的旧调用保留原入口。

phone.wait 支持 100～15000 ms，也可单独传 visual_stable=true。显式列表采集预算为 500～20000 ms。invalid_timeout_range 表示请求越界，wait_condition_timeout 表示条件实际未满足。

## 连续感知对照

保持相同起始页面、设备、网络、应用版本和权限，交替运行 BASELINE 与 AUTO。日常使用在详情里选智能或高性能，手动压测以压测策略为准。手机开始执行任务后启动感知，任务停止、暂停或无障碍断开时清理。发出需求后至第一条设备指令前不主动读取其他应用。兼容模式维持原有按需读取。

模型保留最近 32 帧摘要。事件防抖 150 ms，两次同窗同内容观察至少间隔 120 ms 才可复用。列表、普通页和静态系统设置页的复用上限分别为 650、1200 和 3000 ms。新事件、窗口、旋转、触摸或操作代次变化使缓存失效。高负载时降频或回退。输入、受保护、键盘、弹窗、加载中及视觉依赖页面不走快速复用。只有普通无图读屏才可能命中。原有 observation_id、frame_id 校验继续独立执行。

导出 JSONL 后运行 `node tools/SessionMetrics.cjs baseline.jsonl auto.jsonl`。输出按文件、策略区分。旧记录缺少分母时显示 null。事件 page_state 的 page_version 为设备工作阶段内的本地版本，version 保留应用版本。按 batch、job、turn、seq 排序追踪，有 call 时可以关联指令。页面摘要不附加文字、图片、像素或控件句柄，原有详细记录仍可能包含私人内容。

| 事件 | value 的含义 |
|---|---|
| sample、read | 后台采集或前台读取耗时，单位为毫秒 |
| event_lag | 最近事件至本次观察的时间，限 5 秒内的样本，合并事件不能逐个计时 |
| hit、expired | 已用快照或失效候选的年龄，单位为毫秒 |
| miss、invalid、error | 无候选、观察不可信、后台异常 |
| stale、revalidated | 上次本地读屏版本，分别表示点击被拦截、唯一目标重新匹配 |
| visual | 已有视觉采样中发生变化的网格数，总数为 384 |
| screen、action_ok、action_failed | 本地指令结果，需结合 device_result 的 sent 和人工标注判断 |

命中率仅以 hit、miss、expired 为分母。changedShare 仅统计可比帧中按位置变化的节点占比。采集仍由 Android 读取完整可访问树，差量复用发生在内存模型。没有截图的时段无法感知纯像素变化。真实成功率、误拦截率和节省时间需要相同任务配对与人工确认，不能由命中次数推算。

进入详情页的「AI 操作评估与压测」。记录默认关闭。先开始压测，再发起任务，最后一个任务结束后停止记录。在任务列表展开记录，按实际结果标注成功或失败。未标注单独保留。导出全部会打开系统文件选择器，选择本地文件。清空只影响本机评估数据库，不删除已导出的副本。

## 可重复的回归流程

在开始手动记录前选择策略，停止记录后恢复详情页选择的日常策略（默认兼容）。自动记录不切换策略。所有模式维持同一套 Muse 工具参数和串行输入守卫。详见[分阶段实现和验证范围](adaptive-validation.md)。

| 模式 | 含义 |
|---|---|
| BASELINE | 对照，不准备下一步 |
| SHADOW | 只预测下一条工具名并与实际到达的指令比较 |
| L1 | 额外建立短期文字索引、按条件预热 OCR、编译断言 |
| L2 | 再预编译已授权计划中后两步的标签，允许 TAP 后提前探测 SEE，仍执行独立验证 |
| AUTO | 调节计划前瞻深度和等待探测间隔，连续低命中时冷却 |

同一场景至少交替运行基线、候选、候选、基线四批，保持版本、设备、网络、温度、速度档和详细记录开关一致。不要把不同任务混合计算提速。先比较人工标注成功率、错点和重复提交，再比较各批任务耗时中位数、P95、读屏和资源使用。用基线耗时减候选耗时估计净节省，不能把异步预备累计耗时当作节省。样本不足或出现丢失时重新测量。

JSONL 的 strategy 表示实验策略，prediction 事件区分 predicted、prediction_hit、prediction_miss、prepared、reused、guard_rejected、unused、expired、cancelled、resource_skip、cooldown 和 plan。命中指工具名预测正确，不能代替真实复用。prepared 的 ms 是任务投递至计算结束的墙钟时间，reused 的 ms 是索引年龄。OBS、FRAME、OP 别名只在当前批次有意义。详细记录不会保存图片、凭据、计划参数或输入原文，切勿将脱敏副本用于直接重放。

每批只测一个场景，同一设备、网络、模型、动作速度和应用版本。先预热 3 次，再开记录。每批建议至少 20 个完整任务。用批次开始时间在实验笔记里关联场景，避免在日志写入用户文本。对照版本执行相同脚本。建议分别测试以下场景。

| 场景 | 成功标准 |
|---|---|
| 打开 Wi-Fi 设置 | 到达正确子页，不修改开关 |
| 同名列表按钮 | 仅指定行状态改变 |
| 中文及 emoji 输入 | 测试框内容正确且只输入一次 |
| 列表查找 | 命中指定行或正确报告边界 |
| Toast 反馈 | 只把新提示归属到本次操作 |
| 页面加载与超时 | 超时报告未验证，无重复提交 |
| 控件树与画面冲突 | 不执行冲突点击 |
| 接管恢复 | 旧动作未重放，重新读取页面 |
| 隐私保护 | 测试页面触发让权，日志无敏感字段 |

使用测试账号和模拟页面，不进行真实支付或对外发送。另测长时间运行、网络断开、应用重启及并发任务。保留初始环境与起止电量。导出后核对 start/stop、序号和 lost，有丢失、中断或历史裁剪的批次不作为完整基线。

## 数据口径

一次压测批次可以包含多次用户需求。先打开详细记录，再从本机 MuseHand 发送需求。按 batch、job 分组，按 seq 排序。requirement 为提交的文字或语音请求标记，transcript 是 Muse 提供的语音转写，不录原始音频。muse_reply 包括中途和最终回复；turn_result 是对话返回状态。end 记录最终状态及 turn_ms，涵盖提交到对话结束及本机任务收尾，可能包含通知静默等待。正文最长 16384 字符。未开启详细记录时只保留事件和指标。

同一需求期间的工具指令和页面回传共享 job，使用 call 对齐并发收发。任务时间线以本机对话回调为边界，非本机发起的任务可能缺少需求和最终回复。请逐条测试，切勿并发提交不同需求。新需求会截断未完成的旧记录。进程中断、主动接管或提前停止时可能没有最终回复。

开始前可勾选详细记录。按 batch 和 call 配对 ai_request 与 device_result，不依赖 job 或相邻行。content 包含工具参数或经过传输大小限制的结果，保留 texts、screen_dsl、差分、坐标、引用和断言等。sent 仅代表本机发送调用是否成功。取消、掉线或跨批次可能缺少回包。任务详情预览限 600 字符，独立读屏在全量导出中查看。

每批详细正文约 32 MiB，超限标记 omitted。图片、输入原文、敏感字段及错误原文不保留，计划仅保留步骤类型。遮蔽为启发式，仍可能包含聊天、联系人或页面隐私。使用测试账号，导出包含其他历史批次，分享前需检查。

- 一行一个 JSON 对象。schema 为格式版本，seq 为数据库顺序，batch 为批次起始 Unix 毫秒，job 为本地任务号。job=0 是批次事件或独立读屏等未归属命令。任务沿用应用工作提示的合并边界，可能包含多条指令。
- kind 包括 start、begin、step、command、summary、end、stop。at_ms 是命令或计划步骤相对批次开始的单调时钟时间，offset_ms 为写入时偏移，队列积压时二者不同。task_at 是任务入库时间。step_ms 是计划步骤耗时数组。
- outcome 是设备生命周期结束原因，DONE 不等于用户目标完成。verdict 为人工标注，1 成功、-1 失败、0 未标注。按 job 去重，成功率为成功数除以已标注数。疑似误报为 DONE 且标为失败。verified 是单步断言或计划验证通过。手动停止的未完任务记 PARTIAL，进程中断后首次打开数据库记 INTERRUPTED。
- summary 的 elapsed_ms 沿用本地任务计时，local_ms 是排队外的命令耗时合计。命令 duration_ms 含排队。read_ms、settle_ms、vision_ms、image_ms 可能重叠，不能直接相加。bytes 仅为观测字段的 UTF-8 序列化字节，不含图片或协议封装。不能据此得出实际 Token 和云端推理耗时。
- 最新批次统计按已记录的命令计算。时间范围按滚动天数。任务 P95 仅含正耗时样本，相邻两批各至少 20 个有效耗时且上升超过 20% 时提示复查。heap_bytes 为进程 Java 堆使用量，thermal 为可用时的系统热状态，battery_pct 是整机电量快照。
- 记录限本机私有目录，默认不备份。队列上限 2048，按批次记录丢失计数。启动记录、刷新和每 500 事件执行保留检查。最多 30 天、5000 个任务、约 10 万条事件，超限时旧时间线可能不完整。长测分批及时导出。文件含时间和设备性能特征，分享前复核。

### 导航识别与断线回归

用同一手机、同一优化级别及首页起点对比。运行 `node tools/SessionMetrics.cjs before.jsonl after.jsonl`。仅在本地处理已授权的详细记录，输出统计值，避免分享含原文的文件。

- 按 batch 与 flow_id 关联 begin 和 end。相同文本在 LOST 后两分钟内重提会记为 retry。DONE 后 1.5 秒内没有新需求的工具片段记为 possible_continuation。保留独立任务和原始结果，候选关联需核对，不能把最后一个 DONE 当作整段业务成功。语音和跨进程重试不依据内容自动关联。
- longWaitMs 统计至少 5 秒的首条指令等待、指令间隔及最后动作后的等待。reconnectMs 从首次 retrying 到 connected 计算。等待可能包含网络与调度，不能直接解释为模型推理时间。
- tab_cells、tab_named、tab_selected、raw_nodes 和 output_nodes 为数量。tab_ocr 表示尝试局部识别，检查 ocr_unavailable 与实际视觉结果确定是否得到内容。tab_result 只判定已点击的标签是否选中，different 表示另一标签被选中，unknown 不计入首次选择率分母。blockedTaps 只统计过期拦截。是否点错用户目标及是否误拦需要核对需求和前后页面。
- 压测中每次用户要求的滑动使用独立 operation_id，同一编号仅用于网络重传。plan_hint 只建议只读检查，是否调用 phone.run 由 Muse 决定。
- 真机用例 LiveNavigationDeviceTest 默认跳过。只在用户授权真实创建笔记、手机解锁、无障碍已绑定、服务已配对、记录开启的条件下，用 instrumentation 参数 liveRankingNote=yes 显式启用。测试发出原始需求，等待空闲。测试通过仅代表请求生命周期完成，需另核对热榜页面、前十条顺序、保存后回读及连接恢复。测试框架退出可能中断服务，应复核绑定。
- 旧版基线取同一次重发到进入热榜约 50 秒，其中第二次打开知乎到正确点击热榜共 17 条指令、5 次 stale、2 次进入故事。首次 LOST 单独统计。测试集构造的七列布局仅用于验证标签、坐标和引用，不能折算成真机耗时。

### 动作耗时与复用

- 用同一设备、策略、启动页面及相同任务各运行多轮。比较读取次数、累计读取时间、稳态探测次数和耗时、从最后动作到结束的时间、目标达成率、被拦截输入及指令间隔。稳态可能包含读屏，不能把二者相加。
- action_preview 表示发布了可复用的动作后快照，真正命中还需检查后续 hit。动作前的快照不会跨输入直接发布。probe_backoff_ms 是昂贵读屏后的最小探测间隔，并非新增睡眠时间。launch_refresh 表示启动空白页在收到变化事件后进行了有界刷新。
- recovery_screen 表示普通标签未找到时随失败返回了小型安全页面，原点击仍为失败且禁止自动重发。hint_deduplicated 表示同应用同内容的只读计划提示在 12 秒内被去重。比较这两类事件后的下一条指令才能判断有无减少往返。
- 更新、内测和评分弹窗沿用原开关，只覆盖启动时能够严格识别的标准对话框。观察 popup 的 manual_or_unknown、defer_attempt、deferred_verified、unverified 及 popup_ms。不把尝试次数当成已成功关闭的次数。
- 收尾提前的前提是手机空闲、没有未完成目标、最后动作经过验证，且有当前轮的完成或安静期信号。任务切分、人工接管、无结束信号和失败恢复需要单独复核。

### 连续操作与长正文回归

用 node tools/SessionMetrics.cjs 读取导出的 JSONL。在各模式的 operationEvidence 下核对 write_read_ms、write_read_count 和 write_match，结合 clipped_fields、extended_fields、content_state、expand_effect、form_advice、form_skip 与 search_result_eval 定位瓶颈。仅统计有记录的命令，缺字段不代表零耗时。pending_write_id 和 resolved_write_id 只汇总出现次数，不能直接相除作为成功率。单次会话按 job 和 call 关联请求、命令和回执，逐条核对原写入与补核标识。多步骤命令的末次诊断不能代替逐步轨迹。

同一设备、输入和起始页面分组比较。分别检查首次填词、正文完整回读、同条笔记持久化、末次动作至结束和用户收到答复的时间。continuity.betweenResultsAndCallsMs 包含传输与调度，不能直接当模型推理时间。本地延迟编辑框用例模拟投递，不代表真实输入法、云端采纳或第三方应用保存成功。

### 单项旁路和订阅时间

在手动压测实验项中，主项关闭时停用对应功能。主项开启且对应 apply_ 项关闭时仅比较候选。全局基线和全局旁路仍优先。七项分别为 write_sampling、editor_rebind、note_evidence、tail_evidence、content_wait、target_body、plan_advice。测试 0、300、800 毫秒骨架等待上限时依次关闭 content_wait、开启两项、只关闭 short_content_wait。常规加载事件仍遵守原有等待。

分组可传入 adPresent、editorKind、contentUnits。缺失标签不和已知标签配对。timingEvidence 中 hold_* 是等待原因，editableToCloseMs 记录进入候选等待到关闭的时间。draft_editable 记录控制器允许继续编辑的时刻，不测量实际绘制或发送权限。advice_gap_ms 指前次工具返回到后次工具到达的端侧间隔估计。advice_failure_ms 只覆盖失败工具耗时中扣除验证的部分，不含人工恢复。

详见 [32 项实施验收清单](session-170-acceptance.md)。
