package com.itwangkai.kb.modules.doc;

import com.itwangkai.kb.ai.AiClient;
import com.itwangkai.kb.ai.dto.AiIngestReq;
import com.itwangkai.kb.ai.dto.AiIngestResp;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.infra.storage.StorageService;
import com.itwangkai.kb.modules.doc.entity.KbDoc;
import com.itwangkai.kb.modules.doc.mapper.KbDocMapper;
import com.itwangkai.kb.modules.doc.service.impl.DocIngestRecovery;
import com.itwangkai.kb.modules.doc.support.IngestRequestFactory;
import com.itwangkai.kb.modules.kb.dto.KbDetailVO;
import com.itwangkai.kb.modules.kb.service.KbService;
import com.itwangkai.kb.modules.user.service.DeptService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DocIngestRecoveryTest {
    private final KbDocMapper mapper = mock(KbDocMapper.class);
    private final KbService kbService = mock(KbService.class);
    private final DeptService departments = mock(DeptService.class);
    private final StorageService storage = mock(StorageService.class);
    private final AiClient ai = mock(AiClient.class);
    private final DocIngestRecovery recovery = new DocIngestRecovery(
            mapper, kbService, departments, new IngestRequestFactory(storage), ai);

    private KbDoc document() {
        KbDoc doc = new KbDoc();
        doc.setId(9901L);
        doc.setKbId(9001L);
        doc.setDeptId(1001L);
        doc.setStatus("PARSING");
        doc.setIndexVersion(3);
        doc.setOssKey("original.md");
        doc.setFileType("md");
        doc.setTitle("示例文档");
        when(mapper.selectStaleIngest(any(), eq(20))).thenReturn(List.of(doc));
        when(kbService.findForIngest(9001L)).thenReturn(new KbDetailVO(
                "9001", "库", "kb", null, "INTERNAL", 400, 60, null,
                "1", "管理员", 1L, 0L, 0L, null, null));
        when(departments.ancestorIdsOf(1001L)).thenReturn(List.of(1000L));
        when(storage.fetchableUrl("original.md")).thenReturn("file:///original.md");
        return doc;
    }

    @Test
    void recoveryPreservesOriginalDepartmentAndVersion() {
        document();
        AiIngestResp accepted = new AiIngestResp();
        accepted.setAccepted(true);
        accepted.setTaskId("persistent-task");
        when(ai.ingest(any())).thenReturn(accepted);
        recovery.recover();
        ArgumentCaptor<AiIngestReq> request = ArgumentCaptor.forClass(AiIngestReq.class);
        verify(ai).ingest(request.capture());
        assertThat(request.getValue().getDeptId()).isEqualTo("1001");
        assertThat(request.getValue().getIndexVersion()).isEqualTo(3);
        assertThat(request.getValue().getChunkSize()).isEqualTo(400);
        assertThat(request.getValue().getAclDeptIds()).containsExactly("1001", "1000");
        verify(mapper, never()).resetForReindex(anyLong(), anyString(), any(), anyInt(), anyString());
    }

    @Test
    void temporaryAiOutageStopsTheBatchWithoutDiscardingDocuments() {
        KbDoc doc = document();
        when(mapper.selectStaleIngest(any(), eq(20))).thenReturn(List.of(doc, doc));
        when(ai.ingest(any())).thenThrow(new BizException(ResultCode.AI_UNAVAILABLE));
        recovery.recover();
        verify(ai, times(1)).ingest(any());
        verify(mapper, never()).deleteById(anyLong());
    }

    @Test
    void legacyDocumentMissingDepartmentBecomesActionableFailure() {
        KbDoc doc = document();
        doc.setDeptId(null);
        recovery.recover();
        verify(mapper).applyStatus(eq(9901L), eq("PARSING"), eq(3), eq("FAILED"), isNull(), contains("部门"));
        verifyNoInteractions(ai);
    }

    @Test
    void deletedKnowledgeBaseIsSkipped() {
        document();
        when(kbService.findForIngest(9001L)).thenReturn(null);
        recovery.recover();
        verifyNoInteractions(ai);
    }
}
