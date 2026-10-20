package com.itwangkai.kb.modules.doc.dto;

/**
 * 上传单个分片的响应（文档 §3.5.3）。
 *
 * <p>两个字段都是"回声"：{@code partNumber} 让客户端确认服务端记下的是它以为的那一片
 * （并发上传多片时，响应乱序到达是正常的，靠它对应回去）；{@code received} 目前恒
 * {@code true} —— 失败走异常，不会有 {@code received=false} 的响应。
 * 保留它是因为契约里有，而且将来若要支持"部分成功"（比如某片校验不过但其余继续），
 * 那就是这个字段的落点。
 *
 * @param partNumber 这一片的序号（从 1 开始）
 * @param received   是否已收下
 */
public record DocChunkVO(int partNumber, boolean received) {
}
