// Copyright (c) Microsoft Corporation.
// SPDX-License-Identifier: MIT

// An explicitly labeled failing template assertion, never a real compatibility verdict.

import org.springframework.data.mongodb.core.query.Query;

final class TestDemonstration {
    private TestDemonstration() {}

    static Profile fixture() throws Exception {
        return Profile.create();
    }

    /** An intentionally incorrect count must produce a failed result and nonzero exit. */
    static void test_failure_demonstration(Profile profile) {
        profile.template.insert(new Item(null, "Item", null));
        Profile.check(profile.template.count(new Query(), Item.class) == 0,
            "Intentional failure demonstration; not a compatibility regression");
    }
}
