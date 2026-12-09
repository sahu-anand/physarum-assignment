package takehome.p2;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** Where traces are kept. The one query support needs is "this user, around this time". */
public interface TraceStore {

    void start(Trace.Header header);

    void append(Trace.HopRecord record);

    Optional<Trace> get(String traceId);

    /**
     * Requests by one user in a time window, oldest first. Replays are left out.
     * A real store needs an index on (user id, start time) for this.
     */
    List<Trace.Header> find(String userId, Instant from, Instant to);

    final class InMemory implements TraceStore {

        private final Map<String, Trace.Header> headers = new ConcurrentHashMap<>();
        private final Map<String, List<Trace.HopRecord>> hops = new ConcurrentHashMap<>();

        @Override
        public void start(Trace.Header header) {
            headers.put(header.traceId(), header);
            hops.put(header.traceId(), new CopyOnWriteArrayList<>());
        }

        @Override
        public void append(Trace.HopRecord record) {
            hops.get(record.traceId()).add(record);
        }

        @Override
        public Optional<Trace> get(String traceId) {
            Trace.Header header = headers.get(traceId);
            if (header == null) {
                return Optional.empty();
            }
            List<Trace.HopRecord> ordered = new ArrayList<>(hops.get(traceId));
            ordered.sort(Comparator.comparingInt(Trace.HopRecord::seq));
            return Optional.of(new Trace(header, List.copyOf(ordered)));
        }

        @Override
        public List<Trace.Header> find(String userId, Instant from, Instant to) {
            return headers.values().stream()
                    .filter(h -> !h.replay())
                    .filter(h -> h.userId().equals(userId))
                    .filter(h -> !h.startedAt().isBefore(from) && !h.startedAt().isAfter(to))
                    .sorted(Comparator.comparing(Trace.Header::startedAt))
                    .toList();
        }
    }
}
