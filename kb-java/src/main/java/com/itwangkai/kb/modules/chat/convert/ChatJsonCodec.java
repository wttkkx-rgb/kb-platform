package com.itwangkai.kb.modules.chat.convert;

import com.itwangkai.kb.modules.chat.dto.CitationVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * 会话模块的 JSON 编解码。两件事：把 {@code kb_ids} 写成 JSON 文本、把 {@code citations} 读回对象。
 *
 * <p><b>为什么单独一个组件而不是塞进 Service</b>：这两处都会被"还没实现"和"已经实现"的
 * 两条路径同时用到 —— {@code kb_ids} 的编码在建会话时用，{@code citations} 的解码在
 * 历史消息里用，将来 §3.6.5 的 SSE 落库两处都要用。放在一处，将来加字段只要改一个地方。
 *
 * <p><b>失败一律降级 + WARN，不抛异常</b>（与 {@code RetrievalLogServiceImpl#toJsonArray} 同一条规矩）：
 * 一次序列化/反序列化失败不该把整个请求变成 500。但也不能静默 —— 这两处降级都会让数据
 * "看起来正常但少了一块"，是必须有人知道的事，所以每次命中都打 WARN。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ChatJsonCodec {

    private final ObjectMapper objectMapper;

    /**
     * 字符串数组 → JSON 文本。空集合与 {@code null} 都返回 {@code null}。
     *
     * <p>{@code NULL} 而不是 {@code []}：{@code chat_session.kb_ids} 的语义是
     * 「{@code NULL} = 不限」，再留一个"空数组"表示同一件事，读取方每次都要判两次。
     */
    public String writeStringArray(List<String> values) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(values);
        } catch (RuntimeException e) {
            // 元素不是字符串、或内容里有无法编码的字符才会走到这里。
            // 落了 null 的后果是"这个会话变成不限范围"，比 500 更容易被忽略 —— 所以必须 WARN。
            log.warn("chat_session.kb_ids 序列化失败（{} 个元素），按 NULL 落库：{}",
                    values.size(), e.getMessage());
            return null;
        }
    }

    /**
     * {@code citations} 的 JSON 文本 → 引用列表。解析不了返回 {@code null}。
     *
     * <p><b>为什么不用 {@code TypeReference<List<CitationVO>>}</b>：读成数组再转 List
     * 少一层泛型擦除，行为完全一样 —— 而"泛型反射"这件事在 Jackson 2/3 之间改过 API，
     * 数组这条路跨版本稳。代价是中间要过滤一次 null 元素（JSON 里写了 {@code null} 项时）。
     *
     * @param raw       JSON 文本，可能为 null（user 消息、或这一轮还没有引用）
     * @param messageId 只用于日志 —— 出问题时得知道是哪条消息的引用没解析出来
     */
    public List<CitationVO> readCitations(String raw, Long messageId) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            CitationVO[] parsed = objectMapper.readValue(raw, CitationVO[].class);
            if (parsed == null || parsed.length == 0) {
                return null;
            }
            return Arrays.stream(parsed).filter(Objects::nonNull).toList();
        } catch (RuntimeException e) {
            // 库里那串文本不是合法 JSON（手工改库、或写入路径出过 bug）。
            // 降级成"没有引用"而不是让整个历史消息接口 500 —— 一条消息的引用丢了，
            // 不该让用户看不到整段对话。WARN 里带上原文的前 200 字，便于直接定位。
            log.warn("chat_message.citations 不是合法 JSON，按无引用处理 messageId={}：{} | 原文={}",
                    messageId, e.getMessage(), abbreviate(raw));
            return null;
        }
    }

    /**
     * {@code kb_ids} 的 JSON 文本 → 字符串列表。解析不了返回空列表（= 不限范围）。
     *
     * <p><b>降级方向是"放宽"还是"收紧"，这里选了收紧之后又放宽——必须说清</b>：
     * 返回空列表的后果是"这次问答不限定库"，但**可见范围仍然是用户可见集合**
     * （提问时会与 {@code accessibleKbIds} 求交集），所以它不会越过权限边界。
     * 反过来说，如果这里选择"解析不了就报错"，那一个手工改坏的 {@code kb_ids}
     * 会让这个会话**再也问不出任何问题**，而且报错信息指向的是数据库而不是用户的动作。
     *
     * <p>所以：降级 + WARN。这与 {@link #readCitations} 的处置一致。
     *
     * @param raw       JSON 文本，可能为 null（建会话时没限定库）
     * @param sessionId 只用于日志
     */
    public List<String> readStringArray(String raw, Long sessionId) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            String[] parsed = objectMapper.readValue(raw, String[].class);
            if (parsed == null) {
                return List.of();
            }
            return Arrays.stream(parsed).filter(Objects::nonNull).toList();
        } catch (RuntimeException e) {
            log.warn("chat_session.kb_ids 不是合法 JSON，按「不限范围」处理 sessionId={}：{} | 原文={}",
                    sessionId, e.getMessage(), abbreviate(raw));
            return List.of();
        }
    }

    private static String abbreviate(String raw) {
        int limit = 200;
        return raw.length() <= limit ? raw : raw.substring(0, limit) + "...";
    }
}
