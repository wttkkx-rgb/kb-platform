package com.itwangkai.kb.common.tx;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@link AfterCommit} 的单元测试。
 *
 * <p><b>为什么要单测这么一个十几行的类</b>：它的价值全在"什么时候跑"上，
而那件事
 * 出错的两种方式都<b>不会报错</b> ——
 * <ul>
 *   <li>注册了但事务回滚时也跑了 → 回滚之后文件没了，比不删更糟；</li>
 *   <li>没有事务时"静默不执行" → 删了库、文件还在，只有看磁盘才发现。</li>
 * </ul>
 *
 * <p>不用 Spring 上下文：{@link TransactionSynchronizationManager} 的同步队列是
 * 线程绑定的静态状态，{@code initSynchronization()} 之后就能手工驱动
 * {@code afterCommit()} / {@code afterCompletion()}，这比为了三行逻辑起一个
 * {@code @SpringBootTest} 便宜得多，也比它更直接（能验"回滚时不跑"）。
 */
class AfterCommitTest {

    @AfterEach
    void clearSync() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("没有活动事务 → 当场执行（不能静默跳过）")
    void runsImmediatelyWithoutTransaction() {
        AtomicBoolean ran = new AtomicBoolean(false);

        AfterCommit.run(() -> ran.set(true));

        assertThat(ran).as("没事务时若不执行，删库就会留下永久孤儿文件且无人知道").isTrue();
    }

    @Test
    @DisplayName("有事务 → 注册时不执行，afterCommit 才执行")
    void runsOnlyAfterCommit() {
        TransactionSynchronizationManager.initSynchronization();
        AtomicBoolean ran = new AtomicBoolean(false);

        AfterCommit.run(() -> ran.set(true));

        assertThat(ran).as("注册阶段就执行的话，回滚也拦不住了").isFalse();

        TransactionSynchronizationManager.getSynchronizations()
                .forEach(TransactionSynchronization::afterCommit);

        assertThat(ran).isTrue();
    }

    @Test
    @DisplayName("★ 回滚时不执行（提交后回调不该被回滚路径触发）")
    void doesNotRunOnRollback() {
        TransactionSynchronizationManager.initSynchronization();
        AtomicBoolean ran = new AtomicBoolean(false);

        AfterCommit.run(() -> ran.set(true));

        TransactionSynchronizationManager.getSynchronizations().forEach(sync ->
                sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

        assertThat(ran).as("事务回滚了还去删文件，等于制造「记录在、文件没了」").isFalse();
    }

    @Test
    @DisplayName("提交后任务自己抛异常 → 吞掉并记日志，不把「已提交」这个结果污染成失败")
    void exceptionAfterCommitIsSwallowed() {
        TransactionSynchronizationManager.initSynchronization();
        AtomicBoolean ran = new AtomicBoolean(false);

        AfterCommit.run(() -> {
            ran.set(true);
            throw new IllegalStateException("存储删文件失败");
        });

        assertThatCode(() -> TransactionSynchronizationManager.getSynchronizations()
                .forEach(TransactionSynchronization::afterCommit))
                .as("事务已提交，这里再抛异常会让前端以为删除失败（然后重试一次得到 10004）")
                .doesNotThrowAnyException();

        assertThat(ran).isTrue();
    }

    @Test
    @DisplayName("注册多个任务：彼此独立，一个抛异常不挡后面的")
    void oneFailureDoesNotBlockTheOthers() {
        TransactionSynchronizationManager.initSynchronization();
        AtomicInteger counter = new AtomicInteger();

        AfterCommit.run(() -> {
            counter.incrementAndGet();
            throw new IllegalStateException("第一个就炸了");
        });
        AfterCommit.run(counter::incrementAndGet);

        TransactionSynchronizationManager.getSynchronizations()
                .forEach(TransactionSynchronization::afterCommit);

        // 注意：本类的语义是"任务内部自己兜住每一项"，所以抛异常的那个任务**整个**放弃了，
        // 但它是独立注册的 —— 第二个任务照常执行（计数到 2）。删库时逐个文件 try/catch
        // 那条路径才是"同一批文件里一个失败不影响其余"的保证，两者互补。
        assertThat(counter).hasValue(2);
    }
}
