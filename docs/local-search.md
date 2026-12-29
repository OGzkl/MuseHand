# 搜索阶段的端侧连续执行

沿用原有 Muse 命令。下面两种写法是替代方案，不应针对同一需求连续发送两次。

## 单次 phone.type

```json
{"label":"search box","text":"测试歌曲","enter":true,"operation_id":"example-search-1"}
```

明确的搜索框标签可定位唯一的顶部搜索容器。若入口不是编辑框，点击一次，在同一应用内等待最多约 1800 ms，重新核验窗口、触摸、控件、焦点和字段身份。已有不同文字时需明确指定 clear 才能覆盖。提交前再次核对原文和焦点。未传 enter 时只填不提交。

## 批量 phone.run

```json
{"plan":"[{\"action\":\"fill\",\"label\":\"搜索框\",\"text\":\"测试歌曲\"},{\"action\":\"enter\"},{\"action\":\"see\",\"label\":\"单曲\"}]","operation_id":"example-search-2"}
```

仅在目标页确有对应核验标签时使用该 SEE。相邻 ENTER 再次核验同一字段。未找到预期结果时检查 completed_steps，不重放已完成的填充。保留原有非搜索 FILL、TYPE、显式滚动和检查点逻辑。

## 任务意图、授权和回退

搜索意图明确时可通过 search_hint 推荐一次下发。搜索入口引用仍须通过 observation_id 及引用检查。单独收到点击时，最多保存五秒的一次性编辑框结构信息供下一条输入指令重新核验，不持有 Android 节点或输入正文。明确要求滑动时不发替代建议。不会从用户整句中猜测关键词，也不会在只有点击指令时写入、提交或执行收藏。已有的安全策略和人工接管继续有效。

手动压测可关闭 local_search 对照。命令记录中 local_flow 区分 type、reference、prepared、plan，local_stage 描述最近到达的阶段，local_stop 记录定位失败类别。local_focus_ms 统计取得焦点前的时间，local_total_ms 包含整个工具调用。连续计划内多次填充按命令统计，逐步耗时仍看 step_ms。输入和计划正文沿用原有脱敏。

使用 node tools/SessionMetrics.cjs before.jsonl after.jsonl 查看 continuousSearch。hintsSent 是已发送建议数，nextLocal 表示下一请求进入连续路径。submitted 代表已发送 Enter，不代表结果正确。结合计划核验、搜索结果和最终任务结论判断。历史记录没有新字段时不能直接推断未发生填写。
