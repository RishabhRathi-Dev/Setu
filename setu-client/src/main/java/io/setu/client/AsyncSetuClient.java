package io.setu.client;

import io.setu.core.protocol.AcknowledgementMode;
import io.setu.core.protocol.BrokerRequest;
import io.setu.core.protocol.BrokerResponse;
import io.setu.core.protocol.Command;
import io.setu.core.protocol.ConsumerCommit;
import io.setu.core.protocol.ErrorCode;
import io.setu.core.protocol.ProducerIdentity;
import io.setu.core.protocol.RequestOptions;
import io.setu.storage.log.MessageValue;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

public final class AsyncSetuClient implements AutoCloseable {

    private final ConnectionFactory connectionFactory;
    private final ThreadPoolExecutor executor;
    private final int readRetries;
    private final Semaphore submissions;
    private final ThreadLocal<SetuClient> local = new ThreadLocal<>();
    private final Set<SetuClient> connections = ConcurrentHashMap.newKeySet();
    private final Set<CompletableFuture<BrokerResponse>> pending = ConcurrentHashMap.newKeySet();
    private final Map<String, Integer> partitionCounts = new ConcurrentHashMap<>();
    private volatile boolean closed;

    public AsyncSetuClient(ConnectionFactory connectionFactory, int connectionCount, int queuedRequests, int readRetries) {
        this.connectionFactory = Objects.requireNonNull(connectionFactory, "connectionFactory");
        if (connectionCount < 1 || connectionCount > 1024 || queuedRequests < 1 || readRetries < 0 || readRetries > 10)
            throw new IllegalArgumentException("connections must be 1..1024, queue positive, and readRetries 0..10");
        this.readRetries = readRetries;
        if (queuedRequests > Integer.MAX_VALUE - connectionCount)
            throw new IllegalArgumentException("Total request capacity exceeds the integer range");
        int capacity = connectionCount + queuedRequests;
        submissions = new Semaphore(capacity);
        // Even idle workers receive tasks via the queue. Let the semaphore alone bound admission
        // so scheduling delays cannot reject a request after we have copied its payload.
        executor = new ThreadPoolExecutor(connectionCount, connectionCount, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity), Thread.ofVirtual().name("setu-async-", 0).factory());
    }

    public CompletableFuture<BrokerResponse> request(BrokerRequest request) {
        Objects.requireNonNull(request, "request");
        return submit(() -> operation(request));
    }

    private ClientTask operation(BrokerRequest request) {
        return cancelled -> exchange(client -> client.request(request), retryable(request.command()), cancelled);
    }

    private CompletableFuture<BrokerResponse> submit(Supplier<ClientTask> prepare) {
        if (closed) return CompletableFuture.failedFuture(new IOException("Client is closed"));
        // Reserve before taking a payload snapshot: overload must not copy batches that cannot be queued.
        if (!submissions.tryAcquire())
            return CompletableFuture.failedFuture(new RejectedExecutionException("Client queue is full"));
        ClientTask operation;
        try { operation = prepare.get(); }
        catch (RuntimeException | Error failure) { submissions.release(); throw failure; }
        var submissionContext = io.opentelemetry.context.Context.current();
        var future = new CompletableFuture<BrokerResponse>();
        Runnable task = () -> {
            try (var scope = submissionContext.makeCurrent()) {
                BrokerResponse response;
                try {
                    if (future.isDone()) return;
                    response = operation.run(future::isDone);
                } finally {
                    // Completion can immediately submit the next request on this worker.
                    submissions.release();
                }
                future.complete(response);
            }
            catch (IOException | RuntimeException failure) { future.completeExceptionally(failure); }
        };
        pending.add(future);
        future.whenComplete((response, failure) -> {
            pending.remove(future);
            // Only a successful removal transfers responsibility for the permit from the worker.
            if (future.isCancelled() && executor.remove(task)) submissions.release();
        });
        if (closed) {
            submissions.release();
            future.completeExceptionally(new IOException("Client is closed"));
            return future;
        }
        try {
            executor.execute(task);
        } catch (RejectedExecutionException failure) {
            submissions.release();
            future.completeExceptionally(failure);
        }
        return future;
    }

    public CompletableFuture<BrokerResponse> produce(String topic, int partition, byte[] value) {
        return submit(() -> operation(new BrokerRequest(0, Command.PRODUCE, topic, partition, -1, -1,
                value, 0, null, null)));
    }

    /** Copies the batch before scheduling and returns its first offset. Ordinary writes are never retried. */
    public CompletableFuture<BrokerResponse> produceBatch(String topic, int partition, List<byte[]> values) {
        return submit(() -> {
            List<byte[]> snapshot = List.copyOf(values).stream().map(byte[]::clone).toList();
            return cancelled -> exchange(client -> client.produceBatch(topic, partition, snapshot), false, cancelled);
        });
    }

    public CompletableFuture<BrokerResponse> produceIdempotent(String topic, int partition,
            List<byte[]> values, ProducerIdentity producer) {
        return submit(() -> operation(new BrokerRequest(0, Command.PRODUCE_IDEMPOTENT, topic, partition, -1, -1,
                null, 0, null, null, values).withOptions(new RequestOptions(
                producer, null, AcknowledgementMode.DURABLE, -1))));
    }

    public CompletableFuture<BrokerResponse> transact(String topic, int partition, List<byte[]> values,
            ProducerIdentity producer, ConsumerCommit commit) {
        return submit(() -> operation(new BrokerRequest(0, Command.TRANSACT, topic, partition, -1, -1,
                null, 0, null, null, values).withOptions(new RequestOptions(
                producer, commit, AcknowledgementMode.DURABLE, -1))));
    }

    public CompletableFuture<BrokerResponse> produce(String topic, String key, byte[] value) {
        Objects.requireNonNull(key, "key");
        return submit(() -> {
            var payload = MessageValue.copyOf(value);
            Integer count = partitionCounts.get(topic);
            return cancelled -> produceRouted(topic, key, payload, count, cancelled);
        });
    }

    private BrokerResponse produceRouted(String topic, String key, MessageValue payload, Integer count,
                                         BooleanSupplier cancelled) throws IOException {
        if (count == null) {
            var response = exchange(SetuClient::metadata, true, cancelled);
            if (response.errorCode() != ErrorCode.NONE)
                return BrokerResponse.error(0, Command.PRODUCE, response.errorCode(), response.errorMessage());
            count = response.topics().get(topic);
            if (count == null)
                return BrokerResponse.error(0, Command.PRODUCE, ErrorCode.UNKNOWN_TOPIC, "Unknown topic: " + topic);
            partitionCounts.putAll(response.topics());
        }
        // The lookup and write share one admission slot, but only the lookup may be retried.
        var request = new BrokerRequest(0, Command.PRODUCE, topic, Math.floorMod(key.hashCode(), count),
                -1, -1, payload, 0, null, null, List.of(), 0);
        return exchange(client -> client.request(request), false, cancelled);
    }

    private static boolean retryable(Command command) {
        return command == Command.METADATA || command == Command.FETCH || command == Command.FETCH_OFFSET
                || command == Command.GROUP_ASSIGNMENT || command == Command.PRODUCE_IDEMPOTENT
                || command == Command.TRANSACT;
    }

    private BrokerResponse exchange(ClientOperation operation, boolean retryable, BooleanSupplier cancelled) throws IOException {
        for (int attempt = 0; ; attempt++) {
            if (closed) throw new IOException("Client is closed");
            if (cancelled.getAsBoolean()) throw new CancellationException();
            SetuClient client = local.get();
            try {
                if (client == null) {
                    client = Objects.requireNonNull(connectionFactory.connect(), "connected client");
                    connections.add(client);
                    local.set(client);
                    if (closed) throw new IOException("Client is closed");
                    if (cancelled.getAsBoolean()) throw new CancellationException();
                }
                return operation.exchange(client);
            } catch (IOException | RuntimeException failure) {
                if (client != null) {
                    // Wire failures invalidate the connection. A local encoding error leaves it usable.
                    if (!closed && !client.isClosed()) throw failure;
                    try { discard(client); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                }
                if (!(failure instanceof IOException) || !retryable || attempt >= readRetries) throw failure;
            }
        }
    }

    private void discard(SetuClient client) throws IOException {
        local.remove();
        connections.remove(client);
        client.close();
    }

    @Override public void close() throws IOException {
        closed = true;
        executor.shutdownNow();
        pending.forEach(future -> future.completeExceptionally(new IOException("Client is closed")));
        IOException failure = null;
        for (SetuClient client : connections) {
            try { client.close(); }
            catch (IOException error) {
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
            }
        }
        connections.clear();
        if (failure != null) throw failure;
    }
}
