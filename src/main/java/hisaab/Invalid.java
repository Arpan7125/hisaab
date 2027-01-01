package hisaab;

/** What was sent makes no sense, and sending it again will not help. */
public class Invalid extends RuntimeException {
    public Invalid(String message) {
        super(message);
    }
}
