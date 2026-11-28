package engine;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

/** Per-request generation options (the body of POST /engine/generate). */
public class GenerateOptions {
    /** Output: UPER (default), WER, JER, XER or APL (raw APL text). */
    public String format = "UPER";
    /**
     * What the overrides apply to: {@code minimal} (default: only mandatory fields, minimal values) · {@code random} (a
     * typical message) · {@code full} (every optional field once, one item per list) · or a payload with its encoding
     * prefix ({@code uper:0202…}, {@code wer:…}, {@code jer:{…}}, {@code xer:<…>}), to modify it. The load fixups apply
     * over minimal/random/full, not over a payload (a payload says what it says).
     */
    public String base;
    /** Older name of {@link #base} (MINIMAL | RANDOM | FULL). */
    public String content;
    /** Also return the raw APL of the result (an extra encode: only when asked). */
    public boolean withApl;

    private List<String> overrides = new ArrayList<>();

    /** One-shot APL lines applied after the fixups, in order (the last one wins). */
    public List<String> getOverrides() { return overrides; }

    @JsonSetter("overrides")
    public void setOverrides(JsonNode n) { overrides = AplCommands.from(n); }

    public void overrides(List<String> lines) { overrides = lines == null ? new ArrayList<>() : lines; }
}
