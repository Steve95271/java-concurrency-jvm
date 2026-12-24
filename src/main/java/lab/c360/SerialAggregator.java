package lab.c360;

import java.util.Set;

public class SerialAggregator implements CustomerAggregator {

    private final DownstreamClient client;

    public SerialAggregator(DownstreamClient client) {
        this.client = client;
    }

    @Override
    public CustomerView aggregate(String customerId) {
        try {
            String managerId = client.get("profile", customerId);
            String manager = client.get("manager", managerId);
            String interactions = client.get("interactions", customerId);
            String subscriptions = client.get("subscriptions", customerId);
            String reports = client.get("reports", customerId);

            return new CustomerView(
                    customerId,
                    managerId,
                    manager,
                    interactions,
                    subscriptions,
                    reports,
                    Set.of()
            );

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DownstreamException("聚合被中断: " + customerId, e);
        }
    }
}
