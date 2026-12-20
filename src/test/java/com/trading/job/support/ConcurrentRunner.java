package com.trading.job.support;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【職責】讓 N 條執行緒「同一瞬間」執行同一件事，收集每條的結果（模擬多個排程節點同時跑 JOB-C）。
 * <p>【技巧】{@code ready}／{@code start} 兩個 {@link CountDownLatch} 當起跑槍：先等全部就位，再一起放行；
 * 就位 10 秒、每條 30 秒的上限避免死鎖時卡住整個 check。
 * <p>【概念】單執行緒測試永遠看不到「先撈再處理」的重複撿取；只有真 DB＋真併發才會現形。
 */
public final class ConcurrentRunner {

    private ConcurrentRunner() {
    }

    /**
     * 【職責】併發執行 {@code task(i)}（i＝0..threads-1），依序回傳結果。
     * <p>【技巧】任務若可能丟例外，請在 task 內轉成結果字串（例如 {@code "EX:ClassName"}），
     * 斷言才看得到「幾條炸掉、炸什麼」。
     */
    public static <T> List<T> run(int threads, IntFunction<Callable<T>> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                Callable<T> body = task.apply(i);
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return body.call();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
