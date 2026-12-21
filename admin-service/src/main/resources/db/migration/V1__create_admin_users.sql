-- V1: administrators of the control plane.
-- Constraint naming convention (used by the application to translate violations into meaningful errors):
--   pk_<table>, uk_<table>_<columns>, fk_<table>_<target>, ck_<table>_<rule>, ix_<table>_<columns>

CREATE TABLE admin_users
(
    id                    UUID         NOT NULL DEFAULT gen_random_uuid(),
    username              VARCHAR(50)  NOT NULL,
    password_hash         VARCHAR(100) NOT NULL,
    role                  VARCHAR(20)  NOT NULL,
    enabled               BOOLEAN      NOT NULL DEFAULT TRUE,
    failed_login_attempts INTEGER      NOT NULL DEFAULT 0,
    locked_until          TIMESTAMPTZ,
    last_login_at         TIMESTAMPTZ,
    created_at            TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at            TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_admin_users PRIMARY KEY (id),
    -- Usernames are stored in lower case (enforced below), so this unique constraint is case-insensitive.
    CONSTRAINT uk_admin_users_username UNIQUE (username),
    CONSTRAINT ck_admin_users_username_format CHECK (username ~ '^[a-z0-9._-]{3,50}$'),
    CONSTRAINT ck_admin_users_password_hash_not_blank CHECK (btrim(password_hash) <> ''),
    CONSTRAINT ck_admin_users_role CHECK (role IN ('ADMIN', 'VIEWER')),
    CONSTRAINT ck_admin_users_failed_login_attempts CHECK (failed_login_attempts >= 0)
);

COMMENT ON TABLE admin_users IS 'Administrators who manage the gateway through admin-service.';
COMMENT ON COLUMN admin_users.password_hash IS 'BCrypt hash; plaintext passwords are never stored.';
COMMENT ON COLUMN admin_users.locked_until IS 'Login lockout end time after repeated failed attempts.';
