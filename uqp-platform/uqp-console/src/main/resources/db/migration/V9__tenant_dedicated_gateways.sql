-- Dedicated per-tenant gateway registry (analytic / serving).
-- When a row exists for (tenant, mode), the shared gateway rejects that tenant's requests and directs clients to endpoint_url.

CREATE TABLE IF NOT EXISTS uqp_tenant_gateway (
  tenant        VARCHAR(32)  NOT NULL REFERENCES uqp_tenant(id) ON DELETE CASCADE,
  mode          VARCHAR(16)  NOT NULL CHECK (mode IN ('analytic', 'serving')),
  gateway_name  VARCHAR(64)  NULL,
  endpoint_url  VARCHAR(255) NOT NULL,
  delivery_ref  VARCHAR(255) NULL,
  updated_by    VARCHAR(128) NOT NULL,
  updated_at    TIMESTAMP(3) NOT NULL DEFAULT (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC'),
  PRIMARY KEY (tenant, mode)
);
