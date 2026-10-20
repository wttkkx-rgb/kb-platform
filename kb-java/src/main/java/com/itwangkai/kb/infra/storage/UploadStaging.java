package com.itwangkai.kb.infra.storage;

import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.config.properties.StorageProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 分片上传的**暂存区**（文档 §3.5.2 ~ §3.5.4）。
 *
 * <p><b>它解决的问题不是"文件太大传不动"</b>：{@code POST /api/doc/upload} 一次就能收满
 * 50MB（容器与业务两道闸门都是这个数）。分片上传真正换来的是两件事：
 * <b>断点续传</b>（断了只补没传完的那几片）与<b>失败不白干</b>（一个 40MB 的文件传到
 * 90% 断了，直传要重来一遍）。所以这个类的核心不是"切开"，而是"<b>切开的那些片存在哪、
 * 怎么知道已经传了哪些</b>"。
 *
 * <p><b>会话存哪：目录 + 一个 {@code session.properties}，不加表</b>。
 * 判断依据是"这些数据的生命周期"：它随分片出生、随合并消失，最长活 24 小时，
 * <b>没有任何人需要按它做查询或统计</b>。为它加一张 {@code kb_doc_upload} 表，
 * 换来的只是一堆"过期的行谁来删"的新问题；而落成目录的话：
 * <ul>
 *   <li><b>重启不丢</b>（进程内 Map 会丢，而"断了可以续"正是这个功能的意义）；</li>
 *   <li><b>断点续传天然成立</b> —— "已上传的分片"就是 {@code parts/} 下的那几个文件，
 *       不需要另存一份可能和磁盘不一致的清单；</li>
 *   <li><b>合并与投递不共享事务，也就不需要事务</b> —— 这里的每一步都是文件操作，
 *       本来就不在数据库的事务边界里。</li>
 * </ul>
 *
 * <p><b>为什么用 {@link Properties} 而不是 JSON</b>：字段全是标量，没有嵌套；
 * 而 JSON 要么引一个 ObjectMapper（本项目的 Jackson 是 3.x，包名 {@code tools.jackson}，
 * 为一个 11 字段的元数据引入一次序列化依赖不值得），要么手写解析。
 * {@code Properties} 自带转义（{@code extraMeta} 里就是 JSON，全是 {@code :} {@code {}}
 * 这些字符），round-trip 是安全的，而且 JDK 自带。
 *
 * <p><b>上传会话的"目录名"就是 uploadId</b>，所以 {@link #resolve(String)} 是这一层
 * 唯一的安全边界：一个 {@code ../../application-local.yml} 形态的 uploadId 能读到
 * 存储根目录之外的东西。所以上传 ID 除了用 UUID 生成，还要在<b>每次使用前</b>
 * 按 UUID 形态校验一遍 —— 生成侧可信与消费侧不检查是两件事（与
 * {@code LocalDiskStorage#resolve} 同一个理由）。
 */
@Slf4j
@Component
public class UploadStaging {

    /** 会话元数据文件名。放在会话目录根下，与 {@code parts/} 平级 */
    private static final String SESSION_FILE = "session.properties";
    /** 分片目录。已上传的分片就是这里的 {@code {n}.part} */
    private static final String PARTS_DIR = "parts";
    /**
     * 合并中的标记文件。
     *
     * <p>挡的是"两次 {@code complete} 并发"：两个请求都会看到分片齐了，然后各自合并、
     * 各自落一条 {@code kb_doc}，结果是用户拿到两个 docId、kb-ai 那边两份切片，
     * 而其中一份永远不会被任何人引用（也让 {@code chunk_count} 对不上）。
     * 用 {@code CREATE_NEW} 抢一个空文件是最便宜的互斥 —— 它依赖的是文件系统的原子性，
     * 不需要分布式锁，也不怕进程重启（重启后这个文件残留，但会话同时过期了）。
     */
    private static final String COMPLETING_MARK = "completing";

    /** uploadId 的形态。只接受 UUID（小写带横杠），其余一律当"会话不存在" */
    private static final Pattern UPLOAD_ID =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    /**
     * 一次 {@code init} 最多顺手清多少个过期会话。
     *
     * <p>清理挂在 {@code init} 上（没有定时任务，这是个已知缺口，写在 README 里），
     * 所以它必须是**有界**的：真攒了几千个孤儿目录时，让每一个 init 请求去删完
     * 等于把一次"顺手打扫"变成一次"全盘扫描"，上传接口会莫名其妙地变慢。
     * 超出上限的留到下一次 —— 反正它们只会一直过期下去。
     */
    private static final int MAX_PURGE_PER_CALL = 200;

    private static final int BUFFER_SIZE = 8192;

    private final Path root;
    private final Duration expire;

    public UploadStaging(StorageProperties properties) {
        properties.validate();
        this.root = properties.stagingRootPath();
        this.expire = properties.getUploadExpire();
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            throw new IllegalStateException("分片暂存区目录建不出来：" + root, e);
        }
        log.info("分片暂存区 = {}（会话 {} 小时过期）", root, expire.toHours());
    }

    /**
     * 一个上传会话的元数据。**全部字段都参与"合并之后那份文档长什么样"**，
     * 少一个都要让前端在 {@code complete} 时再传一遍 —— 而那时它已经拿不到这些值了
     * （{@code complete} 的请求体按 §3.5.4 只有一个 {@code fileMd5}）。
     *
     * @param kbId      目标知识库
     * @param fileName  原始文件名（已净化过）
     * @param fileSize  整文件字节数
     * @param fileMd5   整文件 MD5（前端算的，合并后要和它比对）
     * @param chunkSize 单片大小
     * @param chunkTotal 片数
     * @param deptId    上传者的部门 —— 与直传同一个口径：切片的权限过滤字段来自**上传那一刻**，
     *                  而不是合并那一刻（这两个时刻可以隔一天，中途换部门不该改变文档归属）
     * @param uploadedBy 发起会话的用户。**它不是审计字段，是访问控制**：
     *                  {@code PUT chunk} 与 {@code complete} 都要先判"这个会话是不是你的"，
     *                  否则任何人拿到一个 uploadId 就能往别人的文档里混入字节。
     *                  （uploadId 是 UUID、猜不到 —— 但"猜不到"从来不是权限模型。）
     * @param title     展示标题；为空时合并后取文件名
     * @param tags      逗号分隔标签，原样落库
     * @param extraMeta 业务自定义元数据（JSON 文本），原样落库
     * @param createdAt 会话创建时间（毫秒），用于过期判定
     */
    public record Session(long kbId,
                          String fileName,
                          long fileSize,
                          String fileMd5,
                          int chunkSize,
                          int chunkTotal,
                          long deptId,
                          long uploadedBy,
                          String title,
                          String tags,
                          String extraMeta,
                          long createdAt) {
    }

    // ------------------------------------------------------------------
    // 会话
    // ------------------------------------------------------------------

    /**
     * 建一个会话，返回新的 {@code uploadId}。
     *
     * <p><b>先写 session 再建 parts 目录</b>：反过来的话，一个"目录在、会话读不出来"的
     * 残留会一直躺在那里，而 {@link #read} 会把它报成"会话损坏"（听起来像 bug）。
     * 现在的顺序让中间态表现为"会话不存在"，那是**正常**的（用户重试 init 就行）。
     */
    public String create(Session session) {
        String uploadId = UUID.randomUUID().toString();
        Path dir = resolve(uploadId);
        Path parts = dir.resolve(PARTS_DIR);
        try {
            Files.createDirectories(parts);
            writeSession(dir, session);
        } catch (IOException e) {
            // 建了一半就回滚掉，别留一个读不出来的空壳
            deleteRecursively(dir);
            throw new BizException(ResultCode.STORAGE_ERROR, "创建上传会话失败：" + e.getMessage());
        }
        log.debug("分片会话已建 uploadId={} kbId={} size={} chunk={}x{}",
                uploadId, session.kbId(), session.fileSize(), session.chunkSize(), session.chunkTotal());
        return uploadId;
    }

    /**
     * 读会话。**过期的会话在这里当场清掉并抛 {@code 10004}**。
     *
     * <p>为什么把"过期"和"不存在"用同一个码：对调用方来说结果一样（这个 uploadId 不能用了），
     * 而分成两个码只是让客户端多一个分支；更重要的是 —— 分开报会告诉一个拿着旧 ID 的人
     * "这个会话曾经存在过"，那是不必要的信息。
     */
    public Session read(String uploadId) {
        Path dir = resolve(uploadId);
        Path sessionFile = dir.resolve(SESSION_FILE);
        if (!Files.isRegularFile(sessionFile)) {
            throw new BizException(ResultCode.NOT_FOUND, "上传会话不存在或已完成：" + uploadId);
        }
        if (isExpired(dir)) {
            deleteRecursively(dir);
            log.info("上传会话已过期，已清理 uploadId={}", uploadId);
            throw new BizException(ResultCode.NOT_FOUND, "上传会话已过期，请重新发起上传：" + uploadId);
        }
        Properties props = new Properties();
        // 【必须用 Reader + UTF-8】{@code Properties#load(InputStream)} 按 **ISO-8859-1** 解码，
        // 而写的时候用的是 UTF-8 的 Writer —— 用 InputStream 读回来，
        // 中文文件名会变成 "ååçææ¡£" 这种乱码，并且<b>一路流到 kb_doc.title</b>。
        // 这个 bug 由 UploadStagingTest 的中文用例抓到（单测里就该有这么一条）。
        try (Reader in = Files.newBufferedReader(sessionFile, StandardCharsets.UTF_8)) {
            props.load(in);
        } catch (IOException e) {
            throw new BizException(ResultCode.STORAGE_ERROR, "读取上传会话失败：" + e.getMessage());
        }
        try {
            return new Session(
                    Long.parseLong(props.getProperty("kbId")),
                    props.getProperty("fileName"),
                    Long.parseLong(props.getProperty("fileSize")),
                    props.getProperty("fileMd5"),
                    Integer.parseInt(props.getProperty("chunkSize")),
                    Integer.parseInt(props.getProperty("chunkTotal")),
                    Long.parseLong(props.getProperty("deptId")),
                    Long.parseLong(props.getProperty("uploadedBy")),
                    blankToNull(props.getProperty("title")),
                    blankToNull(props.getProperty("tags")),
                    blankToNull(props.getProperty("extraMeta")),
                    Long.parseLong(props.getProperty("createdAt")));
        } catch (RuntimeException e) {
            // 手工改坏、或者上个版本写下的不同格式。报 50001 而不是 10004：
            // 这不是"用户拿着一个过期的 ID"，是**这个会话的数据坏了**，需要人去看目录。
            log.error("上传会话文件损坏 uploadId={} path={}", uploadId, sessionFile, e);
            throw new BizException(ResultCode.STORAGE_ERROR, "上传会话数据损坏，请重新发起上传");
        }
    }

    /**
     * 写一个分片。重复上传同一序号 = 覆盖（§3.5.3 明确要求幂等）。
     *
     * <p><b>先写临时文件再原子改名</b>，与 {@code LocalDiskStorage#save} 同一个理由：
     * 直接写目标路径时中途断开会在那里留一个半截分片，而它<b>看起来是完整的</b>
     * （文件在、名字对），直到 complete 拼出来的 MD5 对不上才暴露 ——
     * 而那时排查方向会变成"前端算的 MD5 不对"。
     *
     * @param expectedSize 这一片应有的字节数（最后一片通常小于 chunkSize）
     */
    public void writePart(String uploadId, int partNumber, InputStream content, long expectedSize) {
        Path dir = resolve(uploadId);
        Path target = dir.resolve(PARTS_DIR).resolve(partNumber + ".part");
        Path temp = target.resolveSibling(target.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            Files.createDirectories(target.getParent());
            long written = copyExactly(content, temp, expectedSize);
            if (written != expectedSize) {
                // 客户端声称这片是 5MB、实际只发了 3MB（断线、或手工构造请求）。
                // 收下它的话，合并时总长度会比 fileSize 少，最终表现成"MD5 校验不通过"——
                // 而真正的原因在这一片。所以就地拒绝。
                throw new BizException(ResultCode.PARAM_INVALID,
                        "分片 " + partNumber + " 的字节数不符：期望 " + expectedSize + "，实际 " + written);
            }
            moveIntoPlace(temp, target);
            log.debug("分片已收 uploadId={} part={} bytes={}", uploadId, partNumber, written);
        } catch (IOException e) {
            throw new BizException(ResultCode.STORAGE_ERROR, "写入分片失败：" + e.getMessage());
        } finally {
            deleteQuietly(temp);
        }
    }

    /**
     * 已收到的分片序号（升序）。断点续传时客户端跳过这些。
     *
     * <p>直接扫目录，不另存清单：清单会和磁盘不一致，而磁盘才是真相。
     */
    public List<Integer> uploadedParts(String uploadId) {
        Path parts = resolve(uploadId).resolve(PARTS_DIR);
        if (!Files.isDirectory(parts)) {
            return List.of();
        }
        List<Integer> result = new ArrayList<>();
        try (Stream<Path> files = Files.list(parts)) {
            files.map(p -> p.getFileName().toString())
                    .filter(name -> name.endsWith(".part"))
                    .map(name -> name.substring(0, name.length() - ".part".length()))
                    .forEach(name -> {
                        try {
                            result.add(Integer.parseInt(name));
                        } catch (NumberFormatException ignored) {
                            // 不是数字的文件名（手工放进去的、或者残留的临时文件）不算分片
                        }
                    });
        } catch (IOException e) {
            throw new BizException(ResultCode.STORAGE_ERROR, "读取分片列表失败：" + e.getMessage());
        }
        result.sort(Integer::compareTo);
        return result;
    }

    /** 缺哪些分片。{@code complete} 用它给出"差哪几片"而不是一句"分片不全" */
    public List<Integer> missingParts(String uploadId, int chunkTotal) {
        List<Integer> have = uploadedParts(uploadId);
        List<Integer> missing = new ArrayList<>();
        for (int i = 1; i <= chunkTotal; i++) {
            if (!have.contains(i)) {
                missing.add(i);
            }
        }
        return missing;
    }

    /**
     * 把 1..{@code chunkTotal} 顺序拼成一个流。**调用方负责关闭。**
     *
     * <p>用 {@link SequenceInputStream} 而不是先合并成一个大文件：合并出一个 50MB 的
     * 中间文件，只为了随后立刻读一遍写进存储，等于多一倍磁盘写入、还要再删一次。
     * 而 {@code StorageService#save} 本来就接受流。
     *
     * <p>所有分片流<b>预先打开</b>：{@code SequenceInputStream} 的枚举是惰性的，
     * 惰性打开意味着"第 5 片不存在"这个错误会在已经读了 20MB 之后才抛出来 ——
     * 那时存储层已经写了一部分临时文件。预先打开让"缺片"在写之前就失败。
     */
    public InputStream openAll(String uploadId, int chunkTotal) {
        Path parts = resolve(uploadId).resolve(PARTS_DIR);
        List<InputStream> streams = new ArrayList<>(chunkTotal);
        try {
            for (int i = 1; i <= chunkTotal; i++) {
                Path part = parts.resolve(i + ".part");
                if (!Files.isRegularFile(part)) {
                    throw new BizException(ResultCode.PARAM_INVALID, "缺少分片：" + i);
                }
                streams.add(Files.newInputStream(part, StandardOpenOption.READ));
            }
        } catch (IOException | RuntimeException e) {
            closeAll(streams);
            if (e instanceof BizException biz) {
                throw biz;
            }
            throw new BizException(ResultCode.STORAGE_ERROR, "读取分片失败：" + e.getMessage());
        }
        Enumeration<InputStream> enumeration = Collections.enumeration(streams);
        return new SequenceInputStream(enumeration);
    }

    /**
     * 抢占"正在合并"的标记。已被别人占着时抛 {@code 30003}。
     */
    public void lockComplete(String uploadId) {
        Path mark = resolve(uploadId).resolve(COMPLETING_MARK);
        try {
            Files.createFile(mark);
        } catch (FileAlreadyExistsException e) {
            // 不重试、不等待：另一个请求正在合并同一份会话，让它跑完。
            // 客户端此时该做的是"等一会儿再点一次"或者直接去轮询文档列表。
            throw new BizException(ResultCode.DOC_STATUS_ILLEGAL, "这个上传会话正在合并中，请稍后重试");
        } catch (IOException e) {
            throw new BizException(ResultCode.STORAGE_ERROR, "锁定上传会话失败：" + e.getMessage());
        }
    }

    /** 释放"正在合并"标记。失败只记日志 —— 它残留的唯一后果是"这个会话不能再合并"，而会话本来就要被删。 */
    public void unlockComplete(String uploadId) {
        deleteQuietly(resolve(uploadId).resolve(COMPLETING_MARK));
    }

    /**
     * 扔掉整个会话（合并成功之后调，或清过期会话时调）。
     *
     * <p><b>幂等</b>：目录不在就直接返回。合并成功后清理失败不该让一次成功的上传变成
     * 一个错误响应 —— 代价只是留下一个过期目录，由下一次 {@link #purgeExpired()} 收拾。
     */
    public void discard(String uploadId) {
        Path dir = resolve(uploadId);
        deleteRecursively(dir);
        log.debug("上传会话已清理 uploadId={}", uploadId);
    }

    /**
     * 扫一遍暂存区，删掉过期会话，返回清掉的数量。
     *
     * <p><b>没有定时任务</b>（已知缺口，见 README）：清理挂在 {@code init} 上。
     * 也就是说"整个系统一个月没人上传"时不会有任何清理 —— 但那种情况下也不会产生新的
     * 孤儿目录，所以这个取舍是成立的。反过来，为了清理专门引一个
     * {@code @Scheduled}（还要开 {@code @EnableScheduling}、还要考虑多实例重复执行）
     * 在只有一个实例的现在是纯粹的复杂度。
     *
     * @return 清掉的会话数；扫描本身失败返回 0（不让一次打扫影响上传）
     */
    public int purgeExpired() {
        int purged = 0;
        try (Stream<Path> children = Files.list(root)) {
            List<Path> candidates = children
                    .filter(Files::isDirectory)
                    .limit(MAX_PURGE_PER_CALL)
                    .toList();
            for (Path dir : candidates) {
                if (isExpired(dir)) {
                    deleteRecursively(dir);
                    purged++;
                }
            }
        } catch (IOException e) {
            log.warn("清理过期上传会话失败 root={}", root, e);
            return 0;
        }
        if (purged > 0) {
            log.info("清理过期上传会话 {} 个 root={}", purged, root);
        }
        return purged;
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private void writeSession(Path dir, Session session) throws IOException {
        Properties props = new Properties();
        props.setProperty("kbId", Long.toString(session.kbId()));
        props.setProperty("fileName", session.fileName());
        props.setProperty("fileSize", Long.toString(session.fileSize()));
        props.setProperty("fileMd5", session.fileMd5());
        props.setProperty("chunkSize", Integer.toString(session.chunkSize()));
        props.setProperty("chunkTotal", Integer.toString(session.chunkTotal()));
        props.setProperty("deptId", Long.toString(session.deptId()));
        props.setProperty("uploadedBy", Long.toString(session.uploadedBy()));
        // Properties 不允许 null 值（put 会 NPE）。这三个字段本来就是可空的，
        // 用空串表示"没传"——读取侧再翻回 null，别让 "" 流到库里。
        props.setProperty("title", session.title() == null ? "" : session.title());
        props.setProperty("tags", session.tags() == null ? "" : session.tags());
        props.setProperty("extraMeta", session.extraMeta() == null ? "" : session.extraMeta());
        props.setProperty("createdAt", Long.toString(session.createdAt()));

        Path target = dir.resolve(SESSION_FILE);
        Path temp = target.resolveSibling(SESSION_FILE + ".tmp-" + UUID.randomUUID());
        // store 出来的文件带一行时间戳注释，对 round-trip 无害；用 store(Writer) 是为了
        // 显式指定 UTF-8 —— 默认的 store(OutputStream) 是 ISO-8859-1，
        // 中文文件名会变成一堆问号，而这条"文件名变了"的故障要等到文档列表里才发现。
        try (OutputStream out = Files.newOutputStream(temp,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            props.store(new OutputStreamWriter(out, StandardCharsets.UTF_8), null);
        }
        moveIntoPlace(temp, target);
    }

    /** 会话是否过期。<b>按最后一次写入算</b>，不是按 createdAt —— 理由见 {@code uploadExpire} 的注释 */
    private boolean isExpired(Path dir) {
        long newest = newestModifiedMillis(dir);
        return Instant.now().toEpochMilli() - newest > expire.toMillis();
    }

    /**
     * 会话目录里最新的修改时间。分片写在 {@code parts/} 下，只会更新那个子目录的 mtime，
     * 所以要把两处都算上 —— 只看会话目录本身的话，一个正在慢慢传的大文件会被判成过期。
     */
    private long newestModifiedMillis(Path dir) {
        long newest = lastModified(dir);
        Path parts = dir.resolve(PARTS_DIR);
        newest = Math.max(newest, lastModified(parts));
        try (Stream<Path> files = Files.list(parts)) {
            newest = Math.max(newest, files.mapToLong(UploadStaging::lastModified).max().orElse(0L));
        } catch (IOException ignored) {
            // 目录不存在 / 读不了：就用已知的那两个时间，不要因为一次读失败把会话判成"很新"
        }
        return newest;
    }

    private static long lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    /**
     * 空串翻回 {@code null}。
     *
     * <p>写进去的时候 null 变成了空串（{@link Properties} 不接受 null 值），读回来要还原 ——
     * 否则 {@code title} 会变成一个空字符串流到 {@code kb_doc.title}，
     * 而"空标题"和"没传标题"在 {@code titleOf} 里走的是两条不同的分支。
     */
    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /**
     * 把 uploadId 解析成 {@code root} 之下的目录，并挡住越界。三步与
     * {@code LocalDiskStorage#resolve} 完全一致（resolve→normalize、startsWith、
     * 拒绝等于 root），多出来的第一步是**形态校验**：这个值是路径参数，直接来自请求。
     */
    private Path resolve(String uploadId) {
        if (uploadId == null || !UPLOAD_ID.matcher(uploadId).matches()) {
            log.warn("uploadId 形态不合法：{}", uploadId);
            throw new BizException(ResultCode.NOT_FOUND, "上传会话不存在或已完成：" + uploadId);
        }
        Path candidate = root.resolve(uploadId).normalize();
        if (candidate.equals(root)) {
            throw new BizException(ResultCode.NOT_FOUND, "上传会话不存在或已完成：" + uploadId);
        }
        if (!candidate.startsWith(root)) {
            log.error("uploadId 越出暂存区 root={} uploadId={} resolved={}", root, uploadId, candidate);
            throw new BizException(ResultCode.NOT_FOUND, "上传会话不存在或已完成：" + uploadId);
        }
        return candidate;
    }

    private long copyExactly(InputStream content, Path temp, long expectedSize) throws IOException {
        long written = 0;
        byte[] buffer = new byte[BUFFER_SIZE];
        try (OutputStream out = Files.newOutputStream(temp,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            int read;
            while ((read = content.read(buffer)) != -1) {
                written += read;
                if (written > expectedSize) {
                    // 声明 5MB、实际发了 100MB：不立刻中断的话，一个恶意请求能用几百个
                    // "分片"把磁盘写满，而每个分片都被当作正常数据。
                    throw new BizException(ResultCode.PARAM_INVALID,
                            "分片内容超过声明的长度（期望 " + expectedSize + " 字节）");
                }
                out.write(buffer, 0, read);
            }
        }
        return written;
    }

    private void moveIntoPlace(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            // 退化后仍然"要么旧要么新"，只是存在极短的双边不存在窗口。
            // 对分片无害：客户端按 partNumber 覆盖重传，幂等。
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void deleteRecursively(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(this::deleteQuietly);
        } catch (IOException e) {
            log.warn("清理上传会话目录失败 dir={}", dir, e);
        }
    }

    private void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.warn("删除文件失败 path={}", path);
        }
    }

    private void closeAll(List<InputStream> streams) {
        for (InputStream in : streams) {
            try {
                in.close();
            } catch (IOException ignored) {
                // 已经在失败路径上，关不掉也没别的办法
            }
        }
    }
}
