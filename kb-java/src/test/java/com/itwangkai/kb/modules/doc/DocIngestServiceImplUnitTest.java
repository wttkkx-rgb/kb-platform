package com.itwangkai.kb.modules.doc;

import com.itwangkai.kb.ai.AiPurgeNotifier;
import com.itwangkai.kb.modules.doc.dto.IngestCallbackReq;
import com.itwangkai.kb.modules.doc.dto.IngestCallbackVO;
import com.itwangkai.kb.modules.doc.mapper.KbDocMapper;
import com.itwangkai.kb.modules.doc.service.impl.DocIngestServiceImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link DocIngestServiceImpl} 的 DOC_NOT_FOUND 分支里，「迟到回调补清切片」这一段。
 *
 * <p>这一段是 HTTP 测试打不到、真机上又很难稳定复现的竞态：文档被逻辑删除（
 * {@code selectById} 拿到 {@code null}），但 kb-ai 的异步 ingest 恰好在删库之后才
 * 写完切片并回调。此前这里只回 DOC_NOT_FOUND、不清理，切片就一直赖在 kb-ai 里
 * （{@code reconcile_index.py} 能查出来）。现在应当拿已删行的 kb_id 去补一次 purge。
 *
 * <p>这里不用真容器：要断的是「Service 选了哪条分支、把什么参数交给了清理器」，
 * 起容器反而测不到。与 {@link DocServiceImplUnitTest} 同一条理由（见其类注释）。
 */
@DisplayName("ingest 迟到回调：DOC_NOT_FOUND 后补清切片")
class DocIngestServiceImplUnitTest {

    private static final long DOC_ID = 9821L;
    private static final long KB_ID = 9003L;

    private final KbDocMapper kbDocMapper = mock(KbDocMapper.class);
    private final AiPurgeNotifier aiPurgeNotifier = mock(AiPurgeNotifier.class);
    private final DocIngestServiceImpl service = new DocIngestServiceImpl(kbDocMapper, aiPurgeNotifier);

    private static IngestCallbackReq callback(long docId) {
        IngestCallbackReq req = new IngestCallbackReq();
        req.setDocId(String.valueOf(docId));
        req.setStatus("READY");
        req.setIndexVersion(1);
        return req;
    }

    @Test
    @DisplayName("★ 文档已删、迟到回调：拿已删行的 kb_id 去补一次清理")
    void deletedDocReclaimsLateChunks() {
        when(kbDocMapper.selectById(DOC_ID)).thenReturn(null);
        when(kbDocMapper.selectKbIdIgnoreDeleted(DOC_ID)).thenReturn(KB_ID);

        IngestCallbackVO result = service.apply(callback(DOC_ID));

        assertThat(result.accepted()).isFalse();
        assertThat(result.reason()).isEqualTo(IngestCallbackVO.Reasons.DOC_NOT_FOUND);
        // kbId + docId 双条件，与 AiPurgeReq 的契约一致（只按 docId 会留跨库误删的口子）
        verify(aiPurgeNotifier).purgeDocsAfterCommit(eq(KB_ID), eq(List.of(DOC_ID)), anyString());
    }

    @Test
    @DisplayName("docId 连已删行都不存在：只回 DOC_NOT_FOUND，绝不误发清理")
    void missingDocDoesNotPurge() {
        when(kbDocMapper.selectById(DOC_ID)).thenReturn(null);
        when(kbDocMapper.selectKbIdIgnoreDeleted(DOC_ID)).thenReturn(null);

        IngestCallbackVO result = service.apply(callback(DOC_ID));

        assertThat(result.accepted()).isFalse();
        assertThat(result.reason()).isEqualTo(IngestCallbackVO.Reasons.DOC_NOT_FOUND);
        verify(aiPurgeNotifier, never()).purgeDocsAfterCommit(anyLong(), anyList(), anyString());
    }
}