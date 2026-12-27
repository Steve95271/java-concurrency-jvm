package lab.c360;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

public class ThreadCountMain {
    private static final int[] THREAD_COUNTS = {1, 2, 4, 10, 50, 100};
    private static final int CPU_TASKS = 40;
    private static final long CPU_LOOPS = 20_000_000L;

    public static void main(String[] args) throws Exception {
        DownstreamClient client = new HttpDownstreamClient("http://localhost:9090");

        Callable<Object> ioTask = () -> client.get("subscriptions", "C1001");
        Callable<Object> cpuTask = () -> burnCpu(CPU_LOOPS);

        // 预热 - 结果不记录
        runTasks(10, 20, ioTask);
        runTasks(4, CPU_TASKS, cpuTask);

        System.out.println("CPU 核心数: " + Runtime.getRuntime().availableProcessors());
        System.out.println("线程数 | I/O 每秒完成数 | CPU 任务总耗时");

        for (int threads : THREAD_COUNTS) {
            int ioTasks = threads < 10 ? 40 : 200;

            long ioMs = runTasks(threads, ioTasks, ioTask);
            long cpuMs = runTasks(threads, CPU_TASKS, cpuTask);

            double ioPerSecond = ioTasks * 1000.0 / ioMs;
            System.out.printf("%6d | %10.0f 次/秒 | %8d ms%n", threads, ioPerSecond, cpuMs);
        }
    }

    private static long runTasks(int threads, int taskCount, Callable<Object> task) throws InterruptedException, ExecutionException {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            long start = System.nanoTime();

            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < taskCount; i++) {
                futures.add(pool.submit(task));
            }
            for (Future<Object> future : futures) {
                future.get();
            }

            return (System.nanoTime() - start) / 1_000_000;
        } finally {
            pool.shutdown();
        }
    }

    private static long burnCpu(long loops) {
        long x = 1;
        for (long i = 0; i < loops; i++) {
            x = x * 31 + i;
        }

        return  x;
    }
}
