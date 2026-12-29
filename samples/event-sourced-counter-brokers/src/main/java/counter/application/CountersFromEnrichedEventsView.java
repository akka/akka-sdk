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

// Holds the same rows as CountersView. The documentation compares the idempotent updater
// below with the updater in CountersView, which is not idempotent.
@Component(id = "counters-from-enriched-events")
public class CountersFromEnrichedEventsView extends View {

  public record CounterEntry(String name, int value) {}

  public record CounterEntries(List<CounterEntry> counters) {}

  // tag::events-enrichment[]
  @Consume.FromEventSourcedEntity(CounterEntity.class)
  public static class CountersUpdater extends TableUpdater<CounterEntry> {

    public Effect<CounterEntry> onEvent(CounterEvent counterEvent) {
      var name = updateContext().eventSubject().get();
      return switch (counterEvent) {
        case ValueIncreased increased -> effects()
          .updateRow(new CounterEntry(name, increased.updatedValue())); // <1>
        case ValueMultiplied multiplied -> effects()
          .updateRow(new CounterEntry(name, multiplied.updatedValue())); // <1>
      };
    }
  }

  // end::events-enrichment[]

  @Query("SELECT * AS counters FROM counters WHERE value > :value")
  public QueryEffect<CounterEntries> findByValueGreaterThan(int value) {
    return queryResult();
  }

  @Query("SELECT * AS counters FROM counters")
  public QueryEffect<CounterEntries> findAll() {
    return queryResult();
  }
  // tag::events-enrichment[]
}
// end::events-enrichment[]
