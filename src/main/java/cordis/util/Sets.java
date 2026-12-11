package cordis.util;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

public class Sets {

    private Sets() {}

    /**
     * Java 8 兼容的 set 构造辅助（对应 Set.of）：只读、去重、保持书写顺序。
     *
     * <p>元素为 null 直接 fail-fast——null 在这里几乎总是"漏传了服务名"，
     * 放过去的话要到运行期才以一句没头绪的 NPE 暴露出来。
     */
    @SafeVarargs
    public static <T> Set<T> of(T... elements) {
        if (elements == null || elements.length == 0) {
            return Collections.emptySet();
        }
        Set<T> set = new LinkedHashSet<>(elements.length * 2);
        for (T element : elements) {
            if (element == null) {
                throw new IllegalArgumentException(
                        "Sets.of 收到 null 元素，检查调用方是否漏传了参数");
            }
            set.add(element);
        }
        return Collections.unmodifiableSet(set);
    }

}
