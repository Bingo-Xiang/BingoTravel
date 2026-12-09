"""Manage a versioned venue knowledge collection."""

import argparse
from datetime import date
import json
from pathlib import Path

from pydantic import TypeAdapter

from ..config import get_settings
from .embeddings import LocalEmbeddings
from .models import KnowledgeSource
from .store import KnowledgeStore


def load_collection(manifest: Path):
    root = manifest.resolve().parent
    sources = TypeAdapter(list[KnowledgeSource]).validate_json(manifest.read_bytes())
    if len({source.id for source in sources}) != len(sources):
        raise ValueError("duplicate source IDs in manifest")
    result = []
    for source in sources:
        path = (root / source.file).resolve()
        if not path.is_relative_to(root) or path.suffix.lower() not in {".md", ".txt"}:
            raise ValueError(f"{source.id}: expected a Markdown or text document inside the collection")
        result.append((source, path.read_text(encoding="utf-8")))
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("init")
    importer = commands.add_parser("import")
    importer.add_argument("manifest", type=Path)
    commands.add_parser("list")
    history = commands.add_parser("history")
    history.add_argument("source_id")
    search = commands.add_parser("search")
    search.add_argument("city")
    search.add_argument("venue_id")
    search.add_argument("date", type=date.fromisoformat)
    search.add_argument("query")
    archive = commands.add_parser("archive")
    archive.add_argument("source_id")
    args = parser.parse_args()
    settings = get_settings()
    if not settings.rag_database_url:
        parser.error("set RAG_DATABASE_URL")
    store = KnowledgeStore(settings.rag_database_url, LocalEmbeddings(settings.rag_cache_dir))
    if args.command == "init":
        store.init()
        print("Knowledge schema initialized")
    elif args.command == "import":
        sources = load_collection(args.manifest)
        store.init()
        print(f"{store.import_sources(sources)} of {len(sources)} active sources updated")
    elif args.command == "list":
        print(json.dumps(store.list_sources(), default=str, ensure_ascii=False, indent=2))
    elif args.command == "history":
        print(json.dumps(store.history(args.source_id), default=str, ensure_ascii=False, indent=2))
    elif args.command == "search":
        vector = store.embeddings.query(args.query)
        with store.connect() as conn:
            hits = store.search(conn, args.city, args.venue_id, args.date, args.date, vector, args.query)
        print(json.dumps([hit.model_dump(mode="json") for hit in hits], ensure_ascii=False, indent=2))
    elif args.command == "archive":
        print("Source archived" if store.archive(args.source_id) else "Source already absent")


if __name__ == "__main__":
    main()
