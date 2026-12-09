CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE IF NOT EXISTS travel_knowledge_source (
    source_id text PRIMARY KEY,
    active_revision text NOT NULL,
    archived boolean NOT NULL DEFAULT false
);

CREATE TABLE IF NOT EXISTS travel_knowledge_revision (
    source_id text NOT NULL,
    revision text NOT NULL,
    city text NOT NULL,
    venue_id text NOT NULL,
    names text[] NOT NULL,
    poi_ids text[] NOT NULL,
    valid_from date NOT NULL,
    valid_until date NOT NULL,
    metadata jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (source_id, revision),
    CHECK (valid_from <= valid_until)
);

CREATE INDEX IF NOT EXISTS travel_knowledge_city_venue
    ON travel_knowledge_revision (city, venue_id);

CREATE TABLE IF NOT EXISTS travel_knowledge_chunk (
    source_id text NOT NULL,
    revision text NOT NULL,
    ordinal integer NOT NULL,
    body text NOT NULL,
    lexemes tsvector NOT NULL,
    embedding vector(512) NOT NULL,
    PRIMARY KEY (source_id, revision, ordinal),
    FOREIGN KEY (source_id, revision)
        REFERENCES travel_knowledge_revision (source_id, revision)
);

CREATE INDEX IF NOT EXISTS travel_knowledge_lexemes
    ON travel_knowledge_chunk USING gin (lexemes);
