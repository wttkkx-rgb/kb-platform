package com.itwangkai.kb.ai;

import com.itwangkai.kb.ai.dto.AiPurgeReq;
import com.itwangkai.kb.ai.dto.AiPurgeResp;
import com.itwangkai.kb.common.tx.AfterCommit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 把"清 kb-ai 切片"这件事包成<b>调用点只写一行</b>的样子。
 *
 * <p><b>为什么要有这个类，而不是 Service 直接调 {@link AiClient#purge}</b>：
 * 删文档（{@code DocServiceImpl}）与删库（{@code KbServiceImpl}）都要做同三件事 ——
 * 放到提交后、吞异常、记日志。三件事里任何一件漏掉都会造成"查不出来"的后果：
 * <ul>
 *   <li><b>忘了放到提交后</b>：事务随后回滚，Java 这边文档还在、kb-ai 的切片却已经删了
 *       —— 那份文档从此检索不到，而所有接口都正常返回，没人会发现；</li>
 *   <li><b>忘了吞异常</b>：删已经成功、数据库也提交了，用户却收到 40002
 *       「知识库服务暂不可用」，前端提示重试；用户一点重试就得到 10004（文档不存在）。</li>
 * </ul>
 * 这两条都是"忘了就会静默出错"的类型，所以不给调用方选择的余地：一个方法里全做完。
 *
 * <p><b>为什么失败只记 ERROR、不做补偿</b>：kb-ai 只在删除那一刻不可用时留下孤儿切片，
 * 而这套实现里<b>没有任何自动发现机制</b>能把它们找回来（不是"以后再补"，是"现在没有"）。
 * 如实写在这里，比写一句"失败会自动重试"更负责 —— 后者没人实现过。
 * 真要补救只有两条路：重新调一次 {@code /ai/purge}（幂等，多删 0 行），或者重建 kb-ai 的库。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AiPurgeNotifier {

    private final AiClient aiClient;

    /**
     * 删文档：清掉这些文档在 kb-ai 里的切片。在<b>事务提交之后</b>执行，失败只记日志。
     *
     * @param kbId   所属知识库（kb-ai 侧删除是"按库 + 按文档"双条件，这个字段不能省）
     * @param docIds 要清的文档；<b>不能为空集合</b>（空集合在 kb-ai 侧 = 什么都不删）
     * @param scene  日志里的人话场景，例如 {@code "删除文档 docId=123"}
     */
    public void purgeDocsAfterCommit(Long kbId, List<Long> docIds, String scene) {
        if (kbId == null || docIds == null || docIds.isEmpty()) {
            // 静默返回会让"该清的没清"变成一个看不见的事。这里至少留一条 WARN ——
            // 它意味着调用方少传了东西，是代码缺陷而不是运行时情况。
            log.warn("跳过一次 kb-ai 切片清理（{}）：kbId={} docIds={} —— 调用方参数不全",
                    scene, kbId, docIds);
            return;
        }
        // 快照在**注册那一刻**做：不能把调用方的 List 引用带进提交后的闭包，
        // 万一它在提交前被 clear/复用，删的就是另一批文档。
        List<String> snapshot = docIds.stream().map(String::valueOf).toList();
        String kb = String.valueOf(kbId);
        AfterCommit.run(() -> purge(kb, snapshot, scene));
    }

    /**
     * 删库：清掉整个库在 kb-ai 里的切片。在<b>事务提交之后</b>执行，失败只记日志。
     *
     * <p>检索上其实"看起来"不会漏 —— 库被逻辑删除后不在 Java 的可见库集合里，
     * 切片天然被 {@code kb_id IN (...)} 过滤掉。但那只是靠另一处条件碰巧挡住，
     * 行还在库里占着。既然要补这条链路，两种删除都清，代价只是一次 HTTP。
     *
     * @param scene 日志里的人类语言场景，例如 {@code "删除知识库 kbId=123"}
     */
    public void purgeKbAfterCommit(Long kbId, String scene) {
        if (kbId == null) {
            log.warn("跳过一次 kb-ai 切片清理（{}）：kbId 为空", scene);
            return;
        }
        String kb = String.valueOf(kbId);
        // 传 null = 清整库（契约里"省略 docIds"就是这个意思，见 AiPurgeReq#docIds）
        AfterCommit.run(() -> purge(kb, null, scene));
    }

    private void purge(String kbId, List<String> docIds, String scene) {
        AiPurgeReq request = new AiPurgeReq();
        request.setKbId(kbId);
        request.setDocIds(docIds);
        try {
            AiPurgeResp response = aiClient.purge(request);
            log.info("{}：kb-ai 切片已清 kbId={} 范围={} 删切片={} 命中文档={}",
                    scene, kbId,
                    docIds == null ? "整库" : docIds.size() + " 篇",
                    response == null ? "?" : response.getDeletedChunks(),
                    response == null ? "?" : response.getMatchedDocs());
        } catch (RuntimeException e) {
            // 必须把"哪些切片没清掉"写清楚：这是唯一能定位孤儿切片的线索。
            // 用 ERROR 而不是 WARN —— 它不会自愈，且症状是"删掉的文档还能被检索到"，
            // 事后没人会想到来查 WARN。
            log.error("{}：kb-ai 切片**没清掉** kbId={} 范围={} —— 被删的内容仍可能被检索到；"
                            + "补救手段是重新调用 /ai/purge（幂等），本实现不会自动重试",
                    scene, kbId, docIds == null ? "整库" : docIds, e);
        }
    }
}
