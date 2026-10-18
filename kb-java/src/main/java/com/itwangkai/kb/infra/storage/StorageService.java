package com.itwangkai.kb.infra.storage;

import java.io.InputStream;

/**
 * 文件存储的抽象层（文档 §5.1 的 {@code infra/oss}）。
 *
 * <p><b>为什么先有接口再有实现</b>：本项目当前没有对象存储（本机没有 Docker、没装 MinIO），
 * 但"上传 → 解析 → 切片 → 检索"这条链路是产品的主干，不能等基础设施到位才能验。
 * 所以这里把"存一个文件、取一个文件、给下游一个可读地址"这三件事抽出来，
 * 先给一个本地磁盘实现把链路跑通；接 MinIO / OSS 时只换实现类，
 * {@code DocService} 一行不用动。
 *
 * <p><b>这个接口刻意只有四个方法</b>，没有 {@code list} / {@code stat} / {@code copy} /
 * {@code presign 多种时效}。判断依据是"有没有调用方"：现在只有上传、下载、投递解析
 * （需要下游能读到文件）、删除（§3.5.8 的"异步删 OSS 对象"）四处用到存储，
 * 对应就是这四个。多写一个没人调的方法，它既不会被验证，也会在换实现时
 * 变成"到底是必须实现还是可以抛 UnsupportedOperationException"的扯皮点。
 *
 * <p><b>关于 {@code key}</b>：它是<b>bucket 内的对象键</b>（对应 {@code kb_doc.oss_key} 列），
 * 由服务端生成，<b>永远不来自用户输入</b>。实现类仍然要做越界检查 ——
 * 因为 key 也会从数据库里读出来（下载、删除都是），而库里那一列今天由上传接口写、
 * 明天可能来自历史数据迁移或人工改库。"生成侧可信"和"消费侧不检查"是两件事，
 * 后者一旦成立，一个脏 key 就能读到存储根目录之外的任意文件。
 *
 * <p><b>失败一律抛 {@code BizException}</b>：存储相关的失败码是
 * {@code 50001 对象存储异常}，文件不存在是 {@code 10004}。
 * 不往外抛 {@code IOException} —— 那会被 {@code GlobalExceptionHandler} 兜成
 * "500 系统繁忙"，而用户此时看到"系统繁忙"是合理的，运维却拿不到任何线索
 * （日志里只有一条 {@code FileNotFoundException}，不知道是哪份文档、哪个 key）。
 */
public interface StorageService {

    /**
     * 存一个文件。
     *
     * <p><b>要么完整存下、要么不留痕迹</b>：实现类必须先写临时文件、校验字节数、再原子改名。
     * 直接把 {@code InputStream} 拷到目标路径的后果是：中途失败（磁盘满、客户端断开、
     * 进程被杀）会在目标路径留一个半截文件，而它<b>看起来完全正常</b> ——
     * 大小不为 0、后缀对、能打开，只有 Python 解析时才发现"PDF 损坏"，
     * 于是排查方向变成"用户传的文件有问题"。
     *
     * <p><b>为什么 {@code size} 是必填参数</b>（不给"未知长度"的语义）：
     * 对象存储的实现（S3 {@code PutObject}）必须知道长度；而本地实现可以拿它做一次
     * "实际写入字节数 == 声明字节数"的校验 —— multipart 的 {@code Content-Length}
     * 与实际内容不符时（客户端中途断开、或有人手工构造请求），这个校验是唯一能发现它的地方。
     *
     * @param key     对象键，由服务端生成（形如 {@code 2026/10/<uuid>.pdf}）
     * @param content 文件内容；<b>由调用方负责关闭</b>（本方法不 close 传入的流，
     *                因为它可能被 {@code DigestInputStream} 之类包过一层，
     *                关错了地方会让 MD5 少算最后一个块）
     * @param size    期望的字节数
     * @throws com.itwangkai.kb.common.exception.BizException 写入失败 {@code 50001}；
     *         实际字节数与 {@code size} 不符也按存储失败处理
     */
    void save(String key, InputStream content, long size);

    /**
     * 打开一个文件供读取。<b>调用方负责关闭返回的流。</b>
     *
     * @param key 对象键
     * @throws com.itwangkai.kb.common.exception.BizException 文件不存在 {@code 10004}、
     *         读取失败 {@code 50001}
     */
    InputStream open(String key);

    /**
     * 文件的真实字节数。
     *
     * <p><b>为什么不直接用 {@code kb_doc.file_size} 那一列</b>：那一列在**上传那一刻**
     * 是对的，之后就没有任何东西保证它还对 —— 文件被外部工具替换、备份恢复时漏了某个文件、
     * 或者干脆是人工改库改错了。用它当 {@code Content-Length} 的后果很具体：
     * <b>声明比实际大</b>时客户端会一直等剩下的字节直到超时（浏览器表现为"下载卡在 99%"），
     * 而服务端日志里什么异常都没有。
     *
     * <p>代价是多一次 {@code stat} 系统调用。对一个下载请求来说可以忽略。
     *
     * @param key 对象键
     * @throws com.itwangkai.kb.common.exception.BizException 文件不存在 {@code 10004}、
     *         读取元数据失败 {@code 50001}
     */
    long size(String key);

    /**
     * 删除一个文件。
     *
     * <p><b>文件不存在视为成功</b>：删除是幂等操作，而"要删的东西已经没了"正是想要的结果。
     * 反过来（抛异常）会让补偿任务永远卡在同一条记录上重试。
     *
     * @param key 对象键；{@code null} / 空串直接返回（库里 {@code oss_key} 允许为空，
     *            比如上传只完成了一半的历史数据）
     * @throws com.itwangkai.kb.common.exception.BizException 删除失败 {@code 50001}
     */
    void delete(String key);

    /**
     * 给下游（{@code kb-ai} 的 {@code /ai/ingest}）一个它能读到的地址。
     *
     * <p><b>这是整个接口里最容易被误用成一个"永久 URL"的方法</b>，所以名字刻意不叫
     * {@code url} 或 {@code downloadUrl}：
     * <ul>
     *   <li>本地磁盘实现 → {@code file:///F:/...}（kb-ai 的 {@code parse.py} 认这种形态）；</li>
     *   <li>对象存储实现 → <b>短期有效的预签名地址</b>（§4.1 明确要求）。</li>
     * </ul>
     * 也就是说这个地址<b>不能缓存、不能存库、不能放进重试队列</b> ——
     * 每次投递都要重新取。这也是为什么它不叫 {@code url}：名字里得能看出"有时效"。
     *
     * <p>另外它<b>不返回</b>公网直链：那等于把文件的访问权限问题甩给了网络边界，
     * 而 §3.5.10 的语义是"服务端签发，权限在签发时判定"。
     *
     * @param key 对象键
     * @throws com.itwangkai.kb.common.exception.BizException 文件不存在 {@code 10004}
     *         （此时代码不该往下走 —— 投一个指向空文件的地址，Python 那边只会得到一个 404，
     *         最终表现成文档"解析失败"，而真正的原因在 Java 这一侧的存储上）
     */
    String fetchableUrl(String key);
}
