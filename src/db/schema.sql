CREATE TABLE IF NOT EXISTS users (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  role text NOT NULL CHECK (role IN ('customer','restaurant','rider','admin')),
  name text NOT NULL,
  lat double precision,
  lng double precision,
  created_at timestamptz NOT NULL DEFAULT now()
);

-- rider-specific state. `load` = orders currently assigned and not finished.
CREATE TABLE IF NOT EXISTS riders (
  id uuid PRIMARY KEY REFERENCES users(id),
  capacity int NOT NULL DEFAULT 2 CHECK (capacity > 0),
  load int NOT NULL DEFAULT 0,
  online boolean NOT NULL DEFAULT false,
  cooldown_until timestamptz,
  CONSTRAINT load_within_capacity CHECK (load >= 0 AND load <= capacity)
);

-- avg kitchen time feeds ETA (updated as orders go ACCEPTED -> READY)
CREATE TABLE IF NOT EXISTS restaurants (
  id uuid PRIMARY KEY REFERENCES users(id),
  avg_prep_seconds int NOT NULL DEFAULT 600
);

CREATE TABLE IF NOT EXISTS orders (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  customer_id uuid NOT NULL REFERENCES users(id),
  restaurant_id uuid NOT NULL REFERENCES users(id),
  rider_id uuid REFERENCES riders(id),
  status text NOT NULL DEFAULT 'PLACED'
    CHECK (status IN ('PLACED','ACCEPTED','READY','PICKED_UP','DELIVERED','CANCELLED')),
  payment_status text NOT NULL DEFAULT 'PENDING' CHECK (payment_status IN ('PENDING','PAID')),
  items jsonb NOT NULL,
  total numeric(10,2) NOT NULL,
  drop_lat double precision NOT NULL,
  drop_lng double precision NOT NULL,
  delay_reason text,
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS orders_rider_active ON orders (rider_id) WHERE status IN ('READY','PICKED_UP');

CREATE TABLE IF NOT EXISTS order_events (
  id bigserial PRIMARY KEY,
  order_id uuid NOT NULL REFERENCES orders(id),
  type text NOT NULL,
  from_status text,
  to_status text,
  meta jsonb,
  at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS order_events_order ON order_events (order_id, at);

CREATE TABLE IF NOT EXISTS offers (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  order_id uuid NOT NULL REFERENCES orders(id),
  rider_id uuid NOT NULL REFERENCES riders(id),
  status text NOT NULL DEFAULT 'OFFERED'
    CHECK (status IN ('OFFERED','ACCEPTED','EXPIRED','DECLINED','CANCELLED')),
  expires_at timestamptz NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now()
);
-- the first line of defence against double assignment: one live offer per order
CREATE UNIQUE INDEX IF NOT EXISTS one_live_offer_per_order ON offers (order_id) WHERE status = 'OFFERED';
CREATE INDEX IF NOT EXISTS offers_rider ON offers (rider_id, status);
CREATE INDEX IF NOT EXISTS offers_expiry ON offers (expires_at) WHERE status = 'OFFERED';

CREATE TABLE IF NOT EXISTS idempotency_keys (
  user_id uuid NOT NULL,
  key text NOT NULL,
  request_hash text NOT NULL,
  response_status int,
  response_body jsonb,
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (user_id, key)
);

CREATE TABLE IF NOT EXISTS payment_events (
  id text PRIMARY KEY,           -- provider event id; unique => replays are no-ops
  order_id uuid NOT NULL,
  amount numeric(10,2) NOT NULL,
  received_at timestamptz NOT NULL DEFAULT now()
);
