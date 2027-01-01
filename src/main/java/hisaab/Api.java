package hisaab;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** For other programs, not for people: whoever has the key may move any money. */
@RestController
@Profile("!demo")
class Api {
    private final Ledger ledger;
    private final KafkaTemplate<String, String> kafka;
    private final String topic;

    Api(Ledger ledger, KafkaTemplate<String, String> kafka, @Value("${hisaab.topic}") String topic) {
        this.ledger = ledger;
        this.kafka = kafka;
        this.topic = topic;
    }

    /** Answers once Kafka has the payment for good. Whether the money moved is asked with GET. */
    @PostMapping("/api/payments")
    ResponseEntity<?> pay(HttpServletRequest request) throws IOException {
        var payment = Payment.read(Web.body(request));
        Optional<Ledger.Result> before;
        try {
            before = ledger.find(payment.id());
        } catch (DataAccessException | TransactionException e) {
            before = Optional.empty(); // The database is away. Kafka still takes the payment, and the books count it once.
        }
        if (before.isPresent()) {
            if (!before.get().payment().equals(payment)) {
                throw new Conflict("Payment " + payment.id() + " is already in the books with other details.");
            }
            return ResponseEntity.ok(json(before.get()));
        }
        try {
            // Payments from one account share a key, so Kafka keeps them in order.
            kafka.send(topic, payment.from(), payment.write()).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return unsure();
        } catch (Exception e) {
            return unsure();
        }
        return ResponseEntity.accepted().body(Map.of("id", payment.id(), "state", "waiting"));
    }

    private static ResponseEntity<?> unsure() {
        return ResponseEntity.status(503).body(Map.of("error",
                "The payment may or may not have been taken in. Send it again with the same ID; it will count once."));
    }

    @GetMapping("/api/payments/{id}")
    ResponseEntity<?> payment(@PathVariable String id) {
        return ledger.find(id).<ResponseEntity<?>>map(r -> ResponseEntity.ok(json(r)))
                .orElseGet(() -> Web.error(404, "This payment is not in the books. It may still be waiting, or it was set aside."));
    }

    private static Map<String, String> json(Ledger.Result r) {
        var p = r.payment();
        var base = Map.of("id", p.id(), "from", p.from(), "to", p.to(), "amount", Money.text(p.paise()));
        var all = new java.util.LinkedHashMap<>(base);
        all.put("state", r.refused() == null ? "done" : "refused");
        if (r.refused() != null) {
            all.put("reason", r.refused());
        }
        return all;
    }

    @PostMapping("/api/accounts")
    ResponseEntity<?> open(HttpServletRequest request) throws IOException {
        var json = Payment.parse(Web.body(request));
        Payment.only(json, 3);
        var account = ledger.open(Payment.text(json, "id"), Payment.text(json, "name"), Money.paise(Payment.text(json, "opening")));
        return ResponseEntity.status(201).body(json(account));
    }

    @GetMapping("/api/accounts/{id}")
    ResponseEntity<?> account(@PathVariable String id) {
        return ledger.account(id).<ResponseEntity<?>>map(a -> ResponseEntity.ok(json(a)))
                .orElseGet(() -> Web.error(404, "There is no such account."));
    }

    private static Map<String, String> json(Ledger.Account a) {
        return Map.of("id", a.id(), "name", a.name(), "balance", Money.text(a.balance()));
    }

    /** The last 50 changes, newest first. */
    @GetMapping("/api/accounts/{id}/entries")
    ResponseEntity<?> entries(@PathVariable String id) {
        if (ledger.account(id).isEmpty()) {
            return Web.error(404, "There is no such account.");
        }
        return ResponseEntity.ok(ledger.entries(id).stream().map(e -> Map.of("payment", e.payment(), "amount", Money.text(e.paise()))).toList());
    }

    @GetMapping("/api/check")
    Map<String, Boolean> check() {
        return Map.of("balanced", ledger.balanced(""));
    }
}
