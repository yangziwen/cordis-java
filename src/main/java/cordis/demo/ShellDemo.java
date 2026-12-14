package cordis.demo;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import cordis.core.Context;
import cordis.core.Fiber;
import cordis.shell.CommandPolicy;
import cordis.shell.ExecDeniedException;
import cordis.shell.ExecRequest;
import cordis.shell.ExecResult;
import cordis.shell.ShellPlugin;
import cordis.shell.ShellService;
import cordis.util.Maps;

/**
 * 命令执行能力层（P1）的验收演示：每条断言对应一处"看起来能跑、其实会出事"
 * 的实现细节。
 *
 * <ol>
 *   <li><b>不经过 shell</b>：{@code ;}、{@code $(whoami)} 必须是普通参数字符；</li>
 *   <li><b>禁止内联代码</b>：{@code sh -c "..."} 在动手之前就被拒；</li>
 *   <li><b>必须跑工作区内的脚本文件</b>：没有文件可跑、或在根外，都拒；</li>
 *   <li><b>沙箱</b>：cwd 用 {@code ../..} 逃不出工作区；</li>
 *   <li><b>策略</b>：不在白名单里的程序抛 {@link ExecDeniedException}；</li>
 *   <li><b>环境变量清洗</b>：子进程只看到白名单变量，{@code CORDIS_JAVA_*}
 *       这类密钥不会被一句 {@code env} 读走；</li>
 *   <li><b>超时 + 进程树清理</b>：超时后连孙进程一起杀掉，不留后台 {@code sleep}；</li>
 *   <li><b>输出截断</b>：超上限的部分读完即弃，结果里标 {@code truncated}；</li>
 *   <li><b>线程契约</b>：主循环上调 {@code runSync} 直接 fail-fast。</li>
 * </ol>
 *
 * <p>任何一条不成立就以非 0 退出，可直接进回归脚本。
 */
public final class ShellDemo {

    /** 环境变量白名单：与 ShellService.BASE_ENV 一致，外加显式设置的 PWD */
    private static final Set<String> EXPECTED_ENV = new HashSet<>(Arrays.asList(
            "PATH", "HOME", "LANG", "LC_ALL", "LC_CTYPE", "TMPDIR", "TEMP", "TMP",
            "SHELL", "USER", "LOGNAME", "PWD"));

    /**
     * sh 自己会补上的变量，与“继承”无关：{@code SHLVL} 是嵌套层数，{@code _}
     * 是可执行文件路径。它们出现在输出里不代表父进程环境漏了。
     */
    private static final Set<String> SHELL_INJECTED = new HashSet<>(Arrays.asList("SHLVL", "_"));

    private ShellDemo() {
    }

    public static void main(String[] argv) throws Exception {
        Checks checks = new Checks();
        Path workspace = Files.createTempDirectory("cordis-shell-demo");
        try {
            writeFixtures(workspace);

            Context root = Context.root();
            Fiber fiber = root.registry.use(ShellPlugin.INSTANCE, Maps.of(
                    "root", workspace,
                    "policy", CommandPolicy.allowlist("sh"),
                    "timeoutMs", 5000,
                    "maxOutputBytes", 4096)).await().join();
            System.out.println("shell fiber = " + fiber);
            System.out.println();

            ShellService shell = root.get("shell");
            if (shell == null) {
                System.out.println("[FAIL] shell 服务没有注册成功");
                System.exit(1);
            }

            sectionNoShell(checks, shell);
            sectionInlineCode(checks, shell);
            sectionScriptOnly(checks, shell);
            sectionSandbox(checks, shell);
            sectionPolicy(checks, shell);
            sectionEnv(checks, shell);
            sectionTimeout(checks, shell);
            sectionTruncate(checks, shell);
            sectionMainLoop(checks, shell, root);
            sectionAsync(checks, shell);
        } finally {
            deleteQuietly(workspace);
        }

        System.out.println();
        System.out.println("断言 " + (checks.passed + checks.failed) + " 条："
                + checks.passed + " 通过， " + checks.failed + " 失败");
        if (checks.failed > 0) {
            System.exit(1);
        }
        System.out.println("[shell-demo] PASS");
    }

    // ---------- 1. 不经过 shell ----------

    private static void sectionNoShell(Checks checks, ShellService shell) {
        System.out.println("== 1. 不经过 shell：; 与 $(...) 只是普通参数字符 ==");
        ExecResult result = shell.runSync(ExecRequest.of("sh", "hello.sh", "a;b"));
        checks.check("退出码 0", result.exitCode == 0, "exit=" + result.exitCode);
        checks.check("分号没有被当成命令分隔符",
                result.stdout.contains("hello a;b"), "stdout=" + result.stdout.trim());

        ExecResult subst = shell.runSync(ExecRequest.of("sh", "hello.sh", "$(whoami)"));
        checks.check("$(whoami) 没有被展开",
                subst.stdout.contains("hello $(whoami)"), "stdout=" + subst.stdout.trim());
    }

    // ---------- 2. 禁止内联代码 ----------

    private static void sectionInlineCode(Checks checks, ShellService shell) {
        System.out.println("== 2. 禁止内联代码：-c / -e / --eval 一律拒绝 ==");
        for (String flag : Arrays.asList("-c", "-e", "--eval", "--exec", "--command")) {
            String message = rejectedByArgument(shell, ExecRequest.of("sh", flag, "echo hi"));
            checks.check("拒绝 " + flag,
                    message != null && message.contains("inline code flag"), "message=" + message);
        }
    }

    // ---------- 3. 必须跑脚本文件 ----------

    private static void sectionScriptOnly(Checks checks, ShellService shell) {
        System.out.println("== 3. 必须跑工作区内的脚本文件 ==");
        String noFile = rejectedByArgument(shell, ExecRequest.of("sh"));
        checks.check("没有脚本文件时拒绝",
                noFile != null && noFile.contains("no script file"), "message=" + noFile);

        String outside = rejectedByArgument(shell, ExecRequest.of("sh", "/etc/hosts"));
        checks.check("根外文件不算脚本",
                outside != null && outside.contains("no script file"), "message=" + outside);

        String missing = rejectedByArgument(shell, ExecRequest.of("sh", "nope.sh"));
        checks.check("不存在的脚本拒绝",
                missing != null && missing.contains("no script file"), "message=" + missing);
    }

    // ---------- 4. 沙箱 ----------

    private static void sectionSandbox(Checks checks, ShellService shell) {
        System.out.println("== 4. 沙箱：cwd 逃不出工作区 ==");
        String escape = rejectedByArgument(shell,
                ExecRequest.of("sh", "hello.sh").cwd("../.."));
        checks.check("../.. 被拒",
                escape != null && escape.contains("escapes workspace root"), "message=" + escape);

        String absolute = rejectedByArgument(shell,
                ExecRequest.of("sh", "hello.sh").cwd("/etc"));
        checks.check("绝对路径 cwd 被拒",
                absolute != null && absolute.contains("escapes workspace root"), "message=" + absolute);

        ExecResult sub = shell.runSync(ExecRequest.of("sh", "../hello.sh").cwd("sub"));
        checks.check("子目录当 cwd + ../ 归一化仍在根内", sub.exitCode == 0 && sub.stdout.contains("hello"),
                "exit=" + sub.exitCode + ", stdout=" + sub.stdout.trim());
    }

    // ---------- 5. 策略 ----------

    private static void sectionPolicy(Checks checks, ShellService shell) {
        System.out.println("== 5. 策略：白名单之外的程序一律拒绝 ==");
        boolean denied = false;
        String message = null;
        try {
            shell.runSync(ExecRequest.of("python3", "hello.sh"));
        } catch (ExecDeniedException e) {
            denied = true;
            message = e.getMessage();
        } catch (RuntimeException e) {
            message = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        checks.check("python3 不在白名单 → ExecDeniedException", denied, "message=" + message);
        checks.check("拒绝信息里带上策略", message != null && message.contains("allowlist"),
                "message=" + message);
    }

    // ---------- 6. 环境变量清洗 ----------

    private static void sectionEnv(Checks checks, ShellService shell) {
        System.out.println("== 6. 环境变量清洗：子进程只看得到白名单变量 ==");
        ExecResult result = shell.runSync(ExecRequest.of("sh", "env.sh"));
        List<String> keys = new ArrayList<>();
        for (String line : result.stdout.split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                keys.add(line.substring(0, eq));
            }
        }
        List<String> leaked = new ArrayList<>();
        for (String key : keys) {
            if (!EXPECTED_ENV.contains(key) && !SHELL_INJECTED.contains(key)) {
                leaked.add(key);
            }
        }
        checks.check("没有白名单之外的变量（共 " + keys.size() + " 个）",
                leaked.isEmpty(), "泄漏=" + leaked);
        checks.check("CORDIS_JAVA_* 没有继承",
                !result.stdout.contains("CORDIS_JAVA_"), "stdout=" + result.stdout);
        checks.check("PATH 仍然可见", result.stdout.contains("PATH="), "stdout=" + result.stdout);

        // 反过来验证：父进程里确实存在、但不在白名单里的变量，子进程一定看不到。
        // 这比“白名单之外的一个都没有”更主动：它证明是清洗生效，而不是恰好没设置。
        String dropped = null;
        for (String key : System.getenv().keySet()) {
            if (!EXPECTED_ENV.contains(key) && !SHELL_INJECTED.contains(key)) {
                dropped = key;
                break;
            }
        }
        if (dropped == null) {
            System.out.println("   [SKIP] 交叉验证：父进程环境没有白名单之外的变量，本条无法验证");
        } else {
            checks.check("父进程的 " + dropped + " 没有传给子进程",
                    !result.stdout.contains(dropped + "="), "stdout=" + result.stdout);
        }
    }

    // ---------- 7. 超时与进程树 ----------

    private static void sectionTimeout(Checks checks, ShellService shell) {
        System.out.println("== 7. 超时：连孙进程一起杀掉 ==");
        ExecResult result = shell.runSync(ExecRequest.of("sh", "spawn.sh").timeoutMs(300));
        checks.check("标记超时", result.timedOut, result.toString());
        checks.check("退出码 -1", result.exitCode == -1, "exit=" + result.exitCode);
        checks.check("没有等到 30 秒自然结束", result.elapsedMs < 6000, result.elapsedMs + "ms");

        Path pidFile = shell.root().resolve("child.pid");
        String pid = readTrimmed(pidFile);
        checks.check("脚本记下了后台子进程 pid", pid != null && !pid.isEmpty(), "pid=" + pid);
        if (pid == null || pid.isEmpty()) {
            return;
        }
        if (shell.canKillProcessTree()) {
            checks.check("孙进程（sleep 30）已被清理", !alive(pid), "pid=" + pid + " 仍存活");
        } else {
            System.out.println("   [SKIP] 孙进程清理：本机无法枚举子进程"
                    + "（JDK 8 且 ps 被沙箱拒绝），能力层已自己 warn；待清理 pid=" + pid);
            // 进入降级路径时至少把残留的 sleep 收掉，别给下一次运行留垃圾
            killQuietly(pid);
        }
    }

    // ---------- 8. 输出截断 ----------

    private static void sectionTruncate(Checks checks, ShellService shell) {
        System.out.println("== 8. 输出截断 ==");
        ExecResult result = shell.runSync(ExecRequest.of("sh", "big.sh"));
        checks.check("标记截断", result.truncated, result.toString());
        checks.check("原文远超上限", result.stdoutBytes > 100_000, result.stdoutBytes + "B");
        checks.check("保留内容不超过上限", result.stdout.length() <= 4096,
                "len=" + result.stdout.length());
        checks.check("退出码仍是 0", result.exitCode == 0, "exit=" + result.exitCode);
    }

    // ---------- 9. 主循环契约 ----------

    private static void sectionMainLoop(Checks checks, ShellService shell, Context root)
            throws InterruptedException {
        System.out.println("== 9. 线程契约：主循环上不许同步跑命令 ==");
        final AtomicBoolean rejected = new AtomicBoolean(false);
        final AtomicBoolean finished = new AtomicBoolean(false);
        root.scheduler.execute(() -> {
            try {
                shell.runSync(ExecRequest.of("sh", "hello.sh"));
            } catch (IllegalStateException e) {
                rejected.set(e.getMessage().contains("main loop"));
            } finally {
                finished.set(true);
            }
        });
        root.scheduler.awaitIdle();
        checks.check("主循环上 runSync 直接 fail-fast",
                finished.get() && rejected.get(), "finished=" + finished.get());
    }

    // ---------- 10. 异步入口 ----------

    private static void sectionAsync(Checks checks, ShellService shell) {
        System.out.println("== 10. 异步入口：run() 走扩展池 ==");
        ExecResult result = shell.run(ExecRequest.of("sh", "hello.sh", "async")).join();
        checks.check("异步结果同样是退出码 0", result.exitCode == 0, "exit=" + result.exitCode);
        checks.check("stdout 正确", result.stdout.contains("hello async"), result.stdout.trim());
    }

    // ---------- 工具 ----------

    private static String rejectedByArgument(ShellService shell, ExecRequest request) {
        try {
            shell.runSync(request);
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        } catch (RuntimeException e) {
            return e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    /** 用 {@code kill -0} 判断进程是否还活着（能发信号 = 还存在） */
    private static boolean alive(String pid) {
        Process process = null;
        try {
            process = new ProcessBuilder("/bin/kill", "-0", pid).start();
            return process.waitFor(2, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    /** 尽力清掉一个残留进程（只在能力降级、演示要收尾时用） */
    private static void killQuietly(String pid) {
        Process process = null;
        try {
            process = new ProcessBuilder("/bin/kill", "-KILL", pid).start();
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (IOException ignore) {
            // 清理失败不影响断言结论
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    private static String readTrimmed(Path file) {
        try {
            return Files.exists(file) ? new String(Files.readAllBytes(file),
                    StandardCharsets.UTF_8).trim() : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static void writeFixtures(Path workspace) throws IOException {
        Files.createDirectories(workspace.resolve("sub"));
        write(workspace, "hello.sh", "#!/bin/sh\necho \"hello $1\"\n");
        write(workspace, "env.sh", "#!/bin/sh\nenv | sort\n");
        write(workspace, "big.sh", "#!/bin/sh\n"
                + "i=0\n"
                + "while [ $i -lt 5000 ]; do echo \"line $i ####################################\"; i=$((i+1)); done\n");
        // 孙进程验证：spawn.sh 起 inner.sh，inner.sh 再起 sleep 30
        write(workspace, "spawn.sh", "#!/bin/sh\nrm -f child.pid\nsh inner.sh &\necho $! > child.pid\nwait\n");
        write(workspace, "inner.sh", "#!/bin/sh\nsleep 30\n");
    }

    private static void write(Path dir, String name, String content) throws IOException {
        Files.write(dir.resolve(name), content.getBytes(StandardCharsets.UTF_8));
    }

    private static void deleteQuietly(Path dir) {
        try {
            Files.walk(dir)
                    .sorted(Comparator.reverseOrder())
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException ignore) {
                            // 临时目录清理失败不影响断言结论
                        }
                    });
        } catch (IOException ignore) {
            // 同上
        }
    }

    private static final class Checks {

        int passed;

        int failed;

        void check(String label, boolean ok, String detail) {
            if (ok) {
                passed++;
                System.out.println("   [PASS] " + label);
            } else {
                failed++;
                System.out.println("   [FAIL] " + label + (detail.isEmpty() ? "" : " —— " + detail));
            }
        }

    }

}
