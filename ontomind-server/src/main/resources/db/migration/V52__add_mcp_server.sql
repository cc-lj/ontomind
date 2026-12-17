CREATE TABLE tm_mcp_server (
    id           VARCHAR(36)  PRIMARY KEY,
    name         VARCHAR(100) NOT NULL,
    type         VARCHAR(16)  NOT NULL,
    url          TEXT         NOT NULL,
    headers_json TEXT,
    description  TEXT,
    enabled      BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by   VARCHAR(50),
    created_at   TIMESTAMP,
    updated_at   TIMESTAMP,
    CONSTRAINT uk_mcp_server_name UNIQUE (name)
);
