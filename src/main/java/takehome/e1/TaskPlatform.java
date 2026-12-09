package takehome.e1;

import java.util.List;
import java.util.Optional;

/**
 * The part of the existing task system that the graph feature calls. In ABCA this is
 * {@code createTaskCore} ({@code cdk/src/handlers/shared/create-task-core.ts}) and a read of
 * the task row. A graph node is created through the same door as any other task, so budget,
 * guardrail and concurrency checks still apply to it.
 */
public interface TaskPlatform {

    record CreateTaskRequest(String idempotencyKey, String ownerId, String repo, String description,
                             String baseBranch, List<String> mergeBranches, String graphId, String nodeId) { }

    /** {@code created} is false when the idempotency key was seen before and the first task is returned. */
    record CreatedTask(String taskId, boolean created) { }

    enum TaskStatus { COMPLETED, FAILED, CANCELLED, TIMED_OUT }

    /**
     * How a task ended.
     *
     * @param buildPassed null when the task ran no build
     * @param branch      the branch the task pushed
     */
    record TaskOutcome(String taskId, TaskStatus status, Boolean buildPassed, String branch) {
        /** COMPLETED only means "PR opened". A failed build still counts as a failure for dependents. */
        public boolean success() {
            return status == TaskStatus.COMPLETED && !Boolean.FALSE.equals(buildPassed);
        }
    }

    /** The platform refused the task, for example because the monthly budget is used up. */
    final class TaskRejectedException extends Exception {
        public TaskRejectedException(String reason) {
            super(reason);
        }
    }

    /** Must be idempotent on {@code idempotencyKey}. */
    CreatedTask create(CreateTaskRequest request) throws TaskRejectedException;

    /** The task's outcome if it has ended. Used by the sweep to catch a lost completion event. */
    Optional<TaskOutcome> terminalOutcome(String taskId);
}
