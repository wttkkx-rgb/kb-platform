package com.itwangkai.kb.modules.perm;

import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.modules.perm.mapper.KbPermissionMapper;
import com.itwangkai.kb.modules.perm.service.impl.KbPermissionServiceImpl;
import com.itwangkai.kb.modules.user.service.DeptService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@code KbPermissionService#accessibleDeptIds} —— 传给 Python 做向量层过滤的那个部门集合。
 *
 * <p><b>为什么这个方法的"方向"值得单独一个测试类</b>：它的规则是「自身 + <b>严格祖先</b>」，
 * 而同样自然的一种写法是「自身 + 后代」—— 两者都能编译、都能跑，区别只在权限模型上：
 * <ul>
 *   <li>{@code kb_grant.include_sub_dept} 说的是"授权挂在 <b>祖先</b> 部门上，覆盖它的整棵子树"
 *       （这条已由 {@code KbPermissionMapper.xml#grantSubjectMatch} 实现并测过）。</li>
 *   <li>所以对某个用户来说，"哪些授权会覆盖我"问的是"授权部门在不在我的<b>祖先链</b>上"。</li>
 *   <li>方向写反的后果<b>不是报错</b>，而是子部门用户的检索被整体过滤成空 ——
 *       表现为"知识库看得见、问什么都答不出依据"，很容易被当成"没召回到"而查很久。</li>
 * </ul>
 * 所以这里不止断言返回值，还断言<b>调用了哪个方法</b>：一旦有人把它换成
 * {@code selfAndDescendantIds}，那条 {@code never()} 会立刻变红。
 *
 * <p>纯单元测试（毫秒级），不连库 —— 部门表在 Java 侧已建好内存索引，
 * 这个方法本身就不该碰权限表，这一点也顺手钉住（{@code verifyNoInteractions}）。
 */
@DisplayName("accessibleDeptIds：自身 + 严格祖先（方向写反会让子部门什么都查不到）")
class AccessibleDeptIdsTest {

    private KbPermissionMapper permissionMapper;
    private DeptService deptService;
    private KbPermissionServiceImpl service;

    @BeforeEach
    void setUp() {
        permissionMapper = mock(KbPermissionMapper.class);
        deptService = mock(DeptService.class);
        service = new KbPermissionServiceImpl(permissionMapper, deptService);
    }

    @Test
    @DisplayName("★ 自身在前，祖先由近到远（总公司 1000 ← 研发部 1001 ← 前端组 1003）")
    void selfFirstThenAncestors() {
        when(deptService.ancestorIdsOf(1003L)).thenReturn(List.of(1001L, 1000L));
        LoginUser user = new LoginUser(5L, "wangwu", "王五", 1003L, List.of("USER"));

        assertThat(service.accessibleDeptIds(user)).containsExactly(1003L, 1001L, 1000L);

        verify(deptService).ancestorIdsOf(1003L);
        verify(deptService, never()).selfAndDescendantIds(any());
        verifyNoInteractions(permissionMapper);
    }

    @Test
    @DisplayName("已经在最顶层（没有祖先）→ 只有自身一个")
    void rootDeptYieldsItself() {
        when(deptService.ancestorIdsOf(1000L)).thenReturn(List.of());
        LoginUser user = new LoginUser(1L, "admin", "系统管理员", 1000L, List.of("USER", "KB_ADMIN"));

        assertThat(service.accessibleDeptIds(user)).containsExactly(1000L);
    }

    @Test
    @DisplayName("没有部门的用户 → 空列表（调用方必须据此短路，不能当成'不过滤'）")
    void userWithoutDeptYieldsEmpty() {
        LoginUser user = new LoginUser(9L, "nodept", "无部门", null, List.of("USER"));

        assertThat(service.accessibleDeptIds(user)).isEmpty();
        verify(deptService, never()).ancestorIdsOf(any());
    }

    @Test
    @DisplayName("user 为 null → 空列表（不抛异常）")
    void nullUserYieldsEmpty() {
        assertThat(service.accessibleDeptIds(null)).isEmpty();
        verifyNoInteractions(deptService);
    }
}
