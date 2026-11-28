package engine;

/**
 * One APL command, parsed (see {@code v2x-tools-docs/APL.md}):
 * <pre>
 *   path=value                      assignment (the value may be "quoted text", {} or [])
 *   path REMOVE                     an optional field absent / a list item taken out
 *   path EXTENSION uper:0180a0      an unknown extension addition (open type bytes, with their encoding)
 *   # comment                       ignored (also empty lines)
 * </pre>
 * Reserved words are upper case: ASN.1 field and value names start with a lower-case letter (X.680), so they
 * cannot clash. Paths never contain {@code =}, spaces or quotes, so the first {@code =} ends the path.
 */
final class AplCommand {

    enum Op { SET, REMOVE, EXTENSION }

    final Op op;
    final String path;      // "" = the root (only for EXTENSION)
    final String value;     // SET: the value (unquoted and unescaped when quoted); EXTENSION: "uper:…"
    final boolean quoted;   // SET: the value was written between quotes (a text)

    private AplCommand(Op op, String path, String value, boolean quoted) {
        this.op = op;
        this.path = path;
        this.value = value;
        this.quoted = quoted;
    }

    static AplCommand set(String path, String value, boolean quoted) {
        return new AplCommand(Op.SET, path, value, quoted);
    }

    /** True for lines that carry no command (empty, or a {@code #} comment). */
    static boolean isBlank(String line) {
        String t = line == null ? "" : line.trim();
        return t.isEmpty() || t.startsWith("#");
    }

    /** Parses one non-blank command. Throws {@link PathResolver.PathException} with a readable message. */
    static AplCommand parse(String line) {
        String t = line.trim();
        int eq = t.indexOf('=');
        if (eq >= 0) {
            String path = t.substring(0, eq).trim();
            if (path.isEmpty())
                throw new PathResolver.PathException("missing path before '='");
            if (path.matches(".*\\s.*"))
                throw new PathResolver.PathException("a path has no spaces: '" + path + "'");
            String raw = t.substring(eq + 1).trim();
            if (raw.startsWith("\""))
                return set(path, unquote(raw), true);
            if (raw.isEmpty())
                throw new PathResolver.PathException("missing value after '" + path + "=' (an empty text is \"\")");
            return set(path, raw, false);
        }
        String[] w = t.split("\\s+");
        if (w.length == 1 && w[0].equals("EXTENSION"))
            throw new PathResolver.PathException("EXTENSION needs the extension's bytes, e.g. 'EXTENSION uper:0180a0'");
        if (w.length == 2 && w[0].equals("EXTENSION"))           // at the root
            return new AplCommand(Op.EXTENSION, "", w[1], false);
        if (w.length == 2 && w[1].equals("REMOVE"))
            return new AplCommand(Op.REMOVE, w[0], null, false);
        if (w.length == 3 && w[1].equals("EXTENSION"))
            return new AplCommand(Op.EXTENSION, w[0], w[2], false);
        if (w.length >= 2 && w[1].equalsIgnoreCase("REMOVE"))
            throw new PathResolver.PathException("reserved words are upper case: '" + w[0] + " REMOVE'");
        throw new PathResolver.PathException("expected 'path=value' or 'path REMOVE', got '" + t + "'");
    }

    /** {@code "Gran \"Via\""} → {@code Gran "Via"}. Escapes as in JSON; nothing may follow the closing quote. */
    static String unquote(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        int k = 1;
        while (k < raw.length()) {
            char c = raw.charAt(k);
            if (c == '"') {
                if (!raw.substring(k + 1).isBlank())
                    throw new PathResolver.PathException("unexpected text after the closing quote: " + raw);
                return sb.toString();
            }
            if (c == '\\') {
                if (k + 1 >= raw.length()) break;
                char n = raw.charAt(++k);
                switch (n) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'u' -> {
                        if (k + 4 >= raw.length())
                            throw new PathResolver.PathException("incomplete \\u escape in " + raw);
                        sb.append((char) Integer.parseInt(raw.substring(k + 1, k + 5), 16));
                        k += 4;
                    }
                    default -> throw new PathResolver.PathException("unknown escape '\\" + n + "' in " + raw);
                }
            } else {
                sb.append(c);
            }
            k++;
        }
        throw new PathResolver.PathException("missing closing quote: " + raw);
    }

    /** The text escaped for an APL line (JSON rules: quote, backslash, control characters). */
    static String quote(String v) {
        StringBuilder sb = new StringBuilder(v.length() + 8).append('"');
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.append('"').toString();
    }
}
