package hisaab;

/** The ID is already used for something else. */
public class Conflict extends RuntimeException {
    public Conflict(String message) {
        super(message);
    }
}
