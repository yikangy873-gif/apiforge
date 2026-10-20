-- A single coalesced outbox entry means "rebuild all published route configuration".
-- It commits with the catalog mutation under the existing catalog advisory writer lock.
-- No business query or result is stored here. An orphan Redis fence also requires reconciliation,
-- even when this row is absent because the catalog transaction rolled back or acknowledgement committed.
CREATE TABLE ly_route_cache_sync (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    mutation_token uuid NOT NULL,
    requested_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
