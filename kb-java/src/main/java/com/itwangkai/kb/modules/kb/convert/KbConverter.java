package com.itwangkai.kb.modules.kb.convert;

import com.itwangkai.kb.common.util.TimeFormat;
import com.itwangkai.kb.modules.kb.dto.KbDetailVO;
import com.itwangkai.kb.modules.kb.dto.KbGrantRow;
import com.itwangkai.kb.modules.kb.dto.KbGrantVO;
import com.itwangkai.kb.modules.kb.dto.KbListRow;
import com.itwangkai.kb.modules.kb.dto.KbVO;
import com.itwangkai.kb.modules.kb.entity.KbGrant;

import java.util.Map;

/**
 * 行 → 出参转换。与 {@code UserConverter} 同一套做法（手写、不用 MapStruct），
 * 理由见那里的说明，这里不重复。
 *
 * <p>两个容易漏的点：
 * <ul>
 *   <li>统计三件套在 SQL 里是 {@code COUNT(*)} 出来的，理论上不会是 null；
 *       但 {@code LEFT JOIN} 场景下仍可能为 null（虽然这里不涉及），
 *       所以 {@code null} 一律兜底成 {@code 0L} —— 前端拿到 null 做减法会得到 NaN。</li>
 *   <li>{@code ownerName} 允许为 null，<b>不兜底成空串</b>：
 *       "创建人未知"和"创建人叫空字符串"是两回事，前者前端应该显示占位符。</li>
 * </ul>
 */
public final class KbConverter {

    private KbConverter() {
    }

    /**
     * 行 → 列表项。见 KbVO 里关于 ID 用 String 的说明。
     *
     * <p>{@code myPermLevel} <b>必须由调用方传进来</b>（来自
     * {@code KbPermissionService#effectiveLevels} 的批量结果），不在这里查：
     * 转换器不碰 Service（同一个文件里 {@link #toGrantVO} 也是这个规矩），
     * 而且"当前用户是谁"它也不知道 —— 那是 {@code UserContext} 的事。
     *
     * <p>所以这个签名里<b>没有</b>单参数的 {@code toVO(KbListRow)} 重载：
     * 留一个不带权限的重载，早晚会有人图省事调它，结果列表里那个字段恒为 null，
     * 表现是"编辑按钮全都不见了"，却没有任何报错。
     */
    public static KbVO toVO(KbListRow row, String myPermLevel) {
        if (row == null) {
            return null;
        }
        return new KbVO(
                str(row.getId()),
                row.getName(),
                row.getCode(),
                row.getDescription(),
                row.getVisibility(),
                nullToZero(row.getDocCount()),
                nullToZero(row.getReadyCount()),
                nullToZero(row.getChunkCount()),
                row.getOwnerName(),
                TimeFormat.iso(row.getUpdatedAt()),
                myPermLevel);
    }

    /** 行 → 详情。比列表项多出切片参数与创建时间 */
    public static KbDetailVO toDetailVO(KbListRow row) {
        if (row == null) {
            return null;
        }
        return new KbDetailVO(
                str(row.getId()),
                row.getName(),
                row.getCode(),
                row.getDescription(),
                row.getVisibility(),
                row.getChunkSize(),
                row.getChunkOverlap(),
                row.getEmbeddingModel(),
                str(row.getOwnerId()),
                row.getOwnerName(),
                nullToZero(row.getDocCount()),
                nullToZero(row.getReadyCount()),
                nullToZero(row.getChunkCount()),
                TimeFormat.iso(row.getCreatedAt()),
                TimeFormat.iso(row.getUpdatedAt()));
    }

    /** Long ID → String。见 KbVO 里关于 JS 精度丢失的说明 */
    public static String str(Long value) {
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 行 → 授权列表项（文档 §3.4.2）。
     *
     * <p>名字是<b>外部传进来的</b>而不是在这里查：转换器不该碰 Service，
     * 也不该知道"部门名去哪个缓存拿、用户名叫什么查"。Service 那边已经为了
     * 判重/校验把两张名字表拿好了，顺手复用，避免为了列表页再查一遍。
     *
     * <p>{@code subjectName} / {@code grantedByName} <b>允许为 null</b>，
     * 不兜底成空串 —— 主体被删掉、创建人被停用，都是真实状态，
     * 前端该显示"已失效"而不是一片空白。所以这里只查表、不编造。
     *
     * <p>{@code includeSubDept} 用 {@code Integer} 转 {@code boolean} 时按
     * "非 0 即 true" 处理，{@code null} 也当成 true —— 与 DDL 的
     * {@code NOT NULL DEFAULT 1} 一致，出现 null 只可能是老数据或手工改库。
     */
    public static KbGrantVO toGrantVO(KbGrantRow row,
                                     Map<Long, String> deptNames,
                                     Map<Long, String> userNames) {
        if (row == null) {
            return null;
        }
        boolean isDept = KbGrant.SUBJECT_DEPT.equals(row.getSubjectType());
        String subjectName = isDept ? deptNames.get(row.getSubjectId()) : userNames.get(row.getSubjectId());
        return new KbGrantVO(
                str(row.getId()),
                row.getSubjectType(),
                str(row.getSubjectId()),
                subjectName,
                row.getPermLevel(),
                row.getIncludeSubDept() == null || row.getIncludeSubDept() != 0,
                row.getGrantedBy() == null ? null : userNames.get(row.getGrantedBy()),
                TimeFormat.iso(row.getGrantedAt()));
    }

    private static long nullToZero(Long value) {
        return value == null ? 0L : value;
    }
}
