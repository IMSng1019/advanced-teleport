package advanced_teleport.api;

import java.util.Objects;

/** Result of a graph operation. Revision is -1 if no authoritative snapshot is available. */
public record AtpResult(AtpCode code, long revision) {
    public AtpResult { Objects.requireNonNull(code); }
    public boolean accepted() { return code.accepted(); }
    public boolean changed() { return code==AtpCode.ACCEPTED; }
    public String id() { return code.id(); }
    public String reason() { return code.reason(); }
    public String format() { return code.format(); }
}
