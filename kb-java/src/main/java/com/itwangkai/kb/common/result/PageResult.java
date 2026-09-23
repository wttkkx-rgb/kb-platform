package com.itwangkai.kb.common.result;

import lombok.Data;

import java.io.Serializable;
import java.util.Collections;
import java.util.List;

/**
 * 分页返回结构。列表接口统一用它，避免每个模块各写一套。
 *
 * <pre>
 * { "list": [], "total": 137, "pageNum": 1, "pageSize": 10, "pages": 14 }
 * </pre>
 *
 * @param <T> 列表元素类型
 */
@Data
public class PageResult<T> implements Serializable {

    private List<T> list;
    private long total;
    private long pageNum;
    private long pageSize;
    /** 总页数，由 total 与 pageSize 算出，避免前端重复计算 */
    private long pages;

    public static <T> PageResult<T> of(List<T> list, long total, long pageNum, long pageSize) {
        PageResult<T> r = new PageResult<>();
        r.list = list == null ? Collections.emptyList() : list;
        r.total = total;
        r.pageNum = pageNum;
        r.pageSize = pageSize;
        r.pages = pageSize <= 0 ? 0 : (total + pageSize - 1) / pageSize;
        return r;
    }

    public static <T> PageResult<T> empty(long pageNum, long pageSize) {
        return of(Collections.emptyList(), 0, pageNum, pageSize);
    }
}
