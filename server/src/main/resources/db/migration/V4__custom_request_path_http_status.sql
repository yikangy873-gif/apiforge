-- Custom request path and success HTTP status. Existing rows stay prefixed / 200.
ALTER TABLE ly_endpoint_revision
    ADD COLUMN IF NOT EXISTS path_mode varchar(16) NOT NULL DEFAULT 'prefixed';

ALTER TABLE ly_endpoint_revision
    ADD COLUMN IF NOT EXISTS success_http_status integer NOT NULL DEFAULT 200;

ALTER TABLE ly_endpoint_revision
    DROP CONSTRAINT IF EXISTS ck_ly_ep_success_http_status;

ALTER TABLE ly_endpoint_revision
    ADD CONSTRAINT ck_ly_ep_success_http_status
    CHECK (success_http_status BETWEEN 200 AND 299 AND success_http_status NOT IN (204, 205));

ALTER TABLE ly_active_route
    ADD COLUMN IF NOT EXISTS request_path varchar(512);

UPDATE ly_active_route
   SET request_path = '/api/open/' || app_code || path_normalized
 WHERE request_path IS NULL;

ALTER TABLE ly_active_route
    ALTER COLUMN request_path SET NOT NULL;

ALTER TABLE ly_active_route
    DROP CONSTRAINT IF EXISTS uq_ly_active_route;

ALTER TABLE ly_active_route
    DROP CONSTRAINT IF EXISTS uq_ly_active_route_method_request_path;

ALTER TABLE ly_active_route
    ADD CONSTRAINT uq_ly_active_route_method_request_path UNIQUE (method, request_path);
