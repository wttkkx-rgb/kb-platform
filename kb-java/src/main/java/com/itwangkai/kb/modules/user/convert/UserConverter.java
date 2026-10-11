package com.itwangkai.kb.modules.user.convert;

import com.itwangkai.kb.common.util.TimeFormat;
import com.itwangkai.kb.modules.user.dto.UserVO;
import com.itwangkai.kb.modules.user.entity.SysUser;

import java.util.Arrays;
import java.util.List;

/**
 * 实体 ↔ DTO 转换。文档 §5.2 要求"出参经 convert 转 DTO，entity 不出 service 层"。
 *
 * <p><b>为什么手写而不是上 MapStruct</b>：文档提了 MapStruct，但它的字段映射是隐式的，
 * 而本项目有几个<b>必须显式处理</b>的地方 —— Long→String 的 ID 转换、逗号分隔的角色串
 * 拆成 List、时间格式化成带时区字符串。这些用 MapStruct 反而要写一堆
 * {@code @Mapping(expression = ...)}，比手写还长，还多引一个注解处理器
 * （Boot 4 + Lombok 已经要在 maven-compiler-plugin 里配 annotationProcessorPaths，
 * 加 MapStruct 得再配一遍，配错就是编译过、运行期字段全 null）。
 * 等将来出现"纯字段搬运"的大对象，再引 MapStruct 才有收益。
 */
public final class UserConverter {

    /** 角色码在 {@code sys_user.roles} 里的分隔符。角色码本身不允许含逗号 */
    public static final String ROLE_SEPARATOR = ",";

    private UserConverter() {
    }

    /** {@code "USER,KB_ADMIN"} → {@code ["USER","KB_ADMIN"]}；空/空白返回空列表。 */
    public static List<String> splitRoles(String roles) {
        if (roles == null || roles.isBlank()) {
            return List.of();
        }
        return Arrays.stream(roles.split(ROLE_SEPARATOR))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
    }

    /** {@code ["USER","KB_ADMIN"]} → {@code "USER,KB_ADMIN"}；null/空 → {@code "USER"}。 */
    public static String joinRoles(List<String> roles) {
        if (roles == null || roles.isEmpty()) {
            return "USER";
        }
        return roles.stream()
                .filter(r -> r != null && !r.isBlank())
                .map(String::trim)
                .distinct()
                .reduce((a, b) -> a + ROLE_SEPARATOR + b)
                .orElse("USER");
    }

    /**
     * 实体 → 出参。
     *
     * @param user     用户实体
     * @param deptName 部门名称（调用方 join 好传进来；部门不存在时传 {@code null}）
     */
    public static UserVO toVO(SysUser user, String deptName) {
        if (user == null) {
            return null;
        }
        return new UserVO(
                str(user.getId()),
                user.getUsername(),
                user.getNickname(),
                str(user.getDeptId()),
                deptName,
                splitRoles(user.getRoles()),
                user.getStatus(),
                TimeFormat.iso(user.getCreatedAt()));
    }

    /** Long ID → String。见 UserVO 里关于 JS 精度丢失的说明 */
    public static String str(Long value) {
        return value == null ? null : String.valueOf(value);
    }
}
