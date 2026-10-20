package com.itwangkai.kb.config.properties;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.StringUtils;
import org.springframework.util.unit.DataSize;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;

/**
 * 文件存储的配置，绑定 {@code kb.storage.*}。
 *
 * <p>注册方式见 {@code infra/storage/StorageConfig} 上的
 * {@code @EnableConfigurationProperties}（与 {@code AiProperties} 挂在
 * {@code RestClientConfig} 上同一个套路：由真正使用它的那个配置类负责注册）。
 *
 * <p><b>为什么现在只有"本地磁盘"这一套参数，却要单独建一个配置类</b>：
 * 因为 {@code kb.storage.*} 是<b>部署形态相关</b>的，而它决定的东西比"文件放哪"多得多 ——
 * `fileUrl` 是 {@code file://} 还是预签名 {@code https://}、文件写得进但读不出来时
 * 该查谁、备份要不要包含这个目录。把这些散进 {@code DocServiceImpl} 的常量里，
 * 换实现类的人就得靠读代码才发现"还有个根目录"。
 *
 * <p><b>换 MinIO / OSS 时这里要改什么</b>：{@link #root} 会失效（对象存储没有本地根目录），
 * 届时加 {@code kb.storage.endpoint / bucket / access-key / secret-key}，
 * 并让 {@code LocalDiskStorage} 只在缺 endpoint 时生效。这是刻意的分步 ——
 * 先让"上传 → 解析 → 检索"整条链路在没有任何外部依赖的情况下能验通，
 * 而不是一开始就卡在"先把 MinIO 装起来"。
 */
@Data
@ConfigurationProperties(prefix = "kb.storage")
public class StorageProperties {

    /**
     * 本地文件根目录。相对路径按<b>进程工作目录</b>解析，启动时会打一条 INFO 报告解析后的绝对路径。
     *
     * <p><b>为什么要打印绝对路径</b>：相对路径的解析结果取决于"从哪个目录启动的 jar"，
     * 而这两者经常不一致 —— IDE 里跑是模块目录（{@code kb-java}），
     * {@code java -jar} 从哪儿起就是哪儿。不打印的话，症状是
     * "昨晚上传的文件今天找不到了"，而两天的日志里都是同一个相对路径、看不出差别。
     *
     * <p>默认值刻意是相对路径（{@code ./.data/storage}）而不是某个机器的绝对路径：
     * 写死 {@code F:/...} 会让换一台机器就启动失败，而"启动失败的原因是一个默认配置指向了别人的盘"
     * 属于纯浪费时间的问题。
     */
    private String root = "./.data/storage";

    /**
     * 单个文件的上限。
     *
     * <p><b>它必须与 {@code spring.servlet.multipart.max-file-size} 一致，但两者管的事不同</b>：
     * 那个是 Servlet 容器层面的闸门，超了会在进 Controller 之前就抛
     * {@code MaxUploadSizeExceededException}（由 {@code GlobalExceptionHandler} 映射成 30002）；
     * 这个是<b>业务层</b>的闸门，即使有人绕过容器配置（或将来换成对象存储直传、
     * 不再经过 multipart），这一层仍然拦得住。只留一层的话，改一处配置就会静默放开。
     *
     * <p>为什么默认 50MB 而不是更大：解析是<b>全量进内存再切片</b>的（kb-ai 侧
     * {@code max_document_chars} 也设了上限），一个几百 MB 的 PDF 会在 Python 那边
     * 撑到 OOM，而在 Java 这边只是"传得慢一点"，看起来像成功了。先用 50MB 把
     * "能传"和"能解析"的上限对齐，等真需要大文件再一起调。
     */
    private DataSize maxFileSize = DataSize.ofMegabytes(50);

    /**
     * 分片上传的临时区根目录（§3.5.2~§3.5.4）。
     *
     * <p><b>为什么不和 {@link #root} 共用</b>：两个目录的语义完全不同 ——
     * {@code root} 下放的是<b>业务对象</b>（会进 {@code kb_doc.oss_key}、会被下载、会被投递给
     * kb-ai），而这里是**半成品**（合并完就该消失）。混在一起的后果很具体：
     * 一个"清理孤儿对象"的任务、或者一次对 {@code oss_key} 的扫描，
     * 会把这些临时分片当成业务文件处理；反过来，分片也不该被 {@code fetchableUrl} 拿到。
     *
     * <p><b>它必须是本机可写的正式目录，不能是 {@code java.io.tmpdir}</b>：
     * 系统临时目录会被一些"磁盘清理"工具和重启策略直接清空，而分片上传的价值恰恰在
     * "断了可以续"。放在自己的数据目录下，重启之后 {@code uploadedParts} 才是真的。
     */
    private String stagingRoot = "./.data/uploads";

    /**
     * 一个上传会话多久没动静就作废。默认 24 小时。
     *
     * <p>为什么是"从最后一次写入算"，而不是"从 init 算"：一个 40MB 的文件在慢网络上
     * 传两个小时是正常的事，按 init 计时会把正在传的会话删掉 —— 而且是在用户不知情的
     * 情况下删，下一次 {@code PUT chunk} 得到"会话不存在"，看起来像后端把东西弄丢了。
     *
     * <p>这个值同时也是"没人调 complete 的孤儿分片"的清理期限。
     */
    private Duration uploadExpire = Duration.ofHours(24);


    /**
     * 校验配置。由 {@code LocalDiskStorage} 在构造函数里调用 —— 失败即启动失败。
     *
     * <p>与 {@code AiProperties#validate()} 同一个理由：配置错了要么立刻说，
     * 要么等到第一个用户点上传才以 {@code 50001 对象存储异常} 的形式炸出来，
     * 而那时排查方向会先怀疑磁盘满了。
     *
     * <p>{@code maxFileSize} 为 0 或负数时<b>必须拒绝</b>而不能当成"不限制"：
     * 把上限写成 0 是很自然的手误，而"0 表示无限制"这种约定会让一次手误变成
     * 一个没人注意到的大小闸门失效。
     */
    public void validate() {
        if (!StringUtils.hasText(root)) {
            throw new IllegalStateException(
                    "缺少配置 kb.storage.root —— 本地上传的文件要有一个落地目录。"
                            + "开发环境在 application-dev.yml 里有默认值，"
                            + "可用环境变量 KB__STORAGE__ROOT 覆盖。");
        }
        if (maxFileSize == null || maxFileSize.toBytes() < 1) {
            throw new IllegalStateException(
                    "配置 kb.storage.max-file-size 必须是正数（如 50MB），当前 = " + maxFileSize);
        }
        if (!StringUtils.hasText(stagingRoot)) {
            throw new IllegalStateException(
                    "缺少配置 kb.storage.staging-root —— 分片上传的临时区要有一个落地目录。");
        }
        if (stagingRootPath().equals(rootPath())) {
            // 两个目录相同是个很容易犯的错（都写 "./.data"），而它不会立刻出错：
            // 分片会和业务对象混在一起，直到某天清理临时区时把真文档一起删了。
            throw new IllegalStateException(
                    "kb.storage.staging-root 不能与 kb.storage.root 相同（当前都是 "
                            + rootPath() + "）—— 临时分片与业务对象必须分开。");
        }
        if (uploadExpire == null || uploadExpire.isNegative() || uploadExpire.isZero()) {
            throw new IllegalStateException(
                    "配置 kb.storage.upload-expire 必须是正的时长（如 24h），当前 = " + uploadExpire);
        }
    }

    /**
     * 把 {@link #stagingRoot} 解析成绝对、规范化之后的路径。理由同 {@link #rootPath()}。
     */
    public Path stagingRootPath() {
        return Paths.get(stagingRoot).toAbsolutePath().normalize();
    }

    /**
     * 把 {@link #root} 解析成绝对、规范化之后的正规路径。
     *
     * <p>用 {@code toAbsolutePath().normalize()} 而不是只做字符串拼接：
     * 根目录本身可能是 {@code ./a/../.data/storage} 这种写法，
     * 不规范化的话下面对 key 的"越界判定"（{@code startsWith}）会拿一个带 {@code ..}
     * 的前缀去比，得到永远为 {@code false} 的结果，于是<b>全部上传都被判成路径穿越</b>。
     */
    public Path rootPath() {
        return Paths.get(root).toAbsolutePath().normalize();
    }
}
