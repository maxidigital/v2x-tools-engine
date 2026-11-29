package engine;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

/**
 * The body of {@code POST /engine/run} (see {@code v2x-tools-docs/APL.md}, "Paso 4"): where the message starts, the
 * APL commands, and the output. One of {@code create} or {@code payload}+{@code from}; {@code to} always.
 */
public class RunOptions {
    /** A new message: {@code minimal}, {@code random} or {@code full}. The load fixups apply to it. */
    public String create;
    /** An existing message, clean (no prefix): UPER/WER as hex, JER/XER/APL as text. No fixups. */
    public String payload;
    /** The payload's format: UPER, WER, JER, XER or APL. */
    public String from;
    /** The output: UPER, WER, JER, XER or APL. Required. */
    public String to;
    /** Also return the raw APL of the result. */
    public boolean withApl;
    /** On a decode failure of a UPER payload, also return the bit-level breakdown of what was read. */
    public boolean diagnose;

    private List<String> commands = new ArrayList<>();

    /** Raw APL commands applied in order (after the fixups when {@code create}). */
    public List<String> getCommands() { return commands; }

    @JsonSetter("commands")
    public void setCommands(JsonNode n) { commands = AplCommands.from(n); }
}
