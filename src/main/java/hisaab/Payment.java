package hisaab;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;
import java.util.regex.Pattern;

/** A request to move money. The ID is chosen by the sender and stays the same when the request is repeated. */
public record Payment(String id, String from, String to, long paise) {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    public Payment {
        checkId("from", from);
        checkId("to", to);
        if (from.equals(to)) {
            throw new Invalid("A payment needs two different accounts.");
        }
        if (paise <= 0) {
            throw new Invalid("A payment has to move some money.");
        }
    }

    static void checkId(String field, String id) {
        if (id == null || !ID.matcher(id).matches()) {
            throw new Invalid("\"" + field + "\" needs 1 to 64 letters, digits, dots, dashes or underscores.");
        }
    }

    public static Payment read(String json) {
        JsonNode node = parse(json);
        only(node, 4);
        checkId("id", text(node, "id"));
        return new Payment(text(node, "id"), text(node, "from"), text(node, "to"), Money.paise(text(node, "amount")));
    }

    /** An unknown field may change the meaning, as "currency" would, so it is not passed over in silence. */
    static void only(JsonNode node, int fields) {
        if (node.size() > fields) {
            throw new Invalid("There are fields here that this service does not know.");
        }
    }

    public String write() {
        return JSON.writeValueAsString(Map.of("id", id, "from", from, "to", to, "amount", Money.text(paise)));
    }

    public static JsonNode parse(String json) {
        try {
            JsonNode node = json == null ? null : JSON.readTree(json);
            if (node != null && node.isObject()) {
                return node;
            }
        } catch (JacksonException e) {
            // The same answer as for JSON of another kind.
        }
        throw new Invalid("This is not a JSON object.");
    }

    /** Only text counts: a JSON number such as 0.1 may already have lost its exact value on the way. */
    public static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isString()) {
            throw new Invalid("\"" + field + "\" is missing or is not text.");
        }
        return value.stringValue();
    }
}
