package cordis.shell;

import java.util.List;

/**
 * 一次执行的结果：退出码 + 两路输出 + 是否被截断 / 是否因超时被杀。
 *
 * <p>失败（非 0 退出、超时、被信号杀掉）不抛异常，而是落在字段里——和
 * {@code Tool.run} 的约定一致：「命令跑了但失败了」是要给模型看的事实，
 * 由它决定重试、改参数还是放弃；抛异常会让整条调用链看起来像框架故障。
 *
 * <p>真正"没跑起来"的情况（策略拒绝、参数非法、程序不存在）才抛异常。
 */
public final class ExecResult {

    /** 实际执行的 argv（已解析、已校验） */
    public final List<String> argv;

    /** 实际工作目录（工作区内的绝对路径） */
    public final String cwd;

    /** 退出码；超时或被杀时为 -1 */
    public final int exitCode;

    /** 标准输出（UTF-8，已被 maxOutputBytes 截断） */
    public final String stdout;

    /** 标准错误（同上） */
    public final String stderr;

    /** stdout 或 stderr 是否被截断 */
    public final boolean truncated;

    /** stdout 原始字节数（截断前） */
    public final long stdoutBytes;

    /** stderr 原始字节数（截断前） */
    public final long stderrBytes;

    /** 是否因超时被杀 */
    public final boolean timedOut;

    /** 从启动到进程结束（含超时后的清理）的耗时 */
    public final long elapsedMs;

    public ExecResult(List<String> argv, String cwd, int exitCode, String stdout, String stderr,
                      boolean truncated, long stdoutBytes, long stderrBytes, boolean timedOut,
                      long elapsedMs) {
        this.argv = argv;
        this.cwd = cwd;
        this.exitCode = exitCode;
        this.stdout = stdout;
        this.stderr = stderr;
        this.truncated = truncated;
        this.stdoutBytes = stdoutBytes;
        this.stderrBytes = stderrBytes;
        this.timedOut = timedOut;
        this.elapsedMs = elapsedMs;
    }

    /** 正常结束且退出码为 0 */
    public boolean succeeded() {
        return !timedOut && exitCode == 0;
    }

    @Override
    public String toString() {
        return "ExecResult(exit=" + exitCode
                + (timedOut ? ", TIMEOUT" : "")
                + ", out=" + stdoutBytes + "B, err=" + stderrBytes + "B"
                + (truncated ? ", truncated" : "")
                + ", " + elapsedMs + "ms)";
    }

}
