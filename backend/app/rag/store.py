"""Atomic, revisioned ingestion and hybrid retrieval in PostgreSQL."""

import hashlib
from pathlib import Path
import re

import psycopg
from psycopg.rows import dict_row
from psycopg.types.json import Jsonb

from .embeddings import MODEL_NAME
from .models import KnowledgeSource, SearchHit, city_key, search_terms


ACTIVE = """
FROM travel_knowledge_source s
JOIN travel_knowledge_revision r
    ON r.source_id = s.source_id AND r.revision = s.active_revision
WHERE NOT s.archived
"""


def split_document(text: str, size=480, overlap=60) -> list[str]:
    """Keep Markdown paragraphs together and bound long sections."""
    chunks, buffer = [], ""
    for paragraph in re.split(r"\n\s*\n", text.strip()):
        if not paragraph.strip():
            continue
        if buffer and len(buffer) + len(paragraph) + 2 > size:
            chunks.append(buffer)
            buffer = ""
        step = size - overlap
        while len(paragraph) > size:
            chunks.append(paragraph[:size])
            paragraph = paragraph[step:]
        buffer = f"{buffer}\n\n{paragraph}".strip()
    if buffer:
        chunks.append(buffer)
    return chunks


class KnowledgeStore:
    def __init__(self, dsn, embeddings):
        self.dsn = dsn
        self.embeddings = embeddings

    def connect(self):
        return psycopg.connect(
            self.dsn, row_factory=dict_row, connect_timeout=4, application_name="binggo-travel-rag",
            options="-c statement_timeout=8000", prepare_threshold=None,
        )

    def init(self):
        with self.connect() as conn:
            conn.execute(Path(__file__).with_name("schema.sql").read_text(encoding="utf-8"))

    def import_sources(self, manifests):
        """Append immutable revisions and switch their active pointers in one transaction."""
        updated = 0
        with self.connect() as conn:
            conn.execute("SELECT pg_advisory_xact_lock(315630765)")
            for source, body in manifests:
                digest_input = f"{MODEL_NAME}:paragraph-v1\n{source.model_dump_json()}\n{body}"
                digest = hashlib.sha256(digest_input.encode()).hexdigest()
                current = conn.execute(
                    "SELECT active_revision, archived FROM travel_knowledge_source WHERE source_id = %s",
                    (source.id,),
                ).fetchone()
                if current and current["active_revision"] == digest and not current["archived"]:
                    continue
                inserted = conn.execute("""
                    INSERT INTO travel_knowledge_revision
                        (source_id, revision, city, venue_id, names, poi_ids, valid_from, valid_until, metadata)
                    VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s)
                    ON CONFLICT DO NOTHING RETURNING revision
                    """, (source.id, digest, city_key(source.city), source.venue_id, source.names,
                          source.poi_ids, source.valid_from, source.valid_until,
                          Jsonb(source.model_dump(mode="json")))).fetchone()
                if inserted:
                    chunks = split_document(body)
                    if not chunks:
                        raise ValueError(f"{source.id} has an empty document")
                    vectors = self.embeddings.documents([f"{source.venue_name} {source.title}\n{chunk}" for chunk in chunks])
                    with conn.cursor() as cursor:
                        cursor.executemany("""
                            INSERT INTO travel_knowledge_chunk
                                (source_id, revision, ordinal, body, lexemes, embedding)
                            VALUES (%s, %s, %s, %s, to_tsvector('simple', %s), %s::vector)
                            """, [
                                (source.id, digest, index, chunk,
                                 search_terms(f"{source.venue_name} {source.title}\n{chunk}"), vec)
                                for index, (chunk, vec) in enumerate(zip(chunks, vectors, strict=True))
                            ])
                conn.execute("""
                    INSERT INTO travel_knowledge_source (source_id, active_revision) VALUES (%s, %s)
                    ON CONFLICT (source_id) DO UPDATE SET active_revision = excluded.active_revision, archived = false
                    """, (source.id, digest))
                updated += 1
        return updated

    def archive(self, source_id):
        with self.connect() as conn:
            conn.execute("SELECT pg_advisory_xact_lock(315630765)")
            result = conn.execute("UPDATE travel_knowledge_source SET archived = true WHERE source_id = %s "
                                  "AND NOT archived", (source_id,))
            return result.rowcount == 1

    def list_sources(self):
        with self.connect() as conn:
            return conn.execute("""
                SELECT r.source_id, r.revision, r.city, r.venue_id, r.valid_from, r.valid_until
                """ + ACTIVE + " ORDER BY r.city, r.venue_id, r.source_id").fetchall()

    def history(self, source_id):
        with self.connect() as conn:
            return conn.execute("""
                SELECT r.revision, r.created_at, r.valid_from, r.valid_until,
                    COALESCE(s.active_revision = r.revision AND NOT s.archived, false) AS active
                FROM travel_knowledge_revision r
                LEFT JOIN travel_knowledge_source s USING (source_id)
                WHERE r.source_id = %s ORDER BY r.created_at DESC, r.revision
                """, (source_id,)).fetchall()

    @staticmethod
    def active_for_city(conn, city, first_day, last_day, names, poi_ids):
        return conn.execute("""
            SELECT r.source_id, r.revision, r.venue_id, r.names, r.poi_ids, r.metadata
            """ + ACTIVE + """
            AND r.city = %s AND r.valid_until >= %s AND r.valid_from <= %s
            AND (r.names && %s::text[] OR r.poi_ids && %s::text[])
            """, (city_key(city), first_day, last_day, names, poi_ids)).fetchall()

    @staticmethod
    def search(conn, city, venue_id, first_day, last_day, vector, terms, limit=5):
        # Exact venue/date filtering runs before dense and lexical ranking.
        entries = conn.execute("""
            WITH filters AS (
                SELECT r.source_id, r.revision, r.metadata
            """ + ACTIVE + """
                AND r.city = %(city)s AND r.venue_id = %(venue)s
                AND r.valid_until >= %(from)s AND r.valid_from <= %(until)s
            ), eligible AS (
                SELECT c.source_id, c.revision, c.ordinal, c.body, f.metadata,
                       c.embedding <=> %(vector)s::vector AS distance,
                       ts_rank_cd(c.lexemes, to_tsquery('simple', %(terms)s)) AS lexical
                FROM filters f
                JOIN travel_knowledge_chunk c USING (source_id, revision)
            ), ranked AS (
                SELECT *,
                    row_number() OVER (ORDER BY distance, source_id, ordinal) AS dense_rank,
                    row_number() OVER (ORDER BY lexical DESC, source_id, ordinal) AS text_rank
                FROM eligible
            )
            SELECT source_id, revision, ordinal, body, metadata FROM ranked
            ORDER BY (1.0 / (60 + dense_rank)
                      + CASE WHEN lexical > 0 THEN 1.0 / (60 + text_rank) ELSE 0 END) DESC,
                     source_id, ordinal
            LIMIT %(limit)s
            """, {"city": city_key(city), "venue": venue_id, "from": first_day, "until": last_day,
                  "vector": vector, "terms": " | ".join(search_terms(terms).split()), "limit": limit}).fetchall()
        return [SearchHit(source=KnowledgeSource.model_validate(row["metadata"]),
                          revision=row["revision"], chunk=row["ordinal"], text=row["body"]) for row in entries]
