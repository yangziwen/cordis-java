package cordis.agent.shell;

import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import cordis.agent.Tool;
import cordis.shell.ExecDeniedException;
import cordis.shell.ExecRequest;
import cordis.shell.ExecResult;
import cordis.shell.ShellService;

/**
 * {@code run_script}：在工作区内跑一个已落盘的脚本文件，把退出码与两路输出
 * 回填给模型。
 *
 * <h3>为什么参数是"脚本文件"而不是一条命令</h3>
 *
 * <p>这是能力层定下的形状：模型先 {@code write_file} 把脚本写进工作区，再执行。
 * 好处是脚本本身成为<b>可审阅的工件</b>——人能看到它要干什么，git 能 diff，
 * 下次还能重跑。反过来说，{@code -c} 这类"把代码塞进命令行"的写法在能力层
 * 就会被拒，模型只会拿到一句明确的错误，而不是一条绕开审查的执行路径。
 *
 * <h3>失败怎么回填</h3>
 *
 * <p>两种失败刻意分开，都不抛异常（抛出去会让整次 tool_call 变成框架错误，
 * 而模型其实还能换条路走）：
 *
 * <ul>
 *   <li><b>跑了但失败</b>（非 0 退出、超时被杀）：正常返回 JSON，带
 *       {@code exitCode} / {@code timedOut} / {@code stderr}，由模型决定改脚本
 *       还是改参数；</li>
 *   <li><b>没跑起来</b>（策略拒绝、参数非法、脚本不在工作区）：返回
 *       {@code {"error": ..., "denied": true|false}}，策略拒绝额外给 {@code hint}。</li>
 * </ul>
 */
final class RunScriptTool implements Tool {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ShellService shell;

    /** 模型没写 interpreter 时用的默认解释器；null 表示必须由模型指定 */
    private final String defaultInterpreter;

    RunScriptTool(ShellService shell, String defaultInterpreter) {
        this.shell = shell;
        this.defaultInterpreter = defaultInterpreter;
    }

    @Override
    public String name() {
        return "run_script";
    }

    @Override
    public String description() {
        return "在工作区内执行一个已经写好的脚本文件（如 .py / .sh），返回退出码、"
                + "标准输出与标准错误。参数逐个传递，不经过 shell——分号、管道、$() 都只是"
                + "普通字符。不接受把代码直接写在参数里的写法（如 -c）：先用 write_file 把"
                + "脚本写进工作区，再执行它。只能执行被允许的程序；超时会把子进程一起清理；"
                + "输出过长会截断。";
    }

    @Override
    public String parametersSchema() {
        // 用节点拼而不是手写 JSON 文本：description 里要嵌入配置决定的默认解释器，
        // 手写就得自己管引号转义，一处漏转义整段 schema 就废了
        ObjectNode properties = JSON.createObjectNode();
        properties.set("script", string("工作区内的脚本文件路径，相对工作区根，如 tools/check.py"));
        properties.set("interpreter", string(defaultInterpreter == null
                ? "执行器，如 python3 / sh / node（必须是被允许的程序）"
                : "执行器，默认 " + defaultInterpreter + "；也可显式指定被允许的其它程序"));
        properties.set("args", arrayOfStrings("传给脚本的参数，逐个传递（可选）"));
        properties.set("cwd", string("工作目录，相对工作区根，默认工作区根（可选）"));
        properties.set("timeoutMs", number("超时毫秒数，默认由服务端决定（可选）"));

        ObjectNode schema = JSON.createObjectNode();
        schema.put("type", "object");
        schema.set("properties", properties);
        schema.putArray("required").add("script");
        return schema.toString();
    }

    /** schema 里的叶子类型：只差 type 与 description 两个字段 */
    private static ObjectNode string(String description) {
        ObjectNode node = JSON.createObjectNode();
        node.put("type", "string");
        if (description != null) {
            node.put("description", description);
        }
        return node;
    }

    private static ObjectNode number(String description) {
        ObjectNode node = JSON.createObjectNode();
        node.put("type", "number");
        node.put("description", description);
        return node;
    }

    private static ObjectNode arrayOfStrings(String description) {
        ObjectNode node = JSON.createObjectNode();
        node.put("type", "array");
        node.put("description", description);
        node.set("items", string(null));
        return node;
    }

    @Override
    public String run(String arguments) throws Exception {
        JsonNode args = JSON.readTree(arguments == null || arguments.trim().isEmpty()
                ? "{}" : arguments);
        String script = args.path("script").asText("").trim();
        String interpreter = args.path("interpreter").asText("").trim();
        if (interpreter.isEmpty()) {
            interpreter = defaultInterpreter;
        }
        if (interpreter == null || interpreter.isEmpty()) {
            return error("interpreter is required: pass \"interpreter\" (e.g. \"python3\")"
                    + " — this server has no default one", false);
        }
        if (script.isEmpty()) {
            return error("script is required: path of a script file inside the workspace", false);
        }

        ExecRequest request = new ExecRequest(
                argv(interpreter, script, args.path("args")),
                args.path("cwd").asText(""),
                args.path("timeoutMs").asLong(0),
                0);
        try {
            return render(shell.runSync(request));
        } catch (ExecDeniedException e) {
            // 策略拒绝不是模型的错，给 hint 让它别再拿同一个程序反复重试
            return error(e.getMessage(), true);
        } catch (IllegalArgumentException e) {
            return error(e.getMessage(), false);
        } catch (RuntimeException e) {
            return error(e.getClass().getSimpleName() + ": " + e.getMessage(), false);
        }
    }

    private static List<String> argv(String interpreter, String script, JsonNode args) {
        List<String> argv = new ArrayList<String>();
        argv.add(interpreter);
        argv.add(script);
        if (args != null && args.isArray()) {
            for (JsonNode arg : args) {
                argv.add(arg.isTextual() ? arg.asText() : arg.toString());
            }
        }
        return argv;
    }

    /** 结果塑形：只留模型判断下一步需要的字段 */
    private static String render(ExecResult result) {
        ObjectNode out = JSON.createObjectNode();
        out.put("exitCode", result.exitCode);
        out.put("succeeded", result.succeeded());
        out.put("timedOut", result.timedOut);
        out.put("truncated", result.truncated);
        out.put("elapsedMs", result.elapsedMs);
        out.put("command", result.argv.toString());
        out.put("stdout", result.stdout);
        out.put("stderr", result.stderr);
        out.put("stdoutBytes", result.stdoutBytes);
        out.put("stderrBytes", result.stderrBytes);
        return out.toString();
    }

    private static String error(String message, boolean denied) {
        ObjectNode out = JSON.createObjectNode();
        out.put("error", message == null ? "unknown error" : message);
        out.put("denied", denied);
        if (denied) {
            // 两种拒绝都在这里：程序不在白名单，或（开了人审时）审批人点了拒绝/没人在
            out.put("hint", "这条命令没有被允许：可能程序不在白名单，也可能审批人拒绝了它"
                    + "或等待超时。看 error 里的原因；不要拿同一个程序反复重试");
        }
        return out.toString();
    }

}
