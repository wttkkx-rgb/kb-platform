package com.itwangkai.kb.modules.chat.controller;

import com.itwangkai.kb.common.result.PageResult;
import com.itwangkai.kb.common.result.Result;
import com.itwangkai.kb.common.util.IdUtils;
import com.itwangkai.kb.modules.chat.dto.ChatQuery;
import com.itwangkai.kb.modules.chat.dto.MessageVO;
import com.itwangkai.kb.modules.chat.dto.SessionCreateReq;
import com.itwangkai.kb.modules.chat.dto.SessionCreateVO;
import com.itwangkai.kb.modules.chat.dto.SessionVO;
import com.itwangkai.kb.modules.chat.service.ChatSessionService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 会话接口（文档 §3.6.1 ~ §3.6.4）。
 *
 * <p><b>类上没有 {@code @PreAuthorize}</b>，与 {@code KbController} / {@code DocController} 同样的理由：
 * 这四个接口只要求"已登录"，再往下是<b>按会话归属</b>判权限（{@code user_id} 是不是我），
 * 不是按角色。写成注解就会造出两套权限来源，而"这条会话是不是我的"这件事注解表达不出来。
 *
 * <p><b>{@code /api/ai/chat}（§3.6.5 的 SSE 问答）不在这个 Controller 里</b>，
 * 它归 {@code AiProxyController} —— §5.1 的目录规划就是这么分的：
 * {@code ChatController} 管会话状态，{@code AiProxyController} 管转发。
 */
@RestController
@RequestMapping("/api/chat")
@RequiredArgsConstructor
public class ChatController {

    private final ChatSessionService chatSessionService;

    /** 新建会话（§3.6.1）。{@code kbIds} 只记录"用户的意图"，权限交集在提问时做 */
    @PostMapping("/sessions")
    public Result<SessionCreateVO> create(@Valid @RequestBody SessionCreateReq req) {
        return Result.ok(chatSessionService.create(req));
    }

    /** 会话列表（§3.6.2）。<b>没有"查别人的会话"的入口</b> —— 归属条件由服务端从登录态取 */
    @GetMapping("/sessions")
    public Result<PageResult<SessionVO>> page(@Valid ChatQuery query) {
        return Result.ok(chatSessionService.page(query));
    }

    /**
     * 会话历史消息（§3.6.3）。按时间正序，<b>不分页</b>（§3.6.3 的响应就是一个消息数组）。
     *
     * <p>ID 走 {@code IdUtils.parseLong}，格式不对落 {@code 10001} —— 不写成 {@code Long id}，
     * 否则 Spring 的类型转换失败会抛 {@code MethodArgumentTypeMismatchException}，
     * 兜出来的文案是英文的。
     */
    @GetMapping("/sessions/{id}/messages")
    public Result<List<MessageVO>> messages(@PathVariable String id) {
        return Result.ok(chatSessionService.messages(IdUtils.parseLong(id, "会话 ID")));
    }

    /** 删除会话（§3.6.4）。软删会话与其全部消息；<b>向量库不受影响</b>（会话不写向量） */
    @DeleteMapping("/sessions/{id}")
    public Result<Void> delete(@PathVariable String id) {
        chatSessionService.delete(IdUtils.parseLong(id, "会话 ID"));
        return Result.ok();
    }
}
