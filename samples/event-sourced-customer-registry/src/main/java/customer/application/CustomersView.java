package customer.application;

// tag::class[]

import akka.javasdk.annotations.Component;
import akka.javasdk.annotations.Consume;
import akka.javasdk.annotations.Query;
import akka.javasdk.annotations.SnapshotHandler;
import akka.javasdk.view.TableUpdater;
import akka.javasdk.view.View;
import customer.domain.Customer;
import customer.domain.CustomerEntries;
import customer.domain.CustomerEntry;
import customer.domain.CustomerEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Component(id = "customers") // <1>
public class CustomersView extends View {

  private static final Logger logger = LoggerFactory.getLogger(CustomersView.class);

  @Consume.FromEventSourcedEntity(CustomerEntity.class)
  public static class CustomersUpdater extends TableUpdater<CustomerEntry> { // <2>

    // end::class[]
    // tag::snapshot[]
    @SnapshotHandler
    public Effect<CustomerEntry> onSnapshot(Customer snapshot) {
      logger.info("onSnapshot [{}]", snapshot);
      return effects()
        .updateRow(new CustomerEntry(snapshot.email(), snapshot.name(), snapshot.address()));
    }

    // end::snapshot[]
    // tag::class[]

    public Effect<CustomerEntry> onEvent(CustomerEvent event) { // <3>
      logger.info("onEvent [{}]", event);
      return switch (event) {
        case CustomerEvent.CustomerCreated created -> effects()
          .updateRow(new CustomerEntry(created.email(), created.name(), created.address()));
        case CustomerEvent.NameChanged nameChanged -> effects()
          .updateRow(rowState().withName(nameChanged.newName()));
        case CustomerEvent.AddressChanged addressChanged -> effects()
          .updateRow(rowState().withAddress(addressChanged.address()));
      };
    }
  }

  @Query("SELECT * AS customers FROM customers WHERE name = :name") // <4>
  public QueryEffect<CustomerEntries> getCustomersByName(String name) {
    return queryResult();
  }

  @Query("SELECT * AS customers FROM customers WHERE email = :email")
  public QueryEffect<CustomerEntries> getCustomersByEmail(String email) {
    return queryResult();
  }

  // end::class[]

  @Query(value = "SELECT * FROM customers WHERE email = :email", streamUpdates = true)
  public QueryStreamEffect<CustomerEntry> streamCustomersByEmail(String email) {
    return queryStreamResult();
  }
  // tag::class[]
}
// end::class[]
