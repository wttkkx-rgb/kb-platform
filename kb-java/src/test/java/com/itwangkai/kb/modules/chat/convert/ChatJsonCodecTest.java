package com.itwangkai.kb.modules.chat.convert;

import com.itwangkai.kb.modules.chat.dto.CitationVO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ChatJsonCodec} 的纯单元测试（不起容器，毫秒级）。
 *
 * <p><b>为什么值得单开一个类</b>：这个编解码器是"脏数据"的唯一收口处，而脏数据
 * 恰恰是 HTTP 测试最难造的 —— 要让 {@code chat_message.citations} 里躺着一串非法 JSON，
 * 得往夹具里塞一行坏数据，而那会污染所有关于消息条数的断言。
 * 直接喂字符串给它，能把每条降级路径单独钉住：
 * <ul>
 *   <li>非法 JSON → 返回 {@code null}（而不是抛出去让整个历史消息接口 500）；</li>
 *   <li>数组里混了 {@code null} 元素 → 过滤掉（{@code List.of} 会因为它直接抛 NPE）；</li>
 *   <li>多出来的未知字段 → 丢掉（这是刻意的：{@code citations} 的结构由 §3.6.5 定义，
 *       契约之外的字段前端也没法用）。</li>
 * </ul>
 *
 * <p>用真的 {@code JsonMapper} 而不是 mock 掉它：这里要验的正是"Jackson 拿到这串字符会怎么解"，
 * mock 掉等于把被测对象换成替身（{@code LESSONS.md} 第 27 条：替身覆写一半 = 假绿）。
 */
@DisplayName("ChatJsonCodec：JSON 编解码与降级")
class ChatJsonCodecTest {

    private final ChatJsonCodec codec = new ChatJsonCodec(JsonMapper.builder().build());

    // ---------- 写 ----------

    @Test
    @DisplayName("kbIds：非空列表 → JSON 数组文本；null / 空列表 → null（不留第二种表示）")
    void writeStringArray() {
        assertThat(codec.writeStringArray(List.of("9002", "9004"))).isEqualTo("[\"9002\",\"9004\"]");
        assertThat(codec.writeStringArray(null)).isNull();
        assertThat(codec.writeStringArray(List.of())).isNull();
    }

    // ---------- 读 ----------

    @Test
    @DisplayName("citations：正常数组 → 逐个字段解出来")
    void readCitationsParsesFields() {
        String raw = """
                [{"index":1,"docId":"9002","docTitle":"研发规范 v1",
                  "headingPath":"研发规范 > 一、分支策略","pageNo":3,
                  "segmentId":"9701","snippet":"满一年五天"}]
                """;
        List<CitationVO> citations = codec.readCitations(raw, 9852L);

        assertThat(citations).hasSize(1);
        CitationVO first = citations.get(0);
        assertThat(first.index()).isEqualTo(1);
        assertThat(first.docId()).isEqualTo("9002");
        assertThat(first.docTitle()).isEqualTo("研发规范 v1");
        assertThat(first.headingPath()).isEqualTo("研发规范 > 一、分支策略");
        assertThat(first.pageNo()).isEqualTo(3);
        assertThat(first.segmentId()).isEqualTo("9701");
        assertThat(first.snippet()).isEqualTo("满一年五天");
    }

    @Test
    @DisplayName("citations：null / 空白 / 空数组 → 一律 null（前端只需判一种情况）")
    void readCitationsReturnsNullForEmpty() {
        assertThat(codec.readCitations(null, 1L)).isNull();
        assertThat(codec.readCitations("", 1L)).isNull();
        assertThat(codec.readCitations("   ", 1L)).isNull();
        assertThat(codec.readCitations("[]", 1L)).isNull();
    }

    @Test
    @DisplayName("★ citations 是非法 JSON → 返回 null，不抛异常（一条消息的引用不该让整个接口 500）")
    void readCitationsSwallowsBrokenJson() {
        assertThat(codec.readCitations("{不是数组", 9852L)).isNull();
        assertThat(codec.readCitations("[\"应该是对象\"]", 9852L)).isNull();
        assertThat(codec.readCitations("[{]", 9852L)).isNull();
    }

    @Test
    @DisplayName("citations 数组里混了 null 元素 → 过滤掉（List.of 遇到 null 会直接 NPE）")
    void readCitationsFiltersNullElements() {
        List<CitationVO> citations = codec.readCitations("[null,{\"index\":2}]", 9852L);
        assertThat(citations).hasSize(1);
        assertThat(citations.get(0).index()).isEqualTo(2);
    }

    @Test
    @DisplayName("citations 里的未知字段被丢掉（契约由 §3.6.5 定义，不留暗路）")
    void readCitationsDropsUnknownFields() {
        List<CitationVO> citations = codec.readCitations("[{\"index\":1,\"不该有的字段\":\"x\"}]", 9852L);
        assertThat(citations).hasSize(1);
        assertThat(citations.get(0).index()).isEqualTo(1);
    }
}
