package customer.application;

// tag::class[]

import akka.javasdk.annotations.Component;
import akka.javasdk.annotations.Consume;
import akka.javasdk.annotations.Query;
import akka.javasdk.view.TableUpdater;
import akka.javasdk.view.View;
import customer.domain.Customer;
import java.util.List;

@Component(id = "customers") // <1>
public class CustomersView extends View { // <2>

  public record Customers(List<Customer> customers) {}

  @Consume.FromKeyValueEntity(CustomerEntity.class) // <3>
  public static class CustomersUpdater extends TableUpdater<Customer> {} // <4>

  @Query("SELECT * AS customers FROM customers WHERE email = :email") // <5>
  public QueryEffect<Customers> getCustomersByEmail(String email) {
    return queryResult(); // <6>
  }

  @Query("SELECT * AS customers FROM customers WHERE name = :name") // <7>
  public QueryEffect<Customers> getCustomersByName(String name) {
    return queryResult();
  }

  // end::class[]

  // tag::in-cities[]
  @Query(
    """
    SELECT * AS customers
      FROM customers
      WHERE address.city = ANY(:cities)
    """
  )
  public QueryEffect<Customers> getCustomersInCities(List<String> cities) {
    return queryResult();
  }

  // end::in-cities[]

  // tag::stream[]
  @Query("SELECT * FROM customers WHERE address.city = :city")
  public QueryStreamEffect<Customer> streamCustomersInCity(String city) {
    return queryStreamResult();
  }

  // end::stream[]

  // tag::continuous-stream[]
  @Query(value = "SELECT * FROM customers WHERE address.city = :city", streamUpdates = true)
  public QueryStreamEffect<Customer> continuousCustomersInCity(String city) {
    return queryStreamResult();
  }

  // end::continuous-stream[]

  // tag::by-name-and-city[]
  public record QueryParams(String customerName, String city) {} // <1>

  @Query(
    """
    SELECT * FROM customers
    WHERE name = :customerName AND address.city = :city"""
  ) // <2>
  public QueryEffect<Customer> getCustomersByCityAndName(QueryParams queryParams) {
    return queryResult();
  }
  // end::by-name-and-city[]

  // tag::class[]
}
// end::class[]
