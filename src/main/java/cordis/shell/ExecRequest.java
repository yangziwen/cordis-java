package cordis.shell;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 一次待执行命令：<b>参数数组</b>，不是命令行字符串。
 *
 * <h3>为什么是 argv 而不是一串命令</h3>
 *
 * <p>字符串形式最终要么交给 shell 解释，要么自己拼——两者都意味着
 * {@code python3 a.py; curl ...} 这种输入能执行第二个程序，白名单形同虚设。
 * 数组形式让「程序」和「它的参数」在类型层面就分开，执行时逐参数传给
 * {@code ProcessBuilder}，中间没有 shell 可以解释 {@code ;}、{@code |}、{@code $()}。
 *
 * <h3>cwd 用相对路径</h3>
 *
 * <p>与文件工具一致：{@code cwd} 是相对工作区根的路径，{@code ""} 表示根目录。
 * 绝对路径与 {@code ../} 逃逸由 {@link ShellService} 在解析时拒绝——命令的
 * 工作目录同样属于沙箱边界。
 */
public final class ExecRequest {

    /** 单次执行时长上限（10 分钟）：再长就不像"一次工具调用"了 */
    public static final long MAX_TIMEOUT_MS = 10 * 60 * 1000L;

    /** 单路输出上限（1MB）：护的是上下文预算，不是内存 */
    public static final int MAX_OUTPUT_BYTES = 1024 * 1024;

    /** argv[0] 是要执行的程序，其余是它的参数 */
    public final List<String> argv;

    /** 相对工作区根的工作目录；空串表示根 */
    public final String cwd;

    /** 超时（毫秒）；0 表示用服务默认值 */
    public final long timeoutMs;

    /** 单路（stdout / stderr 各自）输出上限（字节）；0 表示用服务默认值 */
    public final int maxOutputBytes;

    public ExecRequest(List<String> argv, String cwd, long timeoutMs, int maxOutputBytes) {
        if (argv == null || argv.isEmpty()) {
            throw new IllegalArgumentException("argv must not be empty");
        }
        List<String> copy = new ArrayList<>(argv.size());
        for (String arg : argv) {
            if (arg == null) {
                throw new IllegalArgumentException("argv contains null element");
            }
            copy.add(arg);
        }
        this.argv = Collections.unmodifiableList(copy);
        this.cwd = cwd == null ? "" : cwd.trim();
        this.timeoutMs = timeoutMs <= 0 ? 0 : Math.min(timeoutMs, MAX_TIMEOUT_MS);
        this.maxOutputBytes = maxOutputBytes <= 0 ? 0 : Math.min(maxOutputBytes, MAX_OUTPUT_BYTES);
    }

    /** 最简形态：只有命令，cwd 为根，超时与输出上限取服务默认值 */
    public static ExecRequest of(String... argv) {
        return new ExecRequest(Arrays.asList(argv), "", 0, 0);
    }

    public String program() {
        return argv.get(0);
    }

    public ExecRequest cwd(String cwd) {
        return new ExecRequest(argv, cwd, timeoutMs, maxOutputBytes);
    }

    public ExecRequest timeoutMs(long timeoutMs) {
        return new ExecRequest(argv, cwd, timeoutMs, maxOutputBytes);
    }

    public ExecRequest maxOutputBytes(int maxOutputBytes) {
        return new ExecRequest(argv, cwd, timeoutMs, maxOutputBytes);
    }

    /**
     * 人能读的命令行（仅用于日志与审批展示，<b>不可</b>用于执行）：含空白或
     * 引号的参数会被引号包起来，避免 {@code python3 -c "a b"} 看起来像三个参数。
     */
    public String commandLine() {
        StringBuilder sb = new StringBuilder();
        for (String arg : argv) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            if (arg.isEmpty() || arg.indexOf(' ') >= 0 || arg.indexOf('"') >= 0) {
                sb.append('"').append(arg.replace("\"", "\\\"")).append('"');
            } else {
                sb.append(arg);
            }
        }
        return sb.toString();
    }

    @Override
    public String toString() {
        return "ExecRequest(" + commandLine() + " @ " + (cwd.isEmpty() ? "." : cwd) + ")";
    }

}
