# Copyright (c) Microsoft Corporation.
# SPDX-License-Identifier: MIT

"""Per-scenario event loops, Beanie initialization, and disposable databases."""

import asyncio
import os
import uuid
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any

from beanie import BsonBinary, DecimalAnnotation, Document, init_beanie
from bson.codec_options import CodecOptions
from pydantic import BaseModel, Field
from pymongo import ASCENDING, DESCENDING, AsyncMongoClient, IndexModel, monitoring
from pymongo.asynchronous.database import AsyncDatabase


class Nested(BaseModel):
    label: str
    value: int


class Item(Document):
    sku: str | None = None
    name: str
    price: float | None = Field(default=None, ge=0)
    tags: list[str] = Field(default_factory=list)
    active: bool = True
    big: int | None = None
    decimal: DecimalAnnotation | None = None
    date: datetime | None = None
    binary: BsonBinary | None = None
    nested: Nested | None = None

    class Settings:
        name = "items"
        keep_nulls = False
        validate_on_save = True
        indexes = [
            IndexModel([("sku", ASCENDING)], name="sku_unique", unique=True),
            IndexModel([("name", ASCENDING), ("price", DESCENDING)], name="name_price"),
        ]


class SkuPrice(BaseModel):
    sku: str
    price: float


class PriceOnly(BaseModel):
    price: float


class CommandNames(monitoring.CommandListener):
    def __init__(self) -> None:
        self.names: list[str] = []

    def started(self, event: monitoring.CommandStartedEvent) -> None:
        self.names.append(event.command_name)

    def succeeded(self, event: monitoring.CommandSucceededEvent) -> None:
        pass

    def failed(self, event: monitoring.CommandFailedEvent) -> None:
        pass


@dataclass
class Fixture:
    client: AsyncMongoClient[dict[str, Any]]
    database: AsyncDatabase[dict[str, Any]]
    commands: list[str]

    async def create_indexes(self) -> None:
        """Apply the model's declared indexes, which ordinary scenarios skip."""
        await init_beanie(database=self.database, document_models=[Item])


Scenario = Callable[[Fixture], Awaitable[None]]


async def execute(body: Scenario) -> None:
    # AsyncMongoClient is bound to the event loop that first uses it, so every
    # scenario creates, uses, and closes its client inside one asyncio.run call.
    commands = CommandNames()
    client: AsyncMongoClient[dict[str, Any]] = AsyncMongoClient(
        "db",
        10260,
        username=os.environ["USERNAME"],
        password=os.environ["PASSWORD"],
        authSource="admin",
        directConnection=True,
        tls=True,
        tlsAllowInvalidCertificates=True,
        serverSelectionTimeoutMS=15000,
        connectTimeoutMS=10000,
        socketTimeoutMS=15000,
        event_listeners=[commands],
        appname="documentdb-beanie-compatibility",
    )
    database = client.get_database(
        f"compat_{uuid.uuid4().hex}",
        codec_options=CodecOptions(tz_aware=True, tzinfo=timezone.utc),
    )
    try:
        await init_beanie(database=database, document_models=[Item], skip_indexes=True)
        await body(Fixture(client, database, commands.names))
    finally:
        try:
            await client.drop_database(database.name)
        finally:
            await client.close()


def scenario(body: Scenario) -> Callable[[], None]:
    """Expose an async scenario as a synchronous pytest function with the same name."""

    def test() -> None:
        asyncio.run(execute(body))

    test.__name__ = test.__qualname__ = body.__name__
    test.__doc__ = body.__doc__
    test.__module__ = body.__module__
    return test
