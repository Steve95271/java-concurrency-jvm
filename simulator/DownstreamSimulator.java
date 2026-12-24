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