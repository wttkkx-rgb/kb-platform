package com.itwangkai.kb.modules.doc.dto;

import org.springframework.web.multipart.MultipartFile;

/**
 * 上传表单（§3.5.1 的 multipart 字段）。
 *
 * <p><b>为什么用这个 record 而不是让 Controller 直接传 5 个裸参数给 Service</b>：
 * 5 个参数里有 4 个是 {@code String}（{@code kbId / title / tags / extraMeta}），
 * 位置传错一个就变成"标题里存了 tags"这种<b>编译通过、跑起来也对</b>的错误 ——
 * 只有人去看库才会发现。record 的构造器按名字对上，这个风险就消失了。
 *
 * <p>也没有做成 {@code @ModelAttribute} 直接绑定到 record：multipart 字段里
 * 混着 {@code MultipartFile} 和文本，绑定走的是构造器参数名匹配，能不能成要看
 * 编译期是否保留参数名（{@code -parameters}）。这类"能不能跑取决于编译器开关"的事
 * 不出现在本项目里 —— Controller 那边老实写 {@code @RequestParam}，然后 new 一个本类。
 *
 * @param kbId      目标知识库 ID（表单里的字符串，雪花号在 JSON 里是字符串）
 * @param file      文件本体
 * @param title     展示标题；为空时取文件名
 * @param tags      逗号分隔标签；<b>原样落库，不在这里切分</b> —— 切分是展示层的事，
 *                  服务端替用户重新拼一遍只会让"我存的和我看到的不一样"
 * @param extraMeta 业务自定义元数据，JSON 文本；<b>必须校验是合法 JSON</b>，
 *                  因为 {@code kb_doc.extra_meta} 是 MySQL 的 JSON 列，非法 JSON 会让
 *                  INSERT 直接失败（4161 之类的错误），最终表现成"系统繁忙"
 * @param allowDuplicate 确认重复上传（§3.5.1 的补充参数，2026-10-24 加）：
 *                  默认 {@code false} 时，同库存在「**整文件 MD5 相同**（内容一致）」的
 *                  文档会先被 {@code 30006} 提醒拦下；前端弹"仍要上传？"，用户确认后带
 *                  {@code true} 重新提交即放行。**只看内容、不看文件名**（2026-10-24 定）：
 *                  同名但内容不同的新版文档不算重复、应当放行；内容相同即使改名也照样提醒。
 *                  它是**提醒级**，不是把"传两份"变成错误 —— 同一份文件贴两个标题是合理需求。
 */
public record DocUploadForm(String kbId,
                            MultipartFile file,
                            String title,
                            String tags,
                            String extraMeta,
                            boolean allowDuplicate) {
}
