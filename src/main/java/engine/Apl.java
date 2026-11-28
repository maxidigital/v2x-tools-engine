package engine;

import a.codecs.uper.OpenType;
import a.codecs.wer.WEROpenType;
import a.enums.Encoding;
import a.interfaces.Extendable;
import i.WindException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Applies APL commands to a message, in order (the last one wins). Every failing command is reported, with its line
 * number, and the others still apply, so a caller fixes them all in one retry.
 *
 * <p>{@code REMOVE}: wind can make a field present but not absent again, and a list can grow but not shrink. So a
 * REMOVE writes the message as raw APL, drops the lines of what is removed (renumbering the list items after it) and
 * rebuilds the message over {@code minimal}: raw APL rebuilds exactly the same message (that is its contract).
 */
final class Apl {

    private Apl() {}

    /** One failing command: {@code line} is 1-based, the position in the list given. */
    record LineError(int line, String message) {}

    /** All the failing commands of one call. */
    static final class AplException extends RuntimeException {
        final List<LineError> errors;

        AplException(List<LineError> errors, int total) {
            super(summary(errors, total));
            this.errors = errors;
        }

        private static String summary(List<LineError> errors, int total) {
            if (errors.size() == 1)
                return total == 1 ? errors.get(0).message() : "line " + errors.get(0).line() + ": " + errors.get(0).message();
            StringBuilder sb = new StringBuilder(errors.size() + " of " + total + " lines failed (the others are fine):");
            for (LineError e : errors) sb.append("\nline ").append(e.line()).append(": ").append(e.message());
            return sb.toString();
        }
    }

    /** The message after the commands, and the encodings of the unknown extensions they added. */
    record Result(i.Sequence message, Set<Encoding> extensionEncodings) {}

    /**
     * Applies {@code lines} to {@code root}. {@code minimal} builds a fresh minimal message (for REMOVE); {@code init}
     * gets every element a path brings into existence. Throws {@link AplException} if any command fails.
     */
    static Result apply(i.Sequence root, List<String> lines, Supplier<i.Sequence> minimal, Consumer<i.Element> init) {
        Set<Encoding> encodings = EnumSet.noneOf(Encoding.class);
        if (lines == null || lines.isEmpty())
            return new Result(root, encodings);
        List<LineError> errors = new ArrayList<>();
        for (int k = 0; k < lines.size(); k++) {
            String text = lines.get(k);
            if (AplCommand.isBlank(text))
                continue;
            try {
                if (text.indexOf('\n') >= 0)
                    throw new PathResolver.PathException("one command per line (a line break inside a text is \\n)");
                AplCommand line = AplCommand.parse(text);
                switch (line.op) {
                    case SET -> PathResolver.apply(root, line.path, line.value, init);
                    case EXTENSION -> encodings.add(extension(root, line, init));
                    case REMOVE -> root = remove(root, line.path, minimal, init);
                }
            } catch (PathResolver.PathException e) {
                errors.add(new LineError(k + 1, e.getMessage()));
            }
        }
        if (!errors.isEmpty())
            throw new AplException(errors, (int) lines.stream().filter(l -> !AplCommand.isBlank(l)).count());
        return new Result(root, encodings);
    }

    /** Raw APL text (one command per line, as {@code convert from=APL} receives it) as a list of commands. */
    static List<String> split(String text) {
        List<String> out = new ArrayList<>();
        for (String l : text.split("\\r?\\n", -1)) out.add(l);
        return out;
    }

    // ---- EXTENSION ----

    private static Encoding extension(i.Sequence root, AplCommand line, Consumer<i.Element> init) {
        i.Element target = line.path.isEmpty() ? root : PathResolver.navigate(root, line.path, init);
        if (!(target instanceof Extendable ext) || !(target instanceof i.Sequence))
            throw new PathResolver.PathException("'" + label(line.path) + "' is not an extensible SEQUENCE: it takes no EXTENSION");
        String v = line.value;
        int colon = v.indexOf(':');
        String prefix = colon < 0 ? "" : v.substring(0, colon).trim().toLowerCase(java.util.Locale.ROOT);
        String hex = colon < 0 ? v : v.substring(colon + 1).trim();
        if (!hex.matches("([0-9A-Fa-f]{2})+"))
            throw new PathResolver.PathException("EXTENSION takes the bytes as hex with their encoding, e.g. 'uper:0180a0', got '" + v + "'");
        byte[] bytes = java.util.HexFormat.of().parseHex(hex);
        switch (prefix) {
            case "uper" -> {
                ext.openTypeContainer().add(OpenType.openTypeUPER(bytes));
                return Encoding.UPER;
            }
            case "wer" -> {
                ext.openTypeContainer().add(WEROpenType.fromData(bytes));
                return Encoding.WER;
            }
            case "aper" -> throw new PathResolver.PathException("APER is not supported yet");
            case "" -> throw new PathResolver.PathException("EXTENSION bytes need their encoding as a prefix, e.g. 'uper:" + hex + "'");
            default -> throw new PathResolver.PathException("EXTENSION bytes are uper: or wer:, got '" + prefix + ":'");
        }
    }

    // ---- REMOVE ----

    private static i.Sequence remove(i.Sequence root, String path, Supplier<i.Sequence> minimal, Consumer<i.Element> init) {
        String canon = PathResolver.locateRemovable(root, path);
        if (canon == null)
            return root;                                   // not there: nothing to remove
        List<String> raw;
        try {
            raw = AplEncoder.lines(root);
        } catch (WindException e) {
            throw new PathResolver.PathException("cannot remove '" + path + "': the message is not valid so far ("
                    + EngineService.clean(e) + ")");
        }
        List<String> kept = drop(raw, canon);
        i.Sequence fresh = minimal.get();
        try {
            return apply(fresh, kept, minimal, init).message();
        } catch (AplException e) {
            throw new PathResolver.PathException("cannot remove '" + path + "': " + e.getMessage());
        }
    }

    /**
     * The raw lines without those of {@code canon} (a field, or a list item {@code list[n]}, whose later items move
     * one up). What stays present but empty gets its {@code {}} / {@code []} line.
     */
    static List<String> drop(List<String> raw, String canon) {
        List<String> out = new ArrayList<>();
        boolean item = canon.endsWith("]");
        String list = item ? canon.substring(0, canon.lastIndexOf('[')) : null;
        int n = item ? Integer.parseInt(canon.substring(canon.lastIndexOf('[') + 1, canon.length() - 1)) : -1;
        for (String l : raw) {
            String p = pathOf(l);
            if (under(p, canon))
                continue;
            if (item && p.startsWith(list + "[")) {
                int close = p.indexOf(']', list.length());
                int m = Integer.parseInt(p.substring(list.length() + 1, close));
                if (m > n) l = list + "[" + (m - 1) + "]" + l.substring(close + 1);
            }
            out.add(l);
        }
        String parent = item ? list : parentOf(canon);
        if (!parent.isEmpty() && out.stream().noneMatch(l -> under(pathOf(l), parent)))
            out.add(parent + (item ? "=[]" : "={}"));
        return out;
    }

    /** The path of a raw line ({@code a.b=1} → {@code a.b}; {@code a EXTENSION uper:..} → {@code a}). */
    private static String pathOf(String line) {
        int eq = line.indexOf('=');
        int ext = line.indexOf("EXTENSION ");
        if (ext >= 0 && (eq < 0 || ext < eq))
            return line.substring(0, ext).trim();
        return eq < 0 ? line.trim() : line.substring(0, eq);
    }

    /** {@code p} is {@code canon} or something inside it. */
    private static boolean under(String p, String canon) {
        if (!p.startsWith(canon)) return false;
        if (p.length() == canon.length()) return true;
        char c = p.charAt(canon.length());
        return c == '.' || c == '[';
    }

    private static String parentOf(String canon) {
        int dot = canon.lastIndexOf('.');
        return dot < 0 ? "" : canon.substring(0, dot);
    }

    private static String label(String path) {
        return path.isEmpty() ? "the message" : path;
    }
}
