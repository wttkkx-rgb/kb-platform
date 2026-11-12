package com.itwangkai.kb.modules.doc.support;

import com.itwangkai.kb.ai.dto.AiIngestReq;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.infra.storage.StorageService;
import com.itwangkai.kb.modules.doc.entity.KbDoc;
import com.itwangkai.kb.modules.kb.dto.KbDetailVO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.List;

/** 上传、重建和后台恢复共用的解析请求组装。 */
@Component
@RequiredArgsConstructor
public class IngestRequestFactory {
    private final StorageService storage;

    public AiIngestReq build(KbDoc doc, KbDetailVO kb, List<Long> aclDeptIds) {
        if (doc.getDeptId() == null || !StringUtils.hasText(doc.getOssKey())) {
            throw new BizException(ResultCode.DOC_STATUS_ILLEGAL,
                    "原始文件或部门归属信息缺失，请重新上传该文档");
        }
        AiIngestReq request = new AiIngestReq();
        request.setDocId(String.valueOf(doc.getId()));
        request.setKbId(String.valueOf(doc.getKbId()));
        request.setFileUrl(storage.fetchableUrl(doc.getOssKey()));
        request.setFileType(doc.getFileType());
        request.setDocTitle(doc.getTitle());
        request.setDeptId(String.valueOf(doc.getDeptId()));
        request.setAclDeptIds(aclDeptIds.stream().map(String::valueOf).toList());
        request.setChunkSize(kb.chunkSize());
        request.setChunkOverlap(kb.chunkOverlap());
        request.setIndexVersion(doc.getIndexVersion() == null ? 1 : doc.getIndexVersion());
        request.setCallbackUrl("/internal/ai/callback/ingest");
        return request;
    }
}
