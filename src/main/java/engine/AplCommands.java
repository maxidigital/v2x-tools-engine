package engine;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

/**
 * Fixups and overrides are APL lines ({@code ["header.messageId=2", ...]}). The older {@code [{path, value}]} form is
 * still read (saved definitions and API clients written before APL) and becomes {@code path=value}.
 */
final class AplCommands {

    private AplCommands() {}

    static List<String> from(JsonNode n) {
        List<String> out = new ArrayList<>();
        if (n == null || n.isNull())
            return out;
        if (!n.isArray())
            throw new IllegalArgumentException("expected a list of APL lines (\"path=value\"), got " + n.getNodeType());
        for (JsonNode e : n) {
            if (e.isTextual()) {
                out.add(e.asText());
            } else if (e.isObject() && e.has("path")) {
                JsonNode v = e.get("value");
                out.add(e.get("path").asText() + "=" + (v == null || v.isNull() ? "" : v.asText()));
            } else {
                throw new IllegalArgumentException("expected an APL line (\"path=value\"), got " + e);
            }
        }
        return out;
    }
}
