package engine;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Typed result of a convert/generate, serialized as the response body. Carries no wind types, so the
 * caller (the hub) reacts without knowing V2X.
 *
 * {"status":"ok","data":...,"apl":...?} | {"status":"engineNotFound","engineId":"..."}
 * | {"status":"decodeError","error":...,"errors":[{line,message}]?}
 *
 * {@code apl} = the raw APL of the message (only when asked: {@code withApl}). {@code errors} = the failing APL lines
 * (overrides, or the lines of an APL input), each with its 1-based line number; {@code error} sums them up.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class EngineResult {

    private String status;
    private String data;
    private String engineId;
    private String error;
    private String apl;
    private java.util.List<Apl.LineError> errors;
    private String failurePath;
    private Integer failureBit;
    private Object diagnose;

    /** Where a payload failed to decode (path without the root type, bit) and, if asked, the breakdown so far. */
    void failure(String path, Integer bit, Object diagnose) {
        this.failurePath = path;
        this.failureBit = bit;
        this.diagnose = diagnose;
    }

    public static EngineResult ok(String data) {
        EngineResult r = new EngineResult();
        r.status = "ok";
        r.data = data;
        return r;
    }

    /** The engineId is not loaded (never loaded, or evicted): the hub must re-supply and retry. */
    public static EngineResult engineNotFound(String engineId) {
        EngineResult r = new EngineResult();
        r.status = "engineNotFound";
        r.engineId = engineId;
        return r;
    }

    public static EngineResult ok(String data, String apl) {
        EngineResult r = ok(data);
        r.apl = apl;
        return r;
    }

    /** Failing APL lines: all of them, with their line numbers. */
    public static EngineResult aplError(Apl.AplException e) {
        EngineResult r = decodeError(e.getMessage());
        r.errors = e.errors;
        return r;
    }

    public static EngineResult decodeError(String error) {
        EngineResult r = new EngineResult();
        r.status = "decodeError";
        r.error = error;
        return r;
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isOk() { return "ok".equals(status); }

    public String getStatus() { return status; }
    public String getData() { return data; }
    public String getEngineId() { return engineId; }
    public String getError() { return error; }
    public String getApl() { return apl; }
    public java.util.List<Apl.LineError> getErrors() { return errors; }
    public String getFailurePath() { return failurePath; }
    public Integer getFailureBit() { return failureBit; }
    public Object getDiagnose() { return diagnose; }
}
