# JSON→元库迁移核对报告

- 时间：2026-10-09T04:32:01.356426405Z（UTC；请按 Asia/Taipei 阅读）
- dry-run：false
- 结果：通过
- catalog：`/home/box/lp/lingye/data/contract-catalog.json`

## 计数

| 项 | JSON | 元库 |
| --- | --- | --- |
| 应用 | 3 | 3 |
| 数据源 | 1 | 1 |
| 接口 | 5 | 5 |
| 已发布路由 | 5 | 5 |
| outcome=passed 的 test_run | （不导入） | 0 |

## 曾标记 passed 的接口（需重测）

- 按员工编号查询 (f4429a25-d22e-43c9-a482-8ea13cb0f157)
- 新增员工 (480b62e7-05f4-43a0-bca0-44b5b7a6e720)
- 修改员工 (f3e5eb9d-fdc7-4a5a-8fce-5fcead556716)
- 删除员工 (dfb099f9-8db8-4c3d-a097-e477fde5d9f3)
- 按状态查询员工 (e6ccedac-4643-42d9-9ae8-a976d5b14301)

## 备注

- 已发布路由保留（需重测）：按员工编号查询
- 已发布路由保留（需重测）：新增员工
- 已发布路由保留（需重测）：修改员工
- 已发布路由保留（需重测）：删除员工
- 已发布路由保留（需重测）：按状态查询员工
- 旧 testStatus=passed 共 5 条未导入为 verified；请按修订重测。
