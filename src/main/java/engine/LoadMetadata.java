package engine;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

/** Metadata envelope passed alongside the tree at load: human description + sticky fixups (APL lines). */
public class LoadMetadata {
    public String description;
    /** null/"standard" = X.691 (default); "asn1c" = encode like asn1c/Vanetza (see {@link Asn1cCompat}). */
    public String compat;

    private List<String> fixups = new ArrayList<>();

    /** APL lines applied before the overrides of every generate (over minimal/random/full; never in convert). */
    public List<String> getFixups() { return fixups; }

    @JsonSetter("fixups")
    public void setFixups(JsonNode n) { fixups = AplCommands.from(n); }
}
