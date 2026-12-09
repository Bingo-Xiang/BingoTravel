"""Local CPU embeddings for Chinese venue documents."""

from functools import cached_property
import math
from pathlib import Path

MODEL_NAME = "BAAI/bge-small-zh-v1.5"
DIMENSIONS = 512


def vector_literal(vector) -> str:
    values = [float(value) for value in vector]
    if len(values) != DIMENSIONS or any(not math.isfinite(value) for value in values):
        raise ValueError(f"embedding must contain {DIMENSIONS} finite values")
    return "[" + ",".join(format(value, ".9g") for value in values) + "]"


class LocalEmbeddings:
    def __init__(self, cache_dir: Path):
        self.cache_dir = cache_dir

    @cached_property
    def model(self):
        from fastembed import TextEmbedding

        return TextEmbedding(model_name=MODEL_NAME, cache_dir=str(self.cache_dir), threads=2)

    def documents(self, texts: list[str]) -> list[str]:
        return [vector_literal(value) for value in self.model.passage_embed(texts)]

    def query(self, text: str) -> str:
        return vector_literal(next(self.model.query_embed(text)))
