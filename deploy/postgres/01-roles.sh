#!/usr/bin/env bash
# PostgreSQL roles for the Compose deployment (Phase 11). Run once by the postgres image's entrypoint, when the data
# volume is initialised (/docker-entrypoint-initdb.d); later starts skip it. Changing a password afterwards therefore
# needs ALTER ROLE (or a new volume), not just a new secret file.
#
#   apigw_admin    admin-service: owns the public schema, runs the Flyway migrations, owns every table
#   apigw_gateway  gateway-service: CONNECT and USAGE only here; its table privileges are granted by grants.sql
#                  (the db-grants job) after admin-service has migrated the schema
#
# Neither role is a superuser or may create databases or roles. The passwords are read by psql itself from the
# secret files (psql's backquote expansion), so they never appear in a command line, an environment variable or the
# output. log_min_error_statement is raised for this session so a failing statement is not logged with its text.
set -euo pipefail

for secret in ADMIN_DB_PASSWORD GATEWAY_DB_PASSWORD; do
    if [[ ! -f /run/secrets/$secret || ! -s /run/secrets/$secret ]]; then
        echo "01-roles.sh: /run/secrets/$secret is missing or empty" >&2
        exit 1
    fi
done

psql -X -q -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
SET log_min_error_statement = panic;
SET log_statement = 'none';
\set admin_password `cat /run/secrets/ADMIN_DB_PASSWORD`
\set gateway_password `cat /run/secrets/GATEWAY_DB_PASSWORD`
CREATE ROLE apigw_admin LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS
    PASSWORD :'admin_password';
CREATE ROLE apigw_gateway LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS
    PASSWORD :'gateway_password';
\unset admin_password
\unset gateway_password

-- Only the two application roles may connect; nobody else may create temporary tables.
REVOKE ALL ON DATABASE :"DBNAME" FROM PUBLIC;
GRANT CONNECT ON DATABASE :"DBNAME" TO apigw_admin, apigw_gateway;

-- admin-service owns the schema (Flyway creates the tables in it); the gateway may only look up objects in it.
ALTER SCHEMA public OWNER TO apigw_admin;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO apigw_gateway;

ALTER ROLE apigw_admin SET search_path = public;
ALTER ROLE apigw_gateway SET search_path = public;
SQL

echo "01-roles.sh: roles apigw_admin and apigw_gateway created"
