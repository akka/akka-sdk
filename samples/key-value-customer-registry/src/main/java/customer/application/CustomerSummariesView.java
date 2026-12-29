package customer.application;

// tag::class[]

import akka.javasdk.annotations.Component;
import akka.javasdk.annotations.Consume;
import akka.javasdk.annotations.DeleteHandler;
import akka.javasdk.annotations.Query;
import akka.javasdk.view.TableUpdater;
import akka.javasdk.view.View;
import customer.domain.Customer;
import java.util.List;

@Component(id = "customer-summaries")
public class CustomerSummariesView extends View {

  // tag::row[]
  public record CustomerSummary(
    String customerId,
    String name,
    String email,
    boolean deleted
  ) {
    CustomerSummary(String customerId, String name, String email) {
      this(customerId, name, email, false);
    }
    // end::row[]
    CustomerSummary asDeleted() {
      return new CustomerSummary(customerId, name, email, true);
    }
    // tag::row[]
  }

  // end::row[]

  // tag::delete[]
  @Consume.FromKeyValueEntity(CustomerEntity.class)
  public static class CustomerSummariesUpdater extends TableUpdater<CustomerSummary> { // <1>

    // end::delete[]
    public Effect<CustomerSummary> onUpdate(Customer customer) { // <2>
      return effects()
        .updateRow(
          new CustomerSummary(
            updateContext().eventSubject().get(),
            customer.name(),
            customer.email()
          )
        ); // <3>
    }

    // end::class[]
    // tag::delete[]
    // ...

    @DeleteHandler // <2>
    public Effect<CustomerSummary> onDelete() {
      return effects().updateRow(rowState().asDeleted()); // <3>
    }
    // tag::class[]
  }

  // end::delete[]

  @Query("SELECT * FROM customer_summaries WHERE name = :name AND deleted = false") // <4>
  public QueryEffect<CustomerSummary> getFirstCustomerSummary(String name) { // <5>
    return queryResult();
  }

  // end::class[]

  public record CustomerSummaries(List<CustomerSummary> customers) {}

  @Query(
    "SELECT * AS customers FROM customer_summaries WHERE name = :name AND deleted = false"
  )
  public QueryEffect<CustomerSummaries> getCustomerSummaries(String name) {
    return queryResult();
  }

  // tag::delete[]
  @Query("SELECT * AS customers FROM customer_summaries WHERE deleted = true") // <4>
  public QueryEffect<CustomerSummaries> getDeletedCustomerSummaries() {
    return queryResult();
  }

  // end::delete[]

  // tag::stream[]
  @Query("SELECT * FROM customer_summaries WHERE name = :name AND deleted = false")
  public QueryStreamEffect<CustomerSummary> getCustomerSummaryStream(String name) {
    return queryStreamResult();
  }

  // end::stream[]

  // tag::projection[]
  @Query(
    "SELECT customerId, name FROM customer_summaries WHERE name = :name AND deleted = false"
  ) // <1>
  public QueryEffect<CustomerSummary> getCustomerIdAndName(String name) {
    return queryResult(); // <2>
  }
  // end::projection[]

  // tag::class[]
}
// end::class[]
