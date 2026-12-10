CREATE TABLE IF NOT EXISTS users (
  id BIGSERIAL PRIMARY KEY,
  email TEXT NOT NULL UNIQUE,
  stripe_customer_id TEXT
);

CREATE TABLE IF NOT EXISTS idempotency_keys (
  id BIGSERIAL PRIMARY KEY,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  idempotency_key TEXT NOT NULL CHECK (char_length(idempotency_key) <= 100),
  last_run_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  locked_at TIMESTAMPTZ,
  request_method TEXT NOT NULL,
  request_params JSONB NOT NULL,
  request_path TEXT NOT NULL,
  response_code INT,
  response_body JSONB,
  recovery_point TEXT NOT NULL,
  user_id BIGINT NOT NULL REFERENCES users(id)
);
CREATE UNIQUE INDEX IF NOT EXISTS idempotency_keys_user_key
  ON idempotency_keys (user_id, idempotency_key);

CREATE TABLE IF NOT EXISTS rides (
  id BIGSERIAL PRIMARY KEY,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  idempotency_key_id BIGINT REFERENCES idempotency_keys(id) ON DELETE SET NULL,
  origin_lat NUMERIC(9,6) NOT NULL,
  origin_lon NUMERIC(9,6) NOT NULL,
  target_lat NUMERIC(9,6) NOT NULL,
  target_lon NUMERIC(9,6) NOT NULL,
  stripe_charge_id TEXT UNIQUE,
  user_id BIGINT NOT NULL REFERENCES users(id),
  UNIQUE (user_id, idempotency_key_id)
);

CREATE TABLE IF NOT EXISTS audit_records (
  id BIGSERIAL PRIMARY KEY,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  action TEXT NOT NULL,
  data JSONB NOT NULL,
  origin_ip INET NOT NULL,
  resource_id BIGINT NOT NULL,
  resource_type TEXT NOT NULL,
  user_id BIGINT NOT NULL REFERENCES users(id)
);

CREATE TABLE IF NOT EXISTS staged_jobs (
  id BIGSERIAL PRIMARY KEY,
  job_name TEXT NOT NULL,
  job_args JSONB NOT NULL
);

INSERT INTO users (email, stripe_customer_id)
VALUES ('test@example.com', 'cus_fake_1')
ON CONFLICT (email) DO NOTHING;
