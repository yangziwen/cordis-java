package cordis.agent;

/**
 * 会话摘要：会话列表用，不含消息正文。
 */
public final class SessionInfo {

    public final String id;

    /**
     * 会话标题：取第一条用户消息，压成一行并截断（见 {@link MemoryService#sessionsSync}）。
     * 会话还没有用户消息时为空串——客户端应回退到显示 id。
     */
    public final String title;

    /** 创建时间（epoch millis） */
    public final long createdAt;

    /** 最后一条消息落库的时间（epoch millis） */
    public final long updatedAt;

    public final int messageCount;

    public SessionInfo(String id, String title, long createdAt, long updatedAt, int messageCount) {
        this.id = id;
        this.title = title == null ? "" : title;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
        this.messageCount = messageCount;
    }

    @Override
    public String toString() {
        return "Session(" + id + ", " + messageCount + " 条, updated=" + updatedAt + ")";
    }

}
