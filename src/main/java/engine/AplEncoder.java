package engine;

import a.codecs.Constraints;
import a.codecs.Encoder;
import a.codecs.uper.OpenType;
import a.enums.Encoding;
import a.interfaces.Extendable;
import a.messages.Payload;
import i.WindException;
import java.util.ArrayList;
import java.util.List;

/**
 * Raw APL encoder: the message as one {@code path=value} line per value of its JER, flattened (see
 * {@code v2x-tools-docs/APL.md}). Same walk and same omission rules as wind's {@code JSONEncoder} (a field is written
 * when it is mandatory or present; an absent extension addition is not), and the same constraint checks, so APL fails
 * exactly when JER fails. On top of JER:
 * <ul>
 * <li>present but empty: {@code path={}} (a SEQUENCE with nothing written inside) and {@code path=[]} (an empty
 * list), so that the lines rebuild the same message over {@code minimal};</li>
 * <li>unknown extension additions (a payload from a newer version than the definition): one line each,
 * {@code path EXTENSION uper:<hex>}, which JER cannot carry.</li>
 * </ul>
 * One form per value: INTEGER the encoded number, ENUMERATED the identifier, BOOLEAN TRUE/FALSE, NULL, BIT STRING
 * the bits, OCTET STRING lower-case hex, text quoted.
 */
final class AplEncoder implements Encoder {

    private final List<String> lines = new ArrayList<>();
    private String path = "";
    private boolean verbose;

    /** The raw APL lines of {@code e}. */
    static List<String> lines(i.Element e) throws WindException {
        AplEncoder enc = new AplEncoder();
        enc.put(e);
        return enc.lines;
    }

    /** The raw APL of {@code e} as text, one line per command. */
    static String text(i.Element e) throws WindException {
        return String.join("\n", lines(e));
    }

    private void line(String value) {
        lines.add(path + "=" + value);
    }

    private String enter(String step) {
        String before = path;
        path = path.isEmpty() ? step : path + "." + step;
        return before;
    }

    @Override
    public void putSequence(i.Sequence s) throws WindException {
        int before = lines.size();
        for (int k = 0; k < s.length(); k++) {
            i.Field f = s.field(k);
            if ((!f.isOptional() && f.extGroup() == 0) || f.isPresent()) {   // as JSONEncoder
                String back = enter(f.getFieldName());
                put(f.getElement());
                path = back;
            }
        }
        if (s instanceof Extendable ext)
            for (OpenType ot : ext.openTypeContainer())
                if (ot.getData() != null)
                    lines.add((path.isEmpty() ? "" : path + " ") + "EXTENSION " + prefix(ot.getEncoding()) + ":"
                            + hex(ot.getData()));
        if (lines.size() == before && !path.isEmpty())
            line("{}");
    }

    @Override
    public void putChoice(i.Choice c) throws WindException {
        int k = c.getChoiceIndex();
        if (k < 0 || k >= c.length())
            throw new WindException("'%s' carries a CHOICE alternative unknown to this definition: it cannot be written "
                    + "as APL (decode it with a newer version of the message)", path.isEmpty() ? c.name() : path);
        i.Field f = c.field(k);
        String back = enter(f.getFieldName());
        put(f.getElement());
        path = back;
    }

    @Override
    public void putSequenceOf(i.SequenceOf s) throws WindException {
        Constraints.sequenceOf(s);
        if (s.getSize() == 0) {
            line("[]");
            return;
        }
        String back = path;
        for (int k = 0; k < s.getSize(); k++) {
            path = back + "[" + k + "]";
            put(s.getElement(k));
        }
        path = back;
    }

    @Override
    public void putInteger(i.Integer n) throws WindException {
        Constraints.numerical(n);
        line(Long.toString(n.getValue()));
    }

    @Override
    public void putDouble(i.Double d) throws WindException {
        Constraints.numerical(d);
        line(Long.toString((long) (d.getValue() * d.scalarOperand())));   // the encoded integer, as JSONEncoder
    }

    @Override
    public void putFloat(i.Float f) throws WindException {
        Constraints.numerical(f);
        line(Long.toString((long) (f.getValue() * f.scalarOperand())));
    }

    @Override
    public void putEnumerated(i.Enumerated e) throws WindException {
        Constraints.enumerated(e);
        line(Constraints.label(e));
    }

    @Override
    public void putBoolean(i.Boolean b) {
        line(b.isValue() ? "TRUE" : "FALSE");
    }

    @Override
    public void putNull(i.Null n) {
        line("NULL");
    }

    @Override
    public void putBitString(i.BitString b) throws WindException {
        Constraints.bitString(b);
        StringBuilder sb = new StringBuilder(b.getLength());
        for (int k = 0; k < b.getLength(); k++)
            sb.append(b.get(k) ? '1' : '0');
        line(sb.toString());
    }

    @Override
    public void putOctetString(i.OctetString o) throws WindException {
        Constraints.octetString(o);
        StringBuilder sb = new StringBuilder(o.getLength() * 2);
        for (int k = 0; k < o.getLength(); k++)
            sb.append(String.format("%02x", o.getValue(k)));
        line(sb.toString());
    }

    @Override
    public void putText(i.Text t) throws WindException {
        Constraints.text(t);
        line(AplCommand.quote(t.getValue()));
    }

    static String prefix(Encoding enc) {
        if (enc == Encoding.UPER) return "uper";
        if (enc == Encoding.WER) return "wer";
        return String.valueOf(enc).toLowerCase(java.util.Locale.ROOT);
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    // ---- the rest of the Encoder interface: not a byte encoder ----

    @Override
    public void putInteger(long min, long max, long value) {
        throw new UnsupportedOperationException("APL has no bare integers");
    }

    @Override
    public void clear() {
        lines.clear();
        path = "";
    }

    @Override
    public Payload getPayload() {
        throw new UnsupportedOperationException("APL is text lines: use AplEncoder.lines/text");
    }

    @Override
    public String printBuffer() {
        return String.join("\n", lines);
    }

    @Override
    public void setVerbose(boolean verbose) {
        this.verbose = verbose;
    }

    @Override
    public boolean getVerbose() {
        return verbose;
    }
}
