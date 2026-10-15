package com.itwangkai.kb.modules.doc.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

/**
 * 文档列表查询条件（文档 §3.5.5）。
 *
 * <p>分页约束按文档 §1.5，与 {@code KbQuery} / {@code UserQuery} 同一套数值
 * （默认 10、上限 100）。上限必须在注解里拒绝 —— 不能指望 MyBatis-Plus 的
 * {@code maxLimit} 兜底，它是静默截断、不报错也不改返回体里的 {@code pageSize}。
 *
 * <p><b>为什么 {@code status} / {@code sortBy} / {@code order} 这三个字段没有 {@code @Pattern}</b>：
 * 它们的合法取值各自还有第二个"实现方"，加注解就会变成两处规则、迟早漂移 ——
 * <ul>
 *   <li>{@code status} 的合法值就是 {@code DocStatus} 枚举。校验放注解里，
 *       等于把枚举名在正则里再抄一遍，而且抄的这一份是<b>大小写敏感</b>的，
 *       枚举那边的 {@code DocStatus#find} 却刻意容忍 {@code "ready"} 这种写法
 *       （见那个方法的注释）。两处口径不一致，表现是"同一个值在查询条件里被拒、
 *       在回调里被接受"。所以这里交给 Service 用 {@code DocStatus#find} 判。</li>
 *   <li>{@code sortBy} / {@code order} 的合法值由 {@code KbDocMapper.xml} 里那段
 *       {@code ORDER BY} 的 {@code <choose>} 分支实现。写在注解里同样会分叉，
 *       而且排序字段这种"加了新值忘了改 XML"的失误，注解根本拦不住
 *       （它只知道字符串合法，不知道那个分支存不存在）。</li>
 * </ul>
 * 三者都由 {@code DocServiceImpl} 归一化，不合法一律 {@code 10001}。
 *
 * <p><b>没有"按上传人过滤"参数</b>：文档 §3.5.5 没设计这个字段，不凭猜测加。
 */
@Data
public class DocQuery {

    /**
     * 所属知识库过滤，字符串形式的雪花 ID（§1.6）。
     *
     * <p>不传 = "当前用户能看到的全部库"；传了则先判对该库的 READ 权限。
     * 这里用 {@code String} 而不是 {@code Long}，是为了让"格式不对"落到
     * {@code IdUtils#parseLong} 的 {@code 10001} 上，而不是让 Spring 的参数绑定
     * 抛 {@code MethodArgumentTypeMismatchException}（那个会被兜成 400 但文案是英文的）。
     */
    private String kbId;

    /** 解析状态过滤，取值见 {@code DocStatus}；不传 = 不过滤 */
    private String status;

    /** 标题模糊匹配。注意**只匹配 title，不含文件名** —— §3.5.5 的字段说明就是"标题模糊" */
    private String keyword;

    /** 排序字段：{@code createdAt}（默认）/ {@code fileSize} / {@code updatedAt} */
    private String sortBy = "createdAt";

    /** {@code asc} / {@code desc}（默认） */
    private String order = "desc";

    @Min(value = 1, message = "pageNum 从 1 开始")
    private Integer pageNum = 1;

    @Min(value = 1, message = "pageSize 至少为 1")
    @Max(value = 100, message = "pageSize 不能超过 100")
    private Integer pageSize = 10;
}
