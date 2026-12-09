"""Opt-in request traces. Raw responses, credentials and prompts stay out of events."""

from contextlib import contextmanager
from contextvars import ContextVar
from dataclasses import asdict, dataclass, field
from functools import wraps
from inspect import iscoroutinefunction
from time import perf_counter


@dataclass
class Event:
    kind: str
    name: str
    start_ms: float
    attributes: dict = field(default_factory=dict)
    duration_ms: float = 0
    status: str = "ok"

    @property
    def end_ms(self):
        return self.start_ms + self.duration_ms


class TripTrace:
    def __init__(self):
        self.started = perf_counter()
        self.events: list[Event] = []

    def rows(self):
        return [asdict(event) for event in self.events]

    def server_timing(self):
        return ", ".join(
            f"{event.name};dur={event.duration_ms:.2f}" for event in self.events if event.kind == "node"
        )


_current: ContextVar[TripTrace | None] = ContextVar("trip_trace", default=None)


@contextmanager
def capture_trace():
    trace = TripTrace()
    token = _current.set(trace)
    try:
        yield trace
    finally:
        _current.reset(token)


@contextmanager
def span(kind, name, attributes=None):
    trace = _current.get()
    if trace is None:
        yield None
        return
    start = perf_counter()
    event = Event(kind, name, (start - trace.started) * 1000, attributes or {})
    trace.events.append(event)
    try:
        yield event
    except BaseException as error:
        event.status = type(error).__name__
        raise
    finally:
        event.duration_ms = (perf_counter() - start) * 1000


def traced_node(name, node, attributes=None):
    if iscoroutinefunction(node):
        @wraps(node)
        async def invoke(state):
            with span("node", name, attributes(state) if attributes else None):
                return await node(state)
        return invoke

    @wraps(node)
    def invoke_sync(state):
        with span("node", name, attributes(state) if attributes else None):
            return node(state)
    return invoke_sync
