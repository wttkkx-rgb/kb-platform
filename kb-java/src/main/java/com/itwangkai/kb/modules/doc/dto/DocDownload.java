package com.itwangkai.kb.modules.doc.dto;

import java.io.InputStream;

/**
 * 下载用的内部载体：文件名 + 内容类型 + 长度 + 内容流。
 *
 * <p><b>它不是 VO，不会被序列化成 JSON</b> —— 前缀与 VO 区分开，名字也不叫 {@code *VO}，
 * 就是为了避免有人把它塞进 {@code Result.ok(...)}。真那样做了，
 * Jackson 会试图把 {@code InputStream} 序列化，得到一个"流已被消费、内容是空的"响应，
 * 而 HTTP 状态码还是 200。
 *
 * <p><b>为什么不让 Controller 自己去 {@code storage.open()} 再拼响应头</b>：
 * 那样"按库判 READ 权限"这一步就跑到 Controller 里去了，
 * 而 {@code DocController} 的类注释明确写着"权限判定在 Service 层"。
 * 更实际的问题是：不认识 {@code ossKey} 的调用方（Controller）一旦自己去取流，
 * 就必然要拿到 {@code ossKey} —— 而 §3.5.6 的契约里这个字段<b>不下发</b>，
 * 迟早有人为了省事把它加进详情响应。
 *
 * @param fileName    原始文件名（含后缀），用于 {@code Content-Disposition}
 * @param contentType 按 {@code fileType} 映射出来的 MIME；不含 {@code charset} 的部分
 *                    由 Controller 补（文本类才需要）
 * @param size        字节数，用于 {@code Content-Length}。
 *                    <b>不能省略</b>：没有它，客户端只能显示"未知大小"的进度条；
 *                    而如果从库里读出的 {@code file_size} 与实际文件不符（历史脏数据），
 *                    宁可在这里就用真实文件长度
 * @param content     文件内容，<b>由调用方（Controller / Spring）负责关闭</b>
 */
public record DocDownload(String fileName, String contentType, long size, InputStream content) {
}
