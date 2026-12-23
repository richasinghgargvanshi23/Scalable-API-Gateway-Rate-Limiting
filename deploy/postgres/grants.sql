-- Table privileges of the gateway role (Phase 11), applied by the one-shot db-grants Compose service as apigw_admin
-- (the owner of every table) after admin-service is healthy, i.e. after Flyway has migrated the schema. Runs on every
-- "docker compose up" and is idempotent: everything is first revoked, then exactly this is granted, in one
-- transaction, so a running gateway never sees a partial state.
--
-- gateway-service runs only these statements (see its *Repository classes):
--   SELECT ... FROM backend_services
--   SELECT ... FROM rate_limit_configs
--   SELECT ... FROM api_keys JOIN clients
--   SELECT ... FROM client_service_access [JOIN backend_services]
--   INSERT INTO request_logs (...) VALUES (...) ON CONFLICT (log_id) DO NOTHING
-- ON CONFLICT (log_id) needs SELECT on the conflict column, so only that column is readable in request_logs. The
-- identity column needs no sequence privilege. No UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER or any other table
-- (admin_users, flyway_schema_history) is granted. A future migration that the gateway must read needs a line here.
\set ON_ERROR_STOP on
SET lock_timeout = '10s';

BEGIN;
REVOKE ALL ON ALL TABLES IN SCHEMA public FROM apigw_gateway;
REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM apigw_gateway;
GRANT USAGE ON SCHEMA public TO apigw_gateway;
GRANT SELECT ON TABLE backend_services, clients, api_keys, client_service_access, rate_limit_configs TO apigw_gateway;
GRANT INSERT ON TABLE request_logs TO apigw_gateway;
GRANT SELECT (log_id) ON TABLE request_logs TO apigw_gateway;
COMMIT;

\echo 'grants.sql: gateway privileges applied'
