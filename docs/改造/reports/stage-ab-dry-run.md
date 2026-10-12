# JSON→元库迁移核对报告

- 时间：2026-10-12T09:40:15.428954Z（UTC；请按 Asia/Taipei 阅读）
- dry-run：true
- 结果：通过
- catalog：`/Users/yangyikang/lp/lingye/data/contract-catalog.json`

## 计数

| 项 | JSON | 元库 |
| --- | --- | --- |
| 应用 | 3 | - |
| 数据源 | 2 | - |
| 接口 | 6 | - |
| 已发布路由 | 4 | - |
| outcome=passed 的 test_run | （不导入） | - |

## 曾标记 passed 的接口（需重测）

- 按员工编号查询 (f4429a25-d22e-43c9-a482-8ea13cb0f157)
- 新增员工 (480b62e7-05f4-43a0-bca0-44b5b7a6e720)
- 修改员工 (f3e5eb9d-fdc7-4a5a-8fce-5fcead556716)
- 删除员工 (dfb099f9-8db8-4c3d-a097-e477fde5d9f3)
- 按状态查询员工 (e6ccedac-4643-42d9-9ae8-a976d5b14301)

## 备注

- dry-run：已在目标库执行完整事务与回读校验，事务已回滚。
- 保留草稿、发布快照和历史修订；旧测试状态需重新测试，不导入为 passed。
