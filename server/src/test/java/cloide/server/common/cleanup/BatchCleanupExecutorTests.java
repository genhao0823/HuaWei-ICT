package cloide.server.common.cleanup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/** 验证共享清理执行器的截断判定与 CleanupResult 兼容构造器。 */
@ExtendWith(MockitoExtension.class)
class BatchCleanupExecutorTests {

    private static final LocalDateTime CUTOFF = LocalDateTime.of(2026, 12, 21, 1, 15);

    @Mock
    private TransactionTemplate transactionTemplate;

    @Mock
    private BatchCleanupExecutor.BatchDeleteOperation operation;

    /** 达到批次上限且最后一批删满时，保守标记可能仍有剩余过期数据。 */
    @Test
    void fullFinalBatchAtMaximumShouldMarkResultTruncated() {
        when(operation.deleteBatch(CUTOFF, 2)).thenReturn(2);

        CleanupResult result = newExecutor().run("metrics", CUTOFF, operation, 2, 2).orElseThrow();

        assertEquals(2, result.batchCount());
        assertEquals(4, result.deletedRows());
        assertTrue(result.truncated());
        verify(operation, times(2)).deleteBatch(CUTOFF, 2);
    }

    /** 达到批次上限但最后一批未删满，表示本轮已经删空，不应误报截断。 */
    @Test
    void partialFinalBatchAtMaximumShouldNotMarkResultTruncated() {
        when(operation.deleteBatch(CUTOFF, 2)).thenReturn(2, 1);

        CleanupResult result = newExecutor().run("metrics", CUTOFF, operation, 2, 2).orElseThrow();

        assertEquals(2, result.batchCount());
        assertEquals(3, result.deletedRows());
        assertFalse(result.truncated());
        verify(operation, times(2)).deleteBatch(CUTOFF, 2);
    }

    /** 上限前出现空批，即使前一批删满也确认本轮已删空。 */
    @Test
    void emptyBatchBeforeMaximumShouldNotMarkResultTruncated() {
        when(operation.deleteBatch(CUTOFF, 2)).thenReturn(2, 0);

        CleanupResult result = newExecutor().run("ingestion", CUTOFF, operation, 2, 3).orElseThrow();

        assertEquals(1, result.batchCount());
        assertEquals(2, result.deletedRows());
        assertFalse(result.truncated());
        verify(operation, times(2)).deleteBatch(CUTOFF, 2);
    }

    /** 没有删除任何行时不属于截断。 */
    @Test
    void emptyCleanupShouldNotMarkResultTruncated() {
        when(operation.deleteBatch(CUTOFF, 2)).thenReturn(0);

        CleanupResult result = newExecutor().run("metrics", CUTOFF, operation, 2, 1).orElseThrow();

        assertEquals(0, result.batchCount());
        assertEquals(0, result.deletedRows());
        assertFalse(result.truncated());
    }

    /** 既有四参构造器与访问器保持可用，未提供截断信息时默认 false。 */
    @Test
    void fourArgumentCleanupResultConstructorShouldRemainCompatible() {
        CleanupResult result = new CleanupResult(CUTOFF, 1, 2, 3L);

        assertEquals(CUTOFF, result.cutoffTime());
        assertEquals(1, result.batchCount());
        assertEquals(2, result.deletedRows());
        assertEquals(3L, result.durationMs());
        assertFalse(result.truncated());
    }

    /** 让事务模板同步执行回调，集中验证执行器而不依赖真实数据库。 */
    private BatchCleanupExecutor newExecutor() {
        doAnswer(invocation -> {
            TransactionCallback<Integer> callback = invocation.getArgument(0);
            return callback.doInTransaction(null);
        }).when(transactionTemplate).execute(any());
        return new BatchCleanupExecutor(transactionTemplate);
    }
}
