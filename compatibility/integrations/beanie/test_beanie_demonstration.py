# Copyright (c) Microsoft Corporation.
# SPDX-License-Identifier: MIT

"""An explicitly labeled failing model assertion, never a real compatibility verdict."""

import os

import pytest
from beanie_profile import Fixture, Item, scenario

pytestmark = [
    pytest.mark.integration,
    pytest.mark.skipif(
        os.environ.get("COMPATIBILITY_ACTIVE") != "1"
        or os.environ.get("COMPATIBILITY_DEMONSTRATION") != "1",
        reason="Only an explicitly requested isolated failure demonstration enables this case",
    ),
]


@scenario
async def test_failure_demonstration(fixture: Fixture) -> None:
    """An intentionally incorrect count must produce a failed result and nonzero exit."""
    await Item(name="Item").insert()
    assert (
        await Item.find_all().count() == 0
    ), "Intentional failure demonstration; not a compatibility regression"
