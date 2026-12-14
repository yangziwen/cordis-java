package cordis.shell;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.BufferedReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cordis.core.Context;
import cordis.core.Promise;
import cordis.core.Service;

/**
 * 命令执行服务（服务名 {@code shell}）：把「跑一个本机程序」做成和
 * {@code filesystem}、{@code cordis.http} 平级的能力。
 *
 * <h3>它是能力层，不是 agent 的一部分</h3>
 *
 * <p>本类不认识模型、不产出给模型看的 JSON。给模型看的 schema、参数解析、
 * 结果塑形属于适配层（将来的 {@code cordis.agent.shell}）——与
 * {@code cordis.http}（能力）和 {@code cordis.agent.http}（适配）分工一致。
 *
 * <h3>安全模型：这道能力比其他能力更需要自己的底线</h3>
 *
 * <p>文件沙箱只约束「模型通过文件工具碰到的路径」。一旦能执行命令，
 * {@code python3 -c "open('/etc/x','w').write('')"} 就绕过了整套 {@code PathScope}。
 * 所以本类的防护只能覆盖「不让它轻易变成 shell」，剩下的必须靠装配方的
 * {@link CommandPolicy} 与 OS 层面（容器 / sandbox）兜底：
 *
 * <ul>
 *   <li><b>不经过 shell</b>：argv 直接交给 {@code ProcessBuilder}，{@code ;}、
 *       {@code |}、{@code $(}、重定向全部失去意义——它们只是普通参数字符；</li>
 *   <li><b>禁止内联代码</b>：{@code -c} / {@code -e} / {@code --eval} /
 *       {@code --exec} / {@code --command} 一律拒绝。这类参数把"代码"
 *       塞进命令行，审批时人看到的是看不见的字符串；</li>
 *   <li><b>必须跑文件</b>（{@code scriptsOnly}，默认开）：至少有一个非 flag
 *       参数是<b>工作区内已存在的普通文件</b>。脚本因此是一个可读、可 diff、
 *       可重跑、可回滚的工件；</li>
 *   <li><b>cwd 在工作区内</b>：绝对路径、{@code ../} 逃逸、符号链接逃逸都在
 *       这里被拒（与 {@code PathScope} 同一套两步校验）；</li>
 *   <li><b>环境变量清洗</b>：子进程只继承白名单里的变量。默认继承会泄漏
 *       {@code CORDIS_JAVA_APP_ID} 之类的密钥——模型一句 {@code env} 就能把
 *       它们读到，然后随工具结果发给模型服务商；</li>
 *   <li><b>超时 + 进程树清理</b>：超时不是杀直接子进程就完事——{@code sh}
 *       拉起的 {@code python3} 会活下来继续写文件，所以按 ppid 递归找出后代，
 *       先叶子后根地 SIGTERM，再 SIGKILL 补刀；</li>
 *   <li><b>输出硬截断</b>：两路各自封顶（默认 32KB），超出部分读完即弃。
 *       不截断的话一次 {@code cat} 就能把上下文预算打爆。</li>
 * </ul>
 *
 * <p>另外可选一道<b>人审</b>（{@link ExecApproval}，默认不装）：策略回答
 * "哪个程序准跑"，人审回答"这一次准不准跑"。两者分开的理由见 {@link ExecApproval}。
 *
 * <p>仍然<b>不做</b>的事（要么归策略，要么归 OS）：限制可写的路径、限制 CPU /
 * 内存、限制网络。启用这条能力时请把"能跑的程序"和"跑在什么隔离里"一起决定。
 *
 * <h3>线程模型</h3>
 *
 * <p>等进程是阻塞的，和 JDBC、磁盘 IO 同一性质。公开方法返回 {@link Promise}，
 * 内部 {@code offload} 到扩展池；{@code *Sync} 变体供已经在线程池上的调用方
 * 复用（例如将来的工具适配层）。在<b>主循环</b>上调 {@code *Sync} 会 fail-fast。
 */
public class ShellService extends Service {

    private static final Logger LOG = LoggerFactory.getLogger(ShellService.class);

    /** 默认超时：一次工具调用不该比这更久 */
    public static final long DEFAULT_TIMEOUT_MS = 60_000L;

    /** 默认单路输出上限：护的是模型上下文，不是内存 */
    public static final int DEFAULT_MAX_OUTPUT_BYTES = 32 * 1024;

    /** 默认并发上限：同时最多几个子进程 */
    public static final int DEFAULT_MAX_CONCURRENT = 4;

    /**
     * 子进程环境变量白名单：只有这些会从父进程继承。
     *
     * <p>刻意不含 {@code CORDIS_JAVA_*}（里面有网关地址与 appId）、不含任何
     * 大小写变体的 {@code *_TOKEN / *_KEY / *_SECRET}——默认继承等于把密钥
     * 交给模型。需要额外变量时由装配方显式加名字，仍然只加"名字"不加值。
     */
    private static final Set<String> BASE_ENV = Collections.unmodifiableSet(
            new LinkedHashSet<>(Arrays.asList(
                    "PATH", "HOME", "LANG", "LC_ALL", "LC_CTYPE", "TMPDIR", "TEMP", "TMP",
                    "SHELL", "USER", "LOGNAME")));

    /**
     * 把代码当参数传的开关：出现即拒绝。
     *
     * <p>注意 {@code -e} 也在这个集合里，所以 {@code sh -e script.sh} 会被拒——
     * 那是刻意的：这类开关应该写进脚本（{@code set -e}），而不该出现在命令行
     * 上，否则"看命令行就能知道它要干什么"这条前提就不成立了。
     */
    private static final Set<String> INLINE_CODE_FLAGS = Collections.unmodifiableSet(
            new LinkedHashSet<>(Arrays.asList("-c", "-e", "--eval", "--exec", "--command")));

    private final Path root;

    private final CommandPolicy policy;

    /** 人审关口；null 表示不审（只看策略） */
    private final ExecApproval approval;

    private final long defaultTimeoutMs;

    private final int defaultMaxOutputBytes;

    private final boolean scriptsOnly;

    /** 允许继承的环境变量名（BASE_ENV 与装配方额外声明的并集） */
    private final Set<String> envNames;

    /** 并发闸门：子进程是重资源，超限时排队而不是无限起进程 */
    private final Semaphore slots;

    public ShellService(Context ctx, Path realRoot, CommandPolicy policy, ExecApproval approval,
                        long defaultTimeoutMs, int defaultMaxOutputBytes, int maxConcurrent,
                        boolean scriptsOnly, Set<String> extraEnvNames) {
        super(ctx, "shell");
        if (realRoot == null) {
            throw new IllegalArgumentException("shell root must not be null");
        }
        this.root = realRoot;
        this.policy = policy == null ? CommandPolicy.denyAll() : policy;
        this.approval = approval;
        this.defaultTimeoutMs = defaultTimeoutMs <= 0 ? DEFAULT_TIMEOUT_MS : defaultTimeoutMs;
        this.defaultMaxOutputBytes =
                defaultMaxOutputBytes <= 0 ? DEFAULT_MAX_OUTPUT_BYTES : defaultMaxOutputBytes;
        this.scriptsOnly = scriptsOnly;
        Set<String> names = new LinkedHashSet<>(BASE_ENV);
        if (extraEnvNames != null) {
            names.addAll(extraEnvNames);
        }
        this.envNames = Collections.unmodifiableSet(names);
        this.slots = new Semaphore(maxConcurrent <= 0 ? DEFAULT_MAX_CONCURRENT : maxConcurrent, true);
    }

    /** 工作区根（真实路径）：cwd 与脚本文件都必须落在它下面 */
    public Path root() {
        return root;
    }

    public CommandPolicy policy() {
        return policy;
    }

    /** 人审关口；null 表示只看 {@link #policy()} */
    public ExecApproval approval() {
        return approval;
    }

    /** 异步执行：结果经主循环结算 */
    public Promise<ExecResult> run(final ExecRequest request) {
        return ctx.scheduler.offload(() -> runSync(request));
    }

    /**
     * 同步执行（调用线程被阻塞）。已经在线程池上的调用方直接用这个，省一次调度。
     *
     * @throws ExecDeniedException    策略拒绝
     * @throws IllegalArgumentException 参数非法 / cwd 越界 / 没有脚本文件可跑
     * @throws IllegalStateException  并发已满、启动失败、被中断
     */
    public ExecResult runSync(ExecRequest request) {
        assertNotMainLoop("ShellService.runSync");
        if (request == null) {
            throw new IllegalArgumentException("request must not be null");
        }
        // 1. 纯字符串校验：不碰磁盘，先把明显非法的形态挡掉
        checkArgvShape(request);
        // 2. 策略：这一步之后才做文件系统检查，避免为注定被拒的命令花 IO
        if (!policy.allow(request)) {
            throw new ExecDeniedException("command denied by policy: " + request.commandLine()
                    + "（" + policy + "）");
        }
        // 3. 沙箱：cwd 与脚本文件都必须落在工作区内
        Path cwd = resolveCwd(request.cwd);
        List<String> argv = resolveScriptsOnly(request, cwd);

        // 4. 人审：放在沙箱解析之后——审批人看到的是解析完的绝对脚本路径与
        //    真实 cwd，而不是一句“python3 a.py”让他去猜 a.py 到底是哪个文件。
        //    也放在取并发槽之前：等人不能占着子进程名额
        requestApproval(request, argv, cwd);

        long timeoutMs = request.timeoutMs > 0 ? request.timeoutMs : defaultTimeoutMs;
        int maxOutput = request.maxOutputBytes > 0 ? request.maxOutputBytes : defaultMaxOutputBytes;

        boolean acquired;
        try {
            // 排队时间也算进这次调用的耐心：宁可晚一点开始，也不要无限等
            acquired = slots.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while queuing " + argv.get(0), e);
        }
        if (!acquired) {
            throw new IllegalStateException("too many concurrent commands; gave up after "
                    + timeoutMs + "ms: " + request.commandLine());
        }
        try {
            return exec(argv, cwd, timeoutMs, maxOutput);
        } finally {
            slots.release();
        }
    }

    // ---------- 校验 ----------

    private void checkArgvShape(ExecRequest request) {
        if (request.program().trim().isEmpty()) {
            throw new IllegalArgumentException("argv[0] must not be blank");
        }
        for (String arg : request.argv) {
            if (INLINE_CODE_FLAGS.contains(arg)) {
                throw new IllegalArgumentException("inline code flag \"" + arg
                        + "\" is not allowed: this capability only runs script files"
                        + " inside the workspace; put the code in a file and pass the file");
            }
            if (arg.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("argv contains NUL byte");
            }
        }
    }

    /** cwd 解析：与 {@code PathScope} 同一套两步校验（词法 + 真实路径） */
    private Path resolveCwd(String raw) {
        Path candidate = raw == null || raw.isEmpty()
                ? root : root.resolve(raw).normalize();
        if (!candidate.startsWith(root)) {
            throw new IllegalArgumentException("cwd escapes workspace root " + root
                    + ": " + raw + "（只接受相对工作区根的路径）");
        }
        if (!Files.isDirectory(candidate)) {
            throw new IllegalArgumentException("cwd is not a directory: "
                    + root.relativize(candidate));
        }
        try {
            if (!candidate.toRealPath().startsWith(root)) {
                throw new IllegalArgumentException("cwd escapes workspace root via symlink: " + raw);
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("cannot resolve cwd " + raw + ": " + e.getMessage(), e);
        }
        return candidate;
    }

    /**
     * {@code scriptsOnly} 时校验"至少有一个参数是工作区内已存在的文件"，
     * 并把**必须是文件**的参数换成绝对路径（子进程的 cwd 已经是 {@code cwd}，
     * 相对路径本来也能用；换成绝对路径是为了让日志与结果里的 argv 可以直接
     * 复现，不依赖 cwd 的猜测）。
     */
    private List<String> resolveScriptsOnly(ExecRequest request, Path cwd) {
        List<String> argv = request.argv;
        if (!scriptsOnly) {
            return argv;
        }
        List<String> resolved = new ArrayList<>(argv.size());
        String script = null;
        for (String arg : argv) {
            if (arg.startsWith("-")) {
                resolved.add(arg);
                continue;
            }
            Path file = cwd.resolve(arg).normalize();
            if (file.startsWith(root) && Files.isRegularFile(file)) {
                if (script == null) {
                    script = arg;
                }
                resolved.add(file.toString());
            } else {
                resolved.add(arg);
            }
        }
        if (script == null) {
            throw new IllegalArgumentException("no script file to run: "
                    + request.commandLine()
                    + "（scriptsOnly 模式下至少有一个参数必须是工作区内的脚本文件，"
                    + "例如 workspace/hello.py；不接受 -c 这类内联代码）");
        }
        return Collections.unmodifiableList(resolved);
    }

    /**
     * 过一遍人审。装配方可以借这个钩子把"要不要跑"交给一个人（例如网页
     * 控制台上的允许/拒绝），并且看到的是<b>解析后</b>的命令：脚本是绝对
     * 路径，cwd 相对工作区根。
     */
    private void requestApproval(ExecRequest request, List<String> argv, Path cwd) {
        if (approval == null) {
            return;
        }
        ExecRequest reviewed = new ExecRequest(argv, displayCwd(cwd),
                request.timeoutMs, request.maxOutputBytes);
        if (!approval.approve(reviewed)) {
            throw new ExecDeniedException("command not approved: " + reviewed.commandLine()
                    + "（" + approval.describe() + "）");
        }
    }

    /** 相对工作区根展示 cwd（根用空串），与 {@link ExecRequest#cwd} 的约定一致 */
    private String displayCwd(Path cwd) {
        return root.relativize(cwd).toString();
    }

    // ---------- 执行 ----------

    private ExecResult exec(List<String> argv, Path cwd, long timeoutMs, int maxOutput) {
        ProcessBuilder builder = new ProcessBuilder(argv);
        builder.directory(cwd.toFile());
        Map<String, String> env = builder.environment();
        env.clear();
        for (String name : envNames) {
            String value = System.getenv(name);
            if (value != null) {
                env.put(name, value);
            }
        }
        // PWD 显式指向 cwd：不少脚本靠它定位自己
        env.put("PWD", cwd.toString());

        long started = System.nanoTime();
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            throw new IllegalStateException("failed to start " + argv.get(0) + ": " + e.getMessage(), e);
        }
        // 不关 stdin 的话，读输入的脚本会一直等到超时
        try {
            process.getOutputStream().close();
        } catch (IOException ignore) {
            // 关不掉也不影响：进程拿不到输入自然就退出了
        }

        // 两路输出必须并发读：只读一路时，另一路缓冲区满了会把子进程卡死在 write 上
        Drain out = Drain.start(process.getInputStream(), maxOutput);
        Drain err = Drain.start(process.getErrorStream(), maxOutput);

        boolean timedOut = false;
        try {
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                timedOut = true;
                killTree(process);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            killTree(process);
            finishDrains(out, err);
            throw new IllegalStateException("interrupted while waiting for " + argv.get(0), e);
        }
        boolean drainsDone = finishDrains(out, err);

        int exitCode;
        if (timedOut) {
            exitCode = -1;
        } else {
            try {
                exitCode = process.exitValue();
            } catch (IllegalThreadStateException e) {
                // 判超时之后才死透的进程会走到这里：仍按"被我们杀掉"处理
                exitCode = -1;
            }
        }
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        ExecResult result = new ExecResult(argv, cwd.toString(), exitCode,
                out.text(), err.text(), out.truncated || err.truncated || !drainsDone,
                out.total, err.total, timedOut, elapsedMs);
        LOG.debug("exec {} -> {}", result.argv, result);
        return result;
    }

    /**
     * 杀进程树：先找出所有后代，<b>先给后代发 SIGTERM、再给直接子进程发</b>，
     * 宽限 500ms 后对还活着的补 SIGKILL。
     *
     * <p>为什么不先杀父进程：父一死，孙进程会被 init 接管，ppid 一变就再也
     * 找不到它们——那正是「{@code sh} 起了个 python 在后台写文件，超时了还在写」
     * 的成因。
     *
     * <p>后代怎么找，按可用性分三级（当前落在哪一级见
     * {@link #canKillProcessTree()}）：
     *
     * <ol>
     *   <li>JDK 9+ 的 {@code ProcessHandle.descendants()}——不依赖外部命令，最稳；</li>
     *   <li>{@code ps -axo pid=,ppid=}——JDK 8 上的常用走法；</li>
     *   <li>两者都没有：只能杀直接子进程，warn 一条。此时孙进程可能活到自然
     *       结束，它们握着的输出管道会让读线程收不了尾，所以结果里的
     *       {@link ExecResult#truncated} 会被置上。</li>
     * </ol>
     *
     * <p><b>这不是理论问题</b>：macOS 的 {@code /bin/ps} 是 setuid 程序，在沙箱
     * 中被执行策略挡住时（实测 CatPaw 的沙箱就是这样）返回 126，于是 JDK 8 上
     * 就落到第 3 级。要拿到完整的进程树清理，跑在 JDK 9+ 上即可。
     */
    private void killTree(Process process) {
        Long pid = pidOf(process);
        if (pid == null) {
            LOG.warn("cannot resolve pid of {}; killing only the direct child", process);
            process.destroyForcibly();
            return;
        }
        List<Long> descendants = descendants(process, pid);
        if (descendants.isEmpty() && !canKillProcessTree()) {
            LOG.warn("cannot enumerate descendants of pid {} on this platform"
                    + " (JDK 8 with an unusable ps); grandchild processes may survive", pid);
        }
        for (Long child : descendants) {
            signal("TERM", child);
        }
        signal("TERM", pid);
        try {
            if (process.waitFor(500, TimeUnit.MILLISECONDS)) {
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // 给了 500ms 还不走：连后代一起 SIGKILL
        for (Long child : descendants) {
            signal("KILL", child);
        }
        signal("KILL", pid);
        process.destroyForcibly();
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 当前 JVM 能不能枚举并清理后代进程。诊断用（banner / {@code /health}）：
     * {@code false} 意味着超时只能杀掉直接子进程。
     */
    public boolean canKillProcessTree() {
        return Capabilities.HANDLES || Capabilities.PS;
    }

    /** 后代 pid：优先 Java 9+ 的 ProcessHandle，退化到 ps 表格 */
    private static List<Long> descendants(Process process, long pid) {
        Object[] handles = descendantsViaHandles(process);
        if (handles != null) {
            List<Long> result = new ArrayList<>(handles.length);
            for (Object handle : handles) {
                Long childPid = pidOfHandle(handle);
                if (childPid != null) {
                    result.add(childPid);
                }
            }
            return result;
        }
        return descendantsViaPs(pid);
    }

    /**
     * JDK 9+：{@code process.toHandle().descendants()}；Java 8 上返回 null。
     *
     * <p>方法必须从 {@code ProcessHandle} <b>接口</b>上取，不能从实例的类上取：
     * 运行时那个类是包私有的 {@code java.lang.ProcessHandleImpl}，反射调用会抛
     * {@code IllegalAccessException}——看上去"JDK 17 也拿不到后代"，其实只是
     * 取错了 Method 的宿主。
     */
    private static Object[] descendantsViaHandles(Process process) {
        Class<?> handleType = Capabilities.HANDLE_TYPE;
        if (handleType == null) {
            return null;
        }
        try {
            Object handle = Process.class.getMethod("toHandle").invoke(process);
            Object stream = handleType.getMethod("descendants").invoke(handle);
            return ((Stream<?>) stream).toArray();
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static Long pidOfHandle(Object handle) {
        try {
            Object value = Capabilities.HANDLE_TYPE.getMethod("pid").invoke(handle);
            return value instanceof Long ? (Long) value : null;
        } catch (Throwable ignore) {
            return null;
        }
    }

    /** 递归收集 pid 的所有后代（广度优先） */
    private static List<Long> descendantsViaPs(long pid) {
        List<long[]> table = psTable();
        if (table.isEmpty()) {
            return Collections.emptyList();
        }
        List<Long> result = new ArrayList<>();
        Deque<Long> queue = new ArrayDeque<>();
        queue.add(pid);
        while (!queue.isEmpty()) {
            long parent = queue.poll();
            for (long[] row : table) {
                if (row[1] == parent) {
                    result.add(row[0]);
                    queue.add(row[0]);
                }
            }
        }
        return result;
    }

    /** {@code ps -axo pid=,ppid=} 的快照；取不到就返回空表（退化为只杀直接子进程） */
    private static List<long[]> psTable() {
        if (isWindows()) {
            return Collections.emptyList();
        }
        List<long[]> rows = new ArrayList<>();
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder("/bin/ps", "-axo", "pid=,ppid=");
            builder.redirectErrorStream(true);
            process = builder.start();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length < 2) {
                    continue;
                }
                try {
                    rows.add(new long[]{Long.parseLong(parts[0]), Long.parseLong(parts[1])});
                } catch (NumberFormatException ignore) {
                    // ps 的头部行或异常行：跳过
                }
            }
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (IOException e) {
            LOG.debug("ps unavailable: {}", e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
        return rows;
    }

    private static void signal(String signal, long pid) {
        if (isWindows()) {
            return;
        }
        Process process = null;
        try {
            process = new ProcessBuilder("/bin/kill", "-" + signal, String.valueOf(pid)).start();
            process.waitFor(1, TimeUnit.SECONDS);
        } catch (IOException e) {
            LOG.debug("kill -{} {} failed: {}", signal, pid, e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    /**
     * 取进程 pid：Java 9+ 有 {@code Process.pid()}，Java 8 只能反射
     * {@code UNIXProcess.pid}。两层都失败就返回 null（调用方退化处理）。
     */
    private static Long pidOf(Process process) {
        try {
            Method pidMethod = Process.class.getMethod("pid");
            Object value = pidMethod.invoke(process);
            if (value instanceof Long) {
                return (Long) value;
            }
        } catch (Throwable ignore) {
            // Java 8：没有这个方法，继续走反射字段
        }
        try {
            Field field = process.getClass().getDeclaredField("pid");
            field.setAccessible(true);
            Object value = field.get(process);
            if (value instanceof Number) {
                return ((Number) value).longValue();
            }
        } catch (Throwable ignore) {
            // 拿不到就算了
        }
        return null;
    }

    /**
     * 收尾两路读线程：先给 500ms 读到 EOF，仍未结束就关掉我们这一端的管道。
     *
     * <p>关门这一步是必要的：若孙进程杀不掉（见 {@link #canKillProcessTree()}），
     * 它们还握着写端，读线程就永远等不到 EOF——实测能把一次 300ms 的超时拖成
     * 十几秒。
     *
     * @return 两路是否都在限期内读完；false 表示输出可能不完整
     */
    private static boolean finishDrains(Drain out, Drain err) {
        out.awaitDone(500);
        err.awaitDone(500);
        if (!out.finished()) {
            out.closeQuietly();
        }
        if (!err.finished()) {
            err.closeQuietly();
        }
        out.awaitDone(2000);
        err.awaitDone(2000);
        return out.finished() && err.finished();
    }

    private static boolean isWindows() {
        String os = System.getProperty("os.name");
        return os != null && os.toLowerCase().startsWith("windows");
    }

    /** 进程树能力探测结果：JDK 9+ 的 ProcessHandle / 可用的 ps，二选一即可 */
    private static final class Capabilities {

        /** Java 9+ 的 {@code ProcessHandle} 接口；Java 8 上为 null */
        static final Class<?> HANDLE_TYPE = resolveHandleType();

        static final boolean HANDLES = HANDLE_TYPE != null;

        static final boolean PS = probePs();

        private static Class<?> resolveHandleType() {
            try {
                return Class.forName("java.lang.ProcessHandle");
            } catch (Throwable ignore) {
                return null;
            }
        }

        /**
         * 真跑一次 ps 看能不能用：只看文件在不在是不够的——macOS 的
         * {@code /bin/ps} 是 setuid 程序，沙箱策略会以“Operation not permitted”
         * 拒掉，退出码是 126 而不是“找不到命令”。
         */
        private static boolean probePs() {
            if (isWindows()) {
                return false;
            }
            Process process = null;
            try {
                ProcessBuilder builder = new ProcessBuilder("/bin/ps", "-axo", "pid=");
                builder.redirectErrorStream(true);
                process = builder.start();
                return process.waitFor(2, TimeUnit.SECONDS) && process.exitValue() == 0;
            } catch (Throwable ignore) {
                return false;
            } finally {
                if (process != null) {
                    process.destroy();
                }
            }
        }

    }

    private void assertNotMainLoop(String operation) {
        if (Thread.currentThread() == ctx.scheduler.mainLoopThread()) {
            throw new IllegalStateException(operation + " blocks on a child process and must"
                    + " not run on the main loop; use the Promise-returning variant instead");
        }
    }

    @Override
    public String toString() {
        return "ShellService(root=" + root + ", policy=" + policy + ")";
    }

    /**
     * 一路输出的读取器：读满上限后继续读但丢弃，保证子进程不会因为管道满而卡死；
     * 同时记下截断前的总字节数，供结果里的诊断用。
     */
    private static final class Drain extends Thread {

        private final InputStream in;

        private final int cap;

        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        private long total;

        private boolean truncated;

        private volatile boolean finished;

        private Drain(InputStream in, int cap) {
            super("cordis-exec-drain");
            this.in = in;
            this.cap = cap;
            setDaemon(true);
        }

        static Drain start(InputStream in, int cap) {
            Drain drain = new Drain(in, cap);
            drain.start();
            return drain;
        }

        @Override
        public void run() {
            byte[] chunk = new byte[8192];
            try {
                int read;
                while ((read = in.read(chunk)) > 0) {
                    total += read;
                    int room = cap - buffer.size();
                    if (room > 0) {
                        buffer.write(chunk, 0, Math.min(room, read));
                    }
                    if (read > room) {
                        truncated = true;
                    }
                }
            } catch (IOException e) {
                // 进程被杀时流会提前断开：这是超时路径的正常现象，不是错误
            } finally {
                finished = true;
                try {
                    in.close();
                } catch (IOException ignore) {
                    // 关闭失败无需上报
                }
            }
        }

        void awaitDone(long millis) {
            try {
                join(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        boolean finished() {
            return finished;
        }

        /** 关掉我们这一端的读句柄：让卡在 read 上的线程收尾（只在确定不再需要输出时调） */
        void closeQuietly() {
            try {
                in.close();
            } catch (IOException ignore) {
                // 已经关了或者进程已退出：都不影响结论
            }
        }

        String text() {
            return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
        }

    }

}
