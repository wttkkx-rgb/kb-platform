package com.itwangkai.kb.modules.kb.service;

import com.itwangkai.kb.common.result.PageResult;
import com.itwangkai.kb.modules.kb.dto.AuthorizeReq;
import com.itwangkai.kb.modules.kb.dto.AuthorizeResultVO;
import com.itwangkai.kb.modules.kb.dto.KbGrantQuery;
import com.itwangkai.kb.modules.kb.dto.KbGrantVO;

/**
 * 知识库授权服务（文档 §3.4）。
 *
 * <p>放在 {@code modules/kb} 而不是 {@code modules/perm}：
 * {@code modules/perm} 是<b>判定</b>层（回答"这个人能不能看/管这个库"），
 * 这里是<b>配置</b>层（增删授权关系本身）。判定层要能在不依赖配置层的前提下被调用
 * —— 检索、列表、详情都要用它，把它们混在一起会让"权限判定"这个最该稳定的地方
 * 跟着授权接口一起改。
 *
 * <p>三个方法的前置权限不同，别混用：
 * <ul>
 *   <li>{@link #authorize} 要 <b>MANAGE</b>（能给别人发权限的人，自己也必须能管这个库）</li>
 *   <li>{@link #page} 要 <b>READ</b>（照文档 §3.4.2）</li>
 *   <li>{@link #revoke} 要 <b>MANAGE</b></li>
 * </ul>
 */
public interface KbGrantService {

    /**
     * 批量授权（文档 §3.4.1）。默认增量添加，{@code replace=true} 时先全量作废再写入。
     *
     * <p><b>部分成功是正常返回，不是错误</b>：某一条重复（20003）或主体不存在（20004）
     * 只记进 {@code failedItems}，其余照常落库，整体仍是 200。
     * 会抛异常的只有"根本没权限"（10003）和"库不存在"（10004）。
     *
     * @return {@code successCount} + 逐条失败明细（无失败时 {@code failedItems} 是空列表，不是 null）
     */
    AuthorizeResultVO authorize(Long kbId, AuthorizeReq req);

    /** 授权列表（文档 §3.4.2），按 {@code grantedAt} 倒序分页 */
    PageResult<KbGrantVO> page(Long kbId, KbGrantQuery query);

    /**
     * 取消单条授权（文档 §3.4.3）。
     *
     * <p>删除后<b>立即失效</b>，没有缓存要等过期 —— 权限判定每次都是实时查库，
     * 这不是巧合，是文档 §3.4.3 明确要求的"无缓存脏读"。所以这里改完就结束，
     * 不需要通知任何人去刷缓存。
     *
     * @throws com.itwangkai.kb.common.exception.BizException 无权管理（10003）、
     *         该库下没有这条有效授权（10004）
     */
    void revoke(Long kbId, Long grantId);
}
