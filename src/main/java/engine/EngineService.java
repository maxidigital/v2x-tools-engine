package engine;

import a.enums.Encoding;
import a.enums.RandomSize;
import a.messages.Payload;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.dlr.ts.v2x.commons.translators.MessagesApp;
import de.dlr.ts.v2x.wind_generic.WindGeneric;
import de.dlr.ts.v2x.wind_model.MessageDefinition;
import de.dlr.ts.v2x.wind_model.WindMessageCodec;
import i.WindException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import wind_parser.i.ParserSequence;

/**
 * The V2X core, as a universal codec. Holds a content-addressed cache of compiled definitions keyed by
 * {@code engineId = hash(tree + metadata)} (no users, no messageId routing). Each loaded definition keeps
 * a factory (build a fresh generic instance), a human description, and its sticky fixups. convert/generate
 * take the engineId explicitly. This is the only place that touches "wind".
 */
@Service
public class EngineService {

    private final WindMessageCodec codec = new WindMessageCodec();
    private final ObjectMapper mapper = new ObjectMapper();
    // MessagesApp holds mutable per-operation state (randomizers, etc.) -> one per thread, reused.
    private final ThreadLocal<MessagesApp> mapp = ThreadLocal.withInitial(MessagesApp::create);

    private final Map<String, CachedDef> cache = new ConcurrentHashMap<>();

    /** Evict a loaded definition after this many minutes with no convert/generate touching it. */
    @Value("${engine.cache.ttl-minutes:60}")
    private long ttlMinutes;

    private static final class CachedDef {
        final Supplier<i.Sequence> factory;   // builds a fresh generic instance
        final String description;
        final List<String> fixups;                // APL lines
        volatile long lastAccessMs = System.currentTimeMillis();   // reset on each access; drives the idle TTL
        CachedDef(Supplier<i.Sequence> factory, String description, List<String> fixups) {
            this.factory = factory;
            this.description = description;
            this.fixups = fixups;
        }
    }

    // ---------------- load ----------------

    /** Compiles (tree + metadata) and caches it under engineId = hash(tree+metadata); returns engineId. */
    public String load(String treeJson, String metadataJson) {
        LoadMetadata meta = parseMetadata(metadataJson);
        String engineId = sha256(treeJson + "\n" + (metadataJson == null ? "" : metadataJson));
        cache.computeIfAbsent(engineId, k -> compile(treeJson, meta));
        return engineId;
    }

    private CachedDef compile(String treeJson, LoadMetadata meta) {
        if (meta.compat != null && !meta.compat.isBlank() && !"standard".equalsIgnoreCase(meta.compat)) {
            if (!Asn1cCompat.ASN1C.equalsIgnoreCase(meta.compat.trim()))
                throw new IllegalArgumentException("unknown compat '" + meta.compat + "' (standard | asn1c)");
            treeJson = Asn1cCompat.apply(treeJson, mapper);
        }
        MessageDefinition def = codec.parse(treeJson);
        final ParserSequence root = def.rootSequence();
        Supplier<i.Sequence> factory = () -> WindGeneric.build(root);

        List<String> fixups = meta.getFixups() != null ? meta.getFixups() : List.of();
        CachedDef cd = new CachedDef(factory, meta.description, fixups);
        if (!fixups.isEmpty()) {
            // fail-fast: apply the fixups to a minimal sample now, not at generate time.
            try {
                Apl.apply(minimal(cd), fixups, () -> minimal(cd), this::initialize);
            } catch (Apl.AplException | PathResolver.PathException e) {
                throw new IllegalArgumentException("invalid fixups: " + e.getMessage());
            }
        }
        return cd;
    }

    public List<Loaded> loaded() {
        List<Loaded> out = new ArrayList<>();
        cache.forEach((id, cd) -> out.add(new Loaded(id, cd.description)));
        return out;
    }

    public boolean evict(String engineId) {
        return cache.remove(engineId) != null;
    }

    /** Fetches a loaded def and marks it just-used (resets its idle TTL). Null if not loaded. */
    private CachedDef access(String engineId) {
        CachedDef cd = cache.get(engineId);
        if (cd != null) cd.lastAccessMs = System.currentTimeMillis();
        return cd;
    }

    /**
     * Evicts definitions idle longer than the TTL, freeing memory. Safe: a later request for an evicted
     * engineId yields {@code engineNotFound}, and the hub reloads the same (deterministic) engineId and retries.
     */
    @Scheduled(fixedDelayString = "${engine.cache.sweep-ms:600000}")
    void sweepIdle() {
        long cutoff = System.currentTimeMillis() - ttlMinutes * 60_000L;
        cache.entrySet().removeIf(e -> e.getValue().lastAccessMs < cutoff);
    }

    // ---------------- convert ----------------

    /** Converts a payload using the definition identified by engineId. The caller says which (no routing). */
    public EngineResult convert(String engineId, byte[] payload, boolean binaryIn, String from, String to) {
        return convert(engineId, payload, binaryIn, from, to, false);
    }

    /**
     * Converts between UPER, WER, JER, XER and APL (raw APL text: rebuilt over minimal on input). With {@code withApl}
     * the raw APL of the message comes along with the output.
     */
    public EngineResult convert(String engineId, byte[] payload, boolean binaryIn, String from, String to, boolean withApl) {
        CachedDef cd = access(engineId);
        if (cd == null)
            return EngineResult.engineNotFound(engineId);
        boolean aplIn = isApl(from), aplOut = isApl(to);
        Encoding fromEnc = aplIn ? null : encoding(from);
        Encoding toEnc = aplOut ? null : encoding(to);
        if ((!aplIn && fromEnc == null) || (!aplOut && toEnc == null))
            return EngineResult.decodeError("unsupported format conversion: " + from + " -> " + to);
        try {
            i.Sequence seq;
            if (aplIn) {
                if (binaryIn)
                    return EngineResult.decodeError("APL is text, not binary");
                Apl.Result r = Apl.apply(minimal(cd), Apl.split(new String(payload, StandardCharsets.UTF_8)),
                        () -> minimal(cd), this::initialize);
                seq = r.message();
                checkExtensions(r, toEnc);
            } else {
                Payload in = binaryIn
                        ? Payload.create(payload, fromEnc)
                        : Payload.create(new String(payload, StandardCharsets.UTF_8), fromEnc);
                seq = cd.factory.get();
                try {
                    seq = mapp.get().decode(seq, in);
                } catch (WindException | RuntimeException e) {
                    return EngineResult.decodeError(decodeFailure(cd, in, fromEnc, e));
                }
            }
            return output(seq, toEnc, withApl);
        } catch (Apl.AplException e) {
            return EngineResult.aplError(e);
        } catch (WindException | RuntimeException e) {
            return EngineResult.decodeError(clean(e));
        }
    }

    /** The message in {@code enc} (null = APL), plus its raw APL when asked. */
    private EngineResult output(i.Sequence seq, Encoding enc, boolean withApl) throws WindException {
        if (enc == null)
            return EngineResult.ok(AplEncoder.text(seq));
        String data = format(mapp.get().encode(seq, enc), enc);
        return EngineResult.ok(data, withApl ? AplEncoder.text(seq) : null);
    }

    /**
     * Unknown extensions added by APL keep the bytes of the encoding they came in (an open type): they can only be
     * written back in that encoding. JER/XER cannot carry them (as when decoding: they are left out).
     */
    private static void checkExtensions(Apl.Result r, Encoding to) {
        if (to == null || r.extensionEncodings().isEmpty() || !(to == Encoding.UPER || to == Encoding.WER))
            return;
        for (Encoding e : r.extensionEncodings())
            if (e != to)
                throw new PathResolver.PathException("the message has an unknown extension in " + AplEncoder.prefix(e)
                        + ": it cannot be written as " + to);
    }

    /**
     * A failed decode, explained. For UPER the bit-level tracer re-reads the payload and says which field broke and
     * why ("invalid value while decoding X (field starts at bit S): ..."), instead of a bare Java exception.
     */
    private String decodeFailure(CachedDef cd, Payload in, Encoding fromEnc, Exception e) {
        if (fromEnc == Encoding.UPER) {
            try {
                byte[] bytes = in.getBytes();
                if (bytes != null && bytes.length > 0) {
                    String why = a.codecs.uper.PERDecoder.trace(cd.factory.get(), bytes).error();
                    if (why != null && !why.isBlank()) return why;
                }
            } catch (RuntimeException ignored) { /* fall back to the codec's own message */ }
        }
        String m = clean(e);
        boolean jdk = e.getClass().getName().startsWith("java.") || String.valueOf(e.getMessage()).startsWith("java.");
        return jdk ? "invalid " + fromEnc + " payload: it does not match the message definition (" + m + ")" : m;
    }

    /** The exception's message without a leading Java class name ("java.lang.Foo: msg" → "msg"). */
    static String clean(Throwable e) {
        String m = e.getMessage();
        if (m == null || m.isBlank()) return "invalid payload (" + e.getClass().getSimpleName() + ")";
        String c = m.replaceFirst("^(?:[a-z_$][\\w$]*\\.)+[A-Z][\\w$]*(?:Exception|Error)(?::\\s*|$)", "").trim();
        return c.isEmpty() ? "invalid payload" : c;
    }

    // ---------------- diagnose ----------------

    /**
     * Bit-level breakdown of a UPER payload: every read of the decoder with its absolute bit range, field path,
     * kind and value. A malformed payload is still {@code ok}: the partial breakdown plus the error (and where it
     * happened) is exactly what diagnosing needs. {@code data} = JSON
     * {@code {payloadBits, decodedBits, trailingBits, error?, failurePath?, failureBit?, entries[], decoded?}}.
     */
    public EngineResult diagnose(String engineId, byte[] payload, boolean binaryIn, String from) {
        CachedDef cd = access(engineId);
        if (cd == null)
            return EngineResult.engineNotFound(engineId);
        if (from != null && !from.isBlank() && !"UPER".equalsIgnoreCase(from.trim()))
            return EngineResult.decodeError("diagnose supports UPER only (got " + from + ")");
        try {
            byte[] bytes = binaryIn
                    ? payload
                    : Payload.create(new String(payload, StandardCharsets.UTF_8).trim(), Encoding.UPER).getBytes();
            if (bytes == null || bytes.length == 0)
                return EngineResult.decodeError("empty payload");
            i.Sequence seq = cd.factory.get();
            a.codecs.uper.PerTrace t = a.codecs.uper.PERDecoder.trace(seq, bytes);
            return EngineResult.ok(mapper.writeValueAsString(traceJson(t, seq)));
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException e) {
            return EngineResult.decodeError(clean(e));
        }
    }

    private Map<String, Object> traceJson(a.codecs.uper.PerTrace t, i.Sequence decoded) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("payloadBits", t.payloadBits());
        out.put("decodedBits", t.decodedBits());
        out.put("trailingBits", t.payloadBits() - t.decodedBits());
        if (t.error() != null) {
            out.put("error", t.error());
            out.put("failurePath", t.failurePath());
            out.put("failureBit", t.failureBit());
            out.put("failureFieldStart", t.failureFieldStart());
        } else {
            // Padding = up to the next octet boundary (UPER fills it with 0s; non-zero = broken encoder).
            // Anything after that boundary is extra data the message does not account for.
            int padEnd = Math.min(t.payloadBits(), (t.decodedBits() + 7) / 8 * 8);
            String pad = t.bits(t.decodedBits(), padEnd);
            out.put("paddingBits", pad.length());
            out.put("padding", pad);
            if (pad.indexOf('1') >= 0) out.put("paddingNonZero", true);
            int extra = t.payloadBits() - padEnd;
            if (extra > 0) {
                out.put("extraBytes", extra / 8);
                out.put("extraHex", hexOf(t.bits(padEnd, t.payloadBits())));
            }
        }
        int violations = 0;
        boolean invalidIndex = false;
        java.util.Set<String> extended = new java.util.HashSet<>();   // paths whose extension bit was 1
        List<Map<String, Object>> entries = new ArrayList<>();
        for (a.codecs.uper.PerTrace.Entry e : t.entries()) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("start", e.startBit);
            m.put("end", e.endBit);
            m.put("path", e.path);
            m.put("kind", e.kind.name());
            m.put("bits", t.bits(e.startBit, e.endBit));
            if (e.value != null) m.put("value", e.value);
            if (e.type != null) m.put("type", e.type);
            if (e.kind == a.codecs.uper.PerTrace.Kind.EXT_BIT && "true".equals(e.value)) extended.add(e.path);
            String v = e.violation != null ? e.violation : extended.contains(e.path) ? null : rangeViolation(e);
            if (e.violation != null && e.violation.startsWith("INVALID_INDEX")) invalidIndex = true;
            if (v != null) {
                m.put("violation", v);
                violations++;
            }
            entries.add(m);
        }
        out.put("constraintViolations", violations);
        out.put("entries", entries);
        if (t.error() == null && !invalidIndex) {   // with an invalid index the JER would show a default, not what was sent
            try {
                out.put("decoded", mapper.readTree(mapp.get().encode(decoded, Encoding.JSON).toText()));
            } catch (Exception ignored) { /* breakdown is what matters; JER is a convenience */ }
        }
        return out;
    }

    private static String hexOf(String bits) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 8 <= bits.length(); i += 8)
            sb.append(String.format("%02x", Integer.parseInt(bits.substring(i, i + 8), 2)));
        return sb.toString();
    }

    private static final java.util.regex.Pattern RANGE =
            java.util.regex.Pattern.compile("\\((-?\\d+)\\.\\.(-?\\d+)(,\\.\\.\\.)?\\)");

    /**
     * A constrained value/count outside its declared range. UPER packs {@code (min..max)} into the bits needed
     * for the span, so e.g. 6 bits for {@code (1..62)} can still carry 63 or 64: the decoder accepts it, but no
     * valid encoder produces it. Values read through the extension (unconstrained) path carry no range here.
     */
    static String rangeViolation(a.codecs.uper.PerTrace.Entry e) {
        if (e.type == null || e.value == null) return null;
        if (e.kind != a.codecs.uper.PerTrace.Kind.VALUE && e.kind != a.codecs.uper.PerTrace.Kind.LENGTH) return null;
        java.util.regex.Matcher m = RANGE.matcher(e.type);
        if (!m.find()) return null;
        try {
            long min = Long.parseLong(m.group(1)), max = Long.parseLong(m.group(2));
            long val = Long.parseLong(e.value.trim().split("\\s+")[0]);
            if (val < min || val > max)
                return "OUT_OF_RANGE: " + val + " not in (" + min + ".." + max + ")";
        } catch (NumberFormatException ignored) { /* non-numeric value: nothing to check */ }
        return null;
    }

    // ---------------- generate ----------------

    /**
     * Generates a message: the base ({@code minimal}/{@code random}/{@code full}, or a payload to modify), then the
     * sticky fixups (not over a payload), then the one-shot overrides (APL lines; they win over the fixups).
     */
    public EngineResult generate(String engineId, GenerateOptions opts) {
        CachedDef cd = access(engineId);
        if (cd == null)
            return EngineResult.engineNotFound(engineId);
        try {
            boolean aplOut = isApl(opts.format);
            Encoding enc = aplOut ? null : encoding(opts.format);
            if (!aplOut && enc == null)
                enc = Encoding.UPER;
            String base = opts.base != null && !opts.base.isBlank() ? opts.base.trim()
                    : opts.content != null && !opts.content.isBlank() ? opts.content.trim() : "minimal";
            i.Sequence seq = cd.factory.get();
            boolean payloadBase = false;
            switch (base.toLowerCase(java.util.Locale.ROOT)) {
                case "minimal" -> seq = mapp.get().initialize(seq);
                case "random" -> seq = mapp.get().randomize(seq, RandomSize.SMALL);
                case "full" -> new a.codecs.RandomDecoder(RandomSize.SMALL).full(true).get(seq);
                default -> {
                    seq = decodeBase(cd, base);
                    payloadBase = true;
                }
            }
            if (!payloadBase)
                seq = Apl.apply(seq, cd.fixups, () -> minimal(cd), this::initialize).message();   // sticky
            Apl.Result r = Apl.apply(seq, opts.getOverrides(), () -> minimal(cd), this::initialize);  // one-shot
            checkExtensions(r, enc);
            return output(r.message(), enc, opts.withApl);
        } catch (Apl.AplException e) {
            return EngineResult.aplError(e);
        } catch (WindException | RuntimeException e) {
            return EngineResult.decodeError(clean(e));
        }
    }

    // ---------------- run ----------------

    private static final java.util.Set<String> CREATE = java.util.Set.of("minimal", "random", "full");

    /**
     * The one operation (see {@code v2x-tools-docs/APL.md}, "Paso 4"): a message created ({@code minimal}/{@code
     * random}/{@code full}, then the load fixups) or decoded ({@code payload} in {@code from}), then the APL commands,
     * then the output in {@code to}. Generate, modify, convert, read and validate are the hub's names for its cases.
     */
    public EngineResult run(String engineId, RunOptions o) {
        if (o == null) return EngineResult.decodeError("missing body: {create | payload+from, commands?, to, withApl?}");
        boolean create = o.create != null && !o.create.isBlank(), payload = o.payload != null;
        if (create == payload)
            return EngineResult.decodeError(create ? "give either create or payload, not both"
                    : "give create (minimal, random or full) or payload with its from");
        if (o.to == null || o.to.isBlank())
            return EngineResult.decodeError("to is required: UPER, WER, JER, XER or APL");
        boolean aplOut = isApl(o.to);
        Encoding toEnc = aplOut ? null : encoding(o.to);
        if (!aplOut && toEnc == null)
            return EngineResult.decodeError("to must be UPER, WER, JER, XER or APL, got '" + o.to + "'");
        String c = create ? o.create.trim().toLowerCase(java.util.Locale.ROOT) : null;
        if (create && !CREATE.contains(c))
            return EngineResult.decodeError("create must be minimal, random or full, got '" + o.create + "'");
        if (!create && (o.from == null || o.from.isBlank()))
            return EngineResult.decodeError("from is required with payload: UPER, WER, JER, XER or APL");
        if (!create && !isApl(o.from) && encoding(o.from) == null)
            return EngineResult.decodeError("from must be UPER, WER, JER, XER or APL, got '" + o.from + "'");
        CachedDef cd = access(engineId);
        if (cd == null)
            return EngineResult.engineNotFound(engineId);
        try {
            i.Sequence seq;
            if (create) {
                seq = cd.factory.get();
                switch (c) {
                    case "minimal" -> seq = mapp.get().initialize(seq);
                    case "random" -> seq = mapp.get().randomize(seq, RandomSize.SMALL);
                    default -> new a.codecs.RandomDecoder(RandomSize.SMALL).full(true).get(seq);
                }
                seq = Apl.apply(seq, cd.fixups, () -> minimal(cd), this::initialize).message();
            } else {
                if (isApl(o.from)) {
                    Apl.Result r = Apl.apply(minimal(cd), Apl.split(o.payload), () -> minimal(cd), this::initialize);
                    seq = r.message();
                    checkExtensions(r, toEnc);
                } else {
                    Encoding fromEnc = encoding(o.from);
                    Payload in = Payload.create(o.payload.trim(), fromEnc);
                    try {
                        seq = mapp.get().decode(cd.factory.get(), in);
                    } catch (WindException | RuntimeException e) {
                        return failure(cd, in, fromEnc, e, o.diagnose);
                    }
                }
            }
            Apl.Result r = Apl.apply(seq, o.getCommands(), () -> minimal(cd), this::initialize);
            checkExtensions(r, toEnc);
            return output(r.message(), toEnc, o.withApl);
        } catch (Apl.AplException e) {
            return EngineResult.aplError(e);
        } catch (WindException | RuntimeException e) {
            return EngineResult.decodeError(clean(e));
        }
    }

    /** A payload that does not decode: the error, where it failed (UPER) and, if asked, the breakdown so far. */
    private EngineResult failure(CachedDef cd, Payload in, Encoding enc, Exception e, boolean diagnose) {
        if (enc == Encoding.UPER) {
            try {
                byte[] bytes = in.getBytes();
                if (bytes != null && bytes.length > 0) {
                    i.Sequence seq = cd.factory.get();
                    a.codecs.uper.PerTrace t = a.codecs.uper.PERDecoder.trace(seq, bytes);
                    if (t.error() != null && !t.error().isBlank()) {
                        EngineResult r = EngineResult.decodeError(t.error());
                        r.failure(withoutRoot(t.failurePath()), t.failureBit(), diagnose ? traceJson(t, seq) : null);
                        return r;
                    }
                }
            } catch (RuntimeException ignored) { /* fall back to the codec's own message */ }
        }
        return EngineResult.decodeError(decodeFailure(cd, in, enc, e));
    }

    /** {@code CAM.header.stationId} → {@code header.stationId}: APL paths do not name the root type. */
    static String withoutRoot(String path) {
        if (path == null) return null;
        int dot = path.indexOf('.');
        return dot < 0 ? "" : path.substring(dot + 1);
    }

    /** A payload base with its encoding prefix ({@code uper:0202…}), decoded. */
    private i.Sequence decodeBase(CachedDef cd, String base) throws WindException {
        int colon = base.indexOf(':');
        String prefix = colon < 0 ? "" : base.substring(0, colon).trim().toLowerCase(java.util.Locale.ROOT);
        Encoding enc = switch (prefix) {
            case "uper" -> Encoding.UPER;
            case "wer" -> Encoding.WER;
            case "jer" -> Encoding.JSON;
            case "xer" -> Encoding.XML;
            case "aper" -> throw new PathResolver.PathException("APER is not supported yet");
            default -> throw new PathResolver.PathException("base must be minimal, random, full or a payload with its "
                    + "encoding prefix (uper:, wer:, jer:, xer:), got '" + (base.length() > 40 ? base.substring(0, 40) + "…" : base) + "'");
        };
        Payload in = Payload.create(base.substring(colon + 1).trim(), enc);
        try {
            return mapp.get().decode(cd.factory.get(), in);
        } catch (WindException | RuntimeException e) {
            throw new PathResolver.PathException("the base payload does not decode: " + decodeFailure(cd, in, enc, e));
        }
    }

    /** A fresh message with minimal values (the base raw APL rebuilds on). */
    private i.Sequence minimal(CachedDef cd) {
        try {
            return mapp.get().initialize(cd.factory.get());
        } catch (WindException e) {
            throw new PathResolver.PathException("cannot build a minimal message: " + clean(e));
        }
    }

    /** The set paths of the message matching {@code query} (fields, CHOICE alternatives, named values). */
    public EngineResult paths(String engineId, String query) {
        CachedDef cd = access(engineId);
        if (cd == null)
            return EngineResult.engineNotFound(engineId);
        try {
            i.Sequence seq = mapp.get().initialize(cd.factory.get());
            return EngineResult.ok(SchemaPaths.find(seq, query));
        } catch (WindException | RuntimeException e) {
            return EngineResult.decodeError(clean(e));
        }
    }

    /** What a path brings into existence gets minimal values (mandatory parts present, lists at their minimum). */
    private void initialize(i.Element e) {
        try {
            mapp.get().initialize(e);
        } catch (WindException ex) {
            throw new PathResolver.PathException("cannot initialize '" + e.name() + "': " + clean(ex));
        }
    }

    // ---------------- helpers ----------------

    private static String format(Payload p, Encoding enc) {
        return (enc.isUPER() || enc.isWER()) ? p.getHexWithEncoding() : p.toText();
    }

    private LoadMetadata parseMetadata(String json) {
        if (json == null || json.isBlank())
            return new LoadMetadata();
        try {
            return mapper.readValue(json, LoadMetadata.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("invalid metadata: " + e.getMessage());
        }
    }

    private static String sha256(String s) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h).substring(0, 32);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static boolean isApl(String format) {
        return format != null && format.trim().equalsIgnoreCase("APL");
    }

    private static Encoding encoding(String format) {
        if (format == null)
            return null;
        switch (format.toUpperCase().trim()) {
            case "UPER": return Encoding.UPER;
            case "WER":  return Encoding.WER;
            case "XER":  return Encoding.XML;   // XER (X.693) = el nombre público; XML es el enum interno de wind
            case "JER":  return Encoding.JSON;  // JER (X.697) = el nombre público; JSON es el enum interno de wind
            default:     return null;
        }
    }
}
