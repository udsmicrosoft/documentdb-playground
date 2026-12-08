// Copyright (c) Microsoft Corporation.
// SPDX-License-Identifier: MIT

// Spring Data MongoDB template and repository coverage, not a full engine feature specification.

import static org.springframework.data.mongodb.core.aggregation.Aggregation.group;
import static org.springframework.data.mongodb.core.aggregation.Aggregation.newAggregation;
import static org.springframework.data.mongodb.core.aggregation.Aggregation.sort;
import static org.springframework.data.mongodb.core.aggregation.Aggregation.unwind;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

import com.mongodb.MongoWriteException;
import com.mongodb.client.result.DeleteResult;
import com.mongodb.client.result.UpdateResult;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.bson.Document;
import org.bson.types.Binary;
import org.bson.types.Decimal128;
import org.bson.types.ObjectId;
import org.springframework.core.convert.ConversionException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.index.IndexInfo;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

final class TestSpringDataMongodb {
    private TestSpringDataMongodb() {}

    static Profile fixture() throws Exception {
        return Profile.create();
    }

    private static List<String> skus(Profile profile) {
        return profile.template.find(new Query().with(Sort.by("sku")), Item.class).stream()
            .map(item -> item.sku).toList();
    }

    /** The template authenticates and receives an administrative reply. */
    static void test_authenticated_ping(Profile profile) {
        Document reply = profile.template.executeCommand("{ping: 1}");
        Profile.equal(1.0, ((Number) reply.get("ok")).doubleValue());
    }

    /** MongoTemplate.insert assigns an ObjectId, keeps defaults, writes a type hint, and reads back. */
    static void test_model_create(Profile profile) {
        Item item = new Item("one", "Item", 3.5);
        Item created = profile.template.insert(item);
        Profile.check(created == item, "insert must return the inserted entity");
        Profile.check(created.id != null, "insert must assign an ObjectId");
        Profile.equal(List.of(), created.tags);
        Profile.equal(true, created.active);
        Profile.equal(created, profile.template.findById(created.id, Item.class));
        Document raw = profile.template.getCollection("items").find().first();
        Profile.equal(Item.class.getName(), raw.getString("_class"));
        Profile.equal(3.5, raw.getDouble("price"));
    }

    /** MongoTemplate.insertAll writes every entity and a projected, sorted query reads them back. */
    static void test_insert_many(Profile profile) {
        var inserted = profile.template.insertAll(
            List.of(new Item("one", "First", 3.0), new Item("two", "Second", 7.0)));
        Profile.equal(2, inserted.size());
        Profile.check(inserted.stream().allMatch(item -> item.id != null), "insertAll assigns ids");
        Query query = new Query().with(Sort.by("sku"));
        query.fields().include("sku", "price").exclude("_id");
        List<Item> documents = profile.template.find(query, Item.class);
        Profile.equal(List.of("one:3.0:null", "two:7.0:null"), documents.stream()
            .map(item -> item.sku + ":" + item.price + ":" + item.name).toList());
    }

    /** Repository and template lookups by id cast a string id and return nothing when missing. */
    static void test_find_by_id(Profile profile) {
        Item created = profile.repository.save(new Item(null, "Item", 3.0));
        Item actual = profile.repository.findById(created.id).orElseThrow();
        Profile.equal(created, actual);
        Profile.equal(created, profile.template.findById(created.id.toHexString(), Item.class));
        Profile.check(profile.repository.findById(new ObjectId()).isEmpty(), "missing id");
    }

    /** A Query combines Criteria, a field projection, Sort, and limit. */
    static void test_find_filter_projection_sort_limit(Profile profile) {
        profile.template.insertAll(List.of(
            new Item(null, "First", 3.0), new Item(null, "Second", 7.0), new Item(null, "Third", 11.0)));
        Query query = query(where("price").gte(5)).with(Sort.by(Sort.Direction.DESC, "price")).limit(1);
        query.fields().include("price").exclude("_id");
        List<Item> documents = profile.template.find(query, Item.class);
        Profile.equal(1, documents.size());
        Profile.equal(11.0, documents.get(0).price);
        Profile.equal(null, documents.get(0).name);
        Profile.equal(null, documents.get(0).id);
    }

    /** MongoTemplate.stream issues getMore and maps every document once across batches. */
    static void test_cursor_batches(Profile profile) {
        profile.template.insertAll(IntStream.range(0, 7)
            .mapToObj(price -> new Item(null, "Item", (double) price)).toList());
        profile.commands.clear();
        List<Double> prices;
        try (Stream<Item> stream = profile.template.stream(
                new Query().with(Sort.by("price")).cursorBatchSize(2), Item.class)) {
            prices = stream.map(item -> item.price).toList();
        }
        Profile.equal(List.of(0.0, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0), prices);
        Profile.check(profile.commands.contains("find"), "find was not observed");
        Profile.check(profile.commands.contains("getMore"), "getMore was not observed");
    }

    /** MongoTemplate.count respects its Criteria and handles an empty match. */
    static void test_count_documents(Profile profile) {
        profile.template.insertAll(List.of(new Item(null, "First", 3.0), new Item(null, "Second", 7.0)));
        Profile.equal(2L, profile.template.count(new Query(), Item.class));
        Profile.equal(1L, profile.template.count(query(where("price").gte(5)), Item.class));
        Profile.equal(0L, profile.template.count(query(where("price").is(99)), Item.class));
    }

    /** Saving a modified loaded entity through the repository updates it without duplicating it. */
    static void test_document_save(Profile profile) {
        Item created = profile.repository.save(new Item(null, "Original", 3.0));
        Item loaded = profile.repository.findById(created.id).orElseThrow();
        loaded.name = "Updated";
        profile.repository.save(loaded);
        Item actual = profile.repository.findById(created.id).orElseThrow();
        Profile.equal("Updated", actual.name);
        Profile.equal(3.0, actual.price);
        Profile.equal(1L, profile.repository.count());
    }

    /** MongoTemplate.updateFirst reports one match and change, and readback agrees. */
    static void test_update_one(Profile profile) {
        profile.template.insert(new Item("one", "Item", 3.0));
        UpdateResult result = profile.template.updateFirst(
            query(where("sku").is("one")), new Update().set("price", 7.0), Item.class);
        Profile.check(result.wasAcknowledged(), "update must be acknowledged");
        Profile.equal(List.of(1L, 1L), List.of(result.getMatchedCount(), result.getModifiedCount()));
        Profile.equal(null, result.getUpsertedId());
        Profile.equal(7.0, profile.template.findOne(query(where("sku").is("one")), Item.class).price);
    }

    /** findAndModify with returnNew returns the changed entity rather than the old one. */
    static void test_find_one_and_update(Profile profile) {
        Item created = new Item("one", "Item", null);
        created.tags = List.of("alpha");
        profile.template.insert(created);
        Item document = profile.template.findAndModify(
            query(where("sku").is("one")), new Update().push("tags", "beta"),
            FindAndModifyOptions.options().returnNew(true), Item.class);
        Profile.equal(List.of("alpha", "beta"), document.tags);
        Profile.equal(document, profile.template.findOne(query(where("sku").is("one")), Item.class));
    }

    /** Removing a loaded entity deletes only that document. */
    static void test_delete_one(Profile profile) {
        profile.template.insertAll(List.of(new Item("one", "First", null), new Item("two", "Second", null)));
        Item document = profile.template.findOne(query(where("sku").is("one")), Item.class);
        DeleteResult result = profile.template.remove(document);
        Profile.check(result.wasAcknowledged(), "delete must be acknowledged");
        Profile.equal(1L, result.getDeletedCount());
        Profile.equal(List.of("two"), skus(profile));
    }

    /** Removing by query returns its count and preserves nonmatching documents. */
    static void test_delete_many(Profile profile) {
        profile.template.insertAll(IntStream.range(0, 3)
            .mapToObj(price -> new Item(null, "Item", (double) price)).toList());
        DeleteResult result = profile.template.remove(query(where("price").lt(2)), Item.class);
        Profile.equal(2L, result.getDeletedCount());
        Profile.equal(List.of(2.0), profile.template.findAll(Item.class).stream()
            .map(item -> item.price).toList());
    }

    /** A typed Aggregation yields exact grouped counts in the requested order. */
    static void test_aggregate(Profile profile) {
        Item first = new Item(null, "First", null);
        first.tags = List.of("alpha", "beta");
        Item second = new Item(null, "Second", null);
        second.tags = List.of("beta");
        profile.template.insertAll(List.of(first, second));
        List<Document> documents = profile.template.aggregate(
            newAggregation(Item.class, unwind("tags"), group("tags").count().as("count"),
                sort(Sort.Direction.ASC, "_id")),
            Document.class).getMappedResults();
        Profile.equal(List.of("alpha=1", "beta=2"), documents.stream()
            .map(document -> document.get("_id") + "=" + ((Number) document.get("count")).intValue())
            .toList());
    }

    /** The entity's @Indexed and @CompoundIndex annotations create the declared indexes. */
    static void test_schema_indexes(Profile profile) {
        Map<String, IndexInfo> indexes = profile.createIndexes().getIndexInfo().stream()
            .collect(Collectors.toMap(IndexInfo::getName, index -> index));
        Profile.equal(java.util.Set.of("_id_", "sku_unique", "name_price"), indexes.keySet());
        Profile.check(indexes.get("sku_unique").isUnique(), "sku_unique must be unique");
        Profile.equal(List.of("sku:ASC"), fields(indexes.get("sku_unique")));
        Profile.equal(List.of("name:ASC", "price:DESC"), fields(indexes.get("name_price")));
    }

    private static List<String> fields(IndexInfo index) {
        return index.getIndexFields().stream()
            .map(field -> field.getKey() + ":" + field.getDirection()).toList();
    }

    /** A unique-index violation becomes DuplicateKeyException without inserting the entity. */
    static void test_duplicate_key_error(Profile profile) {
        profile.createIndexes();
        profile.template.insert(new Item("one", "Original", null));
        DuplicateKeyException raised = Profile.raises(DuplicateKeyException.class,
            () -> profile.template.insert(new Item("one", "Duplicate", null)));
        Profile.check(raised.getCause() instanceof MongoWriteException write
            && write.getCode() == 11000, "DuplicateKeyException must carry server code 11000");
        Profile.equal(List.of("Original"), profile.template.findAll(Item.class).stream()
            .map(item -> item.name).toList());
    }

    /** Stored values that cannot convert to the entity's field types are rejected on read. */
    static void test_schema_validation(Profile profile) {
        ObjectId invalid = new ObjectId();
        profile.template.getCollection("items").insertOne(
            new Document("_id", invalid).append("name", "Invalid").append("price", "not-a-number"));
        Profile.raises(ConversionException.class,
            () -> profile.template.findById(invalid, Item.class));
        Item valid = profile.template.insert(new Item("one", "Valid", 3.0));
        Profile.equal(valid, profile.template.findById(valid.id, Item.class));
        Profile.equal(2L, profile.template.getCollection("items").countDocuments());
    }

    /** Entity fields survive mapping to representative BSON types and back. */
    static void test_bson_round_trip(Profile profile) {
        Item document = new Item(null, "Typed", 2.5);
        document.id = new ObjectId();
        document.big = (1L << 60) + 7;
        document.decimal = new BigDecimal("3.14");
        document.date = Instant.parse("2024-01-01T00:00:00Z");
        document.binary = new byte[] {0, (byte) 0xff};
        document.tags = List.of("one", "two");
        document.active = false;
        document.nested = new Nested("Child", 7);
        profile.template.insert(document);
        Profile.equal(document, profile.template.findById(document.id, Item.class));
        Document raw = profile.template.getCollection("items").find(new Document("_id", document.id)).first();
        Profile.equal(ObjectId.class, raw.get("_id").getClass());
        Profile.equal((1L << 60) + 7, raw.get("big"));
        Profile.equal(new Decimal128(new BigDecimal("3.14")), raw.get("decimal"));
        Profile.equal(Date.from(document.date), raw.get("date"));
        Profile.check(raw.get("binary") instanceof Binary binary
            && java.util.Arrays.equals(binary.getData(), document.binary), "binary must round-trip");
        Profile.equal(new Document("label", "Child").append("value", 7), raw.get("nested"));
    }
}
