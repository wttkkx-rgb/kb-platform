package com.itwangkai.kb.modules.kb.controller;

import com.itwangkai.kb.common.result.PageResult;
import com.itwangkai.kb.common.result.Result;
import com.itwangkai.kb.common.util.IdUtils;
import com.itwangkai.kb.modules.kb.dto.AuthorizeReq;
import com.itwangkai.kb.modules.kb.dto.AuthorizeResultVO;
import com.itwangkai.kb.modules.kb.dto.KbGrantQuery;
import com.itwangkai.kb.modules.kb.dto.KbGrantVO;
import com.itwangkai.kb.modules.kb.service.KbGrantService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.regex.Pattern;

/**
 * 知识库授权接口（文档 §3.4）。
 *
 * <p>单独一个 Controller 而不是塞进 {@code KbController}：路径前缀虽然也是
 * {@code /api/kb}，但这一段是<b>授权关系</b>的增删查，和知识库自身的 CRUD 是两件事
 * —— 它们的权限要求、失败码、返回体形状都不一样，混在一个类里会越来越难读。
 *
 * <p>类上同样不是 {@code @PreAuthorize}：这几个接口的权限是<b>按库</b>判的
 * （该库的 MANAGE / READ），由 {@code KbGrantService} 交给
 * {@code KbPermissionService}，加注解会造出第二套权限来源。
 */
@Slf4j
@RestController
@RequestMapping("/api/kb/{id}/authorize")
@RequiredArgsConstructor
public class KbAuthorizeController {

    /**
     * 合法幂等键的形状。和 traceId 用的是同一套白名单思路：
     * 客户端传来的值要进日志，而带换行的值能在日志里伪造出整行假记录（log injection），
     * 所以不在白名单里的一律不记原值，只记"收到了一个非法值"。
     */
    private static final Pattern SAFE_KEY = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");

    private final KbGrantService grantService;

    /**
     * 批量授权（文档 §3.4.1）。需该库 MANAGE 权限。
     *
     * <p>整体 200，逐条结果看 {@code data.failedItems}。
     *
     * <p><b>{@code Idempotency-Key} 目前只是收下并记日志，不产生任何效果</b>
     * （要真做需要一张幂等表或 Redis，见 {@code KbGrantServiceImpl} 的类注释）。
     * 之所以还是把它接下来而不是完全忽略：现在是"收了但不生效"，
     * 前端可以先把这个头带上；将来落幂等表时，客户端不用改。
     * 但<b>不要以为带上它就安全了</b> —— 同一批重复提交，
     * 第一次全部成功、第二次会全部返回 20003。
     */
    @PostMapping
    public Result<AuthorizeResultVO> authorize(@PathVariable String id,
                                              @Valid @RequestBody AuthorizeReq req,
                                              @RequestHeader(name = "Idempotency-Key", required = false)
                                              String idempotencyKey) {
        long kbId = IdUtils.parseLong(id, "知识库 ID");
        if (idempotencyKey != null) {
            log.info("批量授权带 Idempotency-Key（当前不生效，仅记录）：kbId={} key={}",
                    kbId, SAFE_KEY.matcher(idempotencyKey).matches() ? idempotencyKey : "(非法值已丢弃)");
        }
        return Result.ok(grantService.authorize(kbId, req));
    }

    /**
     * 授权列表（文档 §3.4.2）。需该库 READ 权限。
     *
     * <p>注意 READ 就能看名单 —— INTERNAL 库对全公司可读，所以它的授权名单
     * 对全体登录用户也是可见的。这是文档的规定，属于已知的信息暴露面。
     */
    @GetMapping
    public Result<PageResult<KbGrantVO>> page(@PathVariable String id, @Valid KbGrantQuery query) {
        return Result.ok(grantService.page(IdUtils.parseLong(id, "知识库 ID"), query));
    }

    /**
     * 取消单条授权（文档 §3.4.3）。需该库 MANAGE 权限。
     *
     * <p>删除后立即失效，没有缓存需要等过期。已取消过的再取消一次返回 10004
     * （"这儿没有这条"），不是静默成功 —— 否则前端没法区分"删掉了"和"点错了"。
     */
    @DeleteMapping("/{grantId}")
    public Result<Void> revoke(@PathVariable String id, @PathVariable String grantId) {
        grantService.revoke(IdUtils.parseLong(id, "知识库 ID"), IdUtils.parseLong(grantId, "授权记录 ID"));
        return Result.ok();
    }
}
