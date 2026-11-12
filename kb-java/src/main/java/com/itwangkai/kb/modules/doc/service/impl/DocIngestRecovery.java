package com.itwangkai.kb.modules.doc.service.impl;

import com.itwangkai.kb.ai.AiClient;
import com.itwangkai.kb.ai.dto.AiIngestResp;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.modules.doc.entity.KbDoc;
import com.itwangkai.kb.modules.doc.mapper.KbDocMapper;
import com.itwangkai.kb.modules.doc.support.IngestRequestFactory;
import com.itwangkai.kb.modules.kb.dto.KbDetailVO;
import com.itwangkai.kb.modules.kb.service.KbService;
import com.itwangkai.kb.modules.user.service.DeptService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/** 恢复旧版遗留和网络投递中断的文档，复用 Python 的文档版本幂等任务。 */
@Slf4j
@Component
@EnableScheduling
@RequiredArgsConstructor
@ConditionalOnProperty(name = "kb.ingest.recovery.enabled", havingValue = "true")
public class DocIngestRecovery {
    private final KbDocMapper mapper;
    private final KbService kbService;
    private final DeptService deptService;
    private final IngestRequestFactory requests;
    private final AiClient aiClient;

    @Scheduled(fixedDelayString = "${kb.ingest.recovery.interval-ms:60000}",
            initialDelayString = "${kb.ingest.recovery.initial-delay-ms:10000}")
    public void recover() {
        List<KbDoc> documents = mapper.selectStaleIngest(LocalDateTime.now().minusMinutes(5), 20);
        for (KbDoc doc : documents) {
            try {
                KbDetailVO kb = kbService.findForIngest(doc.getKbId());
                if (kb == null) {
                    continue;
                }
                List<Long> departmentIds = new ArrayList<>();
                if (doc.getDeptId() != null) {
                    departmentIds.add(doc.getDeptId());
                    departmentIds.addAll(deptService.ancestorIdsOf(doc.getDeptId()));
                }
                AiIngestResp response = aiClient.ingest(requests.build(doc, kb, departmentIds));
                if (response != null && Boolean.TRUE.equals(response.getAccepted())) {
                    log.info("恢复解析投递 docId={} version={} taskId={}",
                            doc.getId(), doc.getIndexVersion(), response.getTaskId());
                }
            } catch (BizException failure) {
                if (failure.getResultCode() == ResultCode.DOC_STATUS_ILLEGAL
                        || failure.getResultCode() == ResultCode.STORAGE_ERROR
                        || failure.getResultCode() == ResultCode.NOT_FOUND) {
                    mapper.applyStatus(doc.getId(), doc.getStatus(), doc.getIndexVersion(),
                            "FAILED", null, failure.getMessage());
                }
                log.warn("恢复解析投递暂未完成 docId={} code={}", doc.getId(), failure.getResultCode());
                if (failure.getResultCode() == ResultCode.AI_TIMEOUT || failure.getResultCode() == ResultCode.AI_UNAVAILABLE) {
                    break;
                }
            } catch (RuntimeException failure) {
                log.error("恢复解析投递异常 docId={}", doc.getId(), failure);
            }
        }
    }
}
