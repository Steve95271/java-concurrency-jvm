package lab.c360;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

public class ThreadStateMain {
    public static void main(String[] args) throws InterruptedException {
        DownstreamClient client = new HttpDownstreamClient("http://localhost:9090");

        Thread a = new Thread(() -> callWithHttpClient(client), "A-HttpClient");
        Thread b = new Thread(() -> callWithSocket(), "B-Socket");
        Thread c = new Thread(() -> burnCpu(), "C-Cpu");

        c.setDaemon(true);

        a.start();
        b.start();
        c.start();

        Thread.sleep(150);

        for (Thread t : new Thread[]{a, b, c}) {
            System.out.printf("%-14s %s%n", t.getName(), t.getState());
        }

        System.out.println("--- JVM 里所有的线程 ---");
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            System.out.println(t.getName());
        }

        for (Thread t : new Thread[]{a, b}) {
            System.out.println("--- " + t.getName() + " 停在哪里 ---");
            for (StackTraceElement frame : t.getStackTrace()) {
                System.out.println("    " + frame);
            }
        }

        a.join();
        b.join();
    }

    private static void callWithHttpClient(DownstreamClient client) {
        try {
            String body = client.get("reports", "C1001");
            System.out.println("A 收到响应: " + body);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.out.println(e.getMessage());
        }
    }

    private static void callWithSocket() {
        String request = "GET /reports/C1001 HTTP/1.1\r\n"
                + "Host: localhost\r\n"
                + "Connection: close\r\n"
                + "\r\n";

        try (Socket socket = new Socket("localhost", 9090)) {
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            InputStream in = socket.getInputStream();
            int firstByte = in.read();
            System.out.println("B 收到第一个字节: " + (char) firstByte);
        } catch (IOException e) {
            System.out.println("B 请求失败: " + e);
        }
    }

    private static void burnCpu() {
        long sum = 0;
        while (true) {
            sum++;
        }
    }
}
