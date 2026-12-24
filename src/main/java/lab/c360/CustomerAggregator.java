package lab.c360;

public interface CustomerAggregator {
    CustomerView aggregate(String customerId);
}