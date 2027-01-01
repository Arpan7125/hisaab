package hisaab;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MoneyTest {
    @ParameterizedTest
    @CsvSource({"0,0", "12,1200", "12.50,1250", "0.01,1", "10000000.00,1000000000"})
    void readsRupees(String text, long paise) {
        assertEquals(paise, Money.paise(text));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " 1", "1.5", "1.005", "-1", "+1", "1,200", "1e3", "01", ".5", "5.", "NaN", "१२", "12.5O", "10000000.01", "99999999999999999999"})
    void refusesAnythingElse(String text) {
        assertThrows(Invalid.class, () -> Money.paise(text));
    }

    @Test
    void writesRupees() {
        assertEquals("-0.05", Money.text(-5));
        assertEquals("1000.00", Money.text(100_000));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "[]", "{", "{} {}",
            "{\"id\":\"p\",\"from\":\"a\",\"to\":\"b\",\"amount\":0.1}",
            "{\"id\":\"p\",\"from\":\"a\",\"to\":\"a\",\"amount\":\"1\"}",
            "{\"id\":\"p\",\"from\":\"a\",\"to\":\"b\",\"amount\":\"0\"}",
            "{\"id\":\"p q\",\"from\":\"a\",\"to\":\"b\",\"amount\":\"1\"}",
            "{\"id\":\"p\",\"from\":\"a\",\"to\":\"b\",\"amount\":\"1\",\"amount\":\"9\"}"})
    void refusesBadMessages(String json) {
        assertThrows(Invalid.class, () -> Payment.read(json));
        assertThrows(Invalid.class, () -> Payment.read(null));
    }

    @Test
    void readsWhatItWrites() {
        var payment = new Payment("p1", "asha", "bilal", 1250);
        assertEquals(payment, Payment.read(payment.write()));
    }
}
