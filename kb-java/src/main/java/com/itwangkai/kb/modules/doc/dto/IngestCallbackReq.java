package com.itwangkai.kb.modules.doc.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.Data;

/**
 * {@code #36 POST /internal/ai/callback/ingest} 的请求体（文档 §3.7.1）。
 *
 * <p>字段与文档那张表<b>逐行对应</b>，逐个说明"缺了会怎样"：
 * <ul>
 *   <li>{@code docId} —— 唯一能定位文档的字段。<b>是 string</b>（§1.6：雪花 ID 超出
 *       JS 安全整数范围，JSON 里统一走字符串），服务层用 {@code IdUtils} 转 {@code Long}。</li>
 *   <li>{@code status} —— 目标状态，取值限于 {@code DocStatus} 的五个。校验只能做
 *       {@code @NotBlank}：真正的合法性要靠枚举，写在服务层（DTO 不该知道枚举）。</li>
 *   <li>{@code chunkCount} —— 已完成切片数。<b>可选</b>，且"不传"与"传 0"语义不同
 *       （不传 = 这次没报数，不该把库里的值抹成 0），所以是包装类型 {@code Integer}。</li>
 *   <li>{@code indexVersion} —— 幂等与防乱序的判据。<b>必填</b>：默认成 1 的话，
 *       重建索引期间一条没带版本的旧回调会被当成"当前版本"，把状态写回上一版。
 *       {@code @Min(1)} 对齐 {@code kb_doc.index_version} 的 {@code NOT NULL DEFAULT 1}。</li>
 *   <li>{@code errorMessage} —— {@code FAILED} 时必填。这条<b>跨字段</b>规则在服务层判，
 *       注解层面写不出来（除非自定义校验器，为一个字段不值当）。</li>
 *   <li>{@code costMs} —— 处理耗时。<b>目前没有落点</b>：{@code kb_doc} 没有对应列，
 *       §3.7.1 却列了它。服务层只把它写进日志（排查"这一版索引慢在哪一步"时能看到），
 *       待定项里单独记了一条。收下而不是拒绝，是因为为一个用不上的字段拒绝整条回调，
 *       会把状态更新一起挡住。</li>
 * </ul>
 */
@Data
public class IngestCallbackReq {

    @NotBlank(message = "docId 不能为空")
    private String docId;

    @NotBlank(message = "status 不能为空")
    private String status;

    @PositiveOrZero(message = "chunkCount 不能为负")
    private Integer chunkCount;

    @NotNull(message = "indexVersion 不能为空")
    @Min(value = 1, message = "indexVersion 最小是 1")
    private Integer indexVersion;

    private String errorMessage;

    @PositiveOrZero(message = "costMs 不能为负")
    private Integer costMs;
}
