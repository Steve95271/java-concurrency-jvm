package lab.c360;

import java.util.Set;

public record CustomerView(
        String id,
        String managerId,
        String manager,
        String interactions,
        String subscriptions,
        String reports,
        Set<String> degraded
) {
}