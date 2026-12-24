package lab.c360;

public interface DownstreamClient {
    String get(String service, String id) throws InterruptedException;
}
