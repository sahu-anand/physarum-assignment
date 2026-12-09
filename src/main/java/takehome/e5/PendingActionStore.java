package takehome.e5;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/** Storage for pending actions. The only write after creation is a conditional status change. */
public interface PendingActionStore {

    void create(PendingAction action);

    Optional<PendingAction> get(String id);

    /**
     * Apply {@code change} only if the current status is in {@code from}. Returns the new value,
     * or empty when the condition failed. Two approvers clicking at once: one wins.
     */
    Optional<PendingAction> transition(String id, Set<PendingAction.Status> from, UnaryOperator<PendingAction> change);

    List<PendingAction> withStatus(PendingAction.Status status);

    /** In-memory version. A real one is one table row per action with a conditional update. */
    final class InMemory implements PendingActionStore {

        private final Map<String, PendingAction> actions = new ConcurrentHashMap<>();

        @Override
        public void create(PendingAction action) {
            if (actions.putIfAbsent(action.id(), action) != null) {
                throw new IllegalStateException("action id already exists");
            }
        }

        @Override
        public Optional<PendingAction> get(String id) {
            return Optional.ofNullable(actions.get(id));
        }

        @Override
        public Optional<PendingAction> transition(String id, Set<PendingAction.Status> from,
                                                  UnaryOperator<PendingAction> change) {
            PendingAction[] written = new PendingAction[1];
            actions.computeIfPresent(id, (key, current) -> {
                if (!from.contains(current.status())) {
                    return current;
                }
                written[0] = change.apply(current);
                return written[0];
            });
            return Optional.ofNullable(written[0]);
        }

        @Override
        public List<PendingAction> withStatus(PendingAction.Status status) {
            List<PendingAction> out = new ArrayList<>();
            for (PendingAction a : actions.values()) {
                if (a.status() == status) {
                    out.add(a);
                }
            }
            return out;
        }

        /** Test hook: overwrite a row behind the service's back, as a bug or an attacker with table access could. */
        public void overwriteForTest(PendingAction action) {
            actions.put(action.id(), action);
        }
    }
}
