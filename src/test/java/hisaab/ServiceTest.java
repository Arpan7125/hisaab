package hisaab;

import org.apache.kafka.clients.consumer.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;

/** The whole service, with a real Kafka broker. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "hisaab.key=" + ServiceTest.KEY,
        "spring.datasource.url=jdbc:h2:mem:service;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=10000;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password="})
@EmbeddedKafka(partitions = 3, bootstrapServersProperty = "spring.kafka.bootstrap-servers")
class ServiceTest {
    static final String KEY = "a-key-that-only-the-tests-use";
    static final AtomicInteger NEXT = new AtomicInteger();

    @LocalServerPort int port;
    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired ConsumerFactory<String, String> consumers;
    @MockitoSpyBean Ledger ledger;

    final HttpClient http = HttpClient.newHttpClient();
    String a, b;

    @BeforeEach
    void twoAccounts() throws Exception {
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

    @Test
    void badMessagesAreSetAsideAndTheRestGoesOn() throws Exception {
        kafka.send("payments", a, message(a + "-bad", "12.5O")).get();
        kafka.send("payments", a, null).get();
        kafka.send("payments", a, message(a + "-good", "1.00")).get();
        booked(a + "-good");
        try (Consumer<String, String> reader = consumers.createConsumer("reader-" + a, "")) {
            reader.subscribe(List.of("payments.set-aside"));
            var bad = KafkaTestUtils.getRecords(reader, Duration.ofSeconds(20), 2);
            assertTrue(java.util.stream.StreamSupport.stream(bad.spliterator(), false)
                    .anyMatch(r -> r.value() != null && r.value().contains(a + "-bad")));
        }
    }

    @Test
    void paymentsWaitWhileTheDatabaseIsAway() throws Exception {
        var left = new AtomicInteger(2);
        doAnswer(call -> {
            if (left.getAndDecrement() > 0) {
                throw new DataAccessResourceFailureException("the database is away");
            }
            return call.callRealMethod();
        }).when(ledger).settle(argThat((Payment p) -> p != null && p.id().equals(a + "-p")));
        call("POST", "/api/payments", message(a + "-p", "10.00"));
        assertTrue(booked(a + "-p").contains("\"state\":\"done\""));
        assertEquals("90.00", balance(a));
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
    }
}
