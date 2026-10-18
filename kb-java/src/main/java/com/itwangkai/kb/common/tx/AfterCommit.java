package com.itwangkai.kb.common.tx;

import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 把<b>不可回滚的副作用</b>推迟到事务提交之后执行。
 *
 * <p><b>为什么需要它</b>：删文档 / 删库这两条路上都有"删存储里的文件"这一步，
 * 而它们都跑在 {@code @Transactional} 里。文件删除不会跟着事务回滚 ——
 * 一旦"文件删完、事务提交失败"，数据库会回到"文档还在"，磁盘上却没有字节了：
 * 下载立刻 {@code 10004}，重建索引也救不回来（源文件已经没了）。
 * 这是查不出来的一致性错误，比"事务成功但文件没删掉"难处理得多。
 *
 * <p>反过来的失败（提交成功、删文件失败）只留下孤儿文件，而 {@code kb_doc} 里那条
 * {@code deleted = 1} 的行还留着 {@code oss_key} —— 补偿任务能照着它清。
 * <b>两种失败里选可以补救的那一种</b>，这就是本类存在的全部理由。
 *
 * <p><b>没有活动事务时怎么办：立刻执行，而不是什么都不做。</b>
 * "静默不执行"正是本类要防的那类问题 —— 删了库、文件还在，不报错、不看磁盘发现不了。
 * 所以 {@link #run(Runnable)} 会先看 {@link TransactionSynchronizationManager#isSynchronizationActive()}，
 * 没有同步就当场跑（例如单元测试里没开事务，或者事务已被 {@code REQUIRES_NEW} 挂起）。
 *
 * <p><b>它的边界</b>：只保证"在提交之后、且只跑一次"。不保证顺序、不保证重试、
 * 也不管分布式事务。任务内部仍然要自己逐项兜住异常（本类会把异常吞掉并记 ERROR ——
 * 那时事务已经提交，再往外抛会把"删除成功"这个结果也污染掉）。
 */
@Slf4j
public final class AfterCommit {

    private AfterCommit() {
    }

    /**
     * 注册一个"提交后执行"的任务。
     *
     * @param task 要做的事；<b>必须自己兜住每一项的失败</b>（这里只能记日志，没法重试）
     */
    public static void run(Runnable task) {
        if (task == null) {
            return;
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            // 没有事务：当场执行。注意这里**让异常往外抛**（与提交后的分支不同）——
            // 没有事务就没有"已经提交"的事实需要保护，调用方有权知道副作用失败了。
            task.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    // 事务已提交，异常不能再往回扔：那会让调用方以为删除失败，
                    // 而数据库里其实已经删了 —— 最糟的是前端会提示"重试"，
                    // 用户重试一次就得到 10004，彻底对不上。
                    log.error("事务已提交，但提交后的副作用执行失败 —— "
                            + "数据库状态是对的，副作用需要人工或补偿任务补做", e);
                }
            }
        });
    }
}
