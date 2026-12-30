# Java 并发与 JVM 实战：客户 360 聚合服务

这份文档带你从零写一个并发服务，再亲手把它弄坏并排查。Codex 给出代码并解释为什么这样写，你手敲、运行、观察结果。

**你的起点**：会启动线程，用 `ReentrantLock` 写过简单阻塞队列，写过三四次线程池。I/O 任务和 `CompletableFuture` 不熟。文档按这个起点设计，所以阶段 1 和阶段 5 讲得最细。

**完成后你能做到**

- 说清什么是 I/O 任务，为什么它需要更多线程，线程数怎么估算
- 独立写出线程池、本地缓存、限流器，并解释每个锁和每个 `while`
- 用 `CompletableFuture` 编排有依赖、有超时、有降级的调用
- 用 `jcmd`、`jstack`、`jstat`、MAT 定位死锁、CPU 飙高、内存泄漏、频繁 GC 和线程池卡死

---

## 目录

1. [项目背景](#1-项目背景)
2. [路线与时间](#2-路线与时间)
3. [怎么和 Codex 配合](#3-怎么和-codex-配合)
4. [阶段 0：搭好环境](#阶段-0搭好环境1-小时)
5. [阶段 1：串行版本，弄懂 I/O 任务](#阶段-1串行版本弄懂-io-任务4-小时)
6. [阶段 2：线程安全的指标统计](#阶段-2线程安全的指标统计5-小时)
7. [阶段 3：手写线程池](#阶段-3手写线程池8-小时)
8. [阶段 4：用 Future 做并行聚合](#阶段-4用-future-做并行聚合4-小时)
9. [阶段 5：CompletableFuture](#阶段-5completablefuture10-小时)
10. [阶段 6：本地缓存](#阶段-6本地缓存6-小时)
11. [阶段 7：限流与隔离](#阶段-7限流与隔离4-小时)
12. [阶段 8：批量导出与背压](#阶段-8批量导出与背压6-小时)
13. [阶段 9：虚拟线程与压测](#阶段-9虚拟线程与压测3-小时)
14. [阶段 10：JVM 故障演练](#阶段-10jvm-故障演练9-小时)
15. [阶段 11：收尾与面试复盘](#阶段-11收尾与面试复盘3-小时)
16. [附录 A：脚手架代码](#附录-a脚手架代码)
17. [附录 B：验收测试](#附录-b验收测试)
18. [附录 C：记录模板与命令速查](#附录-c记录模板与命令速查)

---

## 1. 项目背景

### 业务场景

客户经理打开一个客户页面，页面要展示 5 类数据，分别来自 5 个下游服务：

| 下游 | 内容 | 延迟 | 是否核心 | 依赖 |
|---|---|---|---|---|
| `profile` | 客户档案，返回客户经理编号 | 80ms | **核心**，失败则整个请求失败 | 无 |
| `manager` | 客户经理信息 | 60ms | 非核心，可降级 | 需要 `profile` 返回的编号 |
| `interactions` | 互动记录 | 200ms | 非核心，可降级 | 无 |
| `subscriptions` | 订阅信息 | 120ms | 非核心，可降级 | 无 |
| `reports` | 推荐报告 | 300ms | 非核心，可降级 | 无 |

逐个调用要 80 + 60 + 200 + 120 + 300 = **760ms**。合理并行后只取决于最慢的一条路径，约 **300ms**。

另外，每天夜里还要批量导出上万个客户的聚合结果。

这类"聚合多个慢服务"的需求在真实后端里很常见，它会自然地逼你用到线程池、超时、降级、缓存、限流和背压。

### 最终结构

```text
                 ┌────────────── Customer360 ──────────────┐
在线请求 ──────▶ │ 本地缓存 ─▶ 聚合器 ─▶ 限流 / 隔离 ─▶ 客户端 │ ──▶ 5 个下游（模拟器）
批量导出 ──────▶ │ 有界队列 ─▶ 多个 worker ─▶ 单线程写文件     │
                 │ 指标统计贯穿全程                           │
                 └──────────────────────────────────────────┘
```

### 两个约定

- **核心代码不用 Spring**。你已经熟悉 Spring，这里去掉框架，才能看清线程到底在做什么。
- **先自己写，再换成 JDK 的实现**。自己写是为了理解原理，生产环境仍然应该用 JDK 或成熟的库。

---

## 2. 路线与时间

| 阶段 | 内容 | 预计 | 核心路线 |
|---|---|---|---|
| 0 | 环境 | 1h | ✅ |
| 1 | 串行版本、I/O 任务 | 4h | ✅ |
| 2 | 线程安全、内存模型 | 5h | ✅ |
| 3 | 手写线程池 | 8h | ✅ |
| 4 | Future 并行聚合 | 4h | ✅ |
| 5 | CompletableFuture | 10h | ✅ |
| 6 | 本地缓存 | 6h | |
| 7 | 限流与隔离 | 4h | |
| 8 | 批量导出、背压 | 6h | |
| 9 | 虚拟线程、压测 | 3h | |
| 10 | JVM 故障演练 | 9h | ✅ |
| 11 | 收尾复盘 | 3h | |

- **完整路线**：约 63 小时，每周 10～12 小时的话，大约 6 周。
- **核心路线**：约 41 小时，大约 4 周。赶着投简历就先走这条，之后再补 6～9。

每个阶段的结构一样：先读"要懂的概念"，再按"步骤"写代码，跑"实验"记录数据，最后过"验收"和"自测题"。

**没通过验收就不要进下一阶段**，后面的代码会用到前面的。

---

## 3. 怎么和 Codex 配合

在项目根目录启动 Codex。[AGENTS.md](../AGENTS.md) 里写了教学约定。开始时说“继续学习”，Codex 会先读[学习进度](progress.md)，从“当前位置”接着讲。

Codex 先讲解 API 和思路，再分段给出代码。你手敲、运行，把结果发给 Codex 一起分析。结束时说“保存进度”，Codex 会更新学习进度，并把新问答追加到[问答记录](Q&A.md)。

---

## 阶段 0：搭好环境（1 小时）

### 步骤

1. 安装 **JDK 21**、Maven，建议用 IntelliJ IDEA。
2. 建立目录：

   ```text
   customer360/
   ├── AGENTS.md
   ├── pom.xml                              ← 附录 A.1
   ├── docs/guide.md                        ← 本文档
   ├── docs/notes/                          ← 你的实验记录
   ├── simulator/DownstreamSimulator.java   ← 附录 A.2
   └── src/
       ├── main/java/lab/c360/              ← 附录 A.3 的 4 个文件，以及你写的代码
       └── test/java/lab/c360/              ← 附录 B 的测试，按阶段逐个加入
   ```

3. 执行 `git init`，每个阶段至少提交一次。
4. 启动模拟器，让它一直在单独的终端里运行：

   ```bash
   java simulator/DownstreamSimulator.java
   ```

5. 用浏览器或 curl 试一下：

   ```bash
   curl http://localhost:9090/profile/C1001
   curl http://localhost:9090/_admin/stats
   # 让 reports 变慢、有一半概率失败、最多同时处理 20 个请求
   curl "http://localhost:9090/_admin/config?name=reports&delay=2000&errorRate=0.5&max=20"
   ```

   `stats` 里的 `peakConcurrent` 是下游见过的最大并发数，后面经常用到。改过配置后，重启模拟器即可恢复默认值。

### 验收

- [ ] `curl` 能返回类似 `M31` 的客户经理编号
- [ ] `mvn test` 能编译通过（此时还没有测试）

> **注意**：测试要按阶段加入。如果一次把所有测试放进去，还没写的类会导致整个测试模块编译失败。

---

## 阶段 1：串行版本，弄懂 I/O 任务（4 小时）

### 要懂的概念

**一个任务的时间花在两种地方：用 CPU 计算，或者等待。**

- **CPU 密集型**：加密、压缩、排序大数组。线程一直占着 CPU。
- **I/O 密集型**：查数据库、调 HTTP 接口、读文件。线程发出请求后，绝大部分时间在等对方回复，CPU 是空闲的。

调用 `reports` 要 300ms，真正用 CPU 的可能不到 1ms，剩下都在等。

打个比方：一个服务员点完单后站在厨房门口等菜，这段时间他什么也没干，但也不能服务别的桌。这就是**阻塞 I/O**：线程被占住了，CPU 却闲着。

由此得到两个结论：

1. 对 I/O 任务，多开线程有用，因为别的线程可以利用闲着的 CPU。
2. 对 CPU 任务，线程数超过核数后没有好处，因为没有闲着的 CPU 可用。

> 你简历里的 WebFlux 上传服务就和这个有关：阻塞 I/O 浪费的主要是**线程**，不是 CPU。

**估算线程数的两个公式**

- 经验公式：`线程数 ≈ CPU 核数 × (1 + 等待时间 / 计算时间)`
- 利特尔法则：`同时在处理的数量 = 每秒请求数 × 每个请求的耗时`

第二个更好用。例如每秒调用 100 次、每次 120ms，那么平均有 100 × 0.12 = 12 个调用同时在进行，阻塞式调用就至少需要 12 个线程。

公式只给起点，最终要靠压测确定。

### 步骤

1. **写 `HttpDownstreamClient implements DownstreamClient`**
   - 用 JDK 自带的 `java.net.http.HttpClient`，调用同步的 `send` 方法
   - `HttpClient` 整个应用只创建一个，重复使用
   - 指定 HTTP/1.1，设置连接超时和请求超时
   - 状态码不是 200 或发生 `IOException` 时，抛 `DownstreamException`
   - `InterruptedException` 直接往外抛，不要吞掉

2. **写 `SerialAggregator implements CustomerAggregator`**：依次调用 5 个下游。

3. **写一个 `main` 方法**，调用一次，打印每一步和总耗时。计时用 `System.nanoTime()`，不要用 `currentTimeMillis()`，后者会受系统校时影响。

### 实验

**实验 1.1：看见"等待"**

写一个小程序启动 3 个线程，给它们起不同的名字：

- A：调用 `HttpDownstreamClient` 请求 `reports`
- B：用原始 `Socket` 向模拟器发请求，然后阻塞在 `InputStream.read()`
- C：死循环做加法

150ms 后打印每个线程的 `getState()`。**先写下你的预测，再运行。**

<details>
<summary>运行后再看：参考结果与解释</summary>

- A 是 `WAITING`：`HttpClient.send` 内部在等另一个线程完成网络读取
- B 是 `RUNNABLE`：线程其实卡在操作系统的读调用里，但 JVM 看不到，仍然算 `RUNNABLE`
- C 是 `RUNNABLE`：真的在用 CPU

所以 **`RUNNABLE` 不等于正在使用 CPU**。排查 CPU 飙高时，不能只看线程状态。这是一个常见面试点。

</details>

**实验 1.2：线程数对两类任务的影响**

用 `Executors.newFixedThreadPool(n)`，n 取 1、2、4、10、50、100：

- I/O 任务：提交 200 个 `subscriptions` 调用（n 很小时可以少提交一些），计算每秒完成数
- CPU 任务：提交 40 个纯计算任务，记录总耗时

我在一台 2 核机器上的结果，供你对比趋势，绝对值会不同：

| 线程数 | I/O 每秒完成数 | 40 个 CPU 任务总耗时 |
|---|---|---|
| 1 | 8 | 833ms |
| 2 | 16 | 427ms |
| 4 | 31 | 443ms |
| 10 | 78 | 424ms |
| 50 | 345 | 445ms |
| 100 | 580 | 419ms |

### 验收

- [ ] 串行聚合总耗时约 760～800ms
- [ ] 实验 1.2 的表格已记录，并能用一句话解释两列为什么不同
- [ ] 能用利特尔法则验证表中任意一行，例如 10 个线程、每次 120ms，理论上每秒 83 次

### 自测题

1. 一个接口耗时 200ms，其中 190ms 在查数据库。4 核机器上线程池大概开多大？这个数字还受什么限制？
2. 线程开到 5000 会有什么问题？
3. `InterruptedException` 为什么不能直接吞掉？如果方法签名不允许抛出它，该怎么处理？

---

## 阶段 2：线程安全的指标统计（5 小时）

### 要懂的概念

并发问题有三个来源：

| 问题 | 含义 | 例子 |
|---|---|---|
| **原子性** | 一个操作被拆成几步，中间被别人插入 | `count++` 是读、加、写三步 |
| **可见性** | 一个线程改了值，另一个线程看不到 | 停止标志改成 `true`，循环却不停 |
| **有序性** | 编译器和 CPU 会调整执行顺序 | 双重检查单例拿到未初始化完的对象 |

**Java 内存模型（JMM）** 用 happens-before 规则规定什么情况下一定能看到别人的修改。先记住最常用的 4 条：

1. 解锁先于后续对**同一把锁**的加锁
2. 写 `volatile` 先于后续对**同一变量**的读
3. `Thread.start()` 之前的操作，对新线程可见
4. 线程里的所有操作，对 `join()` 返回后的线程可见

**工具怎么选**

| 工具 | 解决什么 | 适合 |
|---|---|---|
| `volatile` | 可见性、有序性，**不保证 `count++` 的原子性** | 停止标志、配置开关 |
| `synchronized` / `ReentrantLock` | 三个都解决 | 多个变量要一起改 |
| `AtomicLong` | 单变量原子操作，基于 CAS | 序号、需要拿到更新后的值 |
| `LongAdder` | 高并发累加，把计数分散到多个格子 | 只累加、偶尔读取的统计 |

**CAS**（比较并交换）：只有当前值还是我读到的旧值时才更新，否则重试。它不会让线程睡眠，但竞争激烈时会反复重试。

### 步骤

实现 `RequestMetrics`：

```java
public class RequestMetrics {
    public record Snapshot(long count, long failures, long totalMillis, long maxMillis) {}
    public void record(String downstream, long millis, boolean success) { /* 你来写 */ }
    public Snapshot snapshot(String downstream) { /* 你来写 */ }
}
```

按顺序写 3 个版本，每一版都跑测试：

1. **故意写错**：`HashMap` 加普通 `long`，直接 `++`。运行 B.1 的测试，看数字丢了多少。
2. **加锁版**：用 `synchronized` 或 `ReentrantLock`。
3. **高并发版**：`ConcurrentHashMap` 加 `LongAdder`，最大值用 `LongAccumulator`。

最后把指标统计接入 `HttpDownstreamClient`，或者更好：写一个 `MeteredClient`，包装任意 `DownstreamClient`。

### 提示

- "如果没有就创建"要用 `computeIfAbsent` 一步完成。先 `get` 再 `put`，中间会被别的线程插入，这叫**先检查后执行**问题。

### 实验

**实验 2.1**：线程 A 循环 `while (!stop) {}`，主线程 1 秒后把 `stop` 设为 `true`。分别试普通变量和 `volatile`，看 A 会不会停。再在循环里加一行 `System.out.println()`，看结果怎么变，想想为什么不能靠这种"碰巧能停"。

**实验 2.2**：16 个线程各累加 1000 万次，对比 `synchronized`、`AtomicLong`、`LongAdder` 的耗时。

### 验收

- [ ] 版本 1 会失败，并且你能画出两个线程丢失一次更新的执行顺序
- [ ] 版本 2、3 通过 `RequestMetricsTest`
- [ ] 实验 2.2 数据已记录

### 自测题

1. `volatile long count` 加上 `count++`，为什么仍然不安全？
2. 版本 3 的 `snapshot` 读取 4 个值时，别的线程还在写。读到的 4 个值是同一时刻的吗？对监控来说能接受吗？
3. `ConcurrentHashMap` 每个方法都线程安全，为什么 `if (!map.containsKey(k)) map.put(k, v)` 不安全？
4. `synchronized` 和 `ReentrantLock` 的区别？后者多了什么能力？

---

## 阶段 3：手写线程池（8 小时）

你写过线程池，这次的要求更完整：能扩容、能缩容、能拒绝、能优雅关闭。

### 要懂的概念

**线程池提交任务的顺序**，和很多人的直觉不同：

```text
线程数 < 核心数？ ── 是 ─▶ 新建核心线程执行
        │否
队列能放下？ ────── 是 ─▶ 放进队列等待
        │否
线程数 < 最大数？ ── 是 ─▶ 新建临时线程执行
        │否
        ▼
      拒绝
```

关键点：**先排队，队列满了才扩容**。所以队列如果是无界的，最大线程数永远不会生效。

**`Condition` 三条规则**

1. `await()` 必须放在 `while` 里，不能用 `if`。被唤醒时条件可能又不满足了，也可能是虚假唤醒。
2. `await()` 期间会释放锁，返回前会重新拿到锁。
3. 用两个 `Condition`（不空、不满）时，要唤醒正确的那一个。

### 步骤

**第一步：升级你的阻塞队列**（下面只列出方法签名，方法体由你来写，后面各阶段也一样）

```java
public class BoundedBlockingQueue<E> {
    public BoundedBlockingQueue(int capacity)
    public void put(E e) throws InterruptedException                       // 满了就等
    public E take() throws InterruptedException                            // 空了就等
    public boolean offer(E e)                                              // 满了立即返回 false
    public E poll(long timeout, TimeUnit unit) throws InterruptedException // 最多等这么久，超时返回 null
    public int size()
}
```

- 带超时的等待用 `awaitNanos`，它会返回剩余时间，要在循环里继续用这个剩余值。
- 通过 `BoundedBlockingQueueTest` 后，**故意把 `while` 改成 `if` 再跑一次**，看它怎么失败。

**第二步：实现线程池**

```java
public class MiniThreadPool implements Executor {
    public MiniThreadPool(int core, int max, long keepAliveMillis, int queueCapacity)
    public void execute(Runnable task)       // 无法接收时抛 RejectedExecutionException
    public void shutdown()                   // 不再接收新任务，已排队的继续做完
    public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException
    public int poolSize()
}
```

建议按这个顺序做，每一步都能运行：

1. 固定线程数，工作线程循环执行 `take()` 并运行任务
2. 任务抛异常时线程不死
3. 按上面的流程图加入扩容和拒绝
4. 临时线程空闲超过 `keepAlive` 后退出
5. `shutdown` 和 `awaitTermination`

**第三步：对照 JDK**

读 `ThreadPoolExecutor` 的 `execute`、`addWorker`、`runWorker`、`getTask` 四个方法，在笔记里写下：它和你的实现有哪 3 处不同，为什么那样做。

### 提示

- "判断线程数"和"新增线程"必须是一个原子操作，否则会多建线程。
- 关闭时，空闲线程正睡在 `take()` 里，想想怎么叫醒它们。
- 被中断不一定代表要退出，醒来后要重新检查状态。
- 任务自己可能留下中断标记，不要让它影响下一个任务。

### 实验

**实验 3.1**：用 `Executors.newFixedThreadPool(2)` 持续提交睡 1 秒的任务，每次提交 1000 个，观察队列长度。再想想：用 `newCachedThreadPool` 会怎样？为什么很多公司的规范禁止直接用 `Executors` 的这些方法？

**实验 3.2**：用 `ThreadPoolExecutor` 分别设置 4 种拒绝策略，观察行为。重点看 `CallerRunsPolicy`：它让提交任务的线程自己去执行，相当于自动减速。

### 验收

- [ ] `BoundedBlockingQueueTest` 和 `MiniThreadPoolTest` 连续跑 10 次都通过
- [ ] 能不看资料画出任务提交流程图
- [ ] 完成与 `ThreadPoolExecutor` 的 3 点对比

### 自测题

1. 核心 10、最大 50、队列 `new LinkedBlockingQueue<>()`，最多会有几个线程？为什么？
2. `submit()` 提交的任务抛了异常，为什么日志里什么都没有？
3. `shutdown()` 和 `shutdownNow()` 的区别？`shutdownNow()` 一定能停掉任务吗？
4. 你的 `poolSize()` 为什么要加锁？

---

## 阶段 4：用 Future 做并行聚合（4 小时）

### 要懂的概念

`Future` 是一张取货单：任务交给线程池，你先拿到单子，之后用 `get()` 取结果，没好就等着。

- **永远用带超时的 `get(timeout, unit)`**，否则下游卡住时你会一直等。
- 任务里的异常会被包成 `ExecutionException`，真正的原因在 `getCause()`。
- `get` 超时后，**任务还在线程池里跑**，要自己调用 `cancel(true)`。它通过中断来通知任务，任务不响应中断就停不下来。

### 步骤

1. 实现 `FutureAggregator`，构造参数为 `DownstreamClient`、`ExecutorService`、`Duration timeout`。
2. 先提交互不依赖的 4 个调用，再取 `profile` 的结果，然后用它去查 `manager`。
3. 非核心数据失败或超时时，字段设为 `null`，并把服务名加进 `degraded`。`profile` 失败时抛 `DownstreamException`。
4. 线程池由外部传入，不要在聚合器里创建。每次请求都新建线程池是常见错误。
5. 把 B.4 的 `create` 方法改成创建你的 `FutureAggregator`，跑测试。

### 实验

**实验 4.1：所有 `get` 都设 500ms 超时，最坏总共要等多久？** 让 4 个非核心下游都延迟 5 秒，测一下，再思考怎么让整个请求共用一个截止时间。

**实验 4.2：线程池饥饿**

用一个大小为 2 的线程池，同时提交 2 个外层任务，每个外层任务再向**同一个池**提交子任务并等待结果。

程序会永远卡住：两个线程都在等子任务，子任务却没有线程可用。这不是锁造成的死锁，`jstack` 不会报告 deadlock，所以更难发现。阶段 10 会再遇到它。

### 验收

- [ ] `AggregatorTest` 4 个测试全部通过
- [ ] 真实模拟器下，总耗时约 300～350ms
- [ ] 能解释实验 4.2 卡住的原因，并说出两种解决办法

### 自测题

1. 你的代码里，`manager` 什么时候才开始调用？如果先等 `reports` 再查 `manager`，总耗时会怎样变化？
2. `cancel(true)` 为什么不保证任务停止？
3. 用 `Future` 写"A 完成后做 B，B 和 C 都完成后做 D"，哪里让你觉得别扭？（这正是下一阶段的动机）

---

## 阶段 5：CompletableFuture（10 小时）

这是你最不熟的部分，分三段走：先理解模型，再做 10 个小练习，最后写聚合器。**不要跳过小练习。**

### 5.1 要懂的概念

`Future` 只能"取"，取的时候线程要停下来等。`CompletableFuture` 可以"登记后续动作"：结果好了以后自动执行下一步，当前线程不用等。

类比：`Future` 是站在柜台等奶茶；`CompletableFuture` 是留个备注"做好了加冰，然后送到 3 号桌"，然后你就走了。

**方法不用死记，按需求找：**

| 我想要 | 方法 | 类似 Stream 的 |
|---|---|---|
| 开始一个有返回值的异步任务 | `supplyAsync(任务, 线程池)` | |
| 结果出来后，**普通转换**一下 | `thenApply` | `map` |
| 结果出来后，**再发起一个异步调用** | `thenCompose` | `flatMap` |
| 两个都完成后，合并结果 | `thenCombine` | |
| 全部完成 | `allOf` | |
| 任意一个完成 | `anyOf` | |
| 只在失败时给默认值 | `exceptionally` | |
| 成功失败都处理 | `handle` | |
| 只想旁观（如打日志），不改变结果 | `whenComplete` | |
| 超时则失败 | `orTimeout` | |
| 超时则用默认值 | `completeOnTimeout` | |

**一个完整例子**（换了业务场景：查天气，再根据天气推荐穿搭）：

```java
ExecutorService ioPool = Executors.newFixedThreadPool(10);

CompletableFuture<String> weather =
        CompletableFuture.supplyAsync(() -> queryWeather("上海"), ioPool);        // 异步查天气

CompletableFuture<String> outfit = weather
        .thenCompose(w -> CompletableFuture.supplyAsync(() -> recommend(w), ioPool)) // 依赖天气结果
        .orTimeout(500, TimeUnit.MILLISECONDS)                                       // 太慢就算失败
        .exceptionally(e -> "随便穿");                                               // 失败时的默认值

CompletableFuture<Integer> aqi =
        CompletableFuture.supplyAsync(() -> queryAqi("上海"), ioPool);            // 与天气同时进行

String result = outfit.thenCombine(aqi, (o, a) -> o + "，空气指数 " + a).join();
```

**四个容易踩的坑**

1. **不传线程池，就会用公共线程池**（`ForkJoinPool.commonPool`）。它的线程数约等于核数减 1，整个 JVM 共用，用来跑 I/O 任务会互相拖累。**I/O 任务一定要传自己的线程池。**
2. **回调在哪个线程执行不固定**：不带 `Async` 的方法，由完成上一步的线程执行；如果登记时上一步已经完成，就由当前线程执行。所以回调里不要做耗时操作。
3. **异常会被包装**：`join()` 抛出 `CompletionException`，`get()` 抛出 `ExecutionException`，真正原因在 `getCause()`。
4. **`orTimeout` 不会停止底层任务**：它只是让这个 future 提前失败，线程还在继续等下游。下游变慢时，线程仍会被占满。

### 5.2 十个小练习

新建 `src/test/java/lab/c360/CfKata.java`，每题写成一个小方法，用 `Thread.sleep` 模拟耗时，**并打印当前线程名**。先预测输出，再运行。

1. 用 `supplyAsync` 跑一个任务，打印线程名。传线程池和不传，名字有什么不同？
2. 用 `thenApply` 把返回的字符串转成长度。
3. 写两个方法：`findUser(id)` 和 `findOrders(user)`，都返回 `CompletableFuture`。先用 `thenApply` 连接，看返回类型变成了什么，再换成 `thenCompose`。
4. 两个各 200ms 的任务，用 `thenCombine` 合并。总耗时是多少？
5. 5 个任务用 `allOf` 等待，再收集成 `List`。注意 `allOf` 返回的是 `CompletableFuture<Void>`，想想结果从哪里拿。
6. 用 `list.stream().map(启动异步任务).map(CompletableFuture::join).toList()` 处理 5 个任务，测总耗时。**为什么变成串行了？** 怎么改？
7. 让任务抛异常，分别用 `exceptionally`、`handle`、`whenComplete` 处理，比较 `join()` 的结果。
8. 在一条链的第 1 步抛异常，看后面的 `thenApply` 会不会执行。
9. 任务睡 3 秒，设 `orTimeout` 500ms。任务最后一行打印"我还活着"，看它是否仍会打印。
10. 自己 `new CompletableFuture<>()`，在另一个线程 1 秒后调用 `complete("ok")`，主线程 `join()`。阶段 6 会用到这个技巧。

### 5.3 写聚合器

实现 `AsyncAggregator`，构造参数为 `DownstreamClient`、`Executor`、`Duration timeout`。

1. **先在纸上画依赖图**：哪些可以同时开始，哪些必须等谁。
2. 写一个私有方法，把一次下游调用包装成 `CompletableFuture<String>`。`client.get` 会抛受检的 `InterruptedException`，而 `Supplier` 不允许，想想怎么处理。
3. 写一个私有方法，给非核心调用统一加上超时和降级，避免重复 4 遍。
4. 用 `thenCompose` 连接 `profile` 和 `manager`。
5. 组合结果。`degraded` 会被多个线程同时写入，要选线程安全的集合。
6. 通过 `AggregatorTest`。

### 实验

**实验 5.1**：对比串行、`Future`、`CompletableFuture` 三个版本的耗时。参考值：串行约 785ms，异步约 308ms。

**实验 5.2：超时不等于释放线程**。线程池设为 10，把 `reports` 延迟改为 5 秒，聚合超时设为 500ms，**每隔 100ms 发起一个聚合请求，共 50 个**（不要一次全发，否则正常情况下也会排队）。用 `ThreadPoolExecutor` 的 `getActiveCount()` 和 `getQueue().size()` 每 200ms 打印一次。你会看到 `reports` 占满线程，把其他正常的下游也拖成超时。我实测时 50 个请求里有 29 个因为 `profile` 超时而整体失败，而 `profile` 本身完全正常。记下来，阶段 7 来解决。

### 验收

- [ ] 10 个练习全部完成，每题能说出"哪个线程执行了哪一步"
- [ ] `AggregatorTest` 全部通过
- [ ] 实验 5.2 能复现，并能解释原因

### 自测题

1. `thenApply` 和 `thenCompose` 的区别？
2. `thenApply` 和 `thenApplyAsync` 的区别？什么时候必须用后者？
3. 为什么说 `CompletableFuture` 并没有让单次 I/O 变快？它到底省了什么？
4. `client.get` 是阻塞的，所以你的异步版本其实仍然每个调用占一个线程。真正不占线程的写法是什么样的？（提示：看 `HttpClient.sendAsync`）
5. 超时之后，怎样才能让底层请求真正停下来？

---

## 阶段 6：本地缓存（6 小时）

客户档案变化不频繁，没必要每次都调用下游。

### 要懂的概念

- **LRU**：容量满了，淘汰最久没被访问的。
- **TTL**：过期时间，到期后重新加载。
- **缓存击穿**：热门 key 过期的瞬间，几百个请求同时去加载同一份数据。解决办法是同一个 key 只让一个线程加载，其他线程等它的结果。
- 对 LRU 来说，**读操作也会修改顺序**，所以读也需要同步。

### 步骤

```java
public class LoadingCache<K, V> {
    public LoadingCache(int maxSize, Duration ttl, Function<K, V> loader, LongSupplier nanoClock)
    public V get(K key)
    public int size()
}
```

`nanoClock` 正式使用时传 `System::nanoTime`，测试时传假时钟，这样不必真的等到过期。

1. 先不考虑并发，用 `LinkedHashMap` 的访问顺序模式实现 LRU 和 TTL
2. 加一把锁，保证线程安全
3. 解决击穿：同一个 key 并发时，`loader` 只执行一次
4. 解决"大锁"：加载 A 时，不能挡住对 B 的访问
5. 加载失败时不能把失败结果留在缓存里，等待的线程也要收到异常

### 提示

- **不要在持有锁时调用 `loader`**，它可能要几百毫秒。
- 缓存里除了存"值"，还可以存"正在加载的承诺"。回想练习 10。
- 移除失败的条目时，要确认移除的还是自己放进去的那一个。
- 实现完再想想：为什么不直接用 `ConcurrentHashMap.computeIfAbsent` 完成加载？它有什么限制？

### 验收

- [ ] `LoadingCacheTest` 4 个测试连续跑 10 次都通过
- [ ] 把缓存接到 `profile` 调用前，同一客户第二次请求时，模拟器 `stats` 里 `profile` 的 `total` 不增加
- [ ] 读一遍 Caffeine 的 README，写下它比你的实现多解决了什么

### 自测题

1. 为什么 `LinkedHashMap` 的访问顺序模式下，`get` 也要加锁？能用读写锁吗？
2. 缓存击穿、穿透、雪崩分别是什么？你解决了哪一个？
3. 本地缓存和 Redis 各适合什么数据？部署 3 个实例时，本地缓存会有什么问题？

---

## 阶段 7：限流与隔离（4 小时）

解决实验 5.2 的问题：一个慢下游拖垮所有功能。

### 要懂的概念

- **限流**控制**速率**：每秒最多多少次。常用令牌桶：桶里以固定速度放令牌，拿到才能通过，桶的容量决定允许多大的突发。
- **隔离**（舱壁）控制**并发数**：同一时刻最多多少个调用。像船舱分隔一样，一个舱进水不会沉船。可用 `Semaphore`，或给每个下游单独的线程池。
- **快速失败**：下游忙不过来时，立即降级，比让请求排队等到超时更好。

### 步骤

1. 实现令牌桶：

   ```java
   public class TokenBucket {
       public TokenBucket(int capacity, double tokensPerSecond, LongSupplier nanoClock)
       public boolean tryAcquire()   // 拿不到立即返回 false
   }
   ```

   不需要后台线程定时放令牌。每次调用时，根据距离上次的时间算出该补多少即可。

2. 写 `GuardedClient implements DownstreamClient`，包装另一个客户端：
   - 每个下游一个 `Semaphore`，用 `tryAcquire` 获取，拿不到就抛 `DownstreamException`
   - `release` 必须放在 `finally`，而且**只有拿到许可后才能释放**
3. 重新思考隔离的位置：`Semaphore` 在线程池里面获取，和提交到线程池之前获取，效果有什么不同？

### 实验

**实验 7.1**：重跑实验 5.2，给 `reports` 限制最多 3 个并发。其他下游应恢复正常，50 个请求全部成功返回，只有 `reports` 被降级。

**实验 7.2**：把模拟器 `reports` 的 `max` 设为 20，不加保护时并发请求它，观察 `rejected`；加上隔离后再看。

### 验收

- [ ] `TokenBucketTest` 通过
- [ ] 实验 7.1 前后数据对比已记录

### 自测题

1. 限流和隔离的区别？只做限流，能防住"下游变慢"吗？（用利特尔法则想）
2. 信号量隔离和线程池隔离，各有什么优缺点？
3. 部署 5 个实例，每个限流 100/s，下游实际承受多少？怎么做全局限流？

---

## 阶段 8：批量导出与背压（6 小时）

夜间导出一万个客户。这里用到你最熟悉的阻塞队列。

### 要懂的概念

- **生产者 - 消费者**：一个线程读客户编号，多个 worker 并行聚合，一个线程写文件。
- **背压**：写文件慢时，压力要能传回去，让前面也慢下来。有界队列天然提供背压：队列满了，`put` 就会阻塞。
- 如果用无界队列，读得快写得慢，数据全堆在内存里，最终 OOM。你在汇丰处理 10MB 大字段时避免 OOM，也是同样的思路：**不要让内存占用随数据量增长**。

```text
读编号(1 线程) ─▶ [有界队列] ─▶ worker × N ─▶ [有界队列] ─▶ 写文件(1 线程)
```

### 步骤

```java
public class BatchExporter {
    public record Result(long succeeded, long failed) {}
    public BatchExporter(CustomerAggregator aggregator, int workers, int queueCapacity)
    public Result export(Iterator<String> ids, Consumer<String> writer) throws InterruptedException
}
```

1. 先搭起三段流水线，用你自己的 `BoundedBlockingQueue` 或 JDK 的 `ArrayBlockingQueue`。
2. 解决**怎么结束**：编号读完后，怎么通知每个 worker？所有 worker 结束后，怎么通知写线程？常用做法是放入一个特殊的"结束标记"，注意要放几个。
3. 单个客户失败只计数，不影响其他客户。
4. `writer` 只能由一个线程调用。
5. `export` 返回前，所有线程都要已经结束。

### 进阶挑战（没有现成测试，自己写）

- `writer` 中途抛异常（比如磁盘满了），会发生什么？多数人的第一版会**永远卡住**：写线程死了，worker 卡在 `put`，读线程也卡住。想办法让整个流程停下并抛出异常。
- 按 Ctrl+C 时，已处理的数据要落盘，并能从断点继续。用 `Runtime.addShutdownHook`。

### 实验

**实验 8.1**：用 `-Xmx64m -XX:+ExitOnOutOfMemoryError` 运行，导出 2 万个客户。用假的聚合器，每次返回约 10KB 的新字符串，`writer` 每写一条睡 1ms。比较有界和无界队列。加第二个参数是因为 OOM 可能只杀死某个 worker 线程，程序看起来像卡住，而不是退出。

**实验 8.2**：对真实模拟器导出 1000 个客户，worker 数取 1、5、20、50，记录耗时，并和利特尔法则的预测对比。

### 验收

- [ ] `BatchExporterTest` 通过
- [ ] 实验 8.1 中，无界队列 OOM，有界队列内存平稳
- [ ] 至少完成一个进阶挑战

### 自测题

1. 有 N 个 worker，结束标记要放几个？只放一个行不行？
2. 如果结果必须按输入顺序写出，怎么改？
3. 汇丰的定时任务如果部署了 2 个实例，怎么避免同一任务执行两遍？

---

## 阶段 9：虚拟线程与压测（3 小时）

### 要懂的概念

普通线程对应一个操作系统线程，比较贵，通常开几百到几千个。**虚拟线程**由 JVM 管理，很便宜，可以开几十万个。它在阻塞等待时会让出底层线程，所以可以用最简单的阻塞写法处理大量 I/O。

- 适合 I/O 密集型任务，**对 CPU 密集型没有帮助**。
- **不要池化**，每个任务新建一个：`Executors.newVirtualThreadPerTaskExecutor()`。
- 线程不再是瓶颈后，**没有线程池替你限制并发了**，必须用 `Semaphore` 保护下游。
- 在 JDK 21 中，虚拟线程在 `synchronized` 块里阻塞时会"钉住"底层线程。JDK 24 起已基本解决。

### 步骤

1. 写 `VirtualThreadAggregator`，用虚拟线程执行器和普通阻塞写法。和 `AsyncAggregator` 比一比可读性。
2. 写一个 `LoadGenerator`：指定并发数和总请求数，用虚拟线程发起，输出吞吐量、P50、P99、失败数。
3. 对比 200 个线程的固定线程池和虚拟线程，并发取 100、500、2000。

### 实验

**实验 9.1**：用 `max=100` 限制模拟器的 `subscriptions`，再用虚拟线程同时发 1000 个请求，看有多少被拒绝。加上 `Semaphore(100)` 后再试。

### 验收

- [ ] 压测对比表已记录
- [ ] 能解释为什么虚拟线程让限流和隔离变得更重要

### 自测题

1. 有了虚拟线程，`CompletableFuture` 还有用吗？
2. 为什么 P99 比平均值更重要？

---

## 阶段 10：JVM 故障演练（9 小时）

### 要懂的概念

**内存分区**

| 区域 | 存什么 | 线程共享 | 可能的错误 |
|---|---|---|---|
| 堆 | 对象 | 是 | `OutOfMemoryError: Java heap space` |
| 虚拟机栈 | 方法调用、局部变量 | 否 | `StackOverflowError` |
| 元空间 | 类的元数据 | 是 | `OutOfMemoryError: Metaspace` |

**垃圾回收**

- 从 **GC Roots**（线程栈上的变量、静态变量等）出发，能到达的对象是活的，其余回收。
- **内存泄漏**在 Java 里的意思是：对象已经没用了，但仍然能从 GC Roots 到达，比如一直往静态 `Map` 里放数据。
- 大部分对象很快就死，所以堆分为**年轻代**和**老年代**。年轻代回收频繁但快。
- **G1** 是 JDK 21 在一般服务器上的默认回收器，把堆分成许多小区域。大于等于半个区域的对象叫**大对象**（Humongous），会被特殊处理，频繁创建会让 GC 变得频繁。
- **ZGC** 追求极低停顿，适合大堆和对延迟敏感的服务，代价是占用更多 CPU 和内存。

### 工具

| 目的 | 命令 |
|---|---|
| 找进程号 | `jcmd` 或 `jps -l` |
| 线程栈 | `jstack <pid>` 或 `jcmd <pid> Thread.print` |
| GC 概况，每秒一次 | `jstat -gcutil <pid> 1000` |
| 哪些类占内存多 | `jcmd <pid> GC.class_histogram` |
| 导出堆 | `jcmd <pid> GC.heap_dump /完整路径/heap.hprof` |
| 录制 30 秒运行数据 | `jcmd <pid> JFR.start duration=30s filename=/完整路径/rec.jfr` |
| 含虚拟线程的线程转储 | `jcmd <pid> Thread.dump_to_file -format=json /完整路径/t.json` |

堆文件用 **Eclipse MAT** 打开，录制文件用 **JDK Mission Control** 打开。再装一个 **Arthas**，国内面试常问，常用命令是 `dashboard`、`thread -n 3`、`thread -b`、`jad`。

> 建议启动参数：`-Xlog:gc*:file=gc.log:time,uptime,level,tags -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/完整路径/`

### 第一部分：自己制造 5 个故障

在 `faults/` 目录为每个故障写一个小程序，用 `java faults/Deadlock.java` 这样的命令直接启动（要用到项目里的类时，加上 `-cp target/classes`）。启动后用工具定位，并按附录 C.1 写记录。**假装自己不知道原因，只根据工具输出推理。**

**故障 1：死锁**

- 做法：两个线程以相反顺序获取两把锁。
- 观察：`jstack` 末尾会直接写出 `Found one Java-level deadlock`。
- 延伸：说出死锁的 4 个必要条件，以及怎么打破其中一个。

**故障 2：CPU 飙高**

- 做法：一个线程死循环，给它起个名字。
- 观察：
  - Linux：`top -H -p <pid>` 找到最忙的线程号，再去 `jstack` 里找对应的 `nid`
  - Windows / macOS：隔几秒执行两次 `jstack`，比较每个线程的 `cpu=` 值，涨得最快的就是它。也可以用 Arthas 的 `thread -n 3`
- 注意：网上教程常说要把线程号转成十六进制再查，**JDK 21 的 `nid` 已经是十进制，可以直接搜**。旧版本 JDK（如 8、11、17）仍是十六进制，面试时两种都要会说。

**故障 3：内存泄漏**

- 做法：用 `-Xmx128m` 启动，不断往静态集合里放数据。
- 观察：`jstat` 中老年代（`O` 列）持续上涨，回收后也降不下来。导出堆后，在 MAT 里看 Dominator Tree 和 Path to GC Roots，找出是谁在引用。
- 延伸：再做一个更隐蔽的版本，在线程池里使用 `ThreadLocal` 却不 `remove()`。

**故障 4：频繁 GC**

- 做法：用 `-Xmx128m` 启动，循环创建 1MB 的数组，马上丢弃。
- 观察：`jstat` 中 `YGC` 快速增长，但老年代用量会降下来，说明不是泄漏。看 `gc.log`，会发现原因写着 `G1 Humongous Allocation`。
- 延伸：把数组改成 100KB，或把堆调大，再看日志有什么变化，想想为什么。

**故障 5：线程池卡死**

- 做法：复用实验 4.2。
- 观察：CPU 很低，没有报告死锁，但请求全部卡住。`jstack` 里线程池的所有线程都停在 `FutureTask.get`。
- 这是最接近真实线上的故障，也最容易讲出彩。

### 第二部分：盲诊

让 Codex 出题，这次允许它写代码，因为写的是故障，不是你的实现：

> 在 `faults/blind/` 下写一个程序 `Case1.java`，模拟一个看起来正常的业务服务，里面藏一个 JVM 或并发故障，不要用我做过的写法。代码里不要有任何暗示性的命名或注释，也不要告诉我是什么故障。只告诉我启动命令和用户反馈的现象，比如"接口越来越慢"。我会给你工具输出和推理，你只能追问，不能提示，直到我给出根因。

**不要打开源码**，用工具诊断。至少做 3 轮，每轮限时 30 分钟。

### 验收

- [ ] 5 份故障记录，每份包含现象、命令、关键输出、推理、根因、修复、预防
- [ ] 盲诊 3 轮，至少 2 轮在限时内找到根因
- [ ] 能流畅说出"线上 CPU 100% 怎么查"和"线上 OOM 怎么查"的完整步骤

### 自测题

1. 内存泄漏和内存溢出的区别？
2. 老年代一直涨，怎么区分"泄漏"和"堆本来就太小"？
3. 线上导出堆有什么风险？
4. 接口变慢，但 CPU 和内存都正常，你会怎么查？

---

## 阶段 11：收尾与面试复盘（3 小时）

1. **写 `README.md`**：架构图、关键设计、实验数据表、踩过的坑。注明机器配置，以及数据来自本地模拟环境。
2. **准备 3 个可以讲 3 分钟的故事**，每个按"问题 → 为什么会这样 → 方案对比 → 结果数据"来讲：
   - 一个慢下游怎样拖垮整个服务，怎么隔离（实验 5.2 和 7.1）
   - 缓存击穿怎么解决，为什么不能在锁里加载（阶段 6）
   - 线程池卡死，没有死锁报告时怎么定位（故障 5）
3. **模拟面试**：让 Codex 扮演面试官，从所有自测题里随机抽 10 题，每题追问两层。

**简历写法**：标为个人项目，数据写明是本地压测。只写自己能讲清楚的内容。例如：

> 客户数据聚合服务（个人项目）：使用 CompletableFuture 编排 5 个下游调用，实现超时降级与信号量隔离，本地模拟环境下聚合耗时由约 __ms 降至约 __ms；编写线程池死锁、内存泄漏等 5 类故障场景，并使用 jstack、jstat、MAT 完成定位。

---

## 附录 A：脚手架代码

这些代码可以直接复制，它们不是练习内容。

### A.1 `pom.xml`

```xml
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>lab</groupId>
  <artifactId>customer360</artifactId>
  <version>1.0</version>
  <properties>
    <maven.compiler.release>21</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
  </properties>
  <dependencies>
    <dependency>
      <groupId>org.junit.jupiter</groupId>
      <artifactId>junit-jupiter</artifactId>
      <version>5.11.4</version>
      <scope>test</scope>
    </dependency>
  </dependencies>
  <build>
    <plugins>
      <plugin>
        <artifactId>maven-surefire-plugin</artifactId>
        <version>3.5.2</version>
      </plugin>
    </plugins>
  </build>
</project>
```

### A.2 `simulator/DownstreamSimulator.java`

```java
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** 模拟 5 个下游服务。启动：java simulator/DownstreamSimulator.java */
public class DownstreamSimulator {
    static class Endpoint {
        volatile long delayMs;
        volatile double errorRate = 0;
        volatile int maxConcurrent = Integer.MAX_VALUE;
        final AtomicInteger inFlight = new AtomicInteger(), peak = new AtomicInteger();
        final LongAdder total = new LongAdder(), rejected = new LongAdder();
        Endpoint(long delayMs) { this.delayMs = delayMs; }
    }

    static final Map<String, Endpoint> ENDPOINTS = new TreeMap<>(Map.of(
            "profile", new Endpoint(80),
            "manager", new Endpoint(60),
            "interactions", new Endpoint(200),
            "subscriptions", new Endpoint(120),
            "reports", new Endpoint(300)));

    public static void main(String[] args) throws Exception {
        System.setProperty("sun.net.httpserver.nodelay", "true");  // 避免 TCP 延迟确认干扰耗时
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 9090), 1024);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", ex -> {
            String[] p = ex.getRequestURI().getPath().split("/");
            int status = 200;
            String body;
            try {
                if (p.length >= 3 && p[1].equals("_admin")) {
                    body = admin(p[2], ex.getRequestURI().getQuery());
                } else {
                    Endpoint e = p.length == 3 ? ENDPOINTS.get(p[1]) : null;
                    if (e == null) { status = 404; body = "not found"; }
                    else {
                        e.total.increment();
                        int now = e.inFlight.incrementAndGet();
                        e.peak.accumulateAndGet(now, Math::max);
                        try {
                            if (now > e.maxConcurrent) { e.rejected.increment(); status = 503; body = "overloaded"; }
                            else {
                                Thread.sleep(e.delayMs);
                                if (ThreadLocalRandom.current().nextDouble() < e.errorRate) { status = 500; body = "error"; }
                                // profile 返回客户经理编号，其他接口返回普通文本
                                else body = p[1].equals("profile") ? "M" + Math.floorMod(p[2].hashCode(), 50)
                                                                   : p[1] + "-of-" + p[2];
                            }
                        } finally { e.inFlight.decrementAndGet(); }
                    }
                }
            } catch (Exception e) { status = 400; body = String.valueOf(e); }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, bytes.length);
            try (var os = ex.getResponseBody()) { os.write(bytes); }
        });
        server.start();
        System.out.println("simulator started: http://localhost:9090");
    }

    static String admin(String action, String query) {
        if (action.equals("config")) {
            Map<String, String> q = new HashMap<>();
            for (String kv : query.split("&")) { String[] a = kv.split("="); q.put(a[0], a[1]); }
            Endpoint e = ENDPOINTS.get(q.get("name"));
            if (q.containsKey("delay")) e.delayMs = Long.parseLong(q.get("delay"));
            if (q.containsKey("errorRate")) e.errorRate = Double.parseDouble(q.get("errorRate"));
            if (q.containsKey("max")) e.maxConcurrent = Integer.parseInt(q.get("max"));
        } else if (action.equals("reset")) {
            ENDPOINTS.values().forEach(e -> { e.peak.set(0); e.total.reset(); e.rejected.reset(); });
        }
        StringBuilder sb = new StringBuilder();
        ENDPOINTS.forEach((n, e) -> sb.append(String.format(
                "%-14s delay=%dms errorRate=%.2f total=%d peakConcurrent=%d rejected=%d%n",
                n, e.delayMs, e.errorRate, e.total.sum(), e.peak.get(), e.rejected.sum())));
        return sb.toString();
    }
}
```

### A.3 `src/main/java/lab/c360/` 下的 4 个文件

`DownstreamClient.java`

```java
package lab.c360;

/** 调用一个下游。失败时抛出 DownstreamException。 */
public interface DownstreamClient {
    String get(String service, String id) throws InterruptedException;
}
```

`DownstreamException.java`

```java
package lab.c360;

public class DownstreamException extends RuntimeException {
    public DownstreamException(String message, Throwable cause) { super(message, cause); }
}
```

`CustomerView.java`

```java
package lab.c360;

import java.util.Set;

/** degraded 记录哪些非核心数据没拿到；没拿到的字段为 null。 */
public record CustomerView(String id, String managerId, String manager, String interactions,
                           String subscriptions, String reports, Set<String> degraded) {}
```

`CustomerAggregator.java`

```java
package lab.c360;

public interface CustomerAggregator {
    CustomerView aggregate(String customerId);
}
```

---

## 附录 B：验收测试

放到 `src/test/java/lab/c360/`，**做到对应阶段时再加入**。运行单个测试：`mvn test -Dtest=MiniThreadPoolTest`

测试通过不代表没有并发 bug，只能说明这次没碰到。所以要多跑几遍，再配合代码审查。

### B.1 阶段 2：`RequestMetricsTest.java`

```java
package lab.c360;

import static org.junit.jupiter.api.Assertions.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;

@Timeout(20)
class RequestMetricsTest {
    @RepeatedTest(5)
    void noLostUpdates() throws Exception {
        var metrics = new RequestMetrics();
        int threads = 16, loops = 20_000;
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(threads);
        for (int t = 0; t < threads; t++) {
            pool.submit(() -> {
                start.await();                       // 让所有线程同时起跑，提高冲突概率
                for (int i = 0; i < loops; i++) metrics.record("profile", i % 100, i % 10 != 0);
                return null;
            });
        }
        start.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));
        var s = metrics.snapshot("profile");
        assertEquals(320_000, s.count());
        assertEquals(32_000, s.failures());
        assertEquals(99, s.maxMillis());
        assertEquals(320_000L * 99 / 2, s.totalMillis());
    }
}
```

### B.2 阶段 3：`BoundedBlockingQueueTest.java`

```java
package lab.c360;

import static org.junit.jupiter.api.Assertions.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.*;

@Timeout(20)
class BoundedBlockingQueueTest {
    @Test
    void offerReturnsFalseWhenFull_pollReturnsNullOnTimeout() throws Exception {
        var q = new BoundedBlockingQueue<Integer>(1);
        assertNull(q.poll(50, TimeUnit.MILLISECONDS));
        assertTrue(q.offer(1));
        assertFalse(q.offer(2));
        assertEquals(1, q.take());
    }

    @Test
    void blockedTakeCanBeInterrupted() throws Exception {
        var q = new BoundedBlockingQueue<Integer>(1);
        var interrupted = new CountDownLatch(1);
        Thread t = new Thread(() -> {
            try { q.take(); } catch (InterruptedException e) { interrupted.countDown(); }
        });
        t.start();
        Thread.sleep(100);
        t.interrupt();
        assertTrue(interrupted.await(2, TimeUnit.SECONDS));
    }

    @RepeatedTest(5)
    void manyProducersAndConsumers_nothingLost() throws Exception {
        var q = new BoundedBlockingQueue<Integer>(8);
        int n = 8, loops = 5_000;
        var sum = new LongAdder();
        var pool = Executors.newFixedThreadPool(n * 2);
        for (int t = 0; t < n; t++) {
            pool.submit(() -> { for (int i = 1; i <= loops; i++) q.put(i); return null; });
            pool.submit(() -> { for (int i = 1; i <= loops; i++) sum.add(q.take()); return null; });
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS), "线程卡住了：检查 while 和 signal");
        assertEquals((long) n * loops * (loops + 1) / 2, sum.sum());
        assertEquals(0, q.size());
    }
}
```

### B.3 阶段 3：`MiniThreadPoolTest.java`

```java
package lab.c360;

import static org.junit.jupiter.api.Assertions.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;

@Timeout(20)
class MiniThreadPoolTest {
    /** 核心 1、最大 2、队列 1：第 1 个进核心线程，第 2 个排队，第 3 个触发扩容，第 4 个被拒绝。 */
    @Test
    void coreThenQueueThenMaxThenReject() throws Exception {
        var pool = new MiniThreadPool(1, 2, 200, 1);
        var gate = new CountDownLatch(1);
        var done = new AtomicInteger();
        Runnable task = () -> { await(gate); done.incrementAndGet(); };
        pool.execute(task);
        assertEquals(1, pool.poolSize());
        pool.execute(task);
        assertEquals(1, pool.poolSize(), "队列没满时不应扩容");
        pool.execute(task);
        assertEquals(2, pool.poolSize(), "队列满了才扩容");
        assertThrows(RejectedExecutionException.class, () -> pool.execute(task));
        gate.countDown();
        Thread.sleep(1_000);
        assertEquals(3, done.get());
        assertEquals(1, pool.poolSize(), "空闲超过 keepAlive 后应缩回核心线程数");
        pool.shutdown();
        assertTrue(pool.awaitTermination(2, TimeUnit.SECONDS));
    }

    @Test
    void taskExceptionDoesNotKillThePool() throws Exception {
        var pool = new MiniThreadPool(1, 1, 100, 10);
        var ok = new CountDownLatch(1);
        pool.execute(() -> { throw new IllegalStateException("这个异常是测试故意抛的"); });
        pool.execute(ok::countDown);
        assertTrue(ok.await(2, TimeUnit.SECONDS));
        pool.shutdown();
        assertTrue(pool.awaitTermination(2, TimeUnit.SECONDS));
    }

    @Test
    void shutdownFinishesQueuedTasksAndRejectsNewOnes() throws Exception {
        var pool = new MiniThreadPool(2, 2, 100, 100);
        var done = new AtomicInteger();
        for (int i = 0; i < 50; i++) pool.execute(() -> { sleep(5); done.incrementAndGet(); });
        pool.shutdown();
        assertThrows(RejectedExecutionException.class, () -> pool.execute(() -> {}));
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(50, done.get());
        assertEquals(0, pool.poolSize());
    }

    static void await(CountDownLatch l) {
        try { l.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
    static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
```

### B.4 阶段 4、5、9：`AggregatorTest.java`

阶段 4 时，把 `create` 方法里的 `AsyncAggregator` 换成 `FutureAggregator`，阶段 5 再改回来。

```java
package lab.c360;

import static org.junit.jupiter.api.Assertions.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;

@Timeout(20)
class AggregatorTest {
    ExecutorService pool;
    @BeforeEach void setUp() { pool = Executors.newFixedThreadPool(10); }
    @AfterEach void tearDown() { pool.shutdownNow(); }

    /** 假下游：可以指定每个服务的延迟和是否失败，不需要启动模拟器。 */
    static DownstreamClient fake(Map<String, Long> delays, Set<String> failing) {
        return (service, id) -> {
            Thread.sleep(delays.getOrDefault(service, 100L));
            if (failing.contains(service)) throw new DownstreamException(service + " failed", null);
            return service.equals("profile") ? "M1" : service + "-of-" + id;
        };
    }

    CustomerAggregator create(DownstreamClient client) {
        return new AsyncAggregator(client, pool, Duration.ofMillis(500));
    }

    @Test
    void independentCallsRunInParallel() {
        long t0 = System.nanoTime();
        var v = create(fake(Map.of(), Set.of())).aggregate("C1");
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertEquals("manager-of-M1", v.manager(), "manager 要用 profile 返回的编号去查");
        assertEquals("reports-of-C1", v.reports());
        assertTrue(v.degraded().isEmpty());
        assertTrue(ms < 350, "profile→manager 必须串行(200ms)，其余并行；实际 " + ms + "ms");
    }

    @Test
    void optionalFailureIsDegraded() {
        var v = create(fake(Map.of(), Set.of("reports", "manager"))).aggregate("C1");
        assertNull(v.reports());
        assertNull(v.manager());
        assertEquals("interactions-of-C1", v.interactions());
        assertEquals(Set.of("reports", "manager"), v.degraded());
    }

    @Test
    void slowOptionalIsCutOffByTimeout() {
        long t0 = System.nanoTime();
        var v = create(fake(Map.of("reports", 5_000L), Set.of())).aggregate("C1");
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertEquals(Set.of("reports"), v.degraded());
        assertTrue(ms < 1_000, "超时没有生效，实际 " + ms + "ms");
    }

    @Test
    void profileFailureFailsTheWholeRequest() {
        assertThrows(DownstreamException.class,
                () -> create(fake(Map.of(), Set.of("profile"))).aggregate("C1"));
    }
}
```

### B.5 阶段 6：`LoadingCacheTest.java`

```java
package lab.c360;

import static org.junit.jupiter.api.Assertions.*;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;

@Timeout(20)
class LoadingCacheTest {
    final AtomicLong now = new AtomicLong();          // 假时钟，不用真的等 TTL
    final AtomicInteger loads = new AtomicInteger();

    LoadingCache<String, String> cache(int max) {
        return new LoadingCache<>(max, Duration.ofSeconds(10),
                k -> { loads.incrementAndGet(); return "v-" + k; }, now::get);
    }

    @Test
    void hitThenExpire() {
        var c = cache(10);
        assertEquals("v-a", c.get("a"));
        c.get("a");
        assertEquals(1, loads.get());
        now.addAndGet(Duration.ofSeconds(11).toNanos());
        c.get("a");
        assertEquals(2, loads.get());
    }

    @Test
    void evictsLeastRecentlyUsed() {
        var c = cache(2);
        c.get("a"); c.get("b");
        c.get("a");                  // a 刚用过，b 成为最久未使用
        c.get("c");                  // 淘汰 b
        assertEquals(2, c.size());
        c.get("a");
        assertEquals(3, loads.get(), "a 不应被淘汰");
        c.get("b");
        assertEquals(4, loads.get(), "b 应该已被淘汰");
    }

    @Test
    void sameKeyLoadedOnce_differentKeysNotBlocked() throws Exception {
        var c = new LoadingCache<String, String>(100, Duration.ofSeconds(10), k -> {
            loads.incrementAndGet();
            try { Thread.sleep(200); } catch (InterruptedException e) { throw new IllegalStateException(e); }
            return k;
        }, now::get);
        var pool = Executors.newFixedThreadPool(40);
        long t0 = System.nanoTime();
        for (int i = 0; i < 40; i++) { String k = "k" + i % 4; pool.submit(() -> c.get(k)); }
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertEquals(4, loads.get(), "同一个 key 并发时只能加载一次");
        assertTrue(ms < 600, "不同 key 的加载应该并行（是不是在锁里调用了 loader？），实际 " + ms + "ms");
    }

    @Test
    void failureIsNotCached() {
        var c = new LoadingCache<String, String>(10, Duration.ofSeconds(10), k -> {
            if (loads.incrementAndGet() == 1) throw new IllegalStateException("first time fails");
            return "ok";
        }, now::get);
        assertThrows(RuntimeException.class, () -> c.get("a"));
        assertEquals("ok", c.get("a"));
    }
}
```

### B.6 阶段 7：`TokenBucketTest.java`

```java
package lab.c360;

import static org.junit.jupiter.api.Assertions.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;

@Timeout(20)
class TokenBucketTest {
    final AtomicLong now = new AtomicLong();

    @Test
    void burstThenRefillButNeverAboveCapacity() {
        var b = new TokenBucket(5, 10, now::get);      // 容量 5，每秒补 10 个
        for (int i = 0; i < 5; i++) assertTrue(b.tryAcquire());
        assertFalse(b.tryAcquire());
        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(110));   // 约补 1 个
        assertTrue(b.tryAcquire());
        assertFalse(b.tryAcquire());
        now.addAndGet(TimeUnit.SECONDS.toNanos(60));         // 很久之后也只能攒到 5 个
        int got = 0;
        while (b.tryAcquire()) got++;
        assertEquals(5, got);
    }

    @RepeatedTest(5)
    void concurrentAcquireNeverOversells() throws Exception {
        var b = new TokenBucket(100, 1, now::get);     // 时钟不动，所以总共只有 100 个
        var got = new AtomicInteger();
        var pool = Executors.newFixedThreadPool(16);
        for (int t = 0; t < 16; t++)
            pool.submit(() -> { for (int i = 0; i < 1_000; i++) if (b.tryAcquire()) got.incrementAndGet(); });
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        assertEquals(100, got.get());
    }
}
```

### B.7 阶段 8：`BatchExporterTest.java`

```java
package lab.c360;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.util.stream.*;
import org.junit.jupiter.api.*;

@Timeout(20)
class BatchExporterTest {
    static CustomerView view(String id) {
        return new CustomerView(id, "M1", "m", "i", "s", "r", Set.of());
    }

    @Test
    void exportsEverythingOnce_andCountsFailures() throws Exception {
        CustomerAggregator agg = id -> {
            if (id.endsWith("7")) throw new DownstreamException("boom", null);
            return view(id);
        };
        List<String> lines = new ArrayList<>();        // 故意用非线程安全的 List：只允许一个线程写
        var ids = IntStream.range(0, 1_000).mapToObj(i -> "C" + i).iterator();
        var r = new BatchExporter(agg, 8, 16).export(ids, lines::add);
        assertEquals(900, r.succeeded());
        assertEquals(100, r.failed());
        assertEquals(900, lines.size());
        assertEquals(900, new HashSet<>(lines).size());
    }

    @Test
    void slowWriterCreatesBackpressure() throws Exception {
        var produced = new AtomicInteger();
        var written = new AtomicInteger();
        var maxGap = new AtomicInteger();
        var ids = IntStream.range(0, 300).mapToObj(i -> { produced.incrementAndGet(); return "C" + i; }).iterator();
        new BatchExporter(BatchExporterTest::view, 4, 10).export(ids, line -> {
            try { Thread.sleep(2); } catch (InterruptedException e) { throw new IllegalStateException(e); }
            maxGap.accumulateAndGet(produced.get() - written.incrementAndGet(), Math::max);
        });
        assertEquals(300, written.get());
        assertTrue(maxGap.get() < 60, "读取远远跑在写入前面，说明没有背压，积压了 " + maxGap.get());
    }
}
```

---

## 附录 C：记录模板与命令速查

### C.1 故障记录模板

```markdown
# 故障：<一句话现象>

- 环境：JDK 版本、启动参数、机器配置
- 现象：用户看到什么，监控看到什么
- 第一判断：我最初怀疑什么，为什么
- 排查过程：每一步的命令、关键输出（只贴几行）、由此排除或确认了什么
- 根因：一句话
- 修复：改了什么，怎么验证
- 预防：代码规范、监控告警、测试
```

### C.2 实验记录模板

```markdown
# 实验 <编号>：<名称>

- 我的预测：
- 环境与参数：
- 结果：
- 和预测不同的地方，以及原因：
```

### C.3 排障思路速查

| 现象 | 先看 | 常见原因 |
|---|---|---|
| CPU 高 | 最忙的线程在执行什么 | 死循环、频繁 GC、正则回溯 |
| CPU 低但接口慢 | 线程栈里大家都在等什么 | 下游慢、连接池耗尽、线程池饥饿、锁竞争 |
| 内存持续上涨 | 老年代在 GC 后是否下降 | 集合只增不减、`ThreadLocal` 未清理、缓存无上限 |
| 周期性卡顿 | GC 日志的停顿时间 | 堆太小、大对象多、分配过快 |
| 完全卡死 | `jstack` 有没有 deadlock | 死锁、线程池饥饿、忘记释放锁 |

### C.4 参考资料

- 《Java 并发编程实战》（Brian Goetz）：重点读第 2、3、5、6、8 章。书较老，没有 `CompletableFuture`，但基础讲得最好
- 《深入理解 Java 虚拟机》（周志明）：重点读内存区域、垃圾收集、性能监控工具三章
- JDK 源码：`ThreadPoolExecutor`、`ArrayBlockingQueue`、`CompletableFuture` 的类注释
