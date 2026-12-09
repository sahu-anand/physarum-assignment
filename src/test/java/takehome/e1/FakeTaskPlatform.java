package takehome.e1;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Test double for the task system. Idempotent on the key, like the real create path,
 * and able to fail on demand so tests can stop a release half way.
 */
public final class FakeTaskPlatform implements TaskPlatform {

    private final Map<String, String> taskIdByKey = new ConcurrentHashMap<>();
    private final Map<String, CreateTaskRequest> requestByTaskId = new ConcurrentHashMap<>();
    private final Map<String, TaskOutcome> outcomes = new ConcurrentHashMap<>();
    private final List<String> createdOrder = new CopyOnWriteArrayList<>();
    private final AtomicInteger sequence = new AtomicInteger();
    private final AtomicInteger createCalls = new AtomicInteger();
    private final AtomicBoolean crashBeforeCreate = new AtomicBoolean();
    private final AtomicBoolean crashAfterCreate = new AtomicBoolean();
    private volatile String rejectReason;
    private volatile boolean staleIdempotencyRead;

    @Override
    public CreatedTask create(CreateTaskRequest request) throws TaskRejectedException {
        createCalls.incrementAndGet();
        if (rejectReason != null) {
            throw new TaskRejectedException(rejectReason);
        }
        if (crashBeforeCreate.compareAndSet(true, false)) {
            throw new IllegalStateException("simulated crash before the task was created");
        }
        if (staleIdempotencyRead && !taskIdByKey.containsKey(request.idempotencyKey())) {
            // Read, pause, write: two callers can both see "no task yet" and both create one.
            pause();
            String id = newTask(request);
            taskIdByKey.put(request.idempotencyKey(), id);
            return new CreatedTask(id, true);
        }
        boolean[] created = new boolean[1];
        String taskId = taskIdByKey.computeIfAbsent(request.idempotencyKey(), key -> {
            created[0] = true;
            String id = "task-" + sequence.incrementAndGet();
            requestByTaskId.put(id, request);
            createdOrder.add(id);
            return id;
        });
        if (crashAfterCreate.compareAndSet(true, false)) {
            throw new IllegalStateException("simulated crash after the task was created");
        }
        return new CreatedTask(taskId, created[0]);
    }

    @Override
    public Optional<TaskOutcome> terminalOutcome(String taskId) {
        return Optional.ofNullable(outcomes.get(taskId));
    }

    private String newTask(CreateTaskRequest request) {
        String id = "task-" + sequence.incrementAndGet();
        requestByTaskId.put(id, request);
        createdOrder.add(id);
        return id;
    }

    private static void pause() {
        try {
            Thread.sleep(20);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- controls for tests

    /**
     * Makes the idempotency check behave like ABCA's: a lookup on an eventually consistent index,
     * followed by a separate write. On its own that check does not stop two concurrent creators.
     */
    public void useStaleIdempotencyRead() {
        staleIdempotencyRead = true;
    }

    public void crashOnceBeforeCreate() {
        crashBeforeCreate.set(true);
    }

    public void crashOnceAfterCreate() {
        crashAfterCreate.set(true);
    }

    public void rejectEverything(String reason) {
        rejectReason = reason;
    }

    /** Ends a task and returns the outcome, as the stream event would carry it. */
    public TaskOutcome finish(String taskId, TaskStatus status, Boolean buildPassed) {
        CreateTaskRequest req = requestByTaskId.get(taskId);
        TaskOutcome outcome = new TaskOutcome(taskId, status, buildPassed, "agent/" + req.nodeId());
        outcomes.put(taskId, outcome);
        return outcome;
    }

    public TaskOutcome succeed(String taskId) {
        return finish(taskId, TaskStatus.COMPLETED, true);
    }

    // ---- observations

    public int tasksCreated() {
        return createdOrder.size();
    }

    public int createCalls() {
        return createCalls.get();
    }

    public List<CreateTaskRequest> requests() {
        List<CreateTaskRequest> out = new ArrayList<>();
        for (String id : createdOrder) {
            out.add(requestByTaskId.get(id));
        }
        return out;
    }

    public CreateTaskRequest requestFor(String nodeId) {
        return requests().stream().filter(r -> r.nodeId().equals(nodeId)).findFirst().orElseThrow();
    }

    public String taskIdFor(String nodeId) {
        return requestByTaskId.entrySet().stream()
                .filter(e -> e.getValue().nodeId().equals(nodeId))
                .map(Map.Entry::getKey).findFirst().orElseThrow();
    }
}
