package cordis.shell;

/**
 * 执行前的<b>人审</b>关口：{@link CommandPolicy} 回答"这个程序准不准跑"，
 * 本接口回答"这一次、现在，准不准跑"。
 *
 * <p>两者刻意分开：
 *
 * <ul>
 *   <li>策略是<b>静态的、可预先声明</b>的——把它写进配置文件，重启不变；</li>
 *   <li>人审是<b>动态的、有上下文的</b>——同一条命令，昨天可以今天不行，
 *       因为它改的是 {@code ~/Documents} 还是 {@code /tmp}。</li>
 * </ul>
 *
 * <p>实现可以是任何东西：网页控制台的一个弹窗（见 {@link ApprovalBoard}）、
 * 终端里的一次 y/n、一条工单系统的审批回调。能力层不关心形式，只要求
 * "返回时这件事已经有了结论"——所以本方法<b>允许阻塞</b>，由调用方
 * （{@link ShellService}）在 worker 线程上等它。
 *
 * <p>默认<b>不装</b>（{@code null}）：装配方已经用 {@link CommandPolicy}
 * 显式放行了程序，再强加一道人审只会让本地脚本化调用莫名挂住。是否要人审，
 * 由宿主决定（{@code AgentServer} 里是 {@code --exec-approve}）。
 */
@FunctionalInterface
public interface ExecApproval {

    /**
     * 等一个决定。实现应当自己带超时——这里没有第二道保护，
     * 一个永不返回的实现会把 worker 线程一直占住。
     *
     * @param request 即将执行的命令：argv 已解析成绝对脚本路径，cwd 相对工作区根
     * @return true 才执行；false 或抛异常都视为拒绝
     */
    boolean approve(ExecRequest request);

    /** 拒绝/超时时写进错误信息里的名字，便于运维区分"策略拒"和"人拒" */
    default String describe() {
        return "exec approval";
    }

    /** 放行一切：等价于不装人审，只留策略 */
    static ExecApproval allowAll() {
        return request -> true;
    }

    /** 拒绝一切：用于"先装上、稍后再接 UI"的中间态 */
    static ExecApproval denyAll() {
        return request -> false;
    }

}
