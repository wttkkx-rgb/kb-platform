package com.itwangkai.kb.modules.kb.service;

import com.itwangkai.kb.common.result.PageResult;
import com.itwangkai.kb.modules.kb.dto.KbCreateReq;
import com.itwangkai.kb.modules.kb.dto.KbDetailVO;
import com.itwangkai.kb.modules.kb.dto.KbQuery;
import com.itwangkai.kb.modules.kb.dto.KbUpdateReq;
import com.itwangkai.kb.modules.kb.dto.KbUpdateVO;
import com.itwangkai.kb.modules.kb.dto.KbVO;

/**
 * 知识库服务（文档 §3.3.1 ~ §3.3.5）。
 *
 * <p>权限判定的入口全部是 {@code KbPermissionService}，本服务<b>不自己拼权限 SQL</b>
 * （§5.2 的硬性要求）。每个方法要什么权限写在各自的方法注释里。
 *
 * <p><b>§3.3.6 统计看板不在这里</b>，原因见实现类里的说明。
 */
public interface KbService {

    /**
     * 新建知识库（§3.3.1）。任何登录用户都可以建，建出来的库归他所有
     * （创建人隐含 MANAGE 权限，否则他建完就管不了自己的库）。
     *
     * @return 新知识库 ID
     * @throws com.itwangkai.kb.common.exception.BizException 名称重复 {@code 20001}、参数冲突 {@code 10001}
     */
    Long create(KbCreateReq req);

    /**
     * 列表（§3.3.2）。<b>只返回当前用户有权访问的库</b>
     * （部门授权 ∪ 用户授权 ∪ INTERNAL ∪ 自己建的），过滤逻辑全在 KbPermissionService。
     *
     * <p>每个返回项带 {@code myPermLevel}（§3.3.2 的补充字段）：列表页需要它才能决定
     * 「编辑/删除/授权」能不能点 —— READ-only 的库同样出现在列表里，而 {@code ownerName}
     * 替代不了这个判断（被授 MANAGE ≠ 是创建人）。级别由
     * {@link com.itwangkai.kb.modules.perm.service.KbPermissionService#effectiveLevels}
     * 批量算，<b>只传当前页的 id</b>，避免 N+1。
     */
    PageResult<KbVO> page(KbQuery query);

    /**
     * 详情（§3.3.3）。需该库 <b>READ</b> 及以上权限。
     *
     * @throws com.itwangkai.kb.common.exception.BizException 不存在 {@code 10004}、无权限 {@code 10003}
     */
    KbDetailVO detail(Long id);

    /** 后台文档处理使用的库配置，返回 null 表示该库已删除。 */
    KbDetailVO findForIngest(Long id);

    /**
     * 编辑（§3.3.4）。需该库 <b>MANAGE</b> 权限。字段全部可选，只更新传入的。
     *
     * @return 是否要提示用户重建索引，判定规则见 {@link KbUpdateVO}
     * @throws com.itwangkai.kb.common.exception.BizException 不存在 {@code 10004}、无权限 {@code 10003}、名称重复 {@code 20001}
     */
    KbUpdateVO update(Long id, KbUpdateReq req);

    /**
     * 删除（§3.3.5）。需该库 <b>MANAGE</b> 权限。逻辑删除 {@code kb_info}。
     *
     * @param force {@code false}（默认）时库内还有文档就拒绝；{@code true} 时级联清理。
     *              注意 <b>级联只覆盖数据库</b>：对象存储文件和 Python 侧的向量
     *              还没接入，见实现类里的日志说明。
     * @throws com.itwangkai.kb.common.exception.BizException 不存在 {@code 10004}、无权限 {@code 10003}、库内仍有文档 {@code 20002}
     */
    void delete(Long id, boolean force);
}
