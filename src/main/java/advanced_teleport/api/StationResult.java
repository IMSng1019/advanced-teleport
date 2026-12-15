package advanced_teleport.api;

/** The revision is -1 for a client-local failure or when the server graph is unavailable. */
public record StationResult(long requestId, Code code, long revision) {
    public enum Code {
        ACCEPTED, UNCHANGED, STALE_GRAPH, ID_CONFLICT, UNKNOWN_PROVIDER, DENIED, INVALID_STATION,
        LIMIT_REACHED, RATE_LIMITED, INTERNAL_ERROR, UNSUPPORTED, NOT_SYNCED, DISCONNECTED, TIMEOUT
    }

    public boolean accepted() { return code == Code.ACCEPTED || code == Code.UNCHANGED; }

    public String reason() {
        return switch (code) {
            case ACCEPTED -> "站点已注册";
            case UNCHANGED -> "该站点已经注册，内容未变";
            case UNKNOWN_PROVIDER -> "服务端未注册站点处理器";
            case DENIED -> "站点未通过权限或设施核验";
            case INVALID_STATION -> "请检查站点维度、道路和投影位置";
            case ID_CONFLICT -> "站点 ID 已存在，请由服务端显式修改";
            case LIMIT_REACHED -> "路网容量已满";
            case RATE_LIMITED -> "站点请求过于频繁";
            case INTERNAL_ERROR -> "服务端处理站点请求失败";
            case UNSUPPORTED -> "服务端不支持带回执的站点提案";
            case NOT_SYNCED -> "路网尚未同步";
            case STALE_GRAPH -> "路网已变化，请刷新并重新选择道路";
            case DISCONNECTED -> "连接已断开，请重连后核对站点状态";
            case TIMEOUT -> "未收到回执，请同步后核对站点状态";
        };
    }
}
