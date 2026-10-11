package com.itwangkai.kb.common.util;

import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;

/**
 * ID 相关工具。文档 §5.1 规划的位置（雪花 ID 生成将来也放这里）。
 *
 * <p><b>为什么需要一个"字符串转 Long"的工具</b>：文档 §1.6 要求所有 ID 在 JSON 里是
 * <b>string</b>（Long 的雪花 ID 超出 JS 安全整数范围），所以前端发回来的 ID 全是字符串。
 * 转成 Long 这一步在每个入参里都要做，而<b>格式不对时必须返回 10001 参数错误，不能让它
 * 抛 NumberFormatException</b> —— 那样会被全局异常处理器兜成 500「系统繁忙」，
 * 前端完全不知道是自己参数写错了。
 */
public final class IdUtils {

    private IdUtils() {
    }

    /**
     * 把字符串 ID 解析成 {@code Long}。
     *
     * @param raw       原始值
     * @param fieldName 字段名，用于拼错误提示（如"所属部门"）
     * @throws BizException 为空或不是合法数字时抛 10001
     */
    public static Long parseLong(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(ResultCode.PARAM_INVALID, fieldName + "不能为空");
        }
        try {
            return Long.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            throw new BizException(ResultCode.PARAM_INVALID, fieldName + "不是合法的数字 ID：" + raw);
        }
    }

    /** Long → String，null 安全。 */
    public static String str(Long value) {
        return value == null ? null : String.valueOf(value);
    }
}
