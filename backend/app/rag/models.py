"""Validated knowledge manifests and retrieval types."""

from datetime import date
import re
from typing import Literal
import unicodedata

from pydantic import BaseModel, Field, HttpUrl, model_validator


def normalized(value: str) -> str:
    return "".join(char for char in unicodedata.normalize("NFKC", value).casefold() if char.isalnum())


def city_key(value: str) -> str:
    return normalized(value).removesuffix("市")


def search_terms(value: str) -> str:
    groups = re.findall(r"[\u3400-\u9fff]+|[a-z0-9]+", value.casefold())
    terms = []
    for group in groups:
        if re.match(r"[\u3400-\u9fff]", group):
            terms.extend(group)
            terms.extend(group[index:index + 2] for index in range(len(group) - 1))
        else:
            terms.append(group)
    return " ".join(dict.fromkeys(terms))


class VenueRule(BaseModel):
    effect: Literal["closed", "open", "reservation", "advisory"]
    note: str = Field(min_length=1, max_length=250)
    weekdays: list[int] = Field(default_factory=list)
    exceptions: list[date] = Field(default_factory=list)

    @model_validator(mode="after")
    def validate_weekdays(self):
        if any(not 0 <= weekday <= 6 for weekday in self.weekdays):
            raise ValueError("weekdays must use Monday=0 through Sunday=6")
        return self

    def applies(self, day: date) -> bool:
        return day not in self.exceptions and (not self.weekdays or day.weekday() in self.weekdays)


class KnowledgeSource(BaseModel):
    id: str = Field(pattern=r"^[a-z0-9][a-z0-9_-]{0,79}$")
    city: str = Field(min_length=1)
    venue_id: str = Field(pattern=r"^[a-z0-9][a-z0-9_-]{0,79}$")
    venue_name: str = Field(min_length=1)
    aliases: list[str] = Field(default_factory=list)
    poi_ids: list[str] = Field(default_factory=list)
    title: str = Field(min_length=1)
    url: HttpUrl
    reviewed_on: date
    valid_from: date
    valid_until: date
    priority: int = Field(default=0, ge=0, le=1000)
    file: str
    rules: list[VenueRule] = Field(default_factory=list)

    @model_validator(mode="after")
    def validate_source(self):
        if self.valid_from > self.valid_until:
            raise ValueError("source validity range is reversed")
        if self.url.username or self.url.password:
            raise ValueError("source URL must not contain credentials")
        if not self.city.strip() or not self.venue_name.strip():
            raise ValueError("source city and venue name are required")
        return self

    @property
    def names(self) -> list[str]:
        return sorted({name for value in [self.venue_name, *self.aliases]
                       if (name := normalized(value))})


class SearchHit(BaseModel):
    source: KnowledgeSource
    revision: str
    chunk: int
    text: str
