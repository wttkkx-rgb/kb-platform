package com.itwangkai.kb.modules.chat.support;

import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.util.IdUtils;
import com.itwangkai.kb.modules.perm.service.KbPermissionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 算"这个用户能看到什么"—— §3.6.6（检索调试）与 §3.6.5（问答）<b>共用同一份</b>。
 *
 * <p><b>为什么单独抽一个组件，而不是让两个 Service 各写一遍</b>：这段逻辑决定的是
 * 「哪些部门的切片能被召回」，也就是权限边界的唯一来源。抄第二份的代价不是多几十行代码，
 * 而是两份会漂移 —— 表现为"检索调试页查不到的东西，问答却能答出来"（或反过来），
 * 而且这种不一致**不会有任何报错**，只会等到某天有人对着两个页面对比才发现。
 *
 * <p>本次抽取是纯重构：{@code ChatProxyServiceImpl} 里原来那两个私有方法（
 * {@code effectiveKbIds} 与部门集合的取值）原样搬到这里，行为一字未改。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VisibleScopeResolver {

    private final KbPermissionService permissionService;

    /**
     * 算出本次要下发的可见范围。
     *
     * @param current         登录用户
     * @param requestedKbIds  调用方给的知识库范围，<b>可为 null / 空</b>（表示"不限"）；
     *                        非空时与用户可见集合求交集，越权部分忽略（不是报错）
     */
    public RetrievalScope resolve(LoginUser current, List<String> requestedKbIds) {
        List<String> deptIds = toStrings(permissionService.accessibleDeptIds(current));
        return new RetrievalScope(deptIds, effectiveKbIds(current, requestedKbIds));
    }

    /**
     * 算出真正下发的知识库集合。
     *
     * <p>不传 {@code kbIds} → 用当前用户<b>全部可见的库</b>（§3.6.6 的字段说明是"限定知识库"，
     * 不传就是"不限"，而不限的边界永远是可见集合，不能是"全部库"）。
     *
     * <p>传了 → 与可见集合求交集，<b>保持调用方给的顺序</b>（用 {@code LinkedHashSet} 去重）。
     * 顺序其实不影响结果，但保持它能让"我传了 3 个、回显里还是那 3 个的次序"这件事可核对。
     */
    private List<String> effectiveKbIds(LoginUser current, List<String> requested) {
        List<Long> visible = permissionService.accessibleKbIds(current);
        if (requested == null || requested.isEmpty()) {
            return toStrings(visible);
        }
        Set<Long> visibleSet = new LinkedHashSet<>(visible);
        Set<String> intersected = new LinkedHashSet<>(requested.size());
        for (String item : requested) {
            // 先解析成雪花号再比：直接比字符串的话，"09002" 与 "9002" 会被判成两个不同的库，
            // 于是"我明明有这个库的权限"却查不到东西。
            Long kbId = IdUtils.parseLong(item, "知识库 ID");
            if (visibleSet.contains(kbId)) {
                intersected.add(String.valueOf(kbId));
            }
        }
        return List.copyOf(intersected);
    }

    private static List<String> toStrings(List<Long> ids) {
        return ids.stream().map(String::valueOf).toList();
    }
}
