// Copyright (c) Microsoft Corporation.
// SPDX-License-Identifier: MIT

// Disposable databases, the mapped entity, and a derived repository for every scenario.

import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCredential;
import com.mongodb.ServerAddress;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.connection.ClusterConnectionMode;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.bson.types.ObjectId;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.IndexOperations;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.index.MongoPersistentEntityIndexResolver;
import org.springframework.data.mongodb.core.mapping.Field;
import org.springframework.data.mongodb.core.mapping.FieldType;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;

@org.springframework.data.mongodb.core.mapping.Document("items")
@CompoundIndex(name = "name_price", def = "{'name': 1, 'price': -1}")
final class Item {
    @Id
    ObjectId id;
    @Indexed(name = "sku_unique", unique = true)
    String sku;
    String name;
    Double price;
    List<String> tags = new ArrayList<>();
    Boolean active = true;
    Long big;
    @Field(targetType = FieldType.DECIMAL128)
    BigDecimal decimal;
    Instant date;
    byte[] binary;
    Nested nested;

    Item() {}

    Item(String sku, String name, Double price) {
        this.sku = sku;
        this.name = name;
        this.price = price;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Item item
            && Objects.equals(id, item.id) && Objects.equals(sku, item.sku)
            && Objects.equals(name, item.name) && Objects.equals(price, item.price)
            && Objects.equals(tags, item.tags) && Objects.equals(active, item.active)
            && Objects.equals(big, item.big) && Objects.equals(decimal, item.decimal)
            && Objects.equals(date, item.date) && Arrays.equals(binary, item.binary)
            && Objects.equals(nested, item.nested);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, sku, name);
    }

    @Override
    public String toString() {
        return "Item{id=" + id + ", sku=" + sku + ", name=" + name + ", price=" + price
            + ", tags=" + tags + ", active=" + active + ", big=" + big + ", decimal=" + decimal
            + ", date=" + date + ", binary=" + Arrays.toString(binary) + ", nested=" + nested + "}";
    }
}

record Nested(String label, Integer value) {}

interface ItemRepository extends MongoRepository<Item, ObjectId> {}

final class Profile implements AutoCloseable {
    final MongoClient client;
    final MongoTemplate template;
    final ItemRepository repository;
    final List<String> commands = Collections.synchronizedList(new ArrayList<>());

    private Profile() throws Exception {
        SSLContext tls = selfSignedContext();
        CommandListener listener = new CommandListener() {
            @Override
            public void commandStarted(CommandStartedEvent event) {
                commands.add(event.getCommandName());
            }
        };
        client = MongoClients.create(MongoClientSettings.builder()
            .applyToClusterSettings(cluster -> cluster
                .hosts(List.of(new ServerAddress("db", 10260)))
                .mode(ClusterConnectionMode.SINGLE)
                .serverSelectionTimeout(15, TimeUnit.SECONDS))
            .credential(MongoCredential.createCredential(
                System.getenv("USERNAME"), "admin", System.getenv("PASSWORD").toCharArray()))
            .applyToSslSettings(ssl -> ssl
                .enabled(true).invalidHostNameAllowed(true).context(tls))
            .applyToSocketSettings(socket -> socket
                .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS))
            .addCommandListener(listener)
            .applicationName("documentdb-spring-data-mongodb-compatibility")
            .build());
        template = new MongoTemplate(client, "compat_" + UUID.randomUUID().toString().replace("-", ""));
        repository = new MongoRepositoryFactory(template).getRepository(ItemRepository.class);
    }

    static Profile create() throws Exception {
        return new Profile();
    }

    /** Apply the entity's annotated indexes, which ordinary scenarios leave uncreated. */
    IndexOperations createIndexes() {
        IndexOperations indexes = template.indexOps(Item.class);
        new MongoPersistentEntityIndexResolver(template.getConverter().getMappingContext())
            .resolveIndexFor(Item.class)
            .forEach(indexes::createIndex);
        return indexes;
    }

    /** The disposable server uses a self-signed certificate; this accepts only that fixture. */
    private static SSLContext selfSignedContext() throws Exception {
        TrustManager trustAll = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String type) {}

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String type) {}

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {trustAll}, new SecureRandom());
        return context;
    }

    @Override
    public void close() {
        try {
            template.getDb().drop();
        } finally {
            client.close();
        }
    }

    static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    static void equal(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError("Expected " + expected + " but was " + actual);
        }
    }

    interface Action {
        void run() throws Exception;
    }

    static <T extends Throwable> T raises(Class<T> type, Action action) {
        try {
            action.run();
        } catch (Throwable error) {
            if (type.isInstance(error)) {
                return type.cast(error);
            }
            throw new AssertionError("Expected " + type.getName() + " but raised " + error, error);
        }
        throw new AssertionError("Expected " + type.getName() + " but nothing was raised");
    }
}
