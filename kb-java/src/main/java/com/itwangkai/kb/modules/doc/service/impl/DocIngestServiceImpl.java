package com.itwangkai.kb.modules.doc.service.impl;

import com.itwangkai.kb.ai.AiPurgeNotifier;
import com.itwangkai.kb.common.enums.DocStatus;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.common.util.IdUtils;
import com.itwangkai.kb.modules.doc.dto.IngestCallbackReq;
import com.itwangkai.kb.modules.doc.dto.IngestCallbackVO;
import com.itwangkai.kb.modules.doc.entity.KbDoc;
import com.itwangkai.kb.modules.doc.mapper.KbDocMapper;
import com.itwangkai.kb.modules.doc.service.DocIngestService;
import com.itwangkai.kb.modules.doc.service.DocStatusMachine;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * {@link DocIngestService} 的实现。
 *
 * <p><b>为什么没有 {@code @Transactional}</b>：整个方法只有一条 UPDATE，本身就是原子的
 * （条件全在 WHERE 里，抢输的那条更新 0 行）。加事务不会让它更安全，
 * 反而会让人以为"回滚能撤销已经发出去的通知"。同 {@code AuthServiceImpl#changePassword}。
 *
 * <p><b>判断顺序是这个类的核心，不能换：</b>
 * <ol>
 *   <li><b>参数与状态本身</b>（认不出的状态、{@code FAILED} 却没带原因）→ 直接 10001。
 *       放在最前面是因为它跟库里那一行无关：连"要往哪儿转"都不成立，就别去查库了。</li>
 *   <li><b>文档在不在</b> → 不在就 {@code accepted = false}。排在版本判断之前：
 *       对一条不存在的文档谈"版本对不对"没有意义。</li>
 *   <li><b>版本等不等</b> → 不等就丢弃，且<b>区分"更旧"和"更新"</b>。
 *       见下面 {@code versionMismatch} 的注释，这是待定项 ⑧ 挑的那个判据。</li>
 *   <li><b>状态是否同一个</b> → 同一个就是重复回调，按文档要求返回 {@code accepted: true}
 *       但不写库。</li>
 *   <li><b>状态机放不放行</b> → 放行才走 UPDATE。</li>
 *   <li><b>UPDATE 的结果</b> → 0 行说明并发的另一条先改了，同样回报"没生效"。</li>
 * </ol>
 * 把 3 放在 4 之前是有意的：{@code PARSING} 对 {@code PARSING} 看着像重复，
 * 但如果它带的是<b>旧版本</b>，那是"上一版的迟到回调"而不是"这一版重复"，
 * 两者的处置结论虽然都是"丢弃"，原因不同，排查时看 {@code reason} 就能分开。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocIngestServiceImpl implements DocIngestService {

    /**
     * {@code kb_doc.error_message} 是 {@code VARCHAR(512)}。
     *
     * <p>超长<b>截断而不是拒绝</b>：Python 那边塞进这个字段的很可能是异常堆栈，
     * 长得离谱是常态，而截断后的前 512 字符通常已经够定位问题。为一个"说明文字"
     * 把整条回调拒掉，代价是文档状态永远推不动。
     */
    private static final int ERROR_MESSAGE_MAX = 512;

    private final KbDocMapper kbDocMapper;

    private final AiPurgeNotifier aiPurgeNotifier;

    @Override
    public IngestCallbackVO apply(IngestCallbackReq req) {
        DocStatus target = DocStatus.find(req.getStatus());
        if (target == null) {
            throw new BizException(ResultCode.PARAM_INVALID,
                    "未知的文档状态：" + req.getStatus() + "（取值见 §1.7，全大写）");
        }

        String errorMessage = normalizeErrorMessage(req.getErrorMessage());
        if (target == DocStatus.FAILED && errorMessage == null) {
            // 文档 §3.7.1：errorMessage 在 FAILED 时必填。没有原因的失败上报等于没上报 ——
            // 前端只能显示"解析失败"，而"失败在哪一步"正是这个字段唯一的价值。
            throw new BizException(ResultCode.PARAM_INVALID,
                    "status=FAILED 时必须带 errorMessage");
        }

        // docId 是 string（§1.6），转不出来的话是调用方数据错误 → 10001，不是 500
        Long docId = IdUtils.parseLong(req.getDocId(), "文档 ID");

        KbDoc doc = kbDocMapper.selectById(docId);
        if (doc == null) {
            // 记 warn 而不是 error：已删除的文档收到迟到回调是正常现象（删库之后的在途任务），
            // 不是系统故障。但「删库时文档还在 PENDING、切片还没落库」那条竞态里，
            // kb-ai 此刻刚把切片写完 —— 不补清就会留孤儿，所以顺手做掉。
            log.warn("ingest 回调找不到文档 docId={}，可能是已删除或 ID 不对", docId);
            reclaimLateChunks(docId);
            return IngestCallbackVO.rejected(IngestCallbackVO.Reasons.DOC_NOT_FOUND);
        }

        DocStatus current = DocStatus.find(doc.getStatus());
        if (current == null) {
            // 库里的状态不在枚举内：要么是历史脏数据，要么是有人绕过状态机写过。
            // 不能"当作 PENDING"继续往下走 —— 那会把一个未知状态覆盖掉，
            // 真正的原因就此消失。让它停在这儿，并留下可查的日志。
            log.warn("文档 docId={} 的状态在枚举内找不到：{}（跳过本次回调，请查这行数据）",
                    docId, doc.getStatus());
            return IngestCallbackVO.ignored(IngestCallbackVO.Reasons.ILLEGAL_TRANSITION);
        }

        String versionReason = versionMismatch(req.getIndexVersion(), doc.getIndexVersion(), docId);
        if (versionReason != null) {
            return IngestCallbackVO.ignored(versionReason);
        }

        if (target == current) {
            log.debug("ingest 回调重复 docId={} status={} version={}，跳过",
                    docId, target, req.getIndexVersion());
            return IngestCallbackVO.ignored(IngestCallbackVO.Reasons.DUPLICATE);
        }

        if (!DocStatusMachine.canTransit(current, target)) {
            log.warn("ingest 回调的流转不被状态机允许 docId={} {} → {} version={}，跳过",
                    docId, current, target, req.getIndexVersion());
            return IngestCallbackVO.ignored(IngestCallbackVO.Reasons.ILLEGAL_TRANSITION);
        }

        // errorMessage 只在转 FAILED 时写入；其它目标一律传 null 去清空上一次的失败原因
        // （否则 READY 的文档会挂着一句早先的"解析失败：xxx"）。
        String messageToWrite = target == DocStatus.FAILED ? errorMessage : null;
        int rows = kbDocMapper.applyStatus(docId, doc.getStatus(), doc.getIndexVersion(),
                target.name(), req.getChunkCount(), messageToWrite);
        if (rows == 0) {
            // 走到这里说明"读出来"和"写回去"之间状态/版本被人改了 —— 并发的另一条回调先到。
            // 乐观锁生效，我们这条什么也没改，如实回报（而不是假装成功）。
            log.warn("ingest 回调的条件更新未命中 docId={} expectStatus={} expectVersion={} "
                            + "（并发的另一条回调先改了状态），本次未生效",
                    docId, doc.getStatus(), doc.getIndexVersion());
            return IngestCallbackVO.ignored(IngestCallbackVO.Reasons.CONCURRENT_UPDATE);
        }

        // costMs 在 §3.7.1 的字段表里有，但 kb_doc 没有对应列（待定项里记了）。
        // 落到日志里，至少"这一版索引慢在哪一步"还能查。
        log.info("ingest 回调生效 docId={} {} → {} version={} chunkCount={} costMs={}",
                docId, current, target, req.getIndexVersion(), req.getChunkCount(), req.getCostMs());
        return IngestCallbackVO.ok();
    }

    /**
     * 文档已删、但回调迟到：kb-ai 可能刚把切片写完（删库时文档还在 PENDING 的那类竞态）。
     * 拿已删行里的 {@code kb_id} 去补一次 {@code /ai/purge}，避免切片滞留在 kb-ai 成孤儿。
     *
     * <p><b>拿不到 {@code kb_id}（ID 根本不存在 / 历史脏数据）就只记日志</b> —— 清不了
     * 比误删好，而且 {@code reconcile_index.py} 还能兜底发现。purge 幂等，重复回调多清 0 行。
     *
     * <p>本方法没有 {@code @Transactional}，所以 {@code AiPurgeNotifier} 借助
     * {@code AfterCommit} 的「无事务就当场执行」立即发出清理；清理失败会被
     * {@code AiPurgeNotifier} 吞掉并记 ERROR，不会污染 {@code DOC_NOT_FOUND} 这个返回值。
     */
    private void reclaimLateChunks(Long docId) {
        Long kbId = kbDocMapper.selectKbIdIgnoreDeleted(docId);
        if (kbId == null) {
            log.warn("迟到回调想补清切片但拿不到 kb_id（docId={} 连已删行都不存在，可能是错的 docId），跳过",
                    docId);
            return;
        }
        aiPurgeNotifier.purgeDocsAfterCommit(kbId, List.of(docId),
                "ingest 迟到回调清理 docId=" + docId);
    }

    /**
     * 版本判据（待定项 ⑧ 挑的那个）。
     *
     * <p>文档给了两句看起来冲突的话：「旧版本回调直接丢弃」和「{@code (docId, indexVersion)}
     * 唯一」。落地时必须挑一个判据，这里挑的是 <b>{@code 不等即丢弃}</b>，并且把不等拆成两种原因。
     *
     * <p>为什么不选"更旧的丢弃、更新的接受"：{@code index_version} 只由 Java 决定
     * （上传时 1，重建索引 +1，并通过 {@code /ai/ingest} 告诉 Python，见 §4.1 的
     * {@code indexVersion} 字段）。所以<b>回调带的版本比库里大，只可能是某一侧有 bug</b>
     * —— Java 从没发起过那一版。顺手接受它，等于把这个 bug 转化成脏数据：
     * 文档版本被推到一个从未建过任何索引的号上，之后所有"版本对不上"的排查都会从错误的起点开始。
     *
     * <p>代价要说清楚：真出现"Java 该 +1 而没 +1"的 bug 时，Python 的回调会被全部丢弃，
     * 文档看起来卡在 PENDING。这是<b>刻意选择的方向</b> —— 卡住不动会有 WARN 日志指路
     * （{@code UNKNOWN_VERSION} 那条），而接受一个野生版本号是静默的。
     *
     * @return {@code null} 表示版本一致、可以继续；否则是要回报的 reason
     */
    private static String versionMismatch(Integer incoming, Integer current, Long docId) {
        if (incoming.equals(current)) {
            return null;
        }
        if (incoming < current) {
            log.debug("ingest 回调版本过旧 docId={} 回调={} 当前={}，丢弃", docId, incoming, current);
            return IngestCallbackVO.Reasons.STALE_VERSION;
        }
        if (incoming > current) {
            log.warn("ingest 回调的版本比库里新 docId={} 回调={} 当前={} —— index_version 只由 Java 侧决定，"
                            + "出现这种情况说明有一条回调对应的重建索引 Java 从未发起过（或版本 +1 没提交成功）",
                    docId, incoming, current);
            return IngestCallbackVO.Reasons.UNKNOWN_VERSION;
        }
        // 三种关系（相等 / 更小 / 更大）上面都判过了，走到这儿不可能
        throw new IllegalStateException("版本关系判断有遗漏");
    }

    /**
     * 归一化 {@code errorMessage}：空白 → {@code null}，超长截断。
     *
     * <p>把空白串归一成 {@code null} 是必要的：{@code ""} 与 {@code null} 在"FAILED 必填"
     * 这条规则下必须同一种语义，否则 Python 发个空串就能绕过校验，
     * 库里留下一行"有失败原因、但看不出原因"的记录。
     */
    private static String normalizeErrorMessage(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() <= ERROR_MESSAGE_MAX) {
            return trimmed;
        }
        log.warn("errorMessage 超长（{} 字符）已截断到 {}，原始长度请到 Python 侧日志查",
                trimmed.length(), ERROR_MESSAGE_MAX);
        return trimmed.substring(0, ERROR_MESSAGE_MAX);
    }
}
