package com.itwangkai.kb.modules.doc.convert;

import com.itwangkai.kb.common.enums.DocStatus;
import com.itwangkai.kb.common.util.TimeFormat;
import com.itwangkai.kb.modules.doc.dto.DocDetailRow;
import com.itwangkai.kb.modules.doc.dto.DocDetailVO;
import com.itwangkai.kb.modules.doc.dto.DocListRow;
import com.itwangkai.kb.modules.doc.dto.DocStatusVO;
import com.itwangkai.kb.modules.doc.dto.DocVO;
import lombok.extern.slf4j.Slf4j;

/**
 * 文档行 → 出参。与 {@code KbConverter} / {@code UserConverter} 同一套做法（手写、不用 MapStruct）。
 *
 * <p><b>{@code uploadedByName} 必须由调用方传进来</b>（来自 {@code UserService#idToName}
 * 的批量结果），和 {@code KbConverter.toVO} 收 {@code myPermLevel} 是同一个规矩：
 * 转换器不碰 Service，也不该知道"用户名叫什么查"。留一个不带名字的重载早晚会被人图省事调它，
 * 结果是列表里上传人全空、却没有任何报错。
 */
@Slf4j
public final class DocConverter {

    private DocConverter() {
    }

    /** 行 → 列表项 */
    public static DocVO toVO(DocListRow row, String uploadedByName) {
        if (row == null) {
            return null;
        }
        return new DocVO(
                str(row.getId()),
                str(row.getKbId()),
                row.getKbName(),
                row.getTitle(),
                row.getFileName(),
                row.getFileType(),
                zeroIfNull(row.getFileSize()),
                row.getStatus(),
                zeroIfNull(row.getChunkCount()),
                row.getErrorMessage(),
                uploadedByName,
                TimeFormat.iso(row.getCreatedAt()),
                TimeFormat.iso(row.getUpdatedAt()));
    }

    /**
     * 行 → 详情。
     *
     * <p>这段是<b>按位置传参</b>的，19 个参数里有好几个同类型（两个 Integer 计数、两个时间串），
     * 顺序写错编译器不会报错。所以 {@code DocApiWebTest} 对详情里的每个字段都单独做了断言，
     * 而不是只看"整体形状对"。改 {@link DocDetailVO} 的组件顺序时，必须同步改这里。
     */
    public static DocDetailVO toDetailVO(DocDetailRow row, String uploadedByName) {
        if (row == null) {
            return null;
        }
        return new DocDetailVO(
                str(row.getId()),
                str(row.getKbId()),
                row.getKbName(),
                row.getTitle(),
                row.getFileName(),
                row.getFileType(),
                zeroIfNull(row.getFileSize()),
                row.getStatus(),
                zeroIfNull(row.getChunkCount()),
                row.getErrorMessage(),
                uploadedByName,
                TimeFormat.iso(row.getCreatedAt()),
                TimeFormat.iso(row.getUpdatedAt()),
                row.getIndexVersion(),
                row.getPageCount(),
                isTrue(row.getOcr()),
                zeroIfNull(row.getHeadingPathCount()),
                row.getTags(),
                row.getExtraMeta());
    }

    /**
     * 行 → 状态（§3.5.7）。{@code progress} / {@code finished} 都取自 {@link DocStatus}。
     *
     * <p><b>认不出的状态怎么办</b>：{@code kb_doc.status} 只由 {@code DocStatusMachine} +
     * {@code applyStatus} 写，写入前会校验是合法枚举名，所以读到脏值只可能来自手工改库
     * （项目里明确禁止，见 §5.2）。真遇到时这里做两件事，都是刻意的：
     * <ul>
     *   <li>{@code status} <b>原样回传</b> —— 不篡改成 {@code FAILED}。字段是对库的如实描述，
     *       编一个值会让人查不出问题在哪。</li>
     *   <li>{@code finished} 给 {@code true} —— 让前端**停止轮询**。这个值只可能来自
     *       一次数据损坏，而让它继续每 2 秒问一次，等于把一个静态的数据问题
     *       变成一个永不停止的请求。</li>
     * </ul>
     * {@code progress} 相应地给 0（没有依据给任何其他数字）。
     * 每次命中都会打 WARN —— 这是需要人工介入的信号，不该是静默降级。
     */
    public static DocStatusVO toStatusVO(Long docId, String rawStatus, Integer chunkCount, String errorMessage) {
        DocStatus status = DocStatus.find(rawStatus);
        if (status == null) {
            log.warn("kb_doc.status 出现 DocStatus 认不出的值，按'不再轮询'处理 docId={} status={}",
                    docId, rawStatus);
            return new DocStatusVO(str(docId), rawStatus, 0, zeroIfNull(chunkCount), errorMessage, true);
        }
        return new DocStatusVO(
                str(docId),
                status.name(),
                status.getProgress(),
                zeroIfNull(chunkCount),
                errorMessage,
                status.isTerminal());
    }

    /** Long ID → String。理由见 {@code DocVO} 的类注释（JS 安全整数范围） */
    public static String str(Long value) {
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 计数类字段的 null 兜底。数据库里这几列都是 {@code NOT NULL DEFAULT 0}，
     * 理论上取不到 null；但前端拿 null 做减法会得到 {@code NaN}（不报错，直接显示成"切片数 NaN"），
     * 所以统一收口，成本是一个三元表达式。
     *
     * <p>两个重载分别对应 {@code BIGINT} 与 {@code INT} 列，<b>不要合成一个</b>：
     * 返回值类型要和 VO 的组件类型对上（返回 {@code long} 去装箱成 {@code Integer} 编译不过），
     * 而"都返回 long"会让 {@code fileSize} 那种超出 int 的值被截断。
     */
    private static long zeroIfNull(Long value) {
        return value == null ? 0L : value;
    }

    private static int zeroIfNull(Integer value) {
        return value == null ? 0 : value;
    }

    /** {@code TINYINT} 的 1/0 → boolean。null 按 false（DDL 是 NOT NULL DEFAULT 0） */
    private static boolean isTrue(Integer flag) {
        return flag != null && flag != 0;
    }
}
