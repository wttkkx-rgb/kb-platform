package com.itwangkai.kb.infra.storage;

import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.config.properties.StorageProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/**
 * 本地磁盘实现。{@link StorageService} 的第一个（当前唯一）实现。
 *
 * <p><b>它的定位不是"临时凑数的假实现"</b>：文件是真的写进磁盘、真的能读回来、
 * {@link #fetchableUrl} 给的地址 {@code kb-ai} 真的能打开（{@code parse.py} 的
 * {@code _materialize()} 显式支持 {@code file://}）。所以"上传 → 解析 → 切片 → 回调 → 检索"
 * 这条链路可以在本机完整验通，与将来换成 MinIO 之后的行为差别只在
 * "文件存在哪"和"下游怎么拿到它"。
 *
 * <p><b>它明确做不到的三件事</b>（换对象存储才会有）：
 * <ol>
 *   <li><b>不跨机器</b> —— {@code file://} 地址只有和 Java 跑在同一台机器、同一个文件系统上的
 *       进程才能读。所以本实现下 {@code kb-ai} 必须与 Java 同机部署。
 *       多机部署时症状很隐蔽：投递成功、回调回来说"文件不存在"，而 Java 这边
 *       {@code ls} 明明有那个文件。</li>
 *   <li><b>没有副本、没有生命周期</b> —— 磁盘坏了就是真的没了；删除是立即的、不可恢复。</li>
 *   <li><b>没有并发保护</b> —— 两个请求同时写同一个 key 的结果取决于文件系统。
 *       正常情况下不会发生（key 带 UUID），这里只是记下来，不假装做了互斥。</li>
 * </ol>
 *
 * <p><b>关于 {@code resolve()} 的越界检查</b>：它是这一层唯一的安全边界。key 由
 * {@code DocServiceImpl} 用 UUID 生成，理论上不含 {@code ..}，但这个类也会拿
 * 数据库里读出来的 {@code oss_key} 去 {@link #open} / {@link #delete} ——
 * 那一列今天由上传接口写，明天可能来自数据迁移或人工改库。少了这道检查，
 * 一个值为 {@code ../../application-local.yml} 的 key 就能让下载接口
 * 把数据库密码当"文档"发出去。
 */
@Slf4j
@Component
public class LocalDiskStorage implements StorageService {

    /** 一次拷多大的块。8KB 与 {@code Files.copy} 的内部缓冲同量级，没必要更花哨 */
    private static final int BUFFER_SIZE = 8192;

    private final Path root;
    private final long maxFileSize;

    public LocalDiskStorage(StorageProperties properties) {
        // 构造期校验：配置错了就启动失败，理由见 StorageProperties#validate()
        properties.validate();
        this.root = properties.rootPath();
        this.maxFileSize = properties.getMaxFileSize().toBytes();
        // 打印解析后的**绝对**路径。这不是"日志噪音"，是排查"文件哪去了"的第一条线索 ——
        // 相对路径在 IDE 里和 java -jar 下解析结果不同，而两天的日志会显示同一个相对路径。
        log.info("本地文件存储根目录 = {}（上限 {} MB）",
                root, maxFileSize / 1024 / 1024);
    }

    @Override
    public void save(String key, InputStream content, long size) {
        Path target = resolve(key);
        if (size > maxFileSize) {
            // 业务层的第二道闸门。第一道在 Controller / multipart 配置上，
            // 见 StorageProperties#maxFileSize 的注释。这里用 30002 而不是 50001：
            // 这是"用户的文件太大"，不是"存储坏了"。
            throw new BizException(ResultCode.DOC_TOO_LARGE,
                    "文件超过上限 " + (maxFileSize / 1024 / 1024) + " MB");
        }

        // 临时文件必须与目标**同目录**：跨目录/跨盘时 ATOMIC_MOVE 会退化成"复制 + 删除"，
        // 那就失去了"原子"的意义，也白写了这个临时文件。
        Path temp = target.resolveSibling(target.getFileName() + ".part-" + UUID.randomUUID());

        try {
            Files.createDirectories(target.getParent());
            long written = copyExactly(content, temp, size);
            if (written != size) {
                // 声明 1000 字节、实际给了 800：说明客户端中途断开，或者有人手工构造了请求。
                // **不能当成功处理** —— 那会落一条"文件在、大小对不上"的文档，
                // 而它在列表里看起来完全正常。
                throw new BizException(ResultCode.STORAGE_ERROR,
                        "写入字节数与声明不符（声明 " + size + "，实际 " + written + "）");
            }
            moveIntoPlace(temp, target);
            log.debug("落盘 key={} bytes={}", key, written);
        } catch (IOException e) {
            throw new BizException(ResultCode.STORAGE_ERROR, "写入文件失败：" + e.getMessage());
        } finally {
            // 失败路径也要清临时文件，否则磁盘上会攒一堆 *.part-* 且没有任何入口能看到它们
            deleteQuietly(temp);
        }
    }

    @Override
    public InputStream open(String key) {
        Path path = resolveExisting(key);
        try {
            return Files.newInputStream(path, StandardOpenOption.READ);
        } catch (IOException e) {
            throw new BizException(ResultCode.STORAGE_ERROR, "读取文件失败：" + e.getMessage());
        }
    }

    @Override
    public long size(String key) {
        Path path = resolveExisting(key);
        try {
            return Files.size(path);
        } catch (IOException e) {
            throw new BizException(ResultCode.STORAGE_ERROR, "读取文件大小失败：" + e.getMessage());
        }
    }

    @Override
    public void delete(String key) {
        if (key == null || key.isBlank()) {
            // 库里的 oss_key 允许为空（历史数据 / 上传只完成一半）。没有 key 就没有对象可删，
            // 这不是错误 —— 让调用方能无条件调用本方法，补偿逻辑才写得干净。
            return;
        }
        Path path = resolve(key);
        try {
            if (Files.deleteIfExists(path)) {
                log.debug("删除文件 key={}", key);
            }
        } catch (IOException e) {
            throw new BizException(ResultCode.STORAGE_ERROR, "删除文件失败：" + e.getMessage());
        }
    }

    @Override
    public String fetchableUrl(String key) {
        // 先确认文件在。不检查也能返回一个地址，但那样"投递了一个指向空文件的地址"
        // 会推迟到 Python 那边变成"文件不存在"，而文档状态最终是 FAILED ——
        // 排查的人会去查解析逻辑，真正的原因却在 Java 这边。
        Path path = resolveExisting(key);
        // Path#toUri 产出的就是 kb-ai 认的形态：
        //   Windows  F:/a/b.pdf → file:///F:/a/b.pdf
        //   Linux    /a/b.pdf   → file:///a/b.pdf
        // 它同时会把空格、中文等字符做百分号编码，所以不要自己拼 "file://" + path ——
        // 路径里有空格时拼出来的地址在 urlparse 那里会被截断（kb-ai 侧收到的是半截路径）。
        String url = path.toUri().toString();
        log.debug("投递给下游的文件地址 key={} url={}", key, url);
        return url;
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    /**
     * 把 {@code content} 拷到 {@code temp}，返回实际写入的字节数；<b>超过 {@code size} 立刻中断</b>。
     *
     * <p>为什么不用 {@code Files.copy}：它不知道"应该有多长"，于是"客户端声明 100 字节、
     * 实际发了 10GB"这种请求会先把磁盘写满才被发现。带上限的循环拷贝是这里唯一能挡住它的方式。
     *
     * <p><b>不 close 入参流</b>：调用方可能把它包在 {@code DigestInputStream} 里，
     * 关闭的时机由调用方掌握（要在算完 MD5 之后）。
     */
    private long copyExactly(InputStream content, Path temp, long size) throws IOException {
        long written = 0;
        byte[] buffer = new byte[BUFFER_SIZE];
        try (OutputStream out = Files.newOutputStream(temp,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            int read;
            while ((read = content.read(buffer)) != -1) {
                written += read;
                if (written > size) {
                    throw new BizException(ResultCode.STORAGE_ERROR,
                            "实际内容超过声明的长度（声明 " + size + " 字节）");
                }
                out.write(buffer, 0, read);
            }
        }
        return written;
    }

    /**
     * 把临时文件原子地换到目标位置。
     *
     * <p><b>目标已存在时报错而不是覆盖</b>：key 由 UUID 生成，正常流程下不可能撞。
     * 真撞上了只有一种解释 —— 有人手工构造了 key，或者调用方算错了。
     * 静默覆盖会把"上一个人的文件"换成"这个人的"，而两份元数据都指向同一个 key，
     * 那是一种查不出来的一致性错误。
     *
     * <p>{@code ATOMIC_MOVE} 在某些文件系统（部分网络盘、FAT32）上不支持，
     * 此时退化成普通 move —— 退化后仍然"要么有要么没有"，只是极短窗口内两边都可能不存在。
     * 这个窗口对本项目无害（投递是下一步的事），但要知道它存在。
     */
    private void moveIntoPlace(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            log.debug("文件系统不支持原子改名，退化为普通 move：{}", target);
            Files.move(temp, target);
        }
    }

    /**
     * 把对象键解析成 {@code root} 之下的路径，并挡住越界。
     *
     * <p>三步都不能少：
     * <ol>
     *   <li><b>{@code resolve} 再 {@code normalize}</b> —— 只 normalize 不 resolve 的话，
     *       以 {@code /} 开头的 key 会变成"从根目录开始"，而不是"从存储根开始"。</li>
     *   <li><b>{@code startsWith(root)}</b> —— 这是真正的越界判定。注意比较的两边都必须是
     *       已规范化的绝对路径（{@code root} 在构造函数里就算好了），否则永远比不中。</li>
     *   <li><b>拒绝等于 {@code root} 的结果</b> —— key 是 {@code "."} 或空串时
     *       {@code resolve(...).normalize()} 恰好得到根目录本身，而 {@code startsWith} 对它返回
     *       {@code true}（根目录以自己开头）。不单独排除的话，删除操作会去删整个存储根目录。</li>
     * </ol>
     *
     * <p>失败用 {@code 50001} 而不是 {@code 10001}：key 不是用户传的参数，
     * 出现非法值意味着<b>服务端自己出了 bug</b>（或库里是脏数据）。给它一个
     * "参数不合法"的 400 会把排查方向引到前端，所以这里按基础设施故障处理并打 ERROR。
     */
    private Path resolve(String key) {
        if (key == null || key.isBlank()) {
            log.error("对象键为空 —— 调用方必须传一个非空的 key");
            throw new BizException(ResultCode.STORAGE_ERROR, "对象键为空");
        }
        Path candidate = root.resolve(key).normalize();
        if (candidate.equals(root)) {
            log.error("对象键指向存储根目录本身，拒绝操作 key={}", key);
            throw new BizException(ResultCode.STORAGE_ERROR, "对象键非法");
        }
        if (!candidate.startsWith(root)) {
            log.error("对象键越出存储根目录 root={} key={} resolved={}", root, key, candidate);
            throw new BizException(ResultCode.STORAGE_ERROR, "对象键非法");
        }
        return candidate;
    }

    /**
     * 解析并要求文件存在。
     *
     * <p>{@code 10004} 而不是 {@code 50001}：文件真的没了（被手工删掉、备份恢复漏了、
     * 换机器没带数据目录）是"这个资源不存在"，前端能据此说"文件已丢失"，
     * 而不是"系统繁忙"。
     */
    private Path resolveExisting(String key) {
        Path path = resolve(key);
        if (!Files.isRegularFile(path)) {
            // 日志里带上 key 与解析后的绝对路径：只打其中一个，排查时都得再猜一次
            log.warn("存储中找不到文件 key={} path={}", key, path);
            throw new BizException(ResultCode.NOT_FOUND,
                    "文件不存在（可能未上传成功或已被清理）");
        }
        return path;
    }

    private void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.warn("清理临时文件失败 path={}", path, e);
        }
    }
}
