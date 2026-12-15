package advanced_teleport.api;

/** Shared API and player-facing results. IDs are stable and never depend on enum ordinals. */
public enum AtpCode {
    ACCEPTED("ATP-0000", "操作成功"),
    UNCHANGED("ATP-0001", "数据未变化"),
    INVALID_ARGUMENT("ATP-1000", "参数无效"),
    INVALID_ID("ATP-1001", "标识符无效"),
    RESERVED_ID("ATP-1002", "auto: 前缀由自动检测保留"),
    ID_CONFLICT("ATP-1003", "标识符冲突"),
    INVALID_CITY("ATP-1004", "城市边界无效，请检查顶点和自交"),
    INVALID_ROAD("ATP-1005", "道路折线无效，请检查端点及零长度路段"),
    INVALID_STATION("ATP-1006", "请检查站点维度、道路和投影位置"),
    INVALID_PORTAL("ATP-1007", "传送门端点或门面无效"),
    INVALID_POINT("ATP-1008", "坐标无效"),
    INVALID_DIMENSION("ATP-1009", "维度无效或不匹配"),
    ROAD_NOT_FOUND("ATP-1010", "找不到站点绑定的道路"),
    NOT_FOUND("ATP-1011", "找不到指定记录"),
    LIMIT_REACHED("ATP-1012", "路网容量已满"),
    DRAFT_MISSING("ATP-1013", "没有正在编辑的城市"),
    UNKNOWN_PROVIDER("ATP-2000", "服务端未注册站点处理器"),
    DENIED("ATP-2001", "权限或设施校验未通过"),
    RATE_LIMITED("ATP-2002", "请求过于频繁"),
    STALE_GRAPH("ATP-2003", "路网已变化，请刷新后重试"),
    NOT_SYNCED("ATP-2004", "路网尚未同步"),
    UNSUPPORTED("ATP-2005", "对端未提供兼容的 ATP 功能"),
    DISCONNECTED("ATP-2006", "连接已断开，请重连后核对结果"),
    TIMEOUT("ATP-2007", "请求超时，请同步后核对结果"),
    SYNC_ERROR("ATP-2008", "路网同步失败"),
    ROUTE_BUSY("ATP-3000", "当前路线仍在更新，请稍后重试"),
    OUTSIDE_NETWORK("ATP-3001", "起点不在城市或道路范围内"),
    STATION_REQUIRED("ATP-3002", "严格模式需要靠近有效站点"),
    TARGET_OUTSIDE_NETWORK("ATP-3003", "目标不在已知城市或道路范围内"),
    UNREACHABLE("ATP-3004", "当前路网没有可达的目标位置"),
    NO_SAFE_LANDING("ATP-3005", "没有安全落脚点"),
    TELEPORT_FAILED("ATP-3006", "传送未能完成"),
    NOT_READY("ATP-4000", "ATP 服务尚未就绪"),
    WRONG_THREAD("ATP-4001", "调用线程不正确"),
    REENTRANT_WRITE("ATP-4002", "不能在路网变更通知中再次写入"),
    STORAGE_ERROR("ATP-4003", "读写 ATP 数据失败"),
    CONFIG_ERROR("ATP-4004", "ATP 配置无效或无法读写"),
    INTERNAL_ERROR("ATP-4999", "ATP 内部错误，请联系管理员检查日志");

    private final String id;
    private final String reason;

    AtpCode(String id, String reason) { this.id=id; this.reason=reason; }
    public String id() { return id; }
    public String reason() { return reason; }
    public boolean accepted() { return this==ACCEPTED || this==UNCHANGED; }
    public String format() { return format(reason); }
    public String format(String detail) { return "["+id+"] "+detail; }

    /** Allows legacy callers to keep catching the original Java exception category. */
    public interface Coded { AtpCode code(); }

    /** Unknown exceptions never gain a code by matching text in their message. */
    public static AtpCode from(Throwable failure) {
        for(int depth=0; failure!=null && depth<32; depth++,failure=failure.getCause())
            if(failure instanceof Coded coded) return coded.code();
        return INTERNAL_ERROR;
    }

    public IllegalArgumentException invalid(String detail) { return new Invalid(this,detail); }
    public IllegalStateException state(String detail) { return new State(this,detail); }
    public NullPointerException missing(String detail) { return new Missing(this,detail); }

    private static final class Invalid extends IllegalArgumentException implements Coded {
        private final AtpCode code;
        Invalid(AtpCode code,String detail){super(detail);this.code=code;}
        public AtpCode code(){return code;}
    }
    private static final class State extends IllegalStateException implements Coded {
        private final AtpCode code;
        State(AtpCode code,String detail){super(detail);this.code=code;}
        public AtpCode code(){return code;}
    }
    private static final class Missing extends NullPointerException implements Coded {
        private final AtpCode code;
        Missing(AtpCode code,String detail){super(detail);this.code=code;}
        public AtpCode code(){return code;}
    }
}
