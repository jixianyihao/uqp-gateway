-- V6: track Helm/GitOps delivery after platform approval of physical isolation or container scaling requests.

DO $$
DECLARE
  c_name TEXT;
BEGIN
  SELECT conname INTO c_name
  FROM pg_constraint
  WHERE conrelid = 'uqp_approval_request'::regclass
    AND contype = 'c'
    AND pg_get_constraintdef(oid) LIKE '%PENDING%APPROVED%REJECTED%CANCELED%';
  IF c_name IS NOT NULL THEN
    EXECUTE format('ALTER TABLE uqp_approval_request DROP CONSTRAINT %I', c_name);
  END IF;
END $$;

ALTER TABLE uqp_approval_request
  DROP CONSTRAINT IF EXISTS uqp_approval_request_status_check;

ALTER TABLE uqp_approval_request
  ADD CONSTRAINT uqp_approval_request_status_check
    CHECK (status IN ('PENDING', 'DELIVERY_PENDING', 'APPROVED', 'REJECTED', 'CANCELED'));

ALTER TABLE uqp_approval_request
  ADD COLUMN IF NOT EXISTS delivery_ref VARCHAR(255) NULL,
  ADD COLUMN IF NOT EXISTS delivered_by VARCHAR(128) NULL,
  ADD COLUMN IF NOT EXISTS delivered_at TIMESTAMP(3) NULL;
