package hisaab;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;

/** The whole service, with a real Kafka broker. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "hisaab.key=" + ServiceTest.KEY,
        "spring.datasource.url=jdbc:h2:mem:service;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=10000;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password="})
@EmbeddedKafka(partitions = 3, bootstrapServersProperty = "spring.kafka.bootstrap-servers",
        brokerProperties = {"transaction.state.log.replication.factor=1", "transaction.state.log.min.isr=1"})
class ServiceTest {
    static final String KEY = "a-key-that-only-the-tests-use";
    static final AtomicInteger NEXT = new AtomicInteger();

    @LocalServerPort int port;
    @MockitoSpyBean KafkaTemplate<?, ?> spied;
    KafkaTemplate<String, String> kafka;
    @Autowired EmbeddedKafkaBroker broker;
    @Autowired ConsumerFactory<String, String> consumers;
    @MockitoSpyBean Ledger ledger;

    final HttpClient http = HttpClient.newHttpClient();
    String a, b;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void twoAccounts() throws Exception {
        kafka = (KafkaTemplate<String, String>) spied;
        int n = NEXT.incrementAndGet();
        a = "a" + n;
        b = "b" + n;
        for (String id : List.of(a, b)) {
            assertEquals(201, call("POST", "/api/accounts", "{\"id\":\"%s\",\"name\":\"%s\",\"opening\":\"100.00\"}".formatted(id, id)).statusCode());
        }
    }

    HttpResponse<String> call(String method, String path, String body) throws Exception {
        return call(method, path, body, "Bearer " + KEY);
    }

    HttpResponse<String> call(String method, String path, String body, String key) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (key != null) {
            request.header("Authorization", key);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    String message(String id, String amount) {
        return "{\"id\":\"%s\",\"from\":\"%s\",\"to\":\"%s\",\"amount\":\"%s\"}".formatted(id, a, b, amount);
    }

    /** Waits until the payment is in the books and returns what the API says about it. */
    String booked(String id) throws Exception {
        for (int i = 0; i < 300; i++) {
            var answer = call("GET", "/api/payments/" + id, null);
            if (answer.statusCode() == 200) {
                return answer.body();
            }
            Thread.sleep(100);
        }
        throw new AssertionError(id + " never arrived");
    }

    String balance(String id) throws Exception {
        return call("GET", "/api/accounts/" + id, null).body().replaceAll(".*\"balance\":\"([^\"]*)\".*", "$1");
    }

    @Test
    void aPaymentGoesThroughKafkaIntoTheBooks() throws Exception {
        assertEquals(202, call("POST", "/api/payments", message(a + "-p", "40.50")).statusCode());
        assertTrue(booked(a + "-p").contains("\"state\":\"done\""));
        assertEquals("59.50", balance(a));
        assertEquals("140.50", balance(b));
        assertTrue(call("GET", "/api/accounts/" + a + "/entries", null).body().contains("\"-40.50\""));
        assertEquals("{\"balanced\":true}", call("GET", "/api/check", null).body());
        // Asking again changes nothing, and the same ID cannot mean something else.
        assertEquals(200, call("POST", "/api/payments", message(a + "-p", "40.50")).statusCode());
        assertEquals(409, call("POST", "/api/payments", message(a + "-p", "41.00")).statusCode());
        assertEquals("59.50", balance(a));
    }

    @Test
    void aMessageDeliveredThreeTimesCountsOnce() throws Exception {
        for (int i = 0; i < 3; i++) {
            kafka.send("payments", a, message(a + "-p", "10.00")).get();
        }
        kafka.send("payments", a, message(a + "-last", "1.00")).get();
        booked(a + "-last");
        assertEquals("89.00", balance(a));
    }

    @Test
    void tooMuchIsRefusedWithAReason() throws Exception {
        call("POST", "/api/payments", message(a + "-p", "100.01"));
        var answer = booked(a + "-p");
        assertTrue(answer.contains("\"state\":\"refused\"") && answer.contains("not enough money"), answer);
        assertEquals("100.00", balance(a));
    }

    /** What was set aside, each with the time it took. */
    Map<String, Long> setAside(String from, int count) {
        var found = new HashMap<String, Long>();
        try (Consumer<String, String> reader = consumers.createConsumer("reader-" + from + count, "")) {
            reader.subscribe(List.of("payments.set-aside"));
            long end = System.currentTimeMillis() + 20_000;
            while (found.size() < count && System.currentTimeMillis() < end) {
                for (var r : reader.poll(Duration.ofMillis(300))) {
                    if (from.equals(r.key())) {
                        found.put(String.valueOf(r.value()), r.timestamp());
                    }
                }
            }
        }
        return found;
    }

    @Test
    void badMessagesAreSetAsideAndTheRestGoesOn() throws Exception {
        long sent = System.currentTimeMillis();
        kafka.send("payments", a, message(a + "-bad", "12.5O")).get();
        kafka.send("payments", a, null).get();
        kafka.send("payments", a, message(a + "-good", "1.00")).get();
        booked(a + "-good");
        var bad = setAside(a, 2);
        assertEquals(Set.of(message(a + "-bad", "12.5O"), "null"), bad.keySet());
        // Trying a hopeless message again would take three seconds and hold up the rest.
        assertTrue(bad.values().stream().allMatch(t -> t - sent < 2500), () -> bad.toString());
    }

    @Test
    void aHugeBrokenMessageDoesNotBlockTheRest() throws Exception {
        kafka.send("payments", a, "x".repeat(1_045_000)).get();
        kafka.send("payments", a, message(a + "-good", "1.00")).get();
        booked(a + "-good");
        assertEquals(10_001, setAside(a, 1).keySet().iterator().next().length());
    }

    @Test
    void aPaymentThatItsSenderTookBackDoesNotCount() throws Exception {
        var settings = KafkaTestUtils.producerProps(broker);
        settings.put("transactional.id", "sender-" + a);
        try (var sender = new KafkaProducer<>(settings, new StringSerializer(), new StringSerializer())) {
            sender.initTransactions();
            sender.beginTransaction();
            sender.send(new ProducerRecord<>("payments", a, message(a + "-back", "7.00"))).get();
            sender.abortTransaction();
            sender.beginTransaction();
            sender.send(new ProducerRecord<>("payments", a, message(a + "-kept", "1.00")));
            sender.commitTransaction();
        }
        booked(a + "-kept");
        assertEquals("99.00", balance(a));
    }

    @Test
    void paymentsWaitWhileTheDatabaseIsAway() throws Exception {
        var failure = new DataAccessResourceFailureException("the database is away");
        doThrow(failure).when(ledger).find(a + "-p");
        // Four failures are one more than an ordinary mistake is allowed.
        var left = new AtomicInteger(4);
        doAnswer(call -> {
            if (left.getAndDecrement() > 0) {
                throw failure;
            }
            doCallRealMethod().when(ledger).find(a + "-p");
            return call.callRealMethod();
        }).when(ledger).settle(argThat((Payment p) -> p != null && p.id().equals(a + "-p")));
        assertEquals(202, call("POST", "/api/payments", message(a + "-p", "10.00")).statusCode());
        assertEquals(503, call("GET", "/api/payments/" + a + "-p", null).statusCode());
        assertTrue(booked(a + "-p").contains("\"state\":\"done\""));
        assertEquals("90.00", balance(a));
    }

    @Test
    void aMessageCountsAsReadOnlyAfterItIsBooked() throws Exception {
        var readUpTo = new AtomicReference<Map<TopicPartition, OffsetAndMetadata>>();
        doAnswer(call -> {
            Thread.sleep(500);
            try (var admin = Admin.create(Map.<String, Object>of("bootstrap.servers", broker.getBrokersAsString()))) {
                readUpTo.set(admin.listConsumerGroupOffsets("hisaab").partitionsToOffsetAndMetadata().get());
            }
            return call.callRealMethod();
        }).when(ledger).settle(argThat((Payment p) -> p != null && p.id().equals(a + "-p")));
        var at = kafka.send("payments", a, message(a + "-p", "1.00")).get().getRecordMetadata();
        booked(a + "-p");
        var before = readUpTo.get().get(new TopicPartition("payments", at.partition()));
        assertTrue(before == null || before.offset() <= at.offset(), () -> before + " but the payment is at " + at.offset());
    }

    @Test
    void saysSoWhenKafkaDidNotTakeThePayment() throws Exception {
        doReturn(CompletableFuture.failedFuture(new IllegalStateException("Kafka is away"))).when(kafka).send(eq("payments"), eq(a), anyString());
        assertEquals(503, call("POST", "/api/payments", message(a + "-p", "1.00")).statusCode());
    }

    @Test
    void nothingWorksWithoutTheKey() throws Exception {
        for (String key : new String[]{null, "", KEY, "Bearer wrong"}) {
            assertEquals(401, call("GET", "/api/accounts/" + a, null, key).statusCode());
            assertEquals(401, call("POST", "/api/payments", message(a + "-p", "1"), key).statusCode());
        }
        assertEquals(200, call("GET", "/health", null, null).statusCode());
    }

    @Test
    void badRequestsGetAClearAnswer() throws Exception {
        assertEquals(400, call("POST", "/api/payments", message(a + "-p", "1.5")).statusCode());
        assertEquals(400, call("POST", "/api/payments", "x".repeat(20_000)).statusCode());
        assertEquals(400, call("POST", "/api/accounts", "{\"id\":\"bank\",\"name\":\"Me\",\"opening\":\"5\"}").statusCode());
        assertEquals(409, call("POST", "/api/accounts", "{\"id\":\"%s\",\"name\":\"Me\",\"opening\":\"5\"}".formatted(a)).statusCode());
        assertEquals(404, call("GET", "/api/payments/none", null).statusCode());
        assertEquals(404, call("GET", "/api/accounts/bank", null).statusCode());
        assertEquals(404, call("GET", "/api/accounts/bank/entries", null).statusCode());
        var dollars = message(a + "-p", "1.00").replace("}", ",\"currency\":\"USD\"}");
        assertEquals(400, call("POST", "/api/payments", dollars).statusCode());
        assertEquals(400, call("POST", "/api/payments", message("opening:x", "1.00")).statusCode());
    }
}
