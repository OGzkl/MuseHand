# Muse 操作优化与回归

旧工具名、默认响应和 operation_id 重试语义保留。新增动作需要 Muse 显式传参。所有写入都应设置唯一 operation_id，同一意图的重试沿用原 ID。若未确认效果，先重新观察，不要直接重复点击。

## 第一阶段 · 控件与滚动

1. phone.read_list 带 package 和 stop_text 可在前台应用内精确寻找文本，找到后只停留，不点击。
2. container 选取本次返回的列表路径。多容器时先查看 containers，不能凭坐标猜测。
3. direction 支持 up/down。在支持粒度滚动的 Android 35 及以上列表上，按重叠与搜索状态改变距离。
4. 限制滚动次数和时间，检查重复页、触底事件、加载、旋转、窗口和触摸。timeout_ms 为循环预算，已经发出的系统调用与稳态检查可能延迟返回。
5. phone.tap 传最新 observation_id、唯一标签或引用和 desired_checked。只支持能读取状态并可点击的开关、复选框和切换按钮。
6. 目标状态相同时返回 already_satisfied。
7. 查看 expect_matched 和 settled。控件状态还会在稳态后复核，ok 仅代表工具调用结果。
8. dismiss_popup=true 只允许显式延后特定更新和评分对话框，要求系统标题与否定按钮标记匹配。不处理业务确认和系统授权。

## 第二阶段 · 跨页采集

9. 示例 `{"package":"com.android.settings","max_scrolls":2,"max_items":30,"timeout_ms":8000}`。省略 package 保持旧系统设置路径，最多滚动 3 次。
10. 使用文本、角色、资源 ID、列号和相邻页重叠去重。同名记录可能不同，无法判定时保留并增加 uncertain。
11. cards 包含 title、fields、actions 和可选 price_candidates。价格仅为候选，未做币种换算。
12. 按无障碍行列及父级列号分组。缺少行信息时按纵向位置近似分组，自绘瀑布流可能拆错卡片。
13. 仅在相邻页首尾同列同行且有唯一重叠字段时拼接残卡。
14. max_items 为 1 到 160，max_scrolls 为 0 到 12，另有响应体预算。
15. item_key 是可见内容指纹。传回并按需反向搜索，命中后重新 phone.screen 定位。价格等内容变化会导致旧键失效。
16. rows 和 cards 同时返回。处理 stopped_by、partial、duplicates、merged 和 uncertain，达到数量上限不表示已遍历整个列表。

## 第三阶段 · 输入、稳态和图像

17. phone.type 的 auto 沿用已有按应用、字段类型和替换模式学习的输入顺序，显式 method 仍有优先权。
18. clear=true、skip_duplicate=true 且不提交 Enter 时，可跳过已一致的非密码输入。
19. 隐藏键盘依赖无障碍服务，可独立于 Shizuku 开启。
20. 系统动画倍率需 Shizuku。新启用默认 0.25×，旧版已启用保留 0×。
21. 正常结束、服务销毁和所有者 Binder 死亡时尝试恢复，跳过已被用户修改的值。两进程同时被杀时没有跨重启恢复保证。
22. phone.wait 的 visual_stable 联合事件、树、加载标记及连续像素采样判断。
23. 连续 phone.screen 传 include_image=true、upload=false、auto_roi=true。根据同窗口 5 秒内树节点变化裁剪。首次、大面积变化及不可靠场景回退到原图像路径。
24. 使用返回的 frame_id 和 JPEG 像素 image_x、image_y 点击，端侧映射 crop_dp。不要自行重复叠加偏移。

## 第四阶段 · 路由与评估

25. phone.screen 的 auto_route=true 可选择树、局部图标分析、OCR 或空树时内联图片。显式视觉参数优先。route_available 表示有可用结果，不能证明内容正确。
26. phone.tap 使用 navigation=true、resource_id 和后置断言。phone.screen 带 navigation=true 获取 page_key，再带 destination 查询最短路径下一步建议。图只在本机会话内存中使用，不执行自动回放。
27. 应用或版本变化、重新同步、配对范围变化会清除旧图。版本无法读取时不建议路径。
28. verified_samples 是匹配边的验证次数，失败会撤销对应建议。按日志 navigation_verified 统计验证比例。
29. receipt=auto 在 JSON 模式且校验成功、页面稳定时允许精简回执。需要继续定位时重新读屏。
30. 在压测页开始记录后再给 Muse 下达完整需求，到任务结束后停止并导出 JSONL。按 batch、job、call 对齐需求、指令、页面回包与终态。仅详细模式保留脱敏正文，图片、受保护内容和超预算正文会省略。检查丢失及省略计数。仅用测试数据。
31. 固定设备、版本、网络和任务集，分批仅改变一个实验开关，交替重复。比较任务人工判定成功率、P50/P90/P95、往返次数、无变化率及字节数。不要把路由可用率当作任务成功率。
32. 在已解锁、允许覆盖安装调试版的测试机上运行 `./tools/Test-Optimization.ps1 -Serial 设备序列号 -Rounds 1`。脚本编译、安装并运行 8 项仪器测试，每轮写入 build/optimization-*.log。测试会打开系统设置，可能调整测试应用的无障碍和 Shizuku 开关。压测前确认设备状态。仪器测试不代表真实 Muse 云端任务耗时。
