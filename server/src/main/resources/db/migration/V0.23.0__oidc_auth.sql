-- 认证方式独立开关与 OIDC 配置
ALTER TABLE system_config
    ADD COLUMN password_login_enabled BOOLEAN NOT NULL DEFAULT TRUE;

ALTER TABLE system_config
    ADD COLUMN passkey_login_enabled BOOLEAN NOT NULL DEFAULT TRUE;

ALTER TABLE system_config
    ADD COLUMN oidc_login_enabled BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE system_config
    ADD COLUMN oidc_config TEXT NOT NULL DEFAULT '{"displayName":"OIDC","issuerUrl":"","clientId":"","clientSecret":"","scopes":"openid profile email","redirectUri":""}';

-- 已绑定的 OIDC 身份表（单用户系统允许绑定多个 OIDC 身份）
CREATE TABLE oidc_binding
(
    id           INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    issuer       TEXT    NOT NULL,
    subject      TEXT    NOT NULL,
    name         TEXT    NOT NULL,
    email        TEXT,
    username     TEXT,
    created_at   INTEGER NOT NULL,
    last_used_at INTEGER
);

CREATE UNIQUE INDEX idx_oidc_binding_issuer_subject
    ON oidc_binding (issuer, subject);

-- OIDC 授权临时状态表（PKCE + state + nonce + 绑定会话校验）
CREATE TABLE oidc_state
(
    id                 TEXT    NOT NULL PRIMARY KEY,
    flow               TEXT    NOT NULL,
    nonce              TEXT    NOT NULL,
    code_verifier      TEXT    NOT NULL,
    redirect_uri       TEXT    NOT NULL,
    binding_name       TEXT,
    session_token_hash TEXT,
    created_at         INTEGER NOT NULL,
    expires_at         INTEGER NOT NULL
);

CREATE INDEX idx_oidc_state_expires_at
    ON oidc_state (expires_at);
