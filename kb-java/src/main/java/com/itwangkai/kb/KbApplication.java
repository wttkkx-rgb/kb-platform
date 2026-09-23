package com.itwangkai.kb;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.Arrays;

/**
 * 企业智能知识库Agent平台 —— Java 业务服务启动类。
 *
 * <p>本服务只负责业务与权限：用户、部门、知识库、文档元数据、授权关系。
 * 切片、向量化、检索、生成全部由 Python 侧（kb-ai）承担，Java 侧不持有 Embedding 模型。
 */
@SpringBootApplication
public class KbApplication {

    private static final String FALLBACK_PORT = "8081";

    public static void main(String[] args) {
        workaroundHostInjectedServerPort(args);
        SpringApplication.run(KbApplication.class, args);
    }

    /**
     * 兜底「被外部会话注入的 SERVER__PORT」。
     *
     * <p><b>实测结论（2026-09-23 已用环境变量快照核实）</b>：
     * {@code SERVER__PORT} / {@code SERVER__HOST} <b>并不在你的用户级或系统级环境变量里</b>
     * （HKCU\Environment 与 HKLM 两个作用域都是空的），你用自己的 IDEA 或 cmd 启动不会被影响。
     * 它只出现在 <b>WorkBuddy 的沙箱会话进程</b>里，由
     * {@code explorer.exe → WorkBuddy.exe → sandbox-cli.exe → powershell.exe}
     * 这条链路注入，且每次会话的端口值都不同（见过 5114、9394）。
     * 也就是说这是沙箱会话的临时产物，不是本机污染。
     *
     * <p><b>为什么还要留着这段代码</b>：Spring 的宽松绑定会把双下划线当作 {@code .}，
     * {@code SERVER__PORT} 因此等价于 {@code server.port}；而
     * {@code OS 环境变量 > application.yml}，所以只要在沙箱会话里跑，
     * 配置文件的 8081 就会被盖掉，若该端口恰好被占用，Tomcat 绑定失败、进程直接退出。
     * 让人工排查时误以为"代码有问题"。留着它可以让「在沙箱里验证」和「在 IDEA 里开发」
     * 两种场景端口一致。
     *
     * <p><b>优先级依据</b>：Spring 属性优先级为
     * {@code 命令行参数 > Java 系统属性(-D) > OS 环境变量 > application.yml}。
     * 用系统属性兜底即可压过环境变量，且不必去改外部环境。
     *
     * <p><b>不会覆盖你的显式指定</b>：若已用 {@code --server.port=9000}
     * 或 {@code -Dserver.port=9000}，这里直接跳过。
     * 换了没有该注入的环境，这段可以整块删除，不影响任何功能。
     */
    private static void workaroundHostInjectedServerPort(String[] args) {
        boolean portSpecified = System.getProperty("server.port") != null
                || Arrays.stream(args).anyMatch(a -> a.startsWith("--server.port="));
        if (!portSpecified && System.getenv("SERVER__PORT") != null) {
            System.setProperty("server.port", FALLBACK_PORT);
        }
    }
}
