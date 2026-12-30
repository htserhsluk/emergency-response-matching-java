CREATE TABLE IF NOT EXISTS requests(
 id text PRIMARY KEY, body jsonb NOT NULL, intent jsonb, checked_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS request_scan ON requests(checked_at,id) WHERE body->>'status' IN ('PENDING','ASSIGNING','UNMATCHED');
CREATE TABLE IF NOT EXISTS resources(id text PRIMARY KEY,body jsonb NOT NULL);
CREATE INDEX IF NOT EXISTS supply ON resources((body->>'type'),(body->>'status'));
CREATE TABLE IF NOT EXISTS notifications(id text PRIMARY KEY,body jsonb NOT NULL);
CREATE INDEX IF NOT EXISTS inbox ON notifications((body->>'requestId'),id);
CREATE TABLE IF NOT EXISTS operations(scope text PRIMARY KEY,payload text NOT NULL,response jsonb NOT NULL);
CREATE TABLE IF NOT EXISTS outbox(request_id text, generation bigint, revision bigint DEFAULT 1, queued_at timestamptz DEFAULT now(), PRIMARY KEY(request_id,generation));
