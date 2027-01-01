package hisaab.demo;

import hisaab.Invalid;
import hisaab.Ledger;
import hisaab.Money;
import hisaab.Payment;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/**
 * One visitor's four accounts. The books are the real ones. Only the message queue is simulated: it hands each message
 * to the same code that reads from Kafka, and it can hand over a message twice, as Kafka may.
 */
class Room {
    static final List<String> NAMES = List.of("Asha", "Bilal", "Chitra", "Dev");
    private static final long[] OPENING = {1000_00, 500_00, 250_00, 0};
    private static final int LINES = 40;
    static final int MOST_PAYMENTS = 300;

    record Line(int n, String kind, String text) {
    }

    record Person(String name, String balance) {
    }

    record State(String room, boolean busy, List<Person> accounts, String total, boolean balanced, List<Line> log) {
    }

    final String id;
    final String owner;
    private final Ledger ledger;
    private final long pace;
    private final List<Line> log = new ArrayList<>();
    private volatile long lastUsed = System.nanoTime();
    private boolean busy;
    private boolean closed;
    private int payments;
    private int lines;

    Room(String id, String owner, Ledger ledger, long pace) {
        this.id = id;
        this.owner = owner;
        this.ledger = ledger;
        this.pace = pace;
    }

    /** Writes the accounts into the books. */
    void begin() {
        ledger.openBank(id + ".bank");
        for (int i = 0; i < NAMES.size(); i++) {
            ledger.open(account(i), NAMES.get(i), OPENING[i], id + ".bank");
        }
    }

    long idleNanos() {
        return System.nanoTime() - lastUsed;
    }

    private String account(int i) {
        return id + "." + NAMES.get(i).toLowerCase();
    }

    /** Null when the books are closed. */
    State state() {
        lastUsed = System.nanoTime();
        boolean working;
        List<Line> written;
        // First the log, then the money: when nothing is going on any more, the balances are the final ones.
        synchronized (this) {
            working = busy;
            written = List.copyOf(log);
        }
        var accounts = ledger.accounts(id + "."); // Asha, Bilal, Chitra, Dev: in the order of their IDs
        if (accounts.size() < NAMES.size()) {
            return null;
        }
        long total = accounts.stream().mapToLong(Ledger.Account::balance).sum();
        var people = accounts.stream().map(a -> new Person(a.name(), Money.text(a.balance()))).toList();
        return new State(id, working, people, Money.text(total), ledger.balanced(id + "."), written);
    }

    /** @return false while something else is still going on */
    boolean pay(int from, int to, long paise) {
        var p = new Payment(next(), account(from), account(to), paise);
        return run(() -> {
            say("sent", NAMES.get(from) + " pays " + NAMES.get(to) + " " + rupees(paise) + ".");
            deliver(p.write());
        });
    }

    boolean trouble(String kind) {
        return switch (kind) {
            case "twice" -> run(this::twice);
            case "rush" -> run(this::rush);
            case "crash" -> run(this::crash);
            case "damaged" -> run(this::damaged);
            default -> throw new Invalid("There is no such button.");
        };
    }

    private void twice() {
        int from = richest();
        int to = (from + 1) % NAMES.size();
        var p = new Payment(next(), account(from), account(to), small(from));
        say("sent", NAMES.get(from) + " pays " + NAMES.get(to) + " " + rupees(p.paise()) + ". The message arrives three times.");
        for (int i = 0; i < 3; i++) {
            deliver(p.write());
        }
    }

    private void rush() {
        int from = richest();
        long all = ledger.account(account(from)).orElseThrow().balance();
        say("sent", NAMES.get(from) + " has " + rupees(all) + " and tries to spend all of it five times at the same moment.");
        pause();
        var go = new CountDownLatch(1);
        var threads = new ArrayList<Thread>();
        for (int i = 0; i < 5; i++) {
            int to = (from + 1 + i % 3) % NAMES.size();
            var p = new Payment(next(), account(from), account(to), all);
            threads.add(Thread.startVirtualThread(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    return;
                }
                settle(p.write());
            }));
        }
        go.countDown();
        for (var t : threads) {
            try {
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void crash() {
        int from = richest();
        int to = (from + 1) % NAMES.size();
        var p = new Payment(next(), account(from), account(to), small(from));
        say("sent", NAMES.get(from) + " pays " + NAMES.get(to) + " " + rupees(p.paise()) + ".");
        pause();
        try {
            ledger.settle(p, () -> {
                throw new IllegalStateException("simulated crash");
            });
        } catch (IllegalStateException e) {
            say("stop", "The service crashes after taking the money from " + NAMES.get(from) + " and before giving it to "
                    + NAMES.get(to) + ". The database undoes the half-made payment.");
        }
        pause();
        say("sent", "The service is back, and the message is delivered again.");
        deliver(p.write());
    }

    private void damaged() {
        say("sent", "A message arrives with the amount \"12.5O\", with a letter O instead of a zero.");
        deliver("{\"id\":\"" + next() + "\",\"from\":\"" + account(0) + "\",\"to\":\"" + account(1) + "\",\"amount\":\"12.5O\"}");
    }

    private void deliver(String message) {
        pause();
        settle(message);
    }

    /** What the Kafka listener does, with the outcome written down for the visitor. */
    private void settle(String message) {
        try {
            var result = ledger.settle(Payment.read(message));
            if (result.repeated()) {
                say("again", "This payment is in the books already. Nothing is moved.");
            } else if (result.refused() != null) {
                say("refused", result.refused().substring(0, 1).toUpperCase() + result.refused().substring(1) + ".");
            } else {
                say("done", rupees(result.payment().paise()) + " moved.");
            }
        } catch (Invalid e) {
            say("aside", "A person has to look at this. " + e.getMessage());
        }
    }

    private int richest() {
        int best = 0;
        long most = -1;
        for (int i = 0; i < NAMES.size(); i++) {
            long balance = ledger.account(account(i)).orElseThrow().balance();
            if (balance > most) {
                most = balance;
                best = i;
            }
        }
        return best;
    }

    /** ₹100, or less when there is less. The four always hold ₹1,750 together, so the richest has enough. */
    private long small(int from) {
        return Math.min(100_00, ledger.account(account(from)).orElseThrow().balance());
    }

    private synchronized String next() {
        return id + ".p" + ++payments;
    }

    private boolean run(Runnable what) {
        synchronized (this) {
            if (busy || closed) {
                return false;
            }
            if (payments >= MOST_PAYMENTS) {
                throw new Rooms.Full(409, "These books are full. Start with new ones.");
            }
            busy = true;
        }
        lastUsed = System.nanoTime();
        Thread.startVirtualThread(() -> {
            try {
                what.run();
            } finally {
                boolean last;
                synchronized (this) {
                    busy = false;
                    last = closed;
                }
                if (last) {
                    ledger.forget(id + ".");
                }
            }
        });
        return true;
    }

    private synchronized void say(String kind, String text) {
        log.add(new Line(++lines, kind, text));
        if (log.size() > LINES) {
            log.removeFirst();
        }
    }

    private void pause() {
        try {
            Thread.sleep(pace);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String rupees(long paise) {
        return "₹%,d.%02d".formatted(paise / 100, paise % 100);
    }

    /** Removes the accounts, or leaves that to what is still going on. Nothing waits here: many waiting rooms would stop the server. */
    void close() {
        synchronized (this) {
            closed = true;
            if (busy) {
                return;
            }
        }
        ledger.forget(id + ".");
    }
}
