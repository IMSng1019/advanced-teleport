package advanced_teleport.api;

/** The revision is -1 for a client-local failure or when the server graph is unavailable. */
public record StationResult(long requestId, Code code, long revision) {
    public enum Code {
        ACCEPTED, UNCHANGED, STALE_GRAPH, ID_CONFLICT, UNKNOWN_PROVIDER, DENIED, INVALID_STATION,
        LIMIT_REACHED, RATE_LIMITED, INTERNAL_ERROR, UNSUPPORTED, NOT_SYNCED, DISCONNECTED, TIMEOUT,
        ROAD_NOT_FOUND, INVALID_DIMENSION, INVALID_POINT, INVALID_ID, RESERVED_ID, REENTRANT_WRITE;

        /** Only names known by 1.1 clients may be sent over their result channel. */
        public Code legacy() {
            return switch (this) {
                case ROAD_NOT_FOUND, INVALID_DIMENSION, INVALID_POINT, INVALID_ID -> INVALID_STATION;
                case RESERVED_ID -> DENIED;
                case REENTRANT_WRITE -> INTERNAL_ERROR;
                default -> this;
            };
        }
    }

    /** Legacy wire names stay stable. New integrations can use the shared error catalog. */
    public AtpCode commonCode() { return AtpCode.valueOf(code.name()); }
    public AtpResult asResult() { return new AtpResult(commonCode(),revision); }
    public boolean accepted() { return commonCode().accepted(); }
    public String reason() { return commonCode().reason(); }
}
