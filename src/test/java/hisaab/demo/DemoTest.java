package hisaab.demo;

import hisaab.Ledger;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "hisaab.demo.pace=5", "hisaab.demo.rooms=6", "hisaab.demo.per-visitor=2", "hisaab.demo.per-minute=5",
        "hisaab.demo.away=300ms", "hisaab.demo.idle=1h", "hisaab.proxy-hops=1"})
@ActiveProfiles("demo")
class DemoTest {
    static final AtomicInteger VISITOR = new AtomicInteger();
    @LocalServerPort int port;
    @Autowired Rooms rooms;
    @Autowired Ledger ledger;
    final HttpClient http = HttpClient.newHttpClient();
    String from = "203.0.113." + VISITOR.incrementAndGet();

    HttpResponse<String> call(String method, String path, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).header("X-Forwarded-For", "1.1.1.1, " + from)
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    String open(String query) throws Exception {
        var answer = call("POST", "/demo/rooms" + query, "");
        assertEquals(201, answer.statusCode(), answer.body());
        return answer.body().replaceAll(".*\"room\":\"(\\w+)\".*", "$1");
    }

    /** Does something and returns the state once it is over. */
    String after(String room, String path, String body) throws Exception {
        var answer = call("POST", "/demo/rooms/" + room + path, body);
        assertEquals(200, answer.statusCode(), answer.body());
        for (int i = 0; i < 2000; i++) {
            String state = call("GET", "/demo/rooms/" + room, "").body();
            assertTrue(state.contains("\"total\":\"1750.00\"") && state.contains("\"balanced\":true"), state);
            if (state.contains("\"busy\":false")) {
                return state;
            }
            Thread.sleep(2);
        }
        throw new AssertionError("still busy");
    }

    static int count(String text, String part) {
        return text.split(java.util.regex.Pattern.quote(part), -1).length - 1;
    }

    @Test
    void everyButtonDoesWhatItSays() throws Exception {
        String room = open("");
        String s = after(room, "/payments", "{\"from\":\"Asha\",\"to\":\"Dev\",\"amount\":\"250.50\"}");
        assertTrue(s.contains("\"Asha\",\"balance\":\"749.50\"") || s.contains("\"749.50\""), s);
        s = after(room, "/trouble/twice", "");
        assertTrue(s.contains("\"649.50\"") && count(s, "\"again\"") == 2, s);
        s = after(room, "/trouble/crash", "");
        assertEquals(1, count(s, "\"stop\""));
        assertEquals(3, count(s, "\"done\""));
        s = after(room, "/trouble/damaged", "");
        assertEquals(1, count(s, "\"aside\""));
        s = after(room, "/trouble/rush", "");
        assertEquals(4, count(s, "\"refused\""));
        assertTrue(s.contains("\"0.00\""));
        rooms.find(room).orElseThrow().close();
    }

    @Test
    void badRequests() throws Exception {
        String room = "/demo/rooms/" + open("");
        assertEquals(400, call("POST", room + "/payments", "{\"from\":\"Asha\",\"to\":\"Asha\",\"amount\":\"1\"}").statusCode());
        assertEquals(400, call("POST", room + "/payments", "{\"from\":\"Asha\",\"to\":\"Eve\",\"amount\":\"1\"}").statusCode());
        assertEquals(400, call("POST", room + "/payments", "{\"from\":\"Asha\",\"to\":\"Dev\",\"amount\":\"-1\"}").statusCode());
        assertEquals(400, call("POST", room + "/payments", "").statusCode());
        assertEquals(400, call("POST", room + "/trouble/other", "").statusCode());
        assertEquals(404, call("GET", "/demo/rooms/other", "").statusCode());
        assertEquals(404, call("POST", "/api/payments", "{}").statusCode());
        assertEquals(405, call("DELETE", room, "").statusCode());
    }

    @Test
    void oneVisitorCannotTakeEverything() throws Exception {
        from = "2001:db8::1";
        String first = open("");
        from = "2001:db8::2"; // the same customer
        String second = open("");
        assertEquals(429, call("POST", "/demo/rooms", "").statusCode());
        assertEquals(200, call("GET", "/demo/rooms/" + first, "").statusCode());
        Thread.sleep(400);
        call("GET", "/demo/rooms/" + second, "");
        open("");
        assertEquals(404, call("GET", "/demo/rooms/" + first, "").statusCode());
        open("?instead=" + second);
        assertEquals(404, call("GET", "/demo/rooms/" + second, "").statusCode());
        Thread.sleep(400);
        open("");
        Thread.sleep(400);
        assertEquals(429, call("POST", "/demo/rooms", "").statusCode()); // five within a minute
        from = "2001:db8:1::1";
        assertNotEquals("", open(""));
    }

    /** Rooms that were busy when they closed once stopped the whole server. */
    @Test
    void manyBusyRoomsCanCloseAtOnce() throws Exception {
        var mine = new Rooms(ledger, 300, 1000, 1000, 1000, Duration.ofMinutes(1), Duration.ofSeconds(1));
        var ids = new ArrayList<String>();
        for (int i = 0; i < 400; i++) {
            var room = mine.open("v", null);
            ids.add(room.id);
            assertTrue(room.trouble("crash"));
            room.close();
        }
        assertEquals(200, CompletableFuture.supplyAsync(() -> {
            try {
                return call("GET", "/health", "").statusCode();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).get(10, TimeUnit.SECONDS));
        for (int i = 0; i < 200 && left(ids) > 0; i++) {
            Thread.sleep(100);
        }
        assertEquals(0, left(ids)); // and nothing of them stays behind
        mine.close();
    }

    long left(List<String> ids) {
        return ids.stream().filter(id -> !ledger.accounts(id + ".").isEmpty()).count();
    }

    @Test
    void oneSetOfBooksHasALimit() throws Exception {
        String room = open("");
        HttpResponse<String> answer;
        int tries = 0;
        do {
            answer = call("POST", "/demo/rooms/" + room + "/trouble/rush", "");
            while (call("GET", "/demo/rooms/" + room, "").body().contains("\"busy\":true")) {
                Thread.sleep(1);
            }
        } while (answer.statusCode() == 200 && ++tries < 100);
        assertEquals(409, answer.statusCode());
        assertTrue(answer.body().contains("full"), answer.body());
        String log = call("GET", "/demo/rooms/" + room, "").body();
        assertEquals(40, count(log, "\"n\":"));
    }

    @Test
    void aSweepGoesOnAfterAMistake() {
        var broken = Mockito.spy(ledger);
        var mine = new Rooms(broken, 1, 10, 10, 10, Duration.ZERO, Duration.ZERO);
        var first = mine.open("v", null);
        mine.open("v", null);
        Mockito.doThrow(new IllegalStateException("database trouble")).when(broken).forget(first.id + ".");
        mine.sweep();
        assertEquals(0, mine.count());
        Mockito.verify(broken, Mockito.times(2)).forget(Mockito.anyString());
        ledger.forget(first.id + ".");
        mine.close();
    }

    @Test
    void thePageIsServedSafely() throws Exception {
        var page = call("GET", "/", "");
        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("<title>"));
        assertTrue(page.headers().firstValue("Content-Security-Policy").orElse("").contains("default-src 'none'"));
        assertEquals(404, call("GET", "/application.properties", "").statusCode());
    }
}
