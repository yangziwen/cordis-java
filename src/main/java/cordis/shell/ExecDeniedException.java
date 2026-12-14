package cordis.shell;

/**
 * 命令被策略拒绝：{@link ShellService} 在<b>动手之前</b>问过
 * {@link CommandPolicy}，得到的是 false。
 *
 * <p>单独一个异常类型，是为了让上层（工具适配层 / 服务端）能把"策略不允许"
 * 和"执行失败"分开处理：前者是配置问题，重试一次也不会变；后者是事实，
 * 应该回填给模型。注意它只覆盖策略拒绝——沙箱越界、内联代码、程序不存在
 * 这类参数问题仍是 {@link IllegalArgumentException}。
 */
public class ExecDeniedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ExecDeniedException(String message) {
        super(message);
    }

}
