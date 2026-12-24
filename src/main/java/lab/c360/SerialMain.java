package lab.c360;

public class SerialMain {
    public static void main(String[] args) {
        DownstreamClient http = new HttpDownstreamClient("http://localhost:9090");

        DownstreamClient timed = (service, id) -> {
            long start = System.nanoTime();
            try {
                return http.get(service, id);
            } finally {
                System.out.printf("%-14s %4d ms%n", service, elapsedMs(start));
            }
        };

        CustomerAggregator aggregator = new SerialAggregator(timed);

        long start = System.nanoTime();
        CustomerView view = aggregator.aggregate("C1001");
        System.out.printf("%-14s %4d ms%n", "total", elapsedMs(start));
        System.out.println(view);
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
