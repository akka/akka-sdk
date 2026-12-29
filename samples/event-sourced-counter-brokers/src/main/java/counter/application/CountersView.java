package counter.application;

import akka.javasdk.annotations.Component;
import akka.javasdk.annotations.Consume;
import akka.javasdk.annotations.Query;
import akka.javasdk.view.TableUpdater;
import akka.javasdk.view.View;
import counter.domain.CounterEvent;
import counter.domain.CounterEvent.ValueIncreased;
import counter.domain.CounterEvent.ValueMultiplied;
import java.util.List;
import java.util.Optional;

// tag::not-idempotent-update[]
@Component(id = "counters")
public class CountersView extends View {

  public record CounterEntry(String name, int value) {}

  // end::not-idempotent-update[]

  public record CounterEntries(List<CounterEntry> counters) {}

  // tag::not-idempotent-update[]
  @Consume.FromEventSourcedEntity(CounterEntity.class)
  public static class CountersUpdater extends TableUpdater<CounterEntry> {

    public Effect<CounterEntry> onEvent(CounterEvent counterEvent) {
      var name = updateContext().eventSubject().get();
      var currentRow = rowState();
      var currentValue = Optional.ofNullable(currentRow).map(CounterEntry::value).orElse(0);
      return switch (counterEvent) {
        case ValueIncreased increased -> effects()
          .updateRow(new CounterEntry(name, currentValue + increased.value())); // <1>
        case ValueMultiplied multiplied -> effects()
          .updateRow(new CounterEntry(name, currentValue * multiplied.multiplier())); // <2>
      };
    }
  }

  // end::not-idempotent-update[]

  @Query("SELECT * AS counters FROM counters WHERE value > :value")
  public QueryEffect<CounterEntries> findByValueGreaterThan(int value) {
    return queryResult();
  }

  @Query("SELECT * AS counters FROM counters")
  public QueryEffect<CounterEntries> findAll() {
    return queryResult();
  }
  // tag::not-idempotent-update[]
}
// end::not-idempotent-update[]
