package com.itwangkai.kb.modules.doc.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.itwangkai.kb.modules.doc.dto.DocDetailRow;
import com.itwangkai.kb.modules.doc.dto.DocListRow;
import com.itwangkai.kb.modules.doc.dto.DocStatusRow;
import com.itwangkai.kb.modules.doc.entity.KbDoc;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.time.LocalDateTime;

/**
 * 文档元数据 Mapper（{@code kb_doc}）。
 *
 * <p>简单 CRUD 走 MyBatis-Plus 自带的（它们会自动带 {@code deleted = 0} 的逻辑删除条件）；
 * 需要 <b>join / 条件更新 / 手写 where</b> 的写在 {@code resources/mapper/KbDocMapper.xml}
 * 与这里的方法上。
 *
 * <p>XML 里的每一段手写 SQL 都要自己写 {@code deleted = 0} —— MyBatis-Plus 的
 * {@code logic-delete-field} 只对它自己生成的语句生效，XML 是原样下发的。
 * 这条已经在 {@code KbInfoMapper.xml} 里踩过一次，这里重复一遍是因为它太容易漏。
 */
@Mapper
public interface KbDocMapper extends BaseMapper<KbDoc> {

    /** 后台恢复使用，按更新时间选择仍在处理中的文档。 */
    List<KbDoc> selectStaleIngest(@Param("before") LocalDateTime before, @Param("limit") int limit);

    // ------------------------------------------------------------------
    // 读：列表 / 详情 / 状态
    // ------------------------------------------------------------------

    /**
     * 按条件统计文档数。与 {@link #selectList} 共用同一段 where，
     * 保证"翻出来的行数"和"总数"永远对得上。
     *
     * <p><b>{@code kbIds} 不能是空集合</b>：会拼出 {@code IN ()} 这种非法 SQL。
     * 调用方（Service）必须先判空并直接返回空页 —— 与 {@code KbInfoMapper.countList} 同一条规矩。
     *
     * @param kbIds   可见知识库 ID 白名单，<b>不可为空</b>
     * @param status  状态过滤，可空
     * @param keyword 标题模糊，可空
     */
    long countList(@Param("kbIds") List<Long> kbIds,
                   @Param("status") String status,
                   @Param("keyword") String keyword);

    /**
     * 分页查询文档列表行（含所属知识库名）。
     *
     * <p>和 {@code KbInfoMapper.selectList} 一样用显式 {@code LIMIT/OFFSET}，
     * 不让 MyBatis-Plus 的拦截器改写：它的 count 优化依赖 JSqlParser 把 select 列表
     * 替换成 {@code COUNT(*)}，而这里带 join，改写结果不一定还是想要的那条。
     * 与其赌它，不如两条 SQL 都自己写清楚（count 见 {@link #countList}）。
     *
     * <p><b>{@code sortBy} / {@code order} 的安全边界在 XML 的 {@code <choose>} 里，
     * 不是靠 {@code ${}} 拼字符串。</b> 这两个值在 Service 已经过白名单校验，
     * 但 XML 那边仍然用 {@code <choose>} 逐值列举、绝不做字符串拼接 ——
     * 这样即使将来有人绕开 Service 直接调 Mapper，也拼不出注入。
     *
     * @param kbIds   可见知识库 ID 白名单，<b>不可为空</b>
     * @param status  状态过滤，可空
     * @param keyword 标题模糊，可空
     * @param sortBy  排序字段字面量：{@code createdAt} / {@code fileSize} / {@code updatedAt}
     * @param order   {@code ASC} / {@code DESC}（已由 Service 归一成大写）
     * @param limit   每页条数
     * @param offset  偏移量 = (pageNum - 1) * pageSize
     */
    List<DocListRow> selectList(@Param("kbIds") List<Long> kbIds,
                                @Param("status") String status,
                                @Param("keyword") String keyword,
                                @Param("sortBy") String sortBy,
                                @Param("order") String order,
                                @Param("limit") int limit,
                                @Param("offset") int offset);

    /**
     * 按 ID 查详情行（含所属知识库名与详情独有列）。
     * 不存在或已逻辑删除时返回 {@code null}。
     *
     * <p><b>刻意不查 {@code oss_key}</b> —— §3.5.6 说它"不下发"，
     * 不查比"查回来再记得别放出去"安全一个量级。
     */
    DocDetailRow selectDetailById(@Param("id") Long id);

    /**
     * 按 ID 查状态行（窄视图，给轮询接口和两个写操作复用）。
     * 不存在或已逻辑删除时返回 {@code null}。
     */
    DocStatusRow selectStatusById(@Param("id") Long id);

    /**
     * 查一份文档的 {@code kb_id}，<b>不过滤逻辑删除</b>（{@code deleted} 为任何值都查得到）。
     *
     * <p>给 ingest 的<b>迟到回调</b>做清理补偿：文档已经被删（{@code selectById} 按逻辑
     * 删除过滤，拿到的是 {@code null}），但 kb-ai 可能刚把切片写完（删库时文档还在
     * {@code PENDING}、切片还没落库的那类竞态）。这时要靠已删行里的 {@code kb_id}
     * 去补一次 {@code /ai/purge}，否则切片滞留在 kb-ai 成孤儿（{@code reconcile_index.py}
     * 能查出来）。
     *
     * @param id 文档 ID（可能已经逻辑删除）
     * @return 所属知识库 ID；连已删行都不存在时返回 {@code null}
     */
    Long selectKbIdIgnoreDeleted(@Param("id") Long id);

    /**
     * 同库重复文档检测（上传提醒用，{@code 30006}）：取一条「整文件 MD5 相同」的
     * 未删除文档，用于提示它的标题。取不到返回 {@code null}。
     *
     * <p><b>只按 MD5（内容）判"同一份"，不看文件名</b>：同名但内容不同（改过的新版
     * 文档）不算重复，应当放行；内容相同即使改了名也照样命中。这是 2026-10-24
     * 用户定的口径 —— 文件名只是表象，内容指纹才是"是不是同一份"的依据。
     *
     * <p><b>这是提醒级判定，不是闸门</b>：命中时 Service 抛 {@code DOC_DUPLICATE}，
     * 前端确认后带 {@code allowDuplicate=true} 重新提交即可放行。所以这里
     * {@code LIMIT 1}、按创建时间取最早的一条 —— 提醒只需要"有这么一份"。
     */
    KbDoc selectDuplicate(@Param("kbId") Long kbId,
                          @Param("fileMd5") String fileMd5);

    // ------------------------------------------------------------------
    // 写
    // ------------------------------------------------------------------

    /**
     * 状态机的唯一落库语句：把文档从 {@code expectStatus} 推到 {@code status}。
     *
     * <p><b>为什么不用 {@code updateById(entity)}</b>：
     * <ol>
     *   <li><b>它会写回不该写的列。</b>实体的 {@code updatedAt} 是从库里查出来的旧值，
     *       {@code updateById} 会把它塞进 SET，MySQL 的
     *       {@code ON UPDATE CURRENT_TIMESTAMP(3)} 于是永不触发 —— 表现是"状态改了、
     *       更新时间没动"，而列表默认按 {@code updated_at} 倒序，刚处理的文档会沉到底部。
     *       手写语句只列真正要改的三列，{@code updated_at} 留给数据库。</li>
     *   <li><b>它没法做条件更新。</b>两个回调并发到达时（{@code PARSING} 与
     *       {@code EMBEDDING} 乱序），"读出来 → 判状态 → 写回去"之间没有任何保护，
     *       后写的会把先写的覆盖掉。这里的 WHERE 带上期望状态与期望版本，
     *       抢输的那条更新 0 行，Service 据此回报"没生效"。</li>
     * </ol>
     *
     * <p><b>WHERE 里三个条件都不能少</b>：{@code id} 定位行、
     * {@code deleted = 0} 是手写 SQL 不会自动带的逻辑删除条件（漏了会把已删文档复活）、
     * {@code status}/{@code index_version} 是乐观锁。
     *
     * <p>{@code error_message} <b>无条件覆盖</b>（而不是 {@code <if>} 判空）：
     * 从 {@code FAILED} 之外的状态成功推进时，必须把上一次的失败原因清掉，
     * 否则前端会看到一个 {@code READY} 的文档挂着"解析失败：xxx"。
     * {@code chunk_count} 相反，用 {@code <if>} —— 回调不带这个字段时表示"这次没报数"，
     * 不是"切片数是 0"，写成 0 会把已经攒起来的进度抹掉。
     *
     * @param id                 文档 ID
     * @param expectStatus       期望的当前状态（乐观锁）
     * @param expectIndexVersion 期望的当前索引版本（乐观锁）
     * @param status             目标状态（{@code DocStatus} 的名字）
     * @param chunkCount         已完成切片数；{@code null} = 本次不改
     * @param errorMessage       失败原因；非 FAILED 时传 {@code null} 以清空
     * @return 实际更新行数。<b>0 表示没更新成功</b>（状态或版本已被别人改走、或文档已删），
     *         调用方不能当成功处理
     */
    int applyStatus(@Param("id") Long id,
                    @Param("expectStatus") String expectStatus,
                    @Param("expectIndexVersion") Integer expectIndexVersion,
                    @Param("status") String status,
                    @Param("chunkCount") Integer chunkCount,
                    @Param("errorMessage") String errorMessage);

    /**
     * 重建索引：把文档推回 {@code PENDING} 并递增版本号（§3.5.9）。
     *
     * <p>与 {@link #applyStatus} 同一套思路：条件更新（{@code status} + {@code index_version}
     * 做乐观锁）、{@code deleted = 0} 显式写、<b>{@code <set>} 里不列 {@code updated_at}</b>
     * 让数据库的 {@code ON UPDATE} 真的推进它。返回 0 行必须当失败处理 ——
     * 那种情况的含义是"在我读出来到我写回去之间，状态已经被别人改走了"，
     * 而对方很可能就是另一个并发到达的重建请求或回调。
     *
     * <p><b>为什么 {@code chunk_count} 和 {@code error_message} 一定是重置而不是保留</b>：
     * 它们描述的是"上一版处理的结果"。版本号都换了，还挂着旧版的切片数和旧版的失败原因，
     * 前端会看到"PENDING 但已经有 86 个切片"。新版本一开始必然是 0 个切片、没有失败原因。
     *
     * @param id                 文档 ID
     * @param expectStatus       期望的当前状态（乐观锁）
     * @param expectIndexVersion 期望的当前索引版本（乐观锁）
     * @param newIndexVersion    递增之后的索引版本（由 Service 算好传入，不在 SQL 里做 +1）
     * @param targetStatus       目标状态，由 Service 传 {@code DocStatus.PENDING.name()} ——
     *                           枚举是状态名的唯一真源，SQL 里不再抄一份 {@code 'PENDING'} 字面量
     * @return 实际更新行数；<b>0 表示没更新成功</b>
     */
    int resetForReindex(@Param("id") Long id,
                        @Param("expectStatus") String expectStatus,
                        @Param("expectIndexVersion") Integer expectIndexVersion,
                        @Param("newIndexVersion") Integer newIndexVersion,
                        @Param("targetStatus") String targetStatus);

    /**
     * {@link #resetForReindex} 的<b>反向补偿</b>：投递解析任务失败时，把文档退回重建之前那一版。
     *
     * <p><b>为什么必须补偿，而不是"失败了就让它停在 PENDING"</b>：
     * {@code guardNotBusy} 只放行终态（{@code READY} / {@code FAILED}），
     * 一份停在 {@code PENDING} 的文档<b>连重建索引都点不了</b> ——
     * 用户看到的是"正在处理中"，而实际没有任何人在处理它。这是死胡同，不是"稍等一下"。
     *
     * <p><b>为什么退回旧版，而不是标 {@code FAILED}</b>：
     * 投递失败时<b>旧版本的切片在 kb-ai 里还在</b>（重建流程没有清它们，清理是
     * {@code /ai/ingest} 落库时按版本覆盖做的）。标成 {@code FAILED} 等于告诉用户
     * "这份文档不可用"，而实际上检索还能命中上一版的内容 —— 状态与事实不符。
     * 退回旧版则如实描述："还是上一版，什么都没动"。
     *
     * <p><b>WHERE 里的两个乐观锁条件不能少</b>：只有"状态仍是 PENDING 且版本仍是刚写进去的
     * 那个新版本"时才回退。否则说明在"投递失败"到"执行补偿"之间有人动过这行
     * （并发删除、或一条野生动物回调），这时硬写回去会覆盖掉别人的结果。
     *
     * @param id                 文档 ID
     * @param expectStatus       刚写进去的目标状态（{@code DocStatus.PENDING.name()}）
     * @param expectIndexVersion 刚写进去的新版本号
     * @param status             退回的目标状态（重建之前那个）
     * @param indexVersion       退回的版本号
     * @param chunkCount         退回的切片数（{@code resetForReindex} 把它清成了 0）
     * @param errorMessage       退回的失败原因（可能为 {@code null}）
     * @return 实际更新行数；<b>0 表示补偿没生效</b>（这行已经变成别的样子了），调用方要打 ERROR
     */
    int restoreAfterFailedReindex(@Param("id") Long id,
                                  @Param("expectStatus") String expectStatus,
                                  @Param("expectIndexVersion") Integer expectIndexVersion,
                                  @Param("status") String status,
                                  @Param("indexVersion") Integer indexVersion,
                                  @Param("chunkCount") Integer chunkCount,
                                  @Param("errorMessage") String errorMessage);

    /**
     * 取某个知识库下所有未删除文档的对象键。<b>只有删库级联用它</b>
     * （单个删文档在 Service 里已经读到实体了，不需要再查一次）。
     *
     * <p><b>为什么返回 {@code List<String>} 而不是实体</b>：这里只要对象键。
     * 把整行读回来，只会让 {@code oss_key} 多一个"可以被某个 DTO 顺手带出去"的机会 ——
     * 详情接口刻意不查这一列，是同一个理由。
     *
     * <p><b>为什么必须在删除之前调</b>：{@code logicDeleteDocsByKbId} 之后这些行
     * 的 {@code deleted} 变成 1，而这条 SQL 带 {@code deleted = 0}，再查就是空列表。
     * 换句话说顺序错了不会报错，只会"静默地一个文件都不删"。
     *
     * @param kbId 知识库 ID
     * @return 对象键列表；没有文档 / 都是历史空键时返回空列表（不返回 null）
     */
    List<String> selectOssKeysByKbId(@Param("kbId") Long kbId);
}
