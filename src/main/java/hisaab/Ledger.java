package hisaab;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;

/** The books. Everything that belongs to one payment is written in one database transaction, or not at all. */
@Component
public class Ledger {
    public static final String BANK = "bank";
    /** The colon keeps these apart from the IDs that senders can choose. */
    static final String OPENING = "opening:";
    static final String NO_MONEY = "not enough money";
    static final String NO_ACCOUNT = "no such account";

    /** @param refused why no money moved, or null
     *  @param repeated whether this payment was in the books before */
    public record Result(Payment payment, String refused, boolean repeated) {
    }

    public record Account(String id, String name, long balance) {
    }

    public record Entry(String payment, long paise) {
    }

    private final JdbcClient db;
    private final TransactionTemplate transaction;

    public Ledger(JdbcClient db, PlatformTransactionManager transactions) {
        this.db = db;
        this.transaction = new TransactionTemplate(transactions);
    }

    public Result settle(Payment p) {
        return settle(p, () -> { });
    }

    /** @param halfway runs when the money has left one account and not reached the other; tests and the demo fail here */
    public Result settle(Payment p, Runnable halfway) {
        try {
            return transaction.execute(t -> book(p, halfway));
        } catch (DuplicateKeyException e) {
            // The same ID arrived twice at the same moment and the other one won. This time it is found.
            return transaction.execute(t -> book(p, halfway));
        }
    }

    private Result book(Payment p, Runnable halfway) {
        // Always locked in the same order, so that two opposite payments cannot wait for each other.
        var accounts = db.sql("select id, name, balance from account where id in (?, ?) and not is_bank order by id for update")
                .params(p.from(), p.to()).query(Account.class).list();
        var before = find(p.id());
        if (before.isPresent()) {
            if (!before.get().payment().equals(p)) {
                throw new Conflict("Payment " + p.id() + " is already in the books with other details.");
            }
            return new Result(p, before.get().refused(), true);
        }
        String refused = null;
        if (accounts.size() < 2) {
            refused = NO_ACCOUNT;
        } else if (accounts.stream().anyMatch(a -> a.id().equals(p.from()) && a.balance() < p.paise())) {
            refused = NO_MONEY;
        }
        record(p, refused);
        if (refused == null) {
            move(p.id(), p.from(), -p.paise());
            halfway.run();
            move(p.id(), p.to(), p.paise());
        }
        return new Result(p, refused, false);
    }

    private void record(Payment p, String refused) {
        db.sql("insert into payment (id, payer, payee, paise, refused) values (?, ?, ?, ?, ?)")
                .params(p.id(), p.from(), p.to(), p.paise(), refused).update();
    }

    private void move(String payment, String account, long paise) {
        db.sql("update account set balance = balance + ? where id = ?").params(paise, account).update();
        db.sql("insert into entry (payment_id, account_id, paise) values (?, ?, ?)").params(payment, account, paise).update();
    }

    public Optional<Result> find(String payment) {
        return db.sql("select id, payer, payee, paise, refused from payment where id = ?").param(payment)
                .query((row, n) -> new Result(new Payment(row.getString(1), row.getString(2), row.getString(3), row.getLong(4)),
                        row.getString(5), true)).optional();
    }

    /** Opens an account. Its first money comes from the bank, so even that has two entries. */
    public Account open(String id, String name, long paise) {
        return open(id, name, paise, BANK);
    }

    public Account open(String id, String name, long paise, String bank) {
        Payment.checkId("id", id);
        if (id.equals(bank)) {
            throw new Invalid("\"" + bank + "\" is taken.");
        }
        if (name == null || name.isBlank() || name.length() > 80) {
            throw new Invalid("\"name\" needs 1 to 80 characters.");
        }
        if (name.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.SURROGATE)) {
            throw new Invalid("\"name\" has characters that cannot be written down.");
        }
        try {
            return transaction.execute(t -> {
                db.sql("insert into account (id, name) values (?, ?)").params(id, name).update();
                if (paise > 0) {
                    var opening = new Payment(OPENING + id, bank, id, paise);
                    record(opening, null);
                    move(opening.id(), bank, -paise);
                    move(opening.id(), id, paise);
                }
                return new Account(id, name, paise);
            });
        } catch (DuplicateKeyException e) {
            throw new Conflict("Account " + id + " already exists.");
        }
    }

    public void openBank(String id) {
        try {
            db.sql("insert into account (id, name, is_bank) values (?, 'Bank', true)").param(id).update();
        } catch (DuplicateKeyException e) {
            // It is there already.
        }
    }

    public Optional<Account> account(String id) {
        return db.sql("select id, name, balance from account where id = ? and not is_bank").param(id).query(Account.class).optional();
    }

    public List<Entry> entries(String account) {
        return db.sql("select payment_id as payment, paise from entry where account_id = ? order by seq desc limit 50")
                .param(account).query(Entry.class).list();
    }

    /** All accounts whose IDs start like this, read at one moment: no payment is seen half done. */
    public List<Account> accounts(String idsStartingWith) {
        return db.sql("select id, name, balance from account where id like ? and not is_bank order by id")
                .param(idsStartingWith + "%").query(Account.class).list();
    }

    /**
     * Whether every balance is exactly the sum of its entries and all balances together add up to zero. This has to
     * stay one statement: two would see different moments, and payments in between would look like mistakes.
     */
    public boolean balanced(String idsStartingWith) {
        return db.sql("""
                select coalesce(sum(a.balance), 0) = 0 and coalesce(sum(case when a.balance = coalesce(e.paise, 0) then 0 else 1 end), 0) = 0
                from account a left join (select account_id, sum(paise) as paise from entry where account_id like ? group by account_id) e
                  on e.account_id = a.id
                where a.id like ?""")
                .params(idsStartingWith + "%", idsStartingWith + "%").query(Boolean.class).single();
    }

    /** Removes the accounts whose IDs start like this, with everything in them. For the demo. */
    public void forget(String idsStartingWith) {
        transaction.executeWithoutResult(t -> {
            db.sql("delete from entry where account_id like ?").param(idsStartingWith + "%").update();
            db.sql("delete from payment where payer like ?").param(idsStartingWith + "%").update();
            db.sql("delete from account where id like ?").param(idsStartingWith + "%").update();
        });
    }
}
