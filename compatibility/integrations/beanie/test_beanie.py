# Copyright (c) Microsoft Corporation.
# SPDX-License-Identifier: MIT

"""Beanie document-model coverage, not a full engine feature specification."""

import os
from datetime import datetime, timezone
from decimal import Decimal

import pytest
from beanie import PydanticObjectId, UpdateResponse
from beanie.operators import GTE, LT, Eq, Push, Set
from beanie_profile import Fixture, Item, Nested, PriceOnly, SkuPrice, scenario
from bson import Binary, Decimal128, ObjectId
from pydantic import ValidationError
from pymongo.errors import DuplicateKeyError

pytestmark = [
    pytest.mark.integration,
    pytest.mark.skipif(
        os.environ.get("COMPATIBILITY_ACTIVE") != "1",
        reason="Run this version-pinned profile through compatibility.runner",
    ),
]


async def skus() -> list[str | None]:
    return [item.sku for item in await Item.find_all(sort="+sku").to_list()]


@scenario
async def test_authenticated_ping(fixture: Fixture) -> None:
    """The initialized model's client authenticates and receives an administrative reply."""
    client = Item.get_pymongo_collection().database.client
    assert (await client.admin.command("ping"))["ok"] == 1


@scenario
async def test_model_create(fixture: Fixture) -> None:
    """Document.insert casts input, applies defaults, assigns an ObjectId, and reads back."""
    created = Item.model_validate({"sku": "one", "name": "Item", "price": "3.5"})
    assert await created.insert() is created
    assert isinstance(created.id, PydanticObjectId)
    assert (created.price, created.active, created.tags) == (3.5, True, [])
    actual = await Item.get(created.id)
    assert isinstance(actual, Item)
    assert actual.model_dump() == created.model_dump()


@scenario
async def test_insert_many(fixture: Fixture) -> None:
    """Document.insert_many writes every model and a projected query reads them back."""
    result = await Item.insert_many(
        [Item(sku="one", name="First", price=3), Item(sku="two", name="Second", price=7)]
    )
    assert len(result.inserted_ids) == 2
    documents = await Item.find_all(sort="+sku").project(SkuPrice).to_list()
    assert documents == [SkuPrice(sku="one", price=3), SkuPrice(sku="two", price=7)]


@scenario
async def test_find_by_id(fixture: Fixture) -> None:
    """Document.get casts a string identifier and returns None for a missing document."""
    created = await Item(name="Item", price=3).insert()
    actual = await Item.get(str(created.id))
    assert isinstance(actual, Item)
    assert (actual.id, actual.name) == (created.id, "Item")
    assert await Item.get(PydanticObjectId()) is None


@scenario
async def test_find_filter_projection_sort_limit(fixture: Fixture) -> None:
    """A Beanie query combines an operator filter, projection model, sort, and limit."""
    await Item.insert_many(
        [Item(name="First", price=3), Item(name="Second", price=7), Item(name="Third", price=11)]
    )
    documents = (
        await Item.find(GTE(Item.price, 5)).sort("-price").limit(1).project(PriceOnly).to_list()
    )
    assert documents == [PriceOnly(price=11)]


@scenario
async def test_cursor_batches(fixture: Fixture) -> None:
    """Async iteration issues getMore and hydrates every document once across batches."""
    await Item.insert_many([Item(name="Item", price=price) for price in range(7)])
    fixture.commands.clear()
    prices = []
    async for document in Item.find_all(sort="+price", batch_size=2):
        assert isinstance(document, Item)
        prices.append(document.price)
    assert prices == [0, 1, 2, 3, 4, 5, 6]
    assert "find" in fixture.commands
    assert "getMore" in fixture.commands


@scenario
async def test_count_documents(fixture: Fixture) -> None:
    """Query counts respect their filter and handle an empty match."""
    await Item.insert_many([Item(name="First", price=3), Item(name="Second", price=7)])
    assert await Item.find_all().count() == 2
    assert await Item.find(GTE(Item.price, 5)).count() == 1
    assert await Item.find(Eq(Item.price, 99)).count() == 0


@scenario
async def test_document_save(fixture: Fixture) -> None:
    """Saving a modified loaded document persists the change without duplicating it."""
    document = await Item(name="Original", price=3).insert()
    document.name = "Updated"
    await document.save()
    actual = await Item.get(document.id)
    assert actual is not None
    assert (actual.name, actual.price) == ("Updated", 3)
    assert await Item.find_all().count() == 1


@scenario
async def test_update_one(fixture: Fixture) -> None:
    """A query-level Set update reports one match and change, and readback agrees."""
    await Item(sku="one", name="Item", price=3).insert()
    result = await Item.find_one(Eq(Item.sku, "one")).update(Set({"price": 7}))
    assert (result.matched_count, result.modified_count, result.upserted_id) == (1, 1, None)
    actual = await Item.find_one(Eq(Item.sku, "one"))
    assert actual is not None
    assert actual.price == 7


@scenario
async def test_find_one_and_update(fixture: Fixture) -> None:
    """UpdateResponse.NEW_DOCUMENT returns the changed model rather than the old one."""
    await Item(sku="one", name="Item", tags=["alpha"]).insert()
    document = await Item.find_one(Eq(Item.sku, "one")).update(
        Push({"tags": "beta"}), response_type=UpdateResponse.NEW_DOCUMENT
    )
    assert isinstance(document, Item)
    assert document.tags == ["alpha", "beta"]
    actual = await Item.find_one(Eq(Item.sku, "one"))
    assert actual is not None
    assert actual.model_dump() == document.model_dump()


@scenario
async def test_delete_one(fixture: Fixture) -> None:
    """Deleting a loaded document removes only that document."""
    await Item.insert_many([Item(sku="one", name="First"), Item(sku="two", name="Second")])
    document = await Item.find_one(Eq(Item.sku, "one"))
    assert document is not None
    result = await document.delete()
    assert result is not None
    assert result.deleted_count == 1
    assert await skus() == ["two"]


@scenario
async def test_delete_many(fixture: Fixture) -> None:
    """A query-level delete returns its count and preserves nonmatching documents."""
    await Item.insert_many([Item(name="Item", price=price) for price in range(3)])
    result = await Item.find(LT(Item.price, 2)).delete()
    assert result is not None
    assert result.deleted_count == 2
    assert [item.price for item in await Item.find_all().to_list()] == [2]


@scenario
async def test_aggregate(fixture: Fixture) -> None:
    """A model aggregation yields exact grouped counts in the requested order."""
    await Item.insert_many(
        [Item(name="First", tags=["alpha", "beta"]), Item(name="Second", tags=["beta"])]
    )
    documents = await Item.aggregate(
        [
            {"$unwind": "$tags"},
            {"$group": {"_id": "$tags", "count": {"$sum": 1}}},
            {"$sort": {"_id": 1}},
        ]
    ).to_list()
    assert documents == [{"_id": "alpha", "count": 1}, {"_id": "beta", "count": 2}]


@scenario
async def test_schema_indexes(fixture: Fixture) -> None:
    """init_beanie creates the model's declared unique and compound indexes."""
    await fixture.create_indexes()
    indexes = {
        index["name"]: index async for index in await Item.get_pymongo_collection().list_indexes()
    }
    assert set(indexes) == {"_id_", "sku_unique", "name_price"}
    assert dict(indexes["sku_unique"]["key"]) == {"sku": 1}
    assert indexes["sku_unique"]["unique"] is True
    assert dict(indexes["name_price"]["key"]) == {"name": 1, "price": -1}


@scenario
async def test_duplicate_key_error(fixture: Fixture) -> None:
    """A unique-index violation raises DuplicateKeyError without inserting the model."""
    await fixture.create_indexes()
    await Item(sku="one", name="Original").insert()
    with pytest.raises(DuplicateKeyError) as raised:
        await Item(sku="one", name="Duplicate").insert()
    assert raised.value.code == 11000
    assert [item.name for item in await Item.find_all().to_list()] == ["Original"]


@scenario
async def test_schema_validation(fixture: Fixture) -> None:
    """Pydantic rejects invalid models on construction and on save without writing data."""
    with pytest.raises(ValidationError) as raised:
        Item.model_validate({"price": -1})
    errors = {error["loc"]: error["type"] for error in raised.value.errors()}
    assert errors == {("name",): "missing", ("price",): "greater_than_equal"}
    assert await Item.find_all().count() == 0
    document = await Item(sku="one", name="Valid", price=3).insert()
    document.price = -1
    with pytest.raises(ValidationError):
        await document.save()
    actual = await Item.find_one(Eq(Item.sku, "one"))
    assert actual is not None
    assert actual.price == 3
    assert await Item.find_all().count() == 1


@scenario
async def test_bson_round_trip(fixture: Fixture) -> None:
    """Model fields survive encoding to representative BSON types and decoding back."""
    document = Item(
        id=PydanticObjectId(),
        name="Typed",
        price=2.5,
        big=2**60 + 7,
        decimal=Decimal("3.14"),
        date=datetime(2024, 1, 1, tzinfo=timezone.utc),
        binary=Binary(b"\x00\xff"),
        tags=["one", "two"],
        active=False,
        nested=Nested(label="Child", value=7),
    )
    await document.insert()
    actual = await Item.get(document.id)
    assert actual is not None
    assert actual.model_dump() == document.model_dump()
    assert actual.date is not None
    assert actual.date.utcoffset() == timezone.utc.utcoffset(None)
    raw = await Item.get_pymongo_collection().find_one({"_id": document.id})
    assert raw is not None
    assert type(raw["_id"]) is ObjectId
    assert raw["big"] == 2**60 + 7
    assert raw["decimal"] == Decimal128("3.14")
    assert raw["binary"] == b"\x00\xff"
    assert raw["nested"] == {"label": "Child", "value": 7}
