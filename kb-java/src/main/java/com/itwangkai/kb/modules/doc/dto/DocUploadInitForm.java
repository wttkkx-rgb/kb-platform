package com.itwangkai.kb.modules.doc.dto;

/**
 * 分片上传的初始化请求（文档 §3.5.2）。
 *
 * <p><b>为什么这个用 {@code @RequestBody} 的 record，而 {@code §3.5.1} 的上传用表单</b>：
 * 这里是纯 JSON、没有文件，走正常的 JSON 反序列化最省事；而直传那边混着
 * {@code MultipartFile} 和文本，只能一个个 {@code @RequestParam} 接。
 * 两条路的差别在<b>传输形态</b>上，不是风格。
 *
 * <p><b>比契约多出来的三个字段</b>（{@code title} / {@code tags} / {@code extraMeta}）：
 * §3.5.2 的表格里只有六个字段，而 {@code §3.5.4} 的合并请求体只有一个 {@code fileMd5} ——
 * 也就是说，如果 init 不把这些带上来，分片上传出来的文档就<b>永远没有标题、标签和自定义元数据</b>，
 * 与直传出来的文档不是同一种东西（列表里会显示成文件名当标题、tag 为空）。
 * 所以它们是<b>可选的补充</b>，语义与直传的同名字段完全一致 —— 不传就是"没有"，
 * 不是"用默认值覆盖"。
 *
 * @param kbId       目标知识库 ID（字符串形态，雪花号在 JSON 里用字符串传）
 * @param fileName   原始文件名（**必带后缀**，类型是从它推出来的，与直传同一个口子）
 * @param fileSize   整文件字节数
 * @param fileMd5    整文件 MD5（前端分片算的）。合并时服务端会自己再算一遍并比对
 * @param chunkSize  单片字节数。建议 5MB；服务端只校验"能不能整除出 chunkTotal"，不规定具体值
 * @param chunkTotal 片数，**必须等于 {@code ceil(fileSize / chunkSize)}** —— 见下面说明
 * @param title      展示标题；不传则合并后取文件名
 * @param tags       逗号分隔标签
 * @param extraMeta  业务自定义元数据（JSON 文本）
 */
public record DocUploadInitForm(String kbId,
                                String fileName,
                                long fileSize,
                                String fileMd5,
                                int chunkSize,
                                int chunkTotal,
                                String title,
                                String tags,
                                String extraMeta) {
}
