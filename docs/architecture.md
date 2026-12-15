# Architecture

Setu is a single-process broker. A topic contains numbered partition logs; each partition assigns dense, monotonically increasing offsets to opaque byte-array records. Clients choose the topic, partition, and fetch offset. Ordering is per partition, with no global ordering across partitions.

This guide describes the implementation in the repository. [Core](../setu-core/README.md), [storage](../setu-storage/README.md), and [server](../setu-server/README.md) document the underlying contracts.

![Setu request path from Java clients through transport and broker partitions to FILE or IN_MEMORY storage, within a single broker process](media/architecture.svg)

## Module dependencies

Arrows show production Maven dependencies. Test-only dependencies and third-party libraries are omitted.

```mermaid
flowchart TD
    server[setu-server] --> core[setu-core]
    server --> client[setu-client]
    server --> security[setu-security]
    client --> core
    client --> security
    core --> storage[setu-storage]
    storage --> chronicle[OpenHFT Chronicle Queue]
```

`setu-server` depends on core, client, and security to assemble the standalone distribution; the client dependency is bundled for packaged examples and smoke tests. Core depends on storage because the broker owns partition logs and shares immutable payload types. Security is independent of the broker protocol and persistence. Integration tests and benchmarks exercise the production modules through public APIs and real sockets.

| Layer | Main types | Owns |
| --- | --- | --- |
| Client | `SetuClient`, `AsyncSetuClient` | Serialized exchanges per connection, bounded async pooling, correlation IDs, TLS hostname verification |
| Transport | `TcpServer`, `SelectorTcpServer`, `FramedConnectionHandler` | Connections, framing, buffer admission, write deadlines |
| Policy / dispatch | `SecuredRequestProcessor`, `BrokerRequestHandler` | Identity/ACL/quota checks and protocol-to-broker dispatch |
| Broker | `DefaultBroker` | Topics, partition lookup, explicit membership, acknowledgements, long-poll coordination |
| Log | `MessageLog`, `MessageLogs` | Logical offsets, immutable values, append/read interface |
| Durable engine | `GroupCommitMessageLog`, `ChronicleMessageLog`, `ChronicleFileSync` | Bounded write admission, Chronicle documents, force boundary, recovery |
| Memory engine | `InMemoryMessageLog`, `MemoryLogBudget` | Immutable chunk publication and accounted retained-memory admission |

Metadata persistence is split into `BrokerJournal` (generation I/O and locking), `BrokerCheckpoint` (versioned snapshot codec) and `ProducerLedger` (sequencing/fencing). Broker state lives in package-private types in the broker package. `DefaultBroker` owns request semantics and lock ordering. [Checkpoint publication](journal-checkpoints.md) preserves the latest producer results and committed group progress without retaining historical payloads indefinitely. The server's optional [operations endpoint](observability.md) exposes bounded metrics through a broker decorator; core and storage remain independent of HTTP.

## Request path

The blocking transport runs a virtual thread for each connection. The selector transport multiplexes plaintext sockets and dispatches requests to virtual threads, allowing one active request per connection. `SetuClient` synchronizes exchanges on each instance, with no pipelining. Independent instances run concurrently; `AsyncSetuClient` manages a bounded pool of these connections and a bounded request queue. Concurrent submissions do not imply ordered execution across connections, even for the same routing key. See [client selection](../setu-client/README.md#choosing-a-client).

```mermaid
flowchart TD
    socket[Socket bytes] --> length[Validate frame length]
    length --> admission{Request credit available?}
    admission -->|Yes| frame[Read privately owned frame]
    admission -->|No| reject[Structured rejection if possible; otherwise close]
    frame --> policy{Embedded secure listener?}
    policy -->|Yes| acl[Authenticated principal: exact ACL and quota checks]
    policy -->|No| decode[Decode and validate protocol]
    acl -->|Allowed| decode
    acl -->|Denied| error[Error response]
    decode --> broker[Execute broker operation]
    broker --> response[Reserve response credit and encode]
    error --> response
    response --> write[Write within total deadline]
    write --> release[Release transmission credit]
```

Secure connections complete the TLS handshake and certificate authentication before this frame-processing path. Quotas charge one message per request and its frame-body bytes; a produce batch is one quota message. [Command-to-permission mappings](../setu-server/README.md#request-authorization-contract) specify exact resource strings.

The protocol uses a four-byte big-endian body length followed by an 11-byte header: magic, request/response kind, command ID, and correlation ID. Every request then carries bounded `traceparent` and `tracestate` strings, with empty values when no trace context exists, followed by command fields. The codec validates lengths, UTF-8, command fields, and trailing bytes. Replies echo command and correlation and include a structured error code. [The wire reference](../setu-core/README.md#protocol) lists commands and limits; the codec is the field-order authority.

## Durable produce and recovery

```mermaid
sequenceDiagram
    participant C as SetuClient
    participant S as Server / dispatcher
    participant B as DefaultBroker
    participant G as GroupCommitMessageLog
    participant Q as ChronicleMessageLog
    participant D as Local storage
    C->>S: PRODUCE_BATCH(topic, partition, values)
    S->>B: Validated request
    B->>G: Append immutable values
    G->>G: Reserve bounded queue credit
    G->>Q: Append adjacent admitted requests as a group
    Q->>D: Write documents and native indexes
    Q->>D: Force touched queue files and roll metadata
    D-->>Q: Force completes
    Q->>Q: Publish committed boundary
    Q-->>G: Logical offsets
    G-->>B: Durability result
    B-->>S: First assigned offset
    S-->>C: Success with matching correlation ID
```

Each partition has one broker owner, an exclusive lock, daily rolled `.cq4` files, and `metadata.cq4t`. Logical Setu offsets are independent of Chronicle's physical indexes. A sparse in-memory index maps document offsets to physical positions. Optional age-based retention checkpoints the first retained logical offset and physical index before deleting completed daily files. Cleanup serializes with appends and reads, closes native mappings and force channels, deletes the expired prefix, then reopens the queue. The newest populated cycle remains as an offset anchor, including on idle partitions. Recovery resumes from the checksummed checkpoint, ignoring any obsolete files left by an interrupted deletion.

The writer admits up to 32 MiB and 1,024 outstanding requests per partition, including active flushing. Adjacent requests share append/force work. Groups linger up to 250 microseconds; 256 KiB of accounted work triggers flushing. Accepted requests drain on close.

Success follows the local OS force boundary for all touched payload, native index/header, and roll metadata files. Linux uses full metadata forcing initially and after file-size changes, and data-only forcing for same-size writes. Other platforms use a scoped mapped-file force followed by a full channel force. Reads of the previously committed prefix can proceed during forcing. See [durability details](../setu-storage/README.md#durability-and-recovery).

On restart, Setu discovers topics and partitions, validates committed documents and dense offsets, and rebuilds its sparse index. Incomplete native documents do not consume recovered offsets. Malformed committed data fails startup. Append failure poisons subsequent operations until reopen. A failed or lost reply can follow a successful write, so retries can duplicate records.

## Consumer lifecycle

![Offsets are ordered independently in each partition; processing records zero and one advances acknowledgement to next offset two](media/partition-offsets.svg)

Explicit membership records per-member progress. Opt-in FILE managed groups assign partitions, rebalance on join/leave/expiry and reject stale generation/ownership on fetch and commit. File brokers force membership changes and acknowledgements into `@consumer-state/` and recover them on restart. Explicit members query `FETCH_OFFSET`; managed members query `GROUP_ASSIGNMENT`. Leave and expiry remove explicit member progress but preserve managed group offsets. Memory metadata remains volatile. See [managed groups and transactions](transactions.md).

```mermaid
stateDiagram-v2
    [*] --> Unregistered
    Unregistered --> Joined: JOIN_GROUP
    Joined --> Reading: FETCH
    Reading --> Reading: FETCH / HEARTBEAT
    Reading --> Joined: Acknowledge next processed offset
    Joined --> Joined: HEARTBEAT
    Joined --> Unregistered: LEAVE_GROUP / inactivity timeout
    Reading --> Unregistered: LEAVE_GROUP / acknowledgement or inactivity timeout
    Unregistered --> Joined: Rejoin
```

File members start at zero; memory members start at the current partition end. Acknowledgements advance to the next offset after processing and cannot acknowledge records the member has not fetched. Fetch supports an optional wait of up to 30 seconds. Append, expiry, timeout, and shutdown can wake waiting readers.

In memory mode, retained prefixes are reclaimed through the slowest registered member across groups. Leaving or expiry removes that retention claim. When no members remain, records can be reclaimed immediately, including after append. Join before producing records that must be consumed. Logical offsets keep increasing after reclamation.

Consumer metadata defaults to 10,000 active members and 100,000 summed partition memberships. Group/member IDs are bounded to 4 KiB UTF-8. Explicit membership owns its acknowledged offsets; managed groups retain partition offsets after members depart. Separate admission limits bound retained managed groups and their partition offsets. Memberless commits validate the boundary without retaining state.

Maintenance checks consumer deadlines every 10 ms. The defaults are 30 seconds for outstanding acknowledgements and 60 seconds of inactivity. Expired consumers must rejoin. Timed memory expiry can additionally discard old records regardless of progress; it is disabled by default and can yield `OFFSET_OUT_OF_RANGE`.

## Ownership and backpressure

Public byte-array APIs defensively copy values. Internally, immutable privately owned frames can be shared between codec, storage, and fetch responses. A small retained slice may keep a whole backing frame alive. Memory snapshots remain valid after log reclamation or closure.

| Boundary | Admission / failure |
| --- | --- |
| Request buffers | Shared server credit before body allocation; rejection or connection closure |
| Response buffers | Credit before fetch materialization/encoding, held through transmission |
| Memory log | Whole-batch reservation; rejection leaves records and offsets unchanged |
| File writer | Bounded outstanding requests/bytes, including active flush |
| Secure request | Exact ACL check, then atomic request/byte quota consumption |
| Consumer metadata | Atomic member and summed partition membership admission; capacity released on leave/expiry |
| Incomplete request / TLS setup | Absolute frame/setup deadlines close stalled or trickling peers and release credit |
| Slow socket reader | Disconnect after the total reply-write deadline |

Log/write-queue saturation returns `QUOTA_EXCEEDED`. Buffer exhaustion also uses that error when request identity and reply credit permit a response; otherwise the server closes the connection. These budgets account for selected allocations, rather than enforcing a whole-process memory cap. Native mappings, indexes, and retained snapshots need separate headroom.

## Persistence boundaries

| State | `FILE` restart | `IN_MEMORY` restart |
| --- | --- | --- |
| Topics, partitions, records | Recovered from the data root | Lost |
| Active memberships and member acknowledged offsets | Recovered from the consumer journal with fresh inactivity deadlines | Lost |
| ACL grants and quota registrations | Recreated by embedding application | Recreated by embedding application |
| Connections, in-flight fetches, waiters | Lost | Lost |

New durable documents validate CRC32C checksums; legacy documents lack this protection. FILE producer sequencing deduplicates the latest batch per producer/partition; one journaled transaction couples one output batch with one input progress advancement. An exclusive transaction gate hides intermediate output/progress; recovery completes committed journal entries before serving requests. External effects are outside this boundary. Replication, automatic failover and multi-output-partition transactions are not implemented. [Operations](operations.md) explains shutdown, recovery, and migration; [benchmarks](../setu-benchmark/README.md) explains what performance results establish.
