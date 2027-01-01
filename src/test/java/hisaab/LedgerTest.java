package hisaab;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs on PostgreSQL when HISAAB_TEST_DB names one, as on GitHub, and otherwise on H2. */
class LedgerTest {
    Ledger ledger;
    JdbcClient db;

    @BeforeEach
    void freshBooks() {
        String url = System.getenv("HISAAB_TEST_DB");
        var source = url == null
                ? new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=20000;DB_CLOSE_DELAY=-1", "sa", "")
                : new DriverManagerDataSource(url, "postgres", "postgres");
        var flyway = Flyway.configure().dataSource(source).cleanDisabled(false).load();
        flyway.clean();
        flyway.migrate();
        db = JdbcClient.create(source);
        ledger = new Ledger(db, new DataSourceTransactionManager(source));
        ledger.openBank(Ledger.BANK);
        ledger.open("asha", "Asha", 1000_00);
        ledger.open("bilal", "Bilal", 500_00);
    }

    long balance(String id) {
        return ledger.account(id).orElseThrow().balance();
    }

    static Payment pay(String id, String from, String to, long paise) {
        return new Payment(id, from, to, paise);
    }

    /** Starts everything at the same moment. */
    static <T> List<T> together(List<Callable<T>> tasks) throws Exception {
        try (var threads = Executors.newFixedThreadPool(tasks.size())) {
            var go = new CountDownLatch(1);
            var running = tasks.stream().map(t -> threads.submit(() -> {
                go.await();
                return t.call();
            })).toList();
            go.countDown();
            var results = new ArrayList<T>();
            for (var r : running) {
                results.add(r.get());
            }
            return results;
        }
    }

    @Test
    void movesMoney() {
        var result = ledger.settle(pay("p1", "asha", "bilal", 100_01));
        assertEquals(null, result.refused());
        assertEquals(899_99, balance("asha"));
        assertEquals(600_01, balance("bilal"));
        assertEquals(List.of(new Ledger.Entry("p1", -100_01), new Ledger.Entry("opening:asha", 1000_00)), ledger.entries("asha"));
        assertTrue(ledger.balanced(""));
    }

    @Test
    void countsARepeatedPaymentOnce() {
        assertFalse(ledger.settle(pay("p1", "asha", "bilal", 100)).repeated());
        assertTrue(ledger.settle(pay("p1", "asha", "bilal", 100)).repeated());
        assertEquals(999_00, balance("asha"));
    }

    @Test
    void refusesAnIdUsedForSomethingElse() {
        ledger.settle(pay("p1", "asha", "bilal", 100));
        assertThrows(Conflict.class, () -> ledger.settle(pay("p1", "asha", "bilal", 200)));
        assertThrows(Conflict.class, () -> ledger.settle(pay("p1", "bilal", "asha", 100)));
        assertEquals(999_00, balance("asha"));
    }

    @Test
    void refusesWhatCannotBePaid() {
        assertEquals(Ledger.NO_MONEY, ledger.settle(pay("p1", "asha", "bilal", 1000_01)).refused());
        assertEquals(Ledger.NO_ACCOUNT, ledger.settle(pay("p2", "asha", "nobody", 1)).refused());
        assertEquals(Ledger.NO_ACCOUNT, ledger.settle(pay("p3", Ledger.BANK, "asha", 1)).refused());
        assertEquals(1000_00, balance("asha"));
        assertEquals(null, ledger.settle(pay("p4", "asha", "bilal", 1000_00)).refused());
        assertEquals(0, balance("asha"));
    }

    @Test
    void aRefusedPaymentStaysRefused() {
        ledger.settle(pay("p1", "asha", "bilal", 1000_01));
        ledger.settle(pay("p2", "bilal", "asha", 100_00));
        var again = ledger.settle(pay("p1", "asha", "bilal", 1000_01));
        assertEquals(Ledger.NO_MONEY, again.refused());
        assertTrue(again.repeated());
    }

    @Test
    void aFailureHalfwayLeavesNothingBehind() {
        assertThrows(IllegalStateException.class, () -> ledger.settle(pay("p1", "asha", "bilal", 100), () -> {
            throw new IllegalStateException("power cut");
        }));
        assertEquals(1000_00, balance("asha"));
        assertTrue(ledger.find("p1").isEmpty());
        assertFalse(ledger.settle(pay("p1", "asha", "bilal", 100)).repeated());
        assertTrue(ledger.balanced(""));
    }

    @Test
    void theSameMoneyIsNotSpentTwice() throws Exception {
        var tasks = new ArrayList<Callable<Ledger.Result>>();
        for (int i = 0; i < 12; i++) {
            var p = pay("rush" + i, "asha", "bilal", 1000_00);
            tasks.add(() -> ledger.settle(p));
        }
        assertEquals(1, together(tasks).stream().filter(r -> r.refused() == null).count());
        assertEquals(0, balance("asha"));
        assertEquals(1500_00, balance("bilal"));
    }

    @Test
    void theSamePaymentAtTheSameMomentCountsOnce() throws Exception {
        for (String to : List.of("bilal", "nobody")) {
            var p = pay("same-" + to, "asha", to, 10_00);
            var results = together(Collections.<Callable<Ledger.Result>>nCopies(12, () -> ledger.settle(p)));
            assertEquals(1, results.stream().filter(r -> !r.repeated()).count());
        }
        assertEquals(990_00, balance("asha"));
    }

    @Test
    void theSamePaymentBetweenStrangersCountsOnceToo() throws Exception {
        // Nothing is locked here, so only the payment's ID can keep them apart.
        for (int i = 0; i < 30; i++) {
            var p = pay("lost" + i, "nobody", "nobody-else", 1);
            var results = together(Collections.<Callable<Ledger.Result>>nCopies(8, () -> ledger.settle(p)));
            assertEquals(1, results.stream().filter(r -> !r.repeated()).count());
        }
    }

    @Test
    void manyPaymentsInAllDirectionsKeepTheBooksRight() throws Exception {
        var names = List.of("asha", "bilal", "chitra", "dev");
        ledger.open("chitra", "Chitra", 50_00);
        ledger.open("dev", "Dev", 0);
        var random = new Random(7);
        var tasks = new ArrayList<Callable<Integer>>();
        for (int t = 0; t < 8; t++) {
            var mine = new ArrayList<Payment>();
            for (int i = 0; i < 40; i++) {
                int from = random.nextInt(4);
                mine.add(pay("m" + t + "-" + i, names.get(from), names.get((from + 1 + random.nextInt(3)) % 4), 1 + random.nextInt(300_00)));
            }
            tasks.add(() -> {
                mine.forEach(ledger::settle);
                return 0;
            });
        }
        // Somebody checks the books all the while, and never sees half a payment.
        tasks.add(() -> {
            for (int i = 0; i < 60; i++) {
                assertTrue(ledger.balanced(""));
                assertEquals(1550_00, ledger.accounts("").stream().mapToLong(Ledger.Account::balance).sum());
            }
            return 0;
        });
        together(tasks);
        assertTrue(ledger.balanced(""));
        assertEquals(1550_00, names.stream().mapToLong(this::balance).sum());
        assertTrue(names.stream().allMatch(n -> balance(n) >= 0));
    }

    @Test
    void noticesBooksThatDoNotAddUp() {
        // The sum is still zero, but two balances don't match their entries.
        db.sql("update account set balance = balance + 1 where id = 'asha'").update();
        db.sql("update account set balance = balance - 1 where id = 'bilal'").update();
        assertFalse(ledger.balanced(""));
        db.sql("update account set balance = balance + 1 where id = 'bilal'").update();
        // Now every balance matches, but money came from nowhere.
        db.sql("update entry set paise = paise + 1 where payment_id = 'opening:asha' and account_id = 'asha'").update();
        assertFalse(ledger.balanced(""));
    }

    @Test
    void opensAnAccountOnce() {
        assertThrows(Conflict.class, () -> ledger.open("asha", "Somebody else", 5_00));
        assertThrows(Invalid.class, () -> ledger.open(Ledger.BANK, "Me", 5_00));
        assertEquals(1000_00, balance("asha"));
        assertTrue(ledger.balanced(""));
    }

    @Test
    void everyAllowedAccountCanBeOpenedWithMoney() {
        ledger.settle(pay("opening.zara", "asha", "bilal", 1_00));
        assertEquals(5_00, ledger.open("zara", "Zara", 5_00).balance());
        assertEquals(5_00, ledger.open("z".repeat(64), "Zed", 5_00).balance());
        for (String name : List.of("a\u0000b", "a\nb", "a\uD83D")) {
            assertThrows(Invalid.class, () -> ledger.open("odd", name, 0));
        }
        ledger.open("fine", "आशा 😀", 0);
    }

    @Test
    void forgetsOnlyWhatItIsToldTo() {
        ledger.openBank("x.bank");
        ledger.open("x.a", "A", 100, "x.bank");
        ledger.open("x.b", "B", 100, "x.bank");
        ledger.settle(pay("x.p", "x.a", "x.b", 50));
        assertTrue(ledger.balanced("x."));
        ledger.forget("x.");
        assertTrue(ledger.account("x.a").isEmpty());
        assertEquals(1000_00, balance("asha"));
        assertTrue(ledger.balanced(""));
    }
}
