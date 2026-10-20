-- A single coalesced outbox entry means "rebuild all published route configuration".
-- It commits with the catalog mutation under the existing catalog advisory writer lock.
-- No business query or result is stored here. An orphan Redis fence also requires reconciliation,
-- even when this row is absent because the catalog transaction rolled back or acknowledgement committed.
CREATE TABLE ly_route_cache_sync (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    mutation_token uuid NOT NULL,
    requested_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

COMMENT ON TABLE ly_route_cache_sync IS '已发布接口缓存的合并同步意图：全表最多一行，表示需要按元库重建全部已发布路由配置。不保存业务查询或调用结果。该行因目录事务回滚而不存在，或在恢复确认后被删除时，缓存侧残留的同步围栏仍须由恢复流程核对。';
COMMENT ON COLUMN ly_route_cache_sync.singleton IS '单行主键，取值恒为 true。再次登记同步意图时按该键覆盖同一行，不追加记录。';
COMMENT ON COLUMN ly_route_cache_sync.mutation_token IS '本次同步意图的 UUID。目录写入提交前由恢复协调器写入；冲突更新时替换为新的 UUID。不是业务数据。';
COMMENT ON COLUMN ly_route_cache_sync.requested_at IS '该意图最近写入时间（带时区）。插入时默认 clock_timestamp()，主键冲突更新时同样刷新为 clock_timestamp()。';
