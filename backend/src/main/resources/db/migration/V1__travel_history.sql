CREATE TABLE trip_plan (
    id varchar(36) PRIMARY KEY,
    owner_key varchar(64) NOT NULL,
    city varchar(120) NOT NULL,
    start_date date NOT NULL,
    end_date date NOT NULL,
    version integer NOT NULL DEFAULT 1 CHECK (version > 0),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CHECK (end_date BETWEEN start_date AND start_date + 29)
);
CREATE INDEX trip_owner_recent ON trip_plan (owner_key, updated_at DESC, id DESC);

CREATE TABLE trip_revision (
    trip_id varchar(36) NOT NULL REFERENCES trip_plan(id) ON DELETE CASCADE,
    version integer NOT NULL CHECK (version > 0),
    plan jsonb NOT NULL CHECK (jsonb_typeof(plan) = 'object'),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (trip_id, version)
);

CREATE TABLE agent_memory (
    owner_key varchar(64) PRIMARY KEY,
    revision varchar(36) NOT NULL,
    preferences jsonb NOT NULL CHECK (jsonb_typeof(preferences) = 'object'),
    updated_at timestamptz NOT NULL DEFAULT now()
);
