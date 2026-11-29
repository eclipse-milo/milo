# Reverse Connect Architecture

OPC UA Reverse Connect (Part 6, Section 7.1.3) inverts the normal connection
direction: the **server** opens a TCP connection to a **client** that is
listening, then the client drives the rest of the OPC UA handshake as usual.
This lets servers behind firewalls or NAT reach clients in a DMZ or IT network
through outbound connections firewalls permit.

Milo's implementation is built around two SDK-level managers — one per side —
that own listener bookkeeping, target scheduling, retry policy, candidate
matching, and lifecycle observability. The transport layers stay thin: they own
exactly the bytes-on-wire steps unique to reverse connect (the `ReverseHello`
write on the server, the inbound listener and `ReverseHello` decode on the
client) and hand off to the standard UASC pipeline as soon as the protocol
allows. A separate "discovery-first" helper is provided so applications can
accept connections from servers whose endpoints are not known in advance.

**Specification references** (all links target OPC UA v1.05):

- [Part 6 Section 7.1 — Connection Protocol](https://reference.opcfoundation.org/Core/Part6/v105/docs/7)
- [Part 6 Section 7.1.3 — Establishing a Connection](https://reference.opcfoundation.org/Core/Part6/v105/docs/7.1.3)
- [Part 2 Section 6.14 — Reverse Connect Security](https://reference.opcfoundation.org/Core/Part2/v105/docs/6.14)
- [Part 7 — Profiles](https://reference.opcfoundation.org/Core/Part7/v105/docs) (Section 6.6.5 "Reverse Connect Server Facet" and Section 6.6.75 "Reverse Connect Client Facet" — the OPC Foundation reference site does not currently expose deep links into Part 7's facet catalog)

* * *

## Table of Contents

1. [Protocol Overview](#1-protocol-overview)
2. [Architecture Overview](#2-architecture-overview)
3. [Component Inventory](#3-component-inventory)
4. [Client-Side Architecture](#4-client-side-architecture)
5. [Server-Side Architecture](#5-server-side-architecture)
6. [Session Integration](#6-session-integration)
7. [Configuration Reference](#7-configuration-reference)
8. [Testing](#8-testing)
9. [Key Design Decisions](#9-key-design-decisions)

* * *

## 1. Protocol Overview

### 1.1 Handshake Sequence

```mermaid
sequenceDiagram
    participant S as Server
    participant C as Client (listening)

    S->>C: TCP SYN (server dials client listener)
    S->>C: ReverseHello (ServerUri + EndpointUrl)
    C->>S: Hello (EndpointUrl echoed from RHE)
    S->>C: Acknowledge
    C->>S: OpenSecureChannel Request
    S->>C: OpenSecureChannel Response
    C->>S: CreateSession / ActivateSession
    Note over S,C: Normal OPC UA from here
```

After the `ReverseHello` + `Hello` exchange, all subsequent messages traverse
the same UASC pipeline as a normal forward connection. From `Acknowledge`
onwards the channel is indistinguishable on the wire from a client-initiated
connection.

### 1.2 ReverseHello Message

The `ReverseHello` (RHE) is a UA-TCP Connection Protocol message (Part 6,
Section 7.1.2.6). The body is two UA-Binary `String` fields after the standard
8-byte UACP header:

```
[52 48 45 46]                 MessageType "RHE" + Chunk "F"
[MessageSize: UInt32 LE]      Total message length including header
[ServerUri length: Int32 LE]  OPC UA String length prefix (-1 = null)
[ServerUri bytes: UTF-8]      Server's ApplicationUri (max 4096 bytes)
[EndpointUrl length: Int32 LE]
[EndpointUrl bytes: UTF-8]    Server's endpoint URL (max 4096 bytes)
```

Both string fields are nullable (`length == -1`) and capped at 4096 UTF-8
bytes per Part 6. `ReverseHelloMessage.MAX_STRING_LENGTH = 4096` enforces the
limit at both encode (`IllegalArgumentException`) and decode
(`Bad_EncodingLimitsExceeded`). The decoder also rejects truncated headers
(`Bad_DecodingError`) and oversized lengths that exceed the readable buffer.

### 1.3 Three Distinct URLs

| Concept | Owner | Purpose |
| --- | --- | --- |
| **Client Listener URL** (`opc.tcp://client:port`) | Client | TCP address the client listens on; configured in the server's target |
| **ServerUri** (in RHE) | Server | Server's `ApplicationUri`; used as a routing/admission hint by the client verifier |
| **EndpointUrl** (in RHE) | Server | Server's OPC UA endpoint URL; echoed by the client in `Hello` and used for endpoint lookup |

Both fields in the `ReverseHello` are **routing hints only**. Identity is
authenticated downstream in the normal certificate, endpoint, and `CreateSession`
validation flow. The implementation enforces this distinction in several
places (`ReverseHelloVerifier`, `ReverseConnectEndpointSelector`,
`ReverseConnectProductionSelectors`) and the client-side `package-info.java`
states it explicitly.

### 1.4 Idle-Connection Invariant

OPC 10000-6 §7.1.3 requires a server configured for reverse connect to
"maintain at least one open socket without an active Session" toward each
client it connects to. Table 78 makes this concrete: once a SecureChannel is
established on a socket, or a SecureChannel closes, the server creates a new
socket unless one without an active SecureChannel already exists. The server
may wait before it dials again only when the client reports an error, or when
the client closes a socket before sending `Hello`.

Milo's `ReverseConnectTargetManager` applies one rule to each target. While
the manager is running and the target is enabled and not paused: if none of
the target's sockets is `DIALING`, `AWAITING_HELLO` or `NEGOTIATING` (Section
5.1), and no timer holds the next dial, the target dials now. So:

- while a client's Session is active, the target holds a spare socket, which
  the client may park until it needs it;
- at most one socket per target is between its dial and its first
  `OpenSecureChannel`, so a client that stalls after `Hello` cannot make the
  server pile up sockets. The stack closes a reverse socket whose first
  `OpenSecureChannel` does not arrive in time (Section 5.3), and the target
  then dials again;
- after a failed connect, a client `ErrorMessage`, or a close before `Hello`,
  the target's `ReverseConnectRetryPolicy` sets the delay before the next
  dial;
- every automatic dial, including one after a retry delay, then passes a
  pacer, which lets four dials through at once and then one per
  `min(1 s, registrationPeriod)`, so neither a client that fails every
  handshake nor a policy with short delays can drive a tight dial loop.

### 1.5 Discovery-First Pattern

For first-time connections the client typically does not know the server's
endpoint descriptions ahead of time. The implementation supports two flows:

1. **Discovery-first helper** (`DiscoveryFirstReverseConnectClient`) — claims
   the first matching reverse connection, opens a `SecurityPolicy.None`
   `SecureChannel`, calls `GetEndpoints`, tears down the discovery channel,
   selects an endpoint, and returns an `OpcUaClient` configured to wait for a
   *later* matching reverse connection for the production Session.
2. **Standalone discovery** (`DiscoveryClient.getEndpoints(connection)`) —
   consumes one pre-claimed `ReverseConnectConnection` for `GetEndpoints` and
   tears down the channel without retaining a client. Suitable for
   persist-and-reuse workflows where endpoint info is saved and the second
   stage is established later.

Both flows rely on the server's idle-connection invariant: the server dials
a spare as soon as the discovery SecureChannel is established, so pass 2
usually finds its socket already waiting.

### 1.6 Retry Behavior

Two retry regimes coexist, independent and on different sides:

- **Server target retries** (this feature) — driven by
  `ReverseConnectTargetManager` and `ReverseConnectRetryPolicy`. Consulted
  after an attempt ends `FAILED` (a failed connect, or a close before
  `Hello`) or `CLIENT_ERROR` (the client wrote an `ERR/F` instead of
  `HEL/F`). A socket that closes after `Hello` is redialed without consulting
  the policy, subject only to the pacer (Section 1.4). Stock policies:
  `registrationPeriod()` (constant cadence equal to the target's configured
  registration period) and `fixedDelay(UInteger)`. There is no built-in
  exponential backoff; custom policies can branch on `event.state()` and
  `event.statusCode()` to implement one.
- **Client SessionFsm reactivation** (unchanged from forward connect) —
  exponential backoff capped at 16 seconds, applied to session
  re-creation/reactivation after `ConnectionLost`, keep-alive failure, or
  service fault. Reset on entering `Active`.

The two regimes are independent because they operate on different concerns:
the server retries the outbound TCP attempt, while the client retries the OPC
UA session over whatever channel is currently usable.

* * *

## 2. Architecture Overview

The implementation spans three layers on each side. The protocol layer
(stack-core) is shared between client and server. Each transport layer owns
the Netty plumbing unique to its direction. The SDK layer owns lifecycle,
registration, policy, observability, and the public API.

### 2.1 Client Side

```mermaid
flowchart TD
    subgraph sdk["SDK (sdk-client/reverse)"]
        Mgr[ReverseConnectManager<br/>listener + candidate FSM]
        Acc[ReverseConnectAcceptor<br/>dynamic dispatch]
        DFC[DiscoveryFirstReverseConnectClient<br/>two-pass helper]
        SelV[Verifier / Selectors]
        Session[SessionFsm<br/>consumes SPIs below]
    end

    subgraph spi["Transport SPIs (transport/client)"]
        CSO[ChannelStateObservable]
        CCP[CurrentChannelProvider]
    end

    subgraph transport["Transport (transport/client/tcp)"]
        RTx[ReverseTcpClientTransport<br/>implements both SPIs]
        Init[OpcTcpClientChannelInitializer]
        Ack[UascClientAcknowledgeHandler]
    end

    subgraph protocol["Protocol (stack-core)"]
        RHE[ReverseHelloMessage<br/>TcpMessageDecoder.decodeReverseHello]
    end

    sdk --> spi
    spi --> transport
    transport --> protocol
    Mgr -.->|decodes RHE on accepted child channels| RHE
    Session -.->|listens for connected/disconnected| CSO
    Session -.->|probes / force-closes current channel| CCP
```

The Transport SPIs row is the architectural seam introduced by this work:
`SessionFsm` depends only on those two interfaces, not on any concrete
transport type, so any transport that implements them (forward or reverse)
participates in the same connection-loss and recovery logic. See
Section 4.6 and Section 6.

### 2.2 Server Side

```mermaid
flowchart TD
    subgraph sdk["SDK (sdk-server/reverse)"]
        TM[ReverseConnectTargetManager<br/>serial lane + socket records]
        T[ReverseConnectTarget<br/>+ Handle + Snapshot + RetryPolicy]
        SC[OpcUaServer integration]
    end

    subgraph transport["Transport (transport/server/tcp)"]
        Con[OpcTcpServerReverseConnector<br/>outbound dialer]
        Att[OpcTcpServerReverseConnectAttempt<br/>per-attempt FSM]
        Resp[OpcTcpServerReverseConnectResponseHandler<br/>HEL/ERR dispatch]
        Init[OpcTcpServerChannelInitializer<br/>initializeReverseChannel]
        Hello[UascServerHelloHandler]
    end

    subgraph protocol["Protocol (stack-core)"]
        RHE[ReverseHelloMessage<br/>TcpMessageEncoder.encode]
    end

    sdk --> transport
    transport --> protocol
    Con -.->|writes RHE| RHE
```

### 2.3 Runtime Data Flow

**Client side.** The application starts a `ReverseConnectManager`, which binds
one or more Netty `ServerBootstrap` listeners. When a server opens an inbound
TCP connection, the listener's child handler installs a `ReverseHelloHandler`
(private inner class of `ReverseConnectManager`) that decodes the first
message and checks that it is an `RHE/F`. The configured
`ReverseHelloVerifier` then runs on the manager's callback executor. If it
accepts, the candidate enters a `PENDING` state and is offered to registered
`ReverseConnectSelector`s; the first match claims the channel and produces a
`ReverseConnectConnection` (a handoff object wrapping the raw Netty channel).

A `ReverseTcpClientTransport` consumes the `ReverseConnectConnection`,
attaches the standard UASC pipeline through
`OpcTcpClientChannelInitializer.initializeConnectedChannel`, and completes its
handshake. From the perspective of `SessionFsm`, the transport behaves
identically to a forward-connect transport — connection-state events flow
through the new `ChannelStateObservable` SPI rather than a direct dependency
on `ChannelFsm`.

**Server side.** The application registers `ReverseConnectTarget`s with the
`ReverseConnectTargetManager`, either through `OpcUaServerConfig.builder()` at
construction time or through `OpcUaServer.addReverseConnectTarget(...)` at
runtime. After `OpcUaServer.startup()`, the manager dials each schedulable
target: it records a socket for the dial and calls
`OpcTcpServerTransport.connectReverse(parameters)` on the server executor,
which delegates to a lazily-created `OpcTcpServerReverseConnector` (see
Section 5.5). The connector builds a fresh Netty `Bootstrap`, dials the
client, encodes and writes a `ReverseHello`, installs
`OpcTcpServerReverseConnectResponseHandler` followed by the standard
`UascServerHelloHandler`, and reports state transitions through an
`OpcTcpServerReverseConnectAttemptObserver`.

When the client's `HEL/F` arrives, the response handler removes itself,
forwards the retained Hello buffer into `UascServerHelloHandler`, and reports
`HANDOFF`. From that point the channel is on the normal server UASC pipeline.
The manager moves the socket to `NEGOTIATING`, learns from
`attempt.secureChannelFuture()` when the first `OpenSecureChannel` completes,
and from `attempt.closeFuture()` when the socket has closed. Each of those
moments applies the rule from Section 1.4.

* * *

## 3. Component Inventory

### 3.1 New Files (Protocol Layer)

| File | Purpose |
| --- | --- |
| `stack-core/.../channel/messages/ReverseHelloMessage.java` | RHE value class, encode/decode, 4096-byte field cap |
| `stack-core/.../channel/messages/MessageType.java` | RHE enum value added at ordinal 6, which is the historic position preserved by `MessageTypeTest.testExistingMessageTypeOrdinalsRemainStable`. (The declaration order in the source file does not by itself imply an ordinal — the pinning test is the contract.) |
| `stack-core/.../channel/messages/TcpMessageDecoder.java` | Added `decodeReverseHello(ByteBuf)` |
| `stack-core/.../channel/messages/TcpMessageEncoder.java` | Added `encode(ReverseHelloMessage)` overload |
| `stack-core/.../channel/messages/package-info.java` | Package-level documentation |

### 3.2 New Files (Client Transport)

| File | Purpose |
| --- | --- |
| `transport/.../client/ChannelStateObservable.java` | Transport SPI for connection-state transitions |
| `transport/.../client/CurrentChannelProvider.java` | Transport SPI for synchronous channel access |
| `transport/.../client/tcp/OpcTcpClientChannelInitializer.java` | Shared client UASC pipeline installer (outbound and connected paths) |

Modified: `AbstractUascClientTransport`, `OpcTcpClientTransport`,
`UascClientAcknowledgeHandler` (added 5-arg constructor with
`Supplier<String> endpointUrlSupplier`).

### 3.3 New Files (Server Transport)

| File | Purpose |
| --- | --- |
| `transport/.../server/tcp/OpcTcpServerReverseConnector.java` | Reusable outbound dialer (lazy in `OpcTcpServerTransport`) |
| `transport/.../server/tcp/OpcTcpServerReverseConnectAttempt.java` | Per-attempt state holder + `channelFuture` + `secureChannelFuture` + `closeFuture` |
| `transport/.../server/tcp/OpcTcpServerReverseConnectAttemptEvent.java` | Immutable transition event |
| `transport/.../server/tcp/OpcTcpServerReverseConnectAttemptObserver.java` | Functional observer for attempt transitions |
| `transport/.../server/tcp/OpcTcpServerReverseConnectAttemptState.java` | Attempt state enum (9 values, 5 terminal) |
| `transport/.../server/tcp/OpcTcpServerReverseConnectParameters.java` | Immutable input record for one attempt |
| `transport/.../server/tcp/OpcTcpServerReverseConnectResponseHandler.java` | `HEL/F` vs `ERR/F` discriminator after RHE |
| `transport/.../server/tcp/OpcTcpServerChannelInitializer.java` | Shared server UASC pipeline installer (passive and reverse paths) |
| `transport/.../server/tcp/package-info.java` | Architectural framing for the package |
| `transport/.../server/uasc/SecureChannelOpenedEvent.java` | Pipeline user event fired on initial `OpenSecureChannelResponse` write success |

Modified: `OpcTcpServerTransport` (adds `connectReverse`, `openReverseConnect`,
and nonblocking `unbindAsync()`; entry-owned lock-free lifecycle splitting
registration from binding, event-loop-checked blocking `unbind()`, caller-owned
dependent completion futures, and aggregate failure/cancellation propagation),
`OpcTcpServerTransportConfig` / `UascServerConfig` (adds
`getReverseConnectBootstrapCustomizer`, `DEFAULT_OPEN_SECURE_CHANNEL_DEADLINE`, and
`getOpenSecureChannelDeadline`),
`UascServerHelloHandler` (exempts reverse channels from the passive Hello deadline
via an internal channel attribute while keeping passive `uint(0)` semantics),
`UascServerAsymmetricHandler` (tracks event-loop-owned negotiation state, enforces the
reverse initial `OpenSecureChannel` negotiation deadline, and fires
`SecureChannelOpenedEvent` on initial response write success).

### 3.4 New Files (Client SDK — `sdk-client/.../reverse`)

| File | Purpose |
| --- | --- |
| `ReverseConnectManager.java` | Shared listener orchestrator + candidate FSM (~1394 lines) |
| `ReverseConnectManagerBuilder.java` | Manager builder |
| `ReverseConnectManagerSnapshot.java` | Observability snapshot |
| `ReverseConnectListener.java` | Listener interface (bound/unbound/accepted/pending/claimed/rejected/expired/error) |
| `ReverseConnectListenerSnapshot.java` | Per-bind-address snapshot |
| `ReverseConnectCandidateSnapshot.java` | Immutable view of one candidate |
| `ReverseConnectCandidateState.java` | Candidate FSM enum (6 values) |
| `ReverseConnectConnection.java` | Claim-time handoff (live channel + snapshot) |
| `ReverseConnectRegistration.java` | One-shot selector registration (AutoCloseable) |
| `ReverseConnectSelector.java` | Synchronous predicate; selects which candidate to claim |
| `ReverseConnectRejectionReason.java` | Rejection reason enum |
| `ReverseConnectVerificationResult.java` | Verifier result (accept/reject) |
| `ReverseHelloVerifier.java` | Synchronous pre-SecureChannel admission hook |
| `ReverseConnectAcceptor.java` | Dynamic dispatch for shared-listener multi-server flows (~708 lines) |
| `ReverseConnectAcceptorClientListener.java` | Acceptor's "client connected" callback |
| `ReverseConnectAcceptorErrorListener.java` | Acceptor's per-flow error callback |
| `ReverseConnectEndpointSelector.java` | Picks an `EndpointDescription` after `GetEndpoints` |
| `ReverseConnectEndpointSelectors.java` | Built-in endpoint selector factories |
| `ReverseConnectClientConfigFactory.java` | Turns `(discovery, endpoint)` into `OpcUaClientConfig` |
| `ReverseConnectProductionSelectors.java` | Default production-phase selector strategies (package-private) |
| `ReverseConnectDiscovery.java` | One-shot `GetEndpoints` over a reverse connection |
| `ReverseConnectDiscoveryResult.java` | `(candidate, endpoints)` immutable record |
| `DiscoveryFirstReverseConnectClient.java` | Two-pass helper: discover then connect (~535 lines) |
| `ReverseTcpClientTransport.java` | Client transport for reverse-claimed channels (~900 lines) |
| `package-info.java` | Package-level architecture documentation |

Modified: `OpcUaClient` (adds four `createReverseConnect` overloads,
`disconnectAsync` timeout for stuck FSMs), `DiscoveryClient` (adds two
`getEndpoints(ReverseConnectConnection)` overloads), `SessionFsm` /
`SessionFsmFactory` (switches from `ChannelFsm` to `ChannelStateObservable` +
`CurrentChannelProvider`).

### 3.5 New Files (Server SDK — `sdk-server/.../reverse`)

| File | Purpose |
| --- | --- |
| `ReverseConnectTargetManager.java` | The SDK orchestrator: one serial lane, one record per socket |
| `ReverseConnectTarget.java` | Immutable target configuration (UUID, URLs, timing, retry policy) |
| `ReverseConnectTargetHandle.java` | Runtime control handle (pause/resume/trigger/remove) |
| `ReverseConnectTargetListener.java` | Listener interface (added/updated/removed + attempt events) |
| `ReverseConnectTargetSnapshot.java` | Immutable target snapshot with defensive `Throwable` copy |
| `ReverseConnectRetryPolicy.java` | Retry policy SPI + stock policies |
| `ReverseConnectAttemptEvent.java` | SDK-facing immutable attempt event |
| `ReverseConnectAttemptState.java` | SDK-facing attempt state enum (mirrors transport enum) |
| `package-info.java` | Lifecycle and threading documentation |

Modified: `OpcUaServer` (adds the 7-method reverse-connect API plus startup
guard), `OpcUaServerConfig` / `OpcUaServerConfigBuilder` (adds
`getReverseConnectTargets()`).

### 3.6 Base Paths

```
opc-ua-stack/stack-core/src/main/java/org/eclipse/milo/opcua/stack/core/
opc-ua-stack/transport/src/main/java/org/eclipse/milo/opcua/stack/transport/
opc-ua-sdk/sdk-client/src/main/java/org/eclipse/milo/opcua/sdk/client/
opc-ua-sdk/sdk-server/src/main/java/org/eclipse/milo/opcua/sdk/server/
opc-ua-sdk/integration-tests/src/test/java/org/eclipse/milo/opcua/sdk/
```

* * *

## 4. Client-Side Architecture

The client side has a four-tier responsibility split. The `ReverseConnectManager`
owns listener sockets and the pre-SecureChannel candidate lifecycle. The
`ReverseTcpClientTransport` consumes a claimed channel and runs the UASC
handshake. Higher-level helpers (`DiscoveryFirstReverseConnectClient`,
`ReverseConnectAcceptor`) compose on top to handle two-pass discovery and
dynamic multi-server flows. The endpoint selection and verification machinery
is the policy layer that ties claim, discovery, and endpoint selection
together.

### 4.1 `ReverseConnectManager`

The central pre-UASC control plane. One instance per application typically
suffices: it can bind multiple listener addresses, serve many concurrent
selector registrations, and feed many `ReverseTcpClientTransport`s.

**Responsibilities:**

- Bind and unbind one or more Netty `ServerBootstrap` listeners, and report a
  stop complete only once their ports are free and each accepted socket it
  owned has the result of its close.
- Decode the first inbound message as a `ReverseHello` (or reject with
  `MALFORMED_REVERSE_HELLO` / `FIRST_MESSAGE_TIMEOUT`).
- Run the configured `ReverseHelloVerifier` to admit or reject the candidate.
- Offer verified candidates to registered `ReverseConnectSelector`s; the first
  match claims the channel. Hold unmatched candidates as `PENDING`, as the
  `ReverseConnectHoldPolicy` says.
- Maintain bounded snapshot histories for accepted (claimed) and rejected
  candidates plus counters per listener.
- Deliver listener callbacks serially, in the order the manager's state
  changed.

**Manager lifecycle.** A manager starts once and stops once.

```mermaid
stateDiagram-v2
    [*] --> NEW
    NEW --> STARTING : startupAsync()
    STARTING --> RUNNING : every listener bound
    STARTING --> STOPPING : a bind fails / shutdownAsync()
    RUNNING --> STOPPING : shutdownAsync()
    NEW --> STOPPING : shutdownAsync()
    STOPPING --> STOPPED : every listener port free, every owned channel closed
    STOPPED --> [*]
```

Listeners bind in order. Each one binds with `AUTO_READ` off, so it accepts
nothing until its bound event is committed; then reading is turned on, unless
the bootstrap customizer asked for it off. No lock is held while a bind
completes, so a connection to an earlier listener can never wait on a later
listener's bind (#2304). A customizer that throws is recorded against the
listener it was customizing.

Every caller of `startupAsync()` gets the outcome of the one startup, and every
caller of `shutdownAsync()` the outcome of the one stop. A startup that failed
reports its own failure to every caller, while its stop is still closing what
it opened and after.

**Owning an accepted socket.** The manager owns a child socket from the
moment its listener accepts it. The listener channel creates each child
itself, as a `NioSocketChannel` subclass, in its own `doReadMessages`, before
Netty hands the child to a child event loop to register. It owns the child
until it closes, or a claim hands it over. Nothing else ends ownership, and
no stop is needed for it. A claim whose registration's future completes
before its delivery, by cancellation or otherwise, hands the child back at
that moment, whether or not the delivery has run: a delivery waits behind the
continuations of earlier ones. The manager closes it as it closes any
accepted socket, and a stop that has yet to complete waits for it.

The future's state is the truth, not the manager's completion action: the JDK
runs an application's action registered later first, and while it runs the
future is already done. Under the manager's lock, a claim does not commit to
a registration whose future is done, so the candidate goes on to the next
matching selector, and a stop counts a claimed connection whose future is
done without it as the manager's until its socket closes. The completion
action still does the closing, and is correct whether it runs before or
after either decision. A claim whose future is still pending is not the
stop's to wait for: its delivery stays independent of the stop. The child's `doClose()` reports every close, on
whichever thread closes the socket: its loop, Netty's global executor for a
socket with `SO_LINGER` set, the transport's close threads for a close forced
past the pipeline, or the caller whose registration a loop refused. None of
these rests on a notification an event loop can lose.

**Closing.** The manager closes listeners and accepted sockets by the server
transport's rule, `OpcTcpServerTransport.closeOrForce()`: it asks the
pipeline to close once, and forces the socket closed past the pipeline, with
one warning, if the close is refused, stalls past 5 seconds, or cannot run on
an event loop that has ended. Every close therefore ends with the socket
closed, and nothing in the manager waits on, or retries, a close result that
may never come. The rule holds on event loops running or terminated normally;
channels moved between loops while a close is pending, rejection handlers
that park the submitting thread, and code that blocks a close continuation on
another caller's close are outside it.

No callback runs on a thread shared beyond the manager. A lingering close
reaches the manager on Netty's global executor, and a forced close on the
transport's close threads; a lane started from one goes to its own thread
first, so a callback that blocks, however the executor runs it, holds up no
one else's close. So does the cancellation of a retired candidate's hold
expiry, which runs the application scheduler's code.

A bootstrap customizer must not replace the child handler: without the
manager's initializer, an accepted socket could be neither read nor closed by
the manager. Startup refuses such a customizer.

**The stop.** One `Stop` object holds each listener it is closing. It closes
the accepted sockets the manager owns; one still waiting to register is closed
once it registers, or by Netty if its registration is refused. A rejection
closes sockets by the same rule, and closes one deregistered after it
registered at once, since it will never register again. The stop settles
exactly once, when each listener is closed and released and the manager owns
no accepted socket, and it always completes normally.

A listener counts as released only once the operating system has released its
socket. The JDK frees a registered NIO channel's descriptor on the event loop's
next selector pass, after the close future has completed, and until then the
listener keeps its port. The selector deregisters the key and then closes the
descriptor in one call on the event-loop thread, so the manager checks the
socket on that same thread, each millisecond, until it is released; a check
there cannot fall between the two. This holds for the OpenJDK selectors;
another provider could differ. The check reschedules itself from the loop, into
the loop's queue of scheduled tasks, which has no bound. A loop whose task
queue is full refuses the first check, and the listener stays unreleased: the
manager's own thread offers the check again each millisecond, one offer at a
time, until the loop takes it or begins to shut down. A loop that ends
releases every socket registered with it; one deregistered before was closed
outright when its close was forced.

**No deadline.** The stop needs none: every close it asks for ends with the
socket closed, within the close rule's bound. A caller that wants a bound of
its own puts it on the future it got, with `orTimeout` or `get(timeout)`,
which ends that caller's wait and no one else's. Once the stop settles, no
listener event is committed after it.

**Which addresses are free.** The stop promises released ports for the
listeners alone. The operating system can keep a closed accepted connection
for a while, in `TIME_WAIT` or while the peer has yet to close its end, and
the manager does not wait for it. On Linux and macOS the listeners set
`SO_REUSEADDR`, which their accepted sockets inherit, so such a connection does
not keep a new listener from binding the same address:

| Platform | What the manager sets | A lingering accepted connection |
| --- | --- | --- |
| Linux | `SO_REUSEADDR`, inherited by each accepted socket | does not block a new listener with `SO_REUSEADDR` |
| macOS | `SO_REUSEADDR`, as on Linux | does not block a new listener with `SO_REUSEADDR` |
| Windows | nothing; the option keeps its default | can keep the address until Windows releases it |

On Windows `SO_REUSEADDR` means something else: it lets a socket bind a port
another socket is actively using. The JDK binds every server socket there for
exclusive use (`SO_EXCLUSIVEADDRUSE`) unless `sun.net.useExclusiveBind` is
false, and keeps `SO_REUSEADDR` only as a flag while it does. With exclusive
binding turned off, an option the manager set would reach Winsock, so the
manager sets none. Exclusive binding is the safe default, and its cost is that
a port is free again only once Windows has let go of the connections accepted
on it.

A connection someone claimed is theirs to close, and another process can still
hold an address.

**Blocking calls.** `startup()` and `shutdown()` wrap the asynchronous forms
for independent callers, and wait, as Netty's `sync()` does:

| Call | Waits for | On the manager's own event loops or its own threads |
| --- | --- | --- |
| `startup()` | the startup's outcome | requests the startup, then throws `IllegalStateException` |
| `shutdown()` | the stop, including the last callback | requests the stop, then throws `IllegalStateException` |

They refuse only where the wait could never end: the manager's own event loops,
which run its binds and closes, and its own threads, which run what the
callback executor refuses. They promise nothing on other
executors' threads, since no test sees every Netty executor. Code the manager
runs, such as listener callbacks, the verifier, selectors and continuations of
the manager's futures, composes with `startupAsync()` and `shutdownAsync()`,
just as a Netty handler does not call `close().sync()`: the work it would wait
for can be queued behind it. So does code on any executor the operation could
need. An interrupt during `startup()` stops the manager, waits for the stop,
and then throws `InterruptedException`.

Each call to `startupAsync()` or `shutdownAsync()` returns its own dependent
future. The outcome it depends on stays private, so a caller that completes,
cancels or times out its own future cannot change another caller's.

**Candidate state machine.** The public state is `ReverseConnectCandidateState`.
The manager tracks finer phases internally, and each maps to one public state:

```mermaid
stateDiagram-v2
    [*] --> AWAITING_HELLO : TCP accepted
    AWAITING_HELLO --> VERIFYING : RHE decoded
    VERIFYING --> MATCHING : verifier accepts
    MATCHING --> CLAIMED : a waiting selector matches
    MATCHING --> HELD : no selector matches
    HELD --> CLAIMED : selector registers and matches / claim()
    AWAITING_HELLO --> REJECTED : malformed RHE / timeout / reject() / shutdown
    VERIFYING --> REJECTED : verifier rejects / reject() / shutdown
    HELD --> REJECTED : reject() / replaced / shutdown
    MATCHING --> REJECTED : pending limit / reject() / shutdown
    HELD --> EXPIRED : hold time elapsed (EXPIRE policy)
    AWAITING_HELLO --> CLOSED : peer close
    VERIFYING --> CLOSED : peer close
    MATCHING --> CLOSED : peer close
    HELD --> CLOSED : peer close
```

`AWAITING_HELLO` and `VERIFYING` report `WAITING_FOR_REVERSE_HELLO`; `MATCHING`
and `HELD` report `PENDING`, and either can be claimed. Only `HELD` candidates
appear in `snapshot().pendingCandidates()`.

`CLAIMED` is the only state that transfers channel ownership out of the
manager. In all other terminal states the manager owns the channel and closes
it (writing a TCP `ErrorMessage` first when applicable, with a 2-second
forced-close fallback if the write does not complete).

**Hold policy.** Under `EXPIRE`, the default, a held candidate expires after
`pendingConnectionHoldTime` with `Bad_Timeout`. Under `KEEP_NEWEST_PER_SERVER`
it has no expiry: a newer candidate with the same `ServerUri` and
`EndpointUrl` replaces it, and the older one is rejected with
`PENDING_REPLACED` and `Bad_ServerTooBusy`. Table 78 lets a client keep a
socket for later use; a client with an active Session to a server that keeps
a spare socket should hold that spare rather than expire it, since an Error
makes the server wait its configured delay before dialling again. A candidate
beyond `maxPendingCandidates` is rejected with `Bad_ServerTooBusy`, as Table 78
asks of a client that lacks the resources to keep a socket.

**Threading model.** One short `ReentrantLock` guards the manager's state. It
is never held across a wait, while user code runs, while Netty does I/O, or
while the application's scheduler is called; a `ReentrantLock` rather than
`synchronized` keeps virtual-thread callers from pinning their carrier.

```text
state change, under the lock          after unlocking: afterChange()
----------------------------          ------------------------------
mutate state                          start each idle lane that has work,
add event to the events lane  ---->   by dispatching it to the executor;
add work to the matching lane         cancel hold timers that no longer apply
```

Every transition adds its listener event, or a future completion that must
follow it, to the events lane before the lock is released. A lane runs its
tasks one at a time, in the order they were added, on the callback executor,
so listeners hear transitions in the order they were made. A claim made on
another thread the moment a candidate becomes pending is therefore heard after
`pending`, never before it. `claim()` and `reject()` take only the lock, so
listeners can call them synchronously from their callbacks. The matching lane
is separate, so a slow verifier cannot delay an unrelated listener.

| Thread | What runs there |
| --- | --- |
| Netty event loop | accepting a socket, decoding `ReverseHello`, observing a close. They only record the transition. |
| callback executor, matching lane (serial) | the verifier, then the selectors waiting when a candidate is verified |
| callback executor, events lane (serial) | listener callbacks; lifecycle future completions; cancelling registrations on shutdown |
| callback executor, deliveries lane (serial) | completing a registration's future with its claimed connection or its failure |
| the thread calling `registerSelector()` | matching the new selector against candidates already pending |
| scheduler | the first-message and hold deadlines, which only record the transition |
| Netty's global executor | a lingering close's result, or a loop's end, which only records it and hands any lane to its own thread |
| a lane's own daemon thread | the lane, when the callback executor refuses it |

Each lane has one daemon thread of its own for when the executor refuses it,
so the manager never has more than three, and no lane waits behind another:
the stop's completion on the events lane does not wait behind a verifier on
the matching lane, or behind a slow continuation on the deliveries lane. The JVM's common pool is not used, since it may have no worker
at all. A task runs at most once, even if the
executor runs it and then throws. An executor that runs tasks inline, such as
`Runnable::run`, runs those tasks on whichever thread caused them, event loops
included.

**Matching.** A verified candidate becomes `MATCHING` and is offered to the
registrations waiting at that moment. A registration made later takes, with
its insertion, the candidates that are `MATCHING` or `HELD`, and matches them
itself, on the registering thread, before `registerSelector()` returns. Each
pair is therefore evaluated exactly once, and the claim itself is decided under
the lock, so a candidate is claimed at most once. A selector can run on the
registering thread and on the matching lane at once, so it should be a
stateless predicate. Matching on the registering thread also means a
transport that re-registers before it notifies its disconnect listeners has
claimed its candidate before any listener can see it pending.

A package-private `registerSelector(selector, beforeMatching)` hands the
registration to a callback on the registering thread before it becomes
active, and so before any candidate, pending or arriving, can match it. A
transport that may disconnect while its selector is matched takes the
registration there. A close before activation means it never becomes active,
and after it a close and a claim contend under the lock, so exactly one wins.
If the callback throws, the registration is closed. The public
`registerSelector(selector)` passes a callback that does nothing.

**Public API:**

```java
static ReverseConnectManagerBuilder builder()

CompletableFuture<Void> startupAsync()                // binds; see the table above
void startup() throws Exception                       // waits for startupAsync()
CompletableFuture<Void> shutdownAsync()               // completes when ports are
                                                      //   free and callbacks done
void shutdown()                                       // waits for shutdownAsync()
void close()                                          // delegates to shutdown

ReverseConnectRegistration registerSelector(ReverseConnectSelector selector)

Optional<ReverseConnectConnection> claim(UUID candidateId)
boolean reject(UUID candidateId, StatusCode statusCode, String diagnostic)

void    addListener(ReverseConnectListener listener)
boolean removeListener(ReverseConnectListener listener)

ReverseConnectManagerSnapshot snapshot()
```

`registerSelector(...)` returns a `ReverseConnectRegistration`, an AutoCloseable
facade with a `CompletableFuture<ReverseConnectConnection>` that completes, on
the callback executor, when the selector claims a candidate, or completes
exceptionally on close or shutdown.

`claim(UUID)` lets applications take ownership directly from a snapshot they
observed through `onCandidatePending`. The acceptor uses this path for its
discovery flow.

### 4.2 `ReverseConnectAcceptor`

A higher-level dispatcher built on top of a `ReverseConnectManager` for the
common "one shared listener, many unknown servers" scenario. The acceptor
attaches a listener to the manager, watches for `PENDING` candidates, and for
each one runs the discovery-first lifecycle automatically.

**Flow per pending candidate:**

```
candidate becomes PENDING
   |
   v
discoverySelector.matches(snapshot)  ----- no -----> ignore
   |
   v yes
keyFunction(snapshot) -> key  (default: serverUri | endpointUrl | candidateId)
activeKeys.add(key)?  ----- no (duplicate) -----> ignore
   |
   v yes
manager.claim(snapshot.id())  ->  ReverseConnectConnection (discovery)
   |
   v
DiscoveryClient.getEndpoints(connection)  ->  ReverseConnectDiscoveryResult
   |
   v
endpointSelector.select(discovery)  ->  EndpointDescription
   |
   v
clientConfigFactory.create(discovery, endpoint)  ->  OpcUaClientConfig
productionSelectorFactory(discovery, endpoint)   ->  ReverseConnectSelector
   |
   v
OpcUaClient.createReverseConnect(config, manager, productionSelector, ...)
client.connectAsync()  // waits for a LATER matching reverse arrival
   |
   v
installs ChannelStateObservable listener to release `key` on disconnect
clientListener.onClientConnected(discovery, endpoint, client)
```

The deduplication key prevents the acceptor from running concurrent discovery
flows for the same logical server. Default key: `serverUri || endpointUrl ||
candidateId`. When the production client's transport later disconnects, the
acceptor releases the key and re-scans pending candidates so any candidate
that arrived while the key was held still gets processed.

The acceptor is `AutoCloseable`. `close()` removes its listener from the
manager, closes in-flight discovery connections, and disconnects in-flight
production clients **that have not yet been delivered to the
`clientListener`**. Already-delivered clients are owned by the application.

### 4.3 Verifier and Selector Model

The client side runs three different selector-style checks at three different
points in a candidate's lifecycle:

| Check | Type | When | Decides |
| --- | --- | --- | --- |
| `ReverseHelloVerifier` | `verify(snapshot) -> VerificationResult` | After RHE decode, before `PENDING` | Whether the candidate proceeds at all (admission gate) |
| `ReverseConnectSelector` | `matches(snapshot) -> boolean` | After `PENDING`, for each selector registration | Whether *this* selector claims the candidate |
| `ReverseConnectEndpointSelector` | `select(snapshot, endpoints) -> Optional<EndpointDescription>` | After `GetEndpoints` in the discovery-first flow | Which endpoint the production client uses |

**`ReverseHelloVerifier`** runs once per accepted candidate. The default
(`acceptAll()`) accepts every candidate. Applications wire in `ServerUri`
checks, `EndpointUrl` checks, or both. A throwing verifier produces
`VERIFIER_REJECTED` + `Bad_TcpInternalError`. A non-throwing `reject(...)`
result uses the caller-supplied reason, status code, and diagnostic; when
those fields are left unset, the manager fills in `VERIFIER_REJECTED` for
the reason and `Bad_TcpEndpointUrlInvalid` for the status code (the
`Bad_TcpInternalError` default applies only to the *throwing* path). The
verifier runs on the callback executor, outside the manager lock, so the
candidate's channel may close, or the application may reject the candidate,
while it runs. Its result applies only if the candidate is still `VERIFYING`;
otherwise the earlier outcome stands, such as `CHANNEL_CLOSED`.

**`ReverseConnectSelector`** has built-in factories `any()`,
`byCandidateId(UUID)`, `byServerUri(String)`, `byEndpointUrl(String)`,
`byServerUriAndEndpointUrl(String, String)`. Application-supplied selectors
are free predicates.

**`ReverseConnectEndpointSelector`** has built-in factories in
`ReverseConnectEndpointSelectors`:

- `noSecurity()` — first None/None endpoint.
- `noSecurityAnonymous()` — first None/None endpoint that advertises an
  Anonymous user token policy.
- `matchReverseHelloEndpointUrl()` — endpoint whose URL equals the RHE
  endpoint URL.
- `matchReverseHelloThen(Predicate)` — URL match plus an extra shape
  predicate.
- `preferReverseHelloEndpointUrl(Predicate)` — URL match if it satisfies the
  predicate, otherwise fall back to the first endpoint that does.
- `first(Predicate)` — first endpoint satisfying the predicate, ignoring the
  RHE hint.

Selectors compose via `default Selector orElse(Selector fallback)`.

**`ReverseConnectProductionSelectors`** (package-private) holds the
production-phase strategy used by the acceptor and the discovery-first
helper. The default is `matchDiscoveryRoutingHints(discoveryCandidate)`,
which produces a `ReverseConnectSelector` matching production candidates with
the same `ServerUri` and `EndpointUrl` as the discovery candidate, with
absent hints treated as "no constraint." When the discovery candidate has
neither hint, the default selector matches nothing and the discovery-first
helper short-circuits with `missingRoutingHintsException()`
(`Bad_ConfigurationError`).

### 4.4 `ReverseTcpClientTransport`

A `UascClientTransport` that consumes server-initiated reverse-connect
channels instead of dialing out. It owns no listening socket — the
`ReverseConnectManager` owns binding and accepting. Two construction modes:

| Mode | Constructor | Behavior |
| --- | --- | --- |
| Manager-bound | `(config, manager, selector)` | Registers a selector on each `connect()` / rearm. Reusable: a failed handshake or a closed connected channel causes the transport to register a fresh selector for the next matching reverse arrival. |
| Direct (one-shot) | `(config, connection)` | Consumes a single pre-claimed `ReverseConnectConnection`. Does not rearm after failure. Terminal failure becomes sticky: later requests and `connect()` calls fail at once. Used by `DiscoveryClient.getEndpoints(connection)`. |

**One state value.** The transport's state is a single immutable value,
replaced under a short lock that is never held while user code runs, a
future completes, or the manager or Netty is called:

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> Waiting : connect() [manager]
    Idle --> Handshaking : connect() [direct]
    Waiting --> Handshaking : claim
    Waiting --> Idle : manager hands over nothing
    Handshaking --> Connected : SecureChannel open
    Handshaking --> Waiting : handshake fails [manager]
    Connected --> Waiting : channel lost [manager]
    Handshaking --> Closed : handshake fails [direct]
    Connected --> Closed : channel lost [direct]
```

`disconnect()` leaves any state for `Idle` in manager mode and for `Closed`
in direct mode. `Idle` and `Closed` report `DISCONNECTED`, `Waiting` and
`Handshaking` report `CONNECTING`, and `Connected` reports `CONNECTED`.

An **attempt** is one try at getting a channel, from a `connect()` or from the
transport waiting again, until it connects, fails or is ended. Its future is
the one that `connect()` callers and waiting requests join. Each state
belongs to one attempt, and holds what it owns: the registration it waits on,
or the channel it handshakes on or serves. `connect()` takes the attempt it
starts or joins once, under the lock, and returns that attempt's outcome,
whatever a claim or a handshake failure starts while it runs.

Every event (a claim, a handshake's outcome, a channel's close, `connect()`,
`disconnect()`) acts only if the state is still the one the event is about,
compared by identity, and a late event changes nothing. An attempt's future is
completed once, by the transition that ends it, after the lock is released,
and callers get dependent futures. `disconnect()` owns the channel of the
state it leaves, and closes it; every other way out of `Handshaking` or
`Connected` is that channel failing or closing.

Three rules keep an attempt's effect on the shared manager, and on its
channel, inside the attempt's lifetime:

- **An attempt claims only while it lasts.** The transport registers its
  selector with `registerSelector(selector, beforeMatching)`, and records the
  registration in its attempt before the manager matches it against any
  candidate. From then on `disconnect()` closes it, and that close and any
  claim contend under the manager's lock, so once `disconnect()` has returned
  the attempt claims nothing. A registration for an attempt that has already
  ended, such as one a connect-failure listener ended, is closed before it
  ever becomes active.
- **No request is built for a dead channel.** A channel-bound request is
  built only for a channel it has just found serving, at the moment it finds
  it. A channel that closes before that is skipped, and the request waits for
  the next one within the same deadline; one lost while the request is built
  fails it with `Bad_SecureChannelClosed`. The connected channel's close
  listener records the loss from the transport's executor, and a channel-bound
  request or a `connect()` that finds the channel inactive first records it
  itself. A plain request in that interval fails with the dead channel, as on
  `OpcTcpClientTransport`, so a CloseSession for the lost channel's Session
  does not wait for a channel that may never come. Registering the next
  attempt and notifying listeners follow on the executor.
- **A loss is reported after its replacement had its chance.** Each transition
  queues its notice under the lock, and notices are delivered one at a time,
  in that order. A lost channel's notice is held, with every notice after it,
  until the next attempt has registered, so a listener that then scans the
  manager's pending candidates no longer finds one the transport claimed, even
  if another `connect()` joins the attempt meanwhile.

Every close the transport makes goes through
`OpcTcpServerTransport.closeOrForce(Channel)`, the rule Milo's own transports
share: the pipeline is asked once, and a close it refuses, that stalls past 5
seconds, or whose event loop has ended is forced past it.

`disconnect()` records the retired attempt's teardown under the lock, as it
retires the attempt. It then removes the registration and starts closing the
channel before any callback runs: failing the attempt's future, or notifying
listeners. Each caller gets a future of its own, completed on the transport's
executor once that teardown and every earlier one is done, so a second
`disconnect()` that overlaps the first cannot succeed while its socket is
still open or its selector still registered.

A request waiting for a channel, channel-bound or plain, waits on its attempt
as a waiter that leaves when the request ends, so an attempt that waits
through an outage keeps only the requests still waiting. Each request has one
such wait, which moves from attempt to attempt. A plain request's wait comes
from `AbstractUascClientTransport.getChannel(CompletableFuture)`, which hands
the transport the request's future so it can let go when the request ends.

**Threads.** Event loops and the stack's close threads only report a
handshake's outcome and a socket's close; the transport acts on them
elsewhere.

| Thread | Runs |
| --- | --- |
| caller of `connect()` | registering the selector, which the manager matches against pending candidates on that thread |
| manager callback executor | acting on a claim; the pipeline is installed on the channel's event loop |
| channel event loop | Hello, Acknowledge and OpenSecureChannel; reporting the handshake's outcome; deciding, for a disconnect during the handshake, whether the SecureChannel opened |
| channel event loop, or a close thread of `OpcTcpServerTransport` | reporting that the socket has closed |
| transport executor | acting on a handshake's outcome or a channel's close: completing futures, registering the selector again, notifying listeners |
| caller of `disconnect()` | closing the registration; sending CloseSecureChannel |
| JDK delay thread | failing a channel-bound request whose wait for a channel timed out |

If the transport's executor runs tasks inline, or refuses them, the work runs
on the thread that submitted it. No method of the transport blocks.

**SecureChannel parity.** Like `OpcTcpClientTransport`, the transport keeps
the `ClientSecureChannel` its handshake produced. `getChannelThumbprint()`
reports its thumbprint, and `getSecureChannel()` its certificates, which
enhanced (ECC and RSA-DH) policies sign over in CreateSession and
ActivateSession (Part 4 §6.1.8); the Session FSM reads the Server's channel
certificate from either transport. `sendRequestMessage(Callable, long)` builds
a channel-bound request only once a channel is open, and fails it with
`Bad_SecureChannelClosed` if that channel is lost while the request is built.
Requests on an open channel are written to it directly.

`disconnect()` closes an open SecureChannel with CloseSecureChannel before the
socket (Part 6 §7.1.4). OpenSecureChannel completes on the channel's event
loop before the transport acts on it, so the transport decides there, inline
when it is already on that loop: a SecureChannel that has opened gets
CloseSecureChannel, and a handshake still running gets none. The pipeline
closes the socket once the CloseSecureChannel write settles. The transport
closes it by the rule above when there is nothing to send or the loop has
ended, and after 5 seconds if CloseSecureChannel has not closed it, because
the write stalled or a handler refused the close. That bound is scheduled only
once the close has started; a timer that refuses it, full or stopped, means
the rule's close at once, so every teardown settles.

The transport learns that a socket has closed, whoever closed it, from
`OpcTcpServerTransport.observeClose(Channel, Runnable)`. That watches the
socket off the channel's event loop, so a socket that finishes closing after
its loop has ended is still seen. A connected channel's loss is then recorded
once, from the transport's executor, and in manager mode the next attempt
registers from there. The requests written to the channel fail with
`Bad_ConnectionClosed`, as they do when the pipeline sees the channel go
inactive, which an ended loop cannot tell it. Each fails once, whether or not
`disconnect()` retired the channel first.

**Pipeline installation.** When the manager hands a claimed channel back, the
transport calls `OpcTcpClientChannelInitializer.initializeConnectedChannel`,
which adds:

1. `DelegatingUascResponseHandler` (wraps the transport's `UascResponseHandler`)
2. `UascClientAcknowledgeHandler` (the 5-arg variant taking a
   `Supplier<String> endpointUrlSupplier` returning the URL from the `RHE`)
3. The user-supplied `channelPipelineCustomizer` (added *after* the
   acknowledge handler so the customizer does not observe Hello writes)

The acknowledge handler proceeds with `Hello` → `Acknowledge` →
`OpenSecureChannel`, after which the standard `UascClientMessageHandler` takes
over. The `initializeConnectedChannel` factory enforces that it is called
from the channel's event loop (`IllegalStateException` otherwise) because it
mutates the pipeline.

**Connection-state SPI.** The transport implements `ChannelStateObservable`
and `CurrentChannelProvider`. Listeners receive `true` after a claimed
channel completes UASC handshake; `false` when that channel later closes or
the transport is explicitly disconnected. Listeners are called from the
transport's executor, one notice at a time, in state-change order, so a
listener or future continuation that calls back into the transport cannot
overtake an earlier notice. Manager-bound rearming happens *before* the
disconnect notification fires, so a listener that scans the manager's
pending candidates sees them already consumed (one of the more subtle
ordering guarantees, exercised by
`channelCloseRearmsBeforeDisconnectListenersScanPendingCandidates` and
`joiningConnectDoesNotReportLossBeforeRearmFinishesMatching`).

### 4.5 Discovery-First Flow

`DiscoveryFirstReverseConnectClient` is a builder-driven helper that wraps
the two-pass flow in a single `CompletableFuture<OpcUaClient>` with
cancellation that cascades to all in-flight stages.

```java
OpcUaClient client =
    DiscoveryFirstReverseConnectClient.builder(manager)
        .setDiscoverySelector(ReverseConnectSelector.byServerUri("urn:server"))
        .setEndpointSelector(
            ReverseConnectEndpointSelectors.preferReverseHelloEndpointUrl(
                ReverseConnectEndpointSelectors::isNoSecurityAndAnonymous))
        .setClientConfig((discovery, endpoint) ->
            OpcUaClientConfig.builder()
                .setEndpoint(endpoint)
                .setApplicationName(LocalizedText.english("My Client"))
                .setApplicationUri("urn:example:client")
                .build())
        .connectAsync()
        .get(60, TimeUnit.SECONDS);
```

Pass 1 (`ReverseConnectDiscovery.getEndpoints`) registers a one-shot selector
on the manager, claims the first matching candidate, opens a None
SecureChannel through a direct-mode `ReverseTcpClientTransport`, calls
`GetEndpoints`, and disconnects. The candidate is consumed; the listening
socket stays open.

Pass 2 builds an `OpcUaClient` with `OpcUaClient.createReverseConnect(config,
manager, productionSelector)` — a manager-bound transport that registers its
own selector with the same manager. The server's idle-connection invariant
guarantees a second outbound TCP attempt, dialed once the discovery
SecureChannel opened, and the production selector matches it.

Cancellation of the public future closes the discovery registration, fails
the discovery connection if claimed, and (if production has started)
disconnects the production client. A client that completes after cancellation
is still disconnected exactly once.

### 4.6 Transport SPIs

The reverse-connect work introduces two small capability interfaces in
`stack-transport/.../client/` that let `SessionFsm` work with any client
transport that opts in:

```java
public interface ChannelStateObservable {
  void addTransitionListener(TransitionListener listener);
  void removeTransitionListener(TransitionListener listener);

  @FunctionalInterface
  interface TransitionListener {
    void onStateTransition(boolean connected);
  }
}

public interface CurrentChannelProvider {
  @Nullable Channel getCurrentChannel();
}
```

Both `OpcTcpClientTransport` (forward) and `ReverseTcpClientTransport`
implement both interfaces. `SessionFsmFactory` uses `instanceof
ChannelStateObservable observable` (Java 17 pattern-matching) on entering
`Active` to attach a listener that fires `Event.ConnectionLost` on `connected
== false`. It also uses `CurrentChannelProvider` in two places:

1. Immediately after attaching the transition listener, probe the current
   channel; if it is already null or inactive (the channel went down between
   the SecureChannel handshake and reaching `Active`), fire a synthetic
   `ConnectionLost` so recovery starts immediately rather than waiting for
   the next request to fail. Without this, a reverse channel that closed
   between handshake and Active would leave the FSM idle until the next user
   request.
2. On exceeding `keepAliveFailuresAllowed`, force-close the current channel
   to short-circuit the TCP keep-alive timeout.

The old `ChannelFsm`-typed context key on `SessionFsm` was renamed to
`KEY_CHANNEL_STATE_TRANSITION_LISTENER` and re-typed to
`ChannelStateObservable.TransitionListener`. No other change was needed to
`SessionFsm`.

### 4.7 Client API

**Setup (typical):**

```java
ReverseConnectManager manager =
    ReverseConnectManager.builder()
        .addBindAddress(new InetSocketAddress("0.0.0.0", 48060))
        .setPendingConnectionHoldTime(Duration.ofSeconds(30))
        .setReverseHelloVerifier(candidate ->
            "urn:example:server".equals(candidate.serverUri())
                ? ReverseConnectVerificationResult.accept()
                : ReverseConnectVerificationResult.reject("unexpected ServerUri"))
        .build();

manager.startup();
```

**Discovery-first (single server, endpoint unknown):**

```java
OpcUaClient client =
    DiscoveryFirstReverseConnectClient.builder(manager)
        .setClientConfig((discovery, endpoint) ->
            OpcUaClientConfig.builder()
                .setEndpoint(endpoint)
                .setApplicationName(LocalizedText.english("My Client"))
                .setApplicationUri("urn:example:client")
                .build())
        .connectAsync()
        .get(60, TimeUnit.SECONDS);
```

**Acceptor (multiple servers sharing one listener):**

```java
ReverseConnectAcceptor acceptor =
    ReverseConnectAcceptor.builder(manager)
        .setClientConfig((discovery, endpoint) ->
            OpcUaClientConfig.builder()
                .setEndpoint(endpoint)
                .setApplicationName(LocalizedText.english("My Client"))
                .setApplicationUri("urn:example:client")
                .build())
        .setClientListener((discovery, endpoint, client) -> {
            // Application owns the client from here.
            client.connect();
            // ...
        })
        .setErrorListener((candidate, failure) -> log.warn(
            "Reverse-connect flow failed for candidate {}: {}",
            candidate.id(), failure.getMessage()))
        .build()
        .start();
```

**Direct construction (endpoint known up-front, manager-bound):**

```java
OpcUaClient client = OpcUaClient.createReverseConnect(
    clientConfig,
    manager,
    ReverseConnectSelector.byServerUri("urn:example:server"));

client.connect();
```

**Direct construction from a pre-claimed candidate:**

```java
ReverseConnectCandidateSnapshot candidate =
    manager.snapshot().pendingCandidates().get(0);
ReverseConnectConnection connection = manager.claim(candidate.id()).orElseThrow();

OpcUaClient client = OpcUaClient.createReverseConnect(clientConfig, connection);
client.connect();
```

**Standalone discovery (persist endpoints for later):**

```java
ReverseConnectConnection connection = manager.claim(candidateId).orElseThrow();
List<EndpointDescription> endpoints =
    DiscoveryClient.getEndpoints(connection).get();
```

Four `OpcUaClient.createReverseConnect` overloads exist (each in pairs with
and without a `Consumer<OpcTcpClientTransportConfigBuilder>` transport
customizer):

| Form | Mode | Rearm on failure |
| --- | --- | --- |
| `(config, manager, selector)` | Manager-bound | Yes |
| `(config, manager, selector, configureTransport)` | Manager-bound | Yes |
| `(config, connection)` | Direct (one-shot) | No |
| `(config, connection, configureTransport)` | Direct (one-shot) | No |

* * *

## 5. Server-Side Architecture

The server side mirrors the client's two-tier split. The SDK
`ReverseConnectTargetManager` owns target registration, the sockets each
target dials, retry policy and pacing, and listener dispatch. The transport
`OpcTcpServerReverseConnector` owns one outbound TCP attempt's Netty
plumbing: dial, write `ReverseHello`, install the response handler and the
standard `UascServerHelloHandler`, observe transitions, and hand off when the
client sends `Hello`. The two layers communicate through immutable parameter
records, an observer callback, and two futures on each attempt:
`channelFuture()`, completed at `Hello`, and `secureChannelFuture()`,
completed once the first `OpenSecureChannelResponse` has been written.

### 5.1 `ReverseConnectTargetManager`

The orchestrator. One instance per `OpcUaServer`. Constructed eagerly in the
`OpcUaServer` constructor with the initial targets from
`OpcUaServerConfig.getReverseConnectTargets()`; activated by
`OpcUaServer.startup()`.

**Responsibilities:**

- Hold an insertion-ordered registry of targets. Each target holds its
  configuration, whether it is paused, at most one timer that holds its next
  dial, the pacer's state, and a record for each socket it has open.
- Validate each target's `endpointUrl` against the server's bound endpoints
  before dialing. A target whose endpoint URL no longer matches any
  configured endpoint is not dialed, and `resume()` fails with
  `IllegalArgumentException`.
- Apply the rule from Section 1.4 whenever a socket changes state, a timer
  fires, or a target is added, resumed, triggered, or updated.
- Close the sockets a target no longer wants: on pause and update, those that
  have not received the client's `Hello`; on removal and shutdown, all of
  them.
- Map transport-layer attempt states (`OpcTcpServerReverseConnectAttemptState`)
  to SDK-facing states (`ReverseConnectAttemptState`) and dispatch
  `ReverseConnectAttemptEvent`s, in order, to listeners on the server
  executor.
- Run the configured `ReverseConnectRetryPolicy` after a `FAILED` or
  `CLIENT_ERROR` attempt.

**Socket records.** A record lives from the moment its dial is decided until
the socket closes. Every stack callback for the socket (the attempt observer
and the attempt's three futures) reaches its record by identity:

```mermaid
stateDiagram-v2
    [*] --> DIALING : dial
    DIALING --> AWAITING_HELLO : REVERSE_HELLO_SENT
    AWAITING_HELLO --> NEGOTIATING : HANDOFF (client Hello)
    NEGOTIATING --> ESTABLISHED : secureChannelFuture completes
    DIALING --> CLOSED : connect failure, cancel, close
    AWAITING_HELLO --> CLOSED : client Error, close
    NEGOTIATING --> CLOSED : channel closes
    ESTABLISHED --> CLOSED : channel closes
    CLOSED --> [*]
```

| State | Meaning | Counts as unfinished |
| --- | --- | --- |
| `DIALING` | TCP connect and the `ReverseHello` write | yes |
| `AWAITING_HELLO` | the spare; the client may park it until it needs it | yes |
| `NEGOTIATING` | `Hello` received; the handshake up to the first `OpenSecureChannel` | yes |
| `ESTABLISHED` | the SecureChannel is open | no |
| `CLOSED` | closed; how it closed sets the next dial's delay | no |

**Closure.** A socket reaches `CLOSED` once two things have arrived: the
stack's report of how the attempt ended (`HANDOFF`, or a failure or close),
and the attempt's `closeFuture()`, which completes once its channel has
closed in every terminal state. The stack settles an attempt before its
channel finishes closing and may report either first, so the manager waits
for both. A dial that never opened a socket, because it was cancelled before
it started or `connectReverse()` threw, closes at once. Removal and shutdown
complete on this one transition, and an old spare closing after an update
still counts as unfinished until it reaches it.

How a socket closes decides the delay before the target's next dial:

| What happened | Delay before the next dial |
| --- | --- |
| A failed connect, a client `ErrorMessage`, a close before `Hello` | the retry policy's delay, then the pacer |
| A socket becomes `ESTABLISHED`, or a `NEGOTIATING` or `ESTABLISHED` socket closes | the pacer |
| The manager closed the socket (pause, update) | the pacer |

While a timer is armed, the rule does not dial; a socket closing does not cut
a retry delay short. `trigger()` does: it cancels the timer and dials, unless
a socket is already unfinished.

**Pacing.** The pacer is a generic cell rate algorithm (GCRA): each target
keeps one theoretical arrival time, which each admitted dial moves one
interval later. Every automatic dial, including one at the end of a retry
delay, passes one admission step: the rule, then the pacer, which lets a dial
through only while that time is no more than three intervals ahead. So four
dials pass at once, later ones are spaced by `min(1 s, registrationPeriod)`,
and a policy that asks for short delays cannot run up a debt beyond one
interval. `trigger()` is not paced and does not count against the pacer. An
update starts the pacer afresh.

**Dials that have not started.** A dial is decided on the lane, but its
`connectReverse()` runs in a task on the server executor. The task and the
lane settle one flag between them: the task claims it before it connects; a
pause, update, removal or shutdown claims it to cancel a dial whose task has
not started, which then never opens a socket and is reported as `CANCELLED`.
A dial whose task has started is closed as soon as its attempt handle
arrives.

**Update, pause, remove and shutdown.**

- `update()` starts a new configuration version. It closes the sockets of
  older versions that are `DIALING` or `AWAITING_HELLO`, since they advertise
  the old endpoint, keeps the rest, and applies the rule. While an older
  version's spare is still closing it counts as unfinished, so the new
  configuration's first dial follows its close.
- `pause()` closes the target's `DIALING` and `AWAITING_HELLO` sockets,
  cancels its timer, and dials nothing more. Sockets past `Hello` stay open.
- `remove()` takes the target out of the registry at once, closes every
  socket it owns, including handed-off ones, and completes once they have
  closed; `onTargetRemoved` is the target's last callback, but listener
  callbacks are asynchronous, so the future may complete before it runs. A
  target added again with the same id meanwhile is registered, and
  announced, after the removal completes. Removing it again meanwhile joins
  the removal.
- `shutdownAsync()` does the same for every target and keeps the
  registrations. The manager stays `STOPPING`, admitting no dial and refusing
  a startup, until the sockets have closed; every call during that time
  completes with the same shutdown. `shutdown()` waits for it.

Every close the manager asks for settles. Before `Hello` it closes a socket
through the attempt's `closeAsync()`, and after through
`OpcTcpServerTransport.closeOrForce(Channel)`. Both ask the pipeline once,
and close the socket past it if the pipeline refuses or holds the close. The
attempt's `closeFuture()` reports when the socket has closed, before and
after `Hello`, and that is what a removal or shutdown waits for.

If the client's `Hello` races a pause or an update, closing the attempt does
nothing: the stack has already handed the socket off. The record moves to
`NEGOTIATING` when the handoff is reported, and the socket stays.

**Threading model:**

- One serial lane, an `ExecutionQueue` on the server executor, owns all
  manager state. Nothing else reads or writes it, so there is no lock.
- Stack callbacks and timer callbacks only post a task to the lane; none of
  them blocks a Netty thread.
- `connectReverse()` runs on the server executor, outside the lane, because
  resolving the client listener's host can block. The retry policy runs
  there too, because it is application code; while it decides, the target's
  timer holds the next dial. If the executor refuses the policy, the target
  waits its registration period without consulting it.
- Every operation has an asynchronous form, which posts a command to the lane
  and returns the caller's own future, completed on the server executor once
  the lane has applied the change. The manager's own completions stay
  private.
- The blocking forms (`addTarget`, `startup`, `validateTargets`, `shutdown`)
  are for independent callers, and wait. They refuse with
  `BlockingOperationException` where the wait could never end: on the
  manager's lane, and on an event loop where its sockets close. Each
  transport names its own loops with `isInEventLoop()`. The manager asks
  the transport it is configured with, which the next dial uses, and every
  transport that still has one of its sockets. It counts a transport by the
  socket records that dialed through it, from the moment the connect task
  picks it until the record retires. They promise nothing about other
  executors, an unrelated Netty event loop included.
  Listener callbacks, retry policies, the server's startup, and tasks on a
  single-threaded server executor use the asynchronous forms. The server's
  shutdown runs on a thread of its own, so it is an independent caller.
- Each change is published to an immutable snapshot map and then queued, at
  once, as listener events on a second serial queue on the server executor.
  So listeners hear events in transition order, and a snapshot read from a
  callback reflects at least the change it reports. `snapshot()`,
  `snapshots()` and `hasSchedulableTargets()` read that map and never wait.

**Public API:**

```java
ReverseConnectTargetHandle                     addTarget(ReverseConnectTarget target)
CompletableFuture<ReverseConnectTargetHandle>  addTargetAsync(ReverseConnectTarget target)
void                                           addListener(ReverseConnectTargetListener listener)
void                                           removeListener(ReverseConnectTargetListener listener)

List<ReverseConnectTargetSnapshot>     snapshots()
Optional<ReverseConnectTargetSnapshot> snapshot(UUID targetId)
boolean                                hasSchedulableTargets()

void                    startup()
CompletableFuture<Void> startupAsync()
void                    validateTargets()
CompletableFuture<Void> validateTargetsAsync()
void                    shutdown()
CompletableFuture<Void> shutdownAsync()

CompletableFuture<ReverseConnectTargetSnapshot> update(ReverseConnectTarget target)
CompletableFuture<ReverseConnectTargetSnapshot> remove(UUID targetId)
```

Per-target operations (`pause`, `resume`, `trigger`) are part of the
public surface only through the `ReverseConnectTargetHandle` returned by
`addTarget`. The manager itself has matching package-private methods that
the handle delegates to; callers that hold only a snapshot must keep the
handle (or look up by UUID through the snapshot accessors and reconstruct
their handle reference).

### 5.2 `ReverseConnectTarget` and Friends

**`ReverseConnectTarget`** (immutable, built via `ReverseConnectTarget.builder()`):

| Field | Type | Default | Purpose |
| --- | --- | --- | --- |
| `id` | `UUID` | random | Stable lifecycle id; the handle's key |
| `clientListenerUrl` | `String` | *(required)* | `opc.tcp://client:port` to dial |
| `endpointUrl` | `String` | *(required)* | Local endpoint URL advertised in RHE |
| `registrationPeriod` | `UInteger` (ms) | 30,000 | Default retry delay |
| `connectTimeout` | `UInteger` (ms) | 5,000 | TCP connect timeout per attempt |
| `enabled` | `boolean` | `true` | Disabled targets are not scheduled |
| `paused` | `boolean` | `false` | Paused targets are not scheduled |
| `retryPolicy` | `ReverseConnectRetryPolicy` | `registrationPeriod()` | Delay after a failed attempt or a client error |

Builder validation rejects non-`opc.tcp` URLs, blank hosts, registration
periods of zero, and connect timeouts outside `(0, Integer.MAX_VALUE]`.

**`ReverseConnectTargetHandle`** is the runtime control object:

```java
UUID getTargetId()
Optional<ReverseConnectTargetSnapshot> snapshot()

CompletableFuture<ReverseConnectTargetSnapshot> pause()
CompletableFuture<ReverseConnectTargetSnapshot> resume()
CompletableFuture<ReverseConnectTargetSnapshot> trigger()
CompletableFuture<ReverseConnectTargetSnapshot> remove()
```

`trigger()` requests an immediate dial; it is a no-op if the target is
disabled, paused, the server is stopped, or one of the target's sockets is
unfinished (Section 5.1). It cancels a retry or pacing timer. `resume()`
re-validates the target against the current bound endpoints before dialing.

**`ReverseConnectTargetSnapshot`** (immutable record): `targetId`, URLs,
timing fields, `enabled`, `paused`, `nextAttemptTime`, `lastAttemptTime`,
`lastSuccessTime`, `activeChannelCount`, `lastStatusCode`, `lastError`.

The `lastError` slot deserves a note. The snapshot defensively copies the
exception (including cause chain and suppressed exceptions) on every read,
through a private nested `LastErrorCopy extends Throwable`. This means the
*type* of the original exception is lost — callers cannot recover
`instanceof UaException`. The `lastStatusCode` field is provided for the
common case of needing the UA error code. The trade-off is intentional: the
manager retains the same defensive copy for itself, so a buggy listener that
mutates the exception's stack trace cannot corrupt the manager's state.

**`ReverseConnectRetryPolicy`** is a functional interface returning a `long`
delay in milliseconds given `(target, event)`. Two stock policies:

- `registrationPeriod()` — singleton returning `target.getRegistrationPeriod()`.
- `fixedDelay(UInteger delay)` — record returning a constant delay.

Both ignore the event details; custom policies may branch on
`event.state()` (e.g., longer back-off for `CLIENT_ERROR`) or
`event.statusCode()`. The manager consults a policy only after a `FAILED`
or `CLIENT_ERROR` attempt. It runs the policy on the server executor, outside
its lane, and holds the target's next dial until the policy returns; if the
executor refuses, the target waits its registration period instead. The manager catches any `Throwable` from a policy and
falls back to `target.getRegistrationPeriod()` with a logged warning, so a
broken policy degrades gracefully rather than killing the manager.

### 5.3 `OpcTcpServerReverseConnector` and Attempt FSM

The transport-layer dialer. Multi-attempt and lifecycle-scoped: one connector
exists per `OpcTcpServerTransport`, lazily created on the first
`connectReverse(...)` call and disposed when the transport unbinds. Each
`connect(parameters)` invocation builds a *fresh* Netty `Bootstrap`, applies
the transport config's `reverseConnectBootstrapCustomizer`, and returns a new
`OpcTcpServerReverseConnectAttempt`.

**Per-attempt sequence:**

1. Inside the connector's lock: re-check the closed flag, mark the attempt as
   bootstrap-pending, add it to the bookkeeping set, and release the lock
   before calling `bootstrap.connect()` so shutdown started during
   `EventLoopGroup.register(Channel)` owns the in-progress admission rather
   than treating the connector as drained. If `bootstrap.connect()` throws
   synchronously, `completeBootstrapFailed()` marks the attempt closed and
   removes it from the bookkeeping set before rethrowing (per Netty's
   `Bootstrap` contract, `register(Channel)` must return a failed
   `ChannelFuture` rather than registering a channel and throwing). Once
   `bootstrap.connect()` returns, `completeBootstrap(connectFuture)` stores
   the connect future and checks whether a close was requested during
   registration; if so, `connect()` immediately closes the channel through
   `OpcTcpServerTransport.closeOrForce(Channel)`.
2. Emit `CONNECTING` to the observer. If `connectFuture` has already failed
   (for example, registration rejected on a terminated or incompatible
   `EventLoopGroup`, or `Bootstrap.init(Channel)` failure where Netty calls
   `unsafe().closeForcibly()` without setting `channel.closeFuture()`),
   fail the attempt and close/settle through `closeOrForce(Channel)`, which
   treats `!isRegistered() && !isOpen()` as already closed while keeping
   Netty's `closeFuture` barrier for registered channels. Otherwise attach the
   `connectFuture.channel().closeFuture()` observer before the connect
   listener so `attempt.closeFuture()` settles as soon as the Netty channel
   closes—even if an outer connect promise is uncancellable and held when the
   attempt is cancelled or closed, or if asynchronous registration fails
   without registering the channel.
3. The connect listener fires (on a Netty I/O thread). On failure, classify
   via `connectFailureStatusCode(cause)` (`Bad_Timeout` for
   `ConnectTimeoutException`, `Bad_ConnectionRejected` for
   `ConnectException` / `UnknownHostException` / `NoRouteToHostException`,
   `Bad_ConnectionClosed` otherwise) and fail the attempt. On success,
   atomically check `!closed && !channelClosed && attempt.attachChannel(channel)`
   under the connector lock (so concurrent `close()`, `cancel()`, or early
   channel closure cannot leak an open socket; each attempt remains tracked
   until its socket closes), and emit `CONNECTED`. Each accessor on
   `OpcTcpServerReverseConnectAttempt` (`channelFuture()`,
   `secureChannelFuture()`, `closeFuture()`, `closeAsync()`, `cancelAsync()`)
   returns a caller-owned dependent future backed by the attempt's private
   completion so one caller's timeout or completion cannot affect other
   consumers. Before handoff, `closeAsync()` and `cancelAsync()` close the
   socket through `OpcTcpServerTransport.closeOrForce(Channel)` (which asks
   the pipeline once and forces closure past the pipeline with one warning if
   refused, stalled past the 5 s bound, or sitting unregistered on a shut-down
   event loop) and return a copy of `closeFuture()`; after `HANDOFF`, they
   return an already-completed future without closing the handed-off channel
   while connector/transport shutdown still closes it.
4. `channel.eventLoop().execute(() -> writeReverseHello(...))`. Encode
   `new ReverseHelloMessage(serverUri, endpointUrl)` via
   `TcpMessageEncoder.encode(...)` and `writeAndFlush`. On failure → `FAILED`
   terminal. On success → emit `REVERSE_HELLO_SENT`, then call
   `installServerHelloPath`. Handler installation is intentionally delayed
   until the write completes so an early client `Hello` cannot be processed
   before the server's `ReverseHello` has been flushed.
5. `installServerHelloPath` adds a pipeline listener for
   `SecureChannelOpenedEvent` and `OpcTcpServerReverseConnectResponseHandler`,
   then calls
   `OpcTcpServerChannelInitializer.initializeReverseChannel(channel, config,
   applicationContext)` — which marks the channel with an internal
   reverse-connect attribute and installs the standard `UascServerHelloHandler`
   without rate limiting or the passive `Hello` deadline. Emit
   `HELLO_HANDLER_INSTALLED`.
6. The response handler decides the terminal: `HEL/F` from the client →
   `onHelloReceived` → emit `HANDOFF` and complete `channelFuture` with the
   channel; only when `onHelloReceived` wins the terminal transition does the
   handler remove itself and forward the retained Hello buffer into
   `UascServerHelloHandler` (dropping inbound bytes once the attempt is
   already terminal). `UascServerHelloHandler` installs
   `UascServerAsymmetricHandler`, which enforces
   `getOpenSecureChannelDeadline()` on reverse channels and fires
   `SecureChannelOpenedEvent` when the initial `OpenSecureChannelResponse`
   write succeeds — completing `attempt.secureChannelFuture()`. If the channel
   closes or times out before `OpenSecureChannel` completes,
   `secureChannelFuture()` fails with `Bad_ConnectionClosed` or `Bad_Timeout`.
   `ERR/F` → `onClientError` → emit `CLIENT_ERROR` and close through
   `closeOrForce`. Anything else (or exception in the handler) →
   `onFirstMessageInvalid` → emit `FAILED` and close through `closeOrForce`.

**Attempt state machine** (mirrored in
`OpcTcpServerReverseConnectAttemptState` and the SDK
`ReverseConnectAttemptState`):

```mermaid
stateDiagram-v2
    [*] --> CONNECTING : connect()
    CONNECTING --> CONNECTED : TCP success
    CONNECTED --> REVERSE_HELLO_SENT : ReverseHello flushed
    REVERSE_HELLO_SENT --> HELLO_HANDLER_INSTALLED : pipeline initialized
    HELLO_HANDLER_INSTALLED --> HANDOFF : client HEL/F
    HELLO_HANDLER_INSTALLED --> CLIENT_ERROR : client ERR/F

    state "any non-terminal" as NT
    NT --> FAILED : I/O error / malformed / channel closed pre-handoff
    NT --> CANCELLED : cancel() (e.g. target paused or updated)
    NT --> CLOSED : connector closed

    HANDOFF --> [*]
    CLIENT_ERROR --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
    CLOSED --> [*]
```

The diagram groups the three "owner-initiated or I/O" terminals
(`FAILED`, `CANCELLED`, `CLOSED`) under a single "any non-terminal" source
because the code allows any of `CONNECTING`, `CONNECTED`,
`REVERSE_HELLO_SENT`, or `HELLO_HANDLER_INSTALLED` to complete into any of
those terminals — `cancel()` from a paused target while writing
`ReverseHello`, a connector `close()` after the pipeline is installed, and
an unexpected exception during handler installation are all legal paths and
all exercised by `OpcTcpServerReverseConnectorTest`. The two
protocol-driven terminals (`HANDOFF`, `CLIENT_ERROR`) are reachable only
from `HELLO_HANDLER_INSTALLED`.

**Non-terminal vs terminal.** `CONNECTING`, `CONNECTED`,
`REVERSE_HELLO_SENT`, `HELLO_HANDLER_INSTALLED` are non-terminal and
transitioned via `transition(state)`. The five terminals
(`HANDOFF`, `CLIENT_ERROR`, `FAILED`, `CANCELLED`, `CLOSED`) are completed
via `completeTerminal(state, statusCode, cause, message)`. Terminal
completion is one-shot; once any terminal is reached, further transitions
are no-ops and the observer will not see any more events for that attempt.

**Single-threaded observer emission.** Each attempt has a per-attempt
emission loop (`emittingTransitions` flag + `pendingTransitions` queue) so
observers see a monotonic stream even when transitions happen concurrently
from multiple threads. If the observer itself triggers another transition
(e.g., a cancellation from inside an observer callback), the next emission
runs after the current one returns rather than re-entering. This is
verified by `reentrantObserverCancellationIsNotNestedInsideTransitionCallback`
in `OpcTcpServerReverseConnectorTest`.

**Channel ownership across handoff.** After `HANDOFF`, the channel logically
belongs to the server SecureChannel/Session path. The attempt's `close()`
method (intended for use after a successful handoff) will not close the
channel — it just removes the attempt from the connector's in-progress set.
The connector's own `close()` is the exception: it always closes every
channel it opened, even handed-off ones. This is the deliberate trade-off
"channel ownership transfers at handoff, but the connector remains
responsible for what it opened until it is itself closed."

### 5.4 Response Handler

`OpcTcpServerReverseConnectResponseHandler` is a `ByteToMessageDecoder`
installed only between RHE-flush and Hello-receipt. It validates that the
first response from the client is either `HEL/F` (forward into
`UascServerHelloHandler`) or `ERR/F` (terminal `CLIENT_ERROR`). Chunk type
other than `F` and unknown message types both produce `Bad_TcpMessageTypeInvalid`
and a terminal `FAILED`.

On the Hello path, it uses `readRetainedSlice(messageLength)`, removes
itself from the pipeline, calls `connector.onHelloReceived(...)` (which
drives the attempt to `HANDOFF` and completes `channelFuture`), then
`ctx.fireChannelRead(helloBuffer)` to dispatch the retained slice into the
standard handler. A `forwarded` flag with a `finally` block releases the
slice if any intermediate step throws so refcount leaks are not possible
on the error path.

### 5.5 `OpcTcpServerTransport` Integration

The reverse-connect and lifecycle entry points on the transport are:

```java
public OpcTcpServerReverseConnectAttempt connectReverse(
    OpcTcpServerReverseConnectParameters parameters);

public void openReverseConnect();

public boolean isInEventLoop();

public CompletableFuture<Void> unbindAsync();

public static CompletableFuture<Void> closeOrForce(Channel channel);
```

`OpcTcpServerTransport` uses a short internal lock only to admit, retire, or
snapshot entries and never holds it across `bind()`, `unbindAsync()`,
`unbind()`, bootstrap customizers, channel closes, or
`connector.connect(parameters)` callbacks. If shutdown has set
`reverseConnectsClosed = true`, `connectReverse(...)` throws
`IllegalStateException("transport is unbound")` before opening a socket.
If a concurrent shutdown closes the connector right after
`connectReverse(...)` releases the transport lock, `ConnectorClosedException`
is translated into the same `IllegalStateException("transport is unbound")`.

The connector itself is created lazily on the first `connectReverse(...)` call
so servers that never use reverse connect pay no cost beyond a null reference.
`bind()` splits Netty channel registration (`bootstrap.register()`) from
binding (`channel.bind(...)`) so retirement requested before or during
registration revokes permission to bind before a registered channel acquires
its address, and resets `reverseConnectsClosed = false` once bound;
reverse-only callers that restart after shutdown without calling `bind()` call
`openReverseConnect()` to re-enable reverse connects.

All channel closes—passive listeners, accepted children, and reverse-connect
sockets—go through `OpcTcpServerTransport.closeOrForce(Channel)`. It asks the
pipeline to close once; if the close is refused, stalls past the 5 s bound, or
cannot run on a terminated event loop, it logs one warning and forces closure
past the pipeline (`channel.unsafe().close(voidPromise())` on the owning live
event loop, or `channel.unsafe().closeForcibly()` on a daemon worker for a
deregistered channel whose loop has ended). Each call receives its own
caller-owned future, published independently once the socket is physically
closed (`!channel.isOpen()`), and never fails. While a live loop owns the
channel, forced closure drains outbound buffers and completes Netty's
`closeFuture()`; once a channel has been deregistered and its loop has
terminated, Netty only permits off-loop `closeForcibly()`, which closes the OS
socket without draining queued outbound writes or completing Netty's
`closeFuture()`.

This forced-close contract is promised for Milo's own transports on Netty event
loops in their normal states—either running or terminated normally. It is not
promised for channels deregistered and moved between event loops while a close
is pending, custom `RejectedExecutionHandler` implementations that park the
submitting thread, or application code that blocks a synchronous close
continuation while waiting on another caller's close.

`unbindAsync()` is the nonblocking shutdown core: it increments the transport
generation, retires active and admitted listeners, closes every listener,
accepted child, and open reverse-connect channel through `closeOrForce`, and
returns a caller-owned dependent `CompletableFuture<Void>` backed by the
retiring generation's private completion. That completion waits for every
participant in the retiring generation—including already-admitted binds and
open reverse-connect sockets—to close, and completes normally once all sockets
have closed (no retry-after-failure state or suppressed close failures).
Overlapping `unbindAsync()` calls with nothing new to retire observe the same
retiring generation, while keeping each caller's future isolated so timing out,
completing, or cancelling one caller's future never releases another caller or
an independent `unbind()` / `bind()`.

`unbind()`—and on `OpcTcpServerReverseConnectAttempt`, the blocking `close()`
and `cancel()` methods—are for independent callers and wait until their
underlying async close future settles. They refuse immediately with
`BlockingOperationException` (without waiting or starting shutdown/close)
**only** when called on one of the transport's own event loops
(`config.getEventLoop()`, exposed via `isInEventLoop()`), just as Netty's
`await()` refuses on its event loop. They promise nothing about other
executors (such as a separate pipeline `EventExecutor` or
`UnorderedThreadPoolEventExecutor`): a handler or callback on another executor
that blocks in `unbind()`, `attempt.close()`, or `attempt.cancel()` on a close
it must forward will deadlock, as it would in Netty. Callbacks and
handlers—including a `bootstrapCustomizer`, an
`EventLoopGroup.register(Channel)` hook, a pipeline handler on any executor, or
a reverse-connect attempt observer—must call `unbindAsync()`,
`attempt.closeAsync()`, or `attempt.cancelAsync()`. Shutdown waits for Netty
channel-close completion and does not promise OS-level port release beyond
Netty's close contract.

### 5.6 `OpcUaServer` Integration

`OpcUaServer` constructs the manager eagerly, passing `transports::get`
(non-mutating lookup), `config.getApplicationUri()` as the server URI,
the application context's endpoint descriptions supplier, and the
executors. Targets from `OpcUaServerConfig.getReverseConnectTargets()` are
loaded at construction.

`startup()` sequence:

1. Bind passive transports normally.
2. `reverseConnectTargetManager.startupAsync()` — runs after binding so the
   transport lookup sees the bound transports. It validates the enabled,
   unpaused targets, reopens the TCP transport's reverse connects
   (`openReverseConnect()`, which a reverse-only server needs after an
   unbind), and dials each target. The server's startup future completes,
   or the rollback below runs, once it has; the caller does not wait on the
   manager.
3. **Reverse-only startup guard.** If `boundEndpoints.isEmpty() &&
   !reverseConnectTargetManager.hasSchedulableTargets()`, startup fails with
   `Bad_ConfigurationError "No endpoints bound"`. Reverse-only servers (no
   passive bind) are explicitly supported provided at least one reverse
   target can be scheduled.
4. Any failure triggers `rollbackStartup()` which shuts down the manager
   first, then unbinds.

`shutdown()` runs one sequence on a thread of its own, and each step waits
for the one before it:

1. `reverseConnectTargetManager.shutdown()`, so no target dials while the
   transports unbind, and the manager's sockets have closed.
2. Each transport's `unbind()`, so every passive channel has closed.
3. Session cleanup, then the lifecycle participants, the namespaces, the
   event services, and the subscriptions.

Until the last channel has closed, a client can still send requests, such as
`GetEndpoints`, that need what step 3 stops, so step 3 waits for steps 1 and
2 to finish. Each step runs even if an earlier one failed; the first
failure fails the shutdown, and later ones are attached to it. A rollback of
a failed startup runs the same steps on its own thread, and what it could
not clean up, such as a transport that failed to unbind, fails the shutdown
that follows it.

Steps 1 and 2 end only once their sockets have closed: the manager and the
transport close a socket past its pipeline if the pipeline refuses or holds
the close. A transport that fails to unbind fails the shutdown, and the
sequence goes on.

A shutdown requested during startup waits for startup to finish or roll
back. It waits on a private future that nothing else depends on, and
startup completes that future before the one callers' futures copy. So the
shutdown is released before any caller hears how startup ended, and a
caller's callback may wait for the shutdown.

Its own thread is what lets the sequence wait. The manager's closes need its
lane on the server executor, the transports' closes need their event loops,
and session cleanup waits for session listener callbacks on the server
executor; a caller on any of those threads could not wait for them. So
`shutdown()` returns at once, wherever it is called, and its future
completes on the shutdown's thread. A session listener that calls it gets
an already-completed future, since the sequence waits for that callback to
return. The server's startup and shutdown completions stay private: each
caller gets its own future.

The manager supports `startup → shutdown → startup` restart cycles. Between
shutdown and the next startup, `addTarget` and `update` fail with
`IllegalStateException`; queries, `pause`, `resume`, `trigger` and `remove`
remain available.

**Public API on `OpcUaServer`** (each delegates 1:1 to the manager):

```java
ReverseConnectTargetHandle                       addReverseConnectTarget(ReverseConnectTarget target)
CompletableFuture<ReverseConnectTargetHandle>    addReverseConnectTargetAsync(ReverseConnectTarget target)
CompletableFuture<ReverseConnectTargetSnapshot>  updateReverseConnectTarget(ReverseConnectTarget target)
CompletableFuture<ReverseConnectTargetSnapshot>  removeReverseConnectTarget(UUID targetId)
List<ReverseConnectTargetSnapshot>               getReverseConnectTargetSnapshots()
Optional<ReverseConnectTargetSnapshot>           getReverseConnectTargetSnapshot(UUID targetId)
void                                             addReverseConnectTargetListener(ReverseConnectTargetListener listener)
void                                             removeReverseConnectTargetListener(ReverseConnectTargetListener listener)
```

Per-target pause/resume/trigger are only on the handle — callers that need
to re-acquire one after a restart must have retained the target's UUID and
look up by snapshot.

* * *

## 6. Session Integration

### 6.1 Decoupling SessionFsm from ChannelFsm

Before this work, `SessionFsm` reached into `OpcTcpClientTransport` directly
via `getChannelFsm()` and installed `ChannelFsm.TransitionListener`s. That
coupling was incompatible with a reverse transport that does not own a
`ChannelFsm`.

The fix introduces two small capability interfaces (Section 4.6),
`ChannelStateObservable` and `CurrentChannelProvider`, both in
`stack-transport/.../client/`. `SessionFsmFactory` now uses
`instanceof ChannelStateObservable observable` and `instanceof
CurrentChannelProvider channelProvider` checks; any transport that
implements them participates in the same recovery logic regardless of
direction.

This was a single-key rename in `SessionFsm` itself
(`KEY_CHANNEL_FSM_TRANSITION_LISTENER` →
`KEY_CHANNEL_STATE_TRANSITION_LISTENER`) and three modified regions in
`SessionFsmFactory` — the FSM topology is unchanged.

### 6.2 Connection-Loss Detection

On entering `State.Active`, `SessionFsmFactory` builds a
`ChannelStateObservable.TransitionListener` that fires `Event.ConnectionLost`
whenever it receives `connected == false`, registers it on the transport,
and stashes the handle in `KEY_CHANNEL_STATE_TRANSITION_LISTENER` for
symmetric removal on leaving `Active`.

For forward connect, the listener is invoked by
`OpcTcpClientTransport`'s `ChannelFsm`-listener bridge whenever the FSM
transitions in or out of `Connected`. For reverse connect,
`ReverseTcpClientTransport` fires `true` when a claimed channel completes
its UASC handshake and `false` when the channel later closes or the
transport is disconnected. `SessionFsm` cannot distinguish the two.

### 6.3 Race Guard Against Channels That Die Before Active

Immediately after registering the transition listener, the factory probes
`CurrentChannelProvider.getCurrentChannel()`. If the result is `null` or
`!isActive`, it fires `Event.ConnectionLost` synthetically. This catches
the race where the channel went down between SecureChannel handshake and
reaching `Active` — the transport already emitted `connected == false`
before the listener was attached. Without this probe, recovery would idle
until the next user request.

This guard is exercised by the commit `Fire ConnectionLost on missed
channel-active transition` and is one of the more subtle pieces of the
reverse-connect work; the same race exists for forward connect but is
much rarer because the forward FSM emits transitions on its own thread.

### 6.4 Service Request Routing Under Reverse Transport

`AbstractUascClientTransport.sendRequestMessage` was modified to schedule
the request timeout *before* awaiting `getChannel()`. With reverse connect,
`getChannel()` can park indefinitely if no server has dialed in yet — there
is no outbound connect attempt to fail. Scheduling the timeout up front
means a request still completes (exceptionally with `Bad_Timeout`) when its
`RequestHeader.timeoutHint` elapses even if no channel is ever produced.
After `getChannel()` resolves, the transport re-checks `pendingRequests`
before writing so a request whose timeout already fired is not emitted on
the late-arriving channel.

### 6.5 Bounded Disconnect Even With Hung FSM

`OpcUaClient.disconnectAsync()` bounds the wait for
`sessionFsm.closeSession()` by
`OpcUaClient.disconnectCloseSessionTimeoutMillis` (default 5 seconds).
After the timeout (or after `closeSession` resolves), it calls
`transport.disconnect()` unconditionally. The reverse transport's
`disconnect` fails the pending `channelFuture` so any FSM events shelved
in `Creating` or `Activating` resolve and the FSM can exit cleanly.
Without this bound, a reverse client whose server never came online would
hang in `disconnectAsync()` indefinitely.

* * *

## 7. Configuration Reference

### 7.1 `ReverseConnectManagerBuilder`

| Property | Type | Default | Description |
| --- | --- | --- | --- |
| `bindAddresses` | `List<InetSocketAddress>` | *(at least one required)* | Listener bind addresses; multi-bind supported |
| `executor` | `Executor` | `Stack.sharedExecutor()` | Runs the verifier, selectors, serialized listener callbacks, and future completions |
| `scheduler` | `ScheduledExecutorService` | `Stack.sharedScheduledExecutor()` | First-message and pending-candidate deadlines |
| `eventLoop` | `EventLoopGroup` | `Stack.sharedEventLoop()` | Listener Netty event loop |
| `firstMessageTimeout` | `Duration` | 5s | Wait for `ReverseHello` after TCP accept |
| `pendingConnectionHoldTime` | `Duration` | 30s | How long parked candidates wait for a selector, under `EXPIRE` |
| `pendingConnectionHoldPolicy` | `ReverseConnectHoldPolicy` | `EXPIRE` | `EXPIRE` after the hold time, or `KEEP_NEWEST_PER_SERVER` with no expiry |
| `maxPendingCandidates` | `int` | 64 | Pool ceiling; overflow → `PENDING_LIMIT_EXCEEDED`, `Bad_ServerTooBusy` |
| `maxRetainedCandidateSnapshots` | `int` | 1024 | Bounded history per accepted/rejected bucket |
| `reverseHelloVerifier` | `ReverseHelloVerifier` | `acceptAll()` | Admission hook, run on the callback executor |
| `bootstrapCustomizer` | `Consumer<ServerBootstrap>` | no-op | Customize each Netty `ServerBootstrap` |

### 7.2 `DiscoveryFirstReverseConnectClient.Builder`

| Property | Type | Default |
| --- | --- | --- |
| `discoverySelector` | `ReverseConnectSelector` | `any()` |
| `endpointSelector` | `ReverseConnectEndpointSelector` | `preferReverseHelloEndpointUrl(isNoSecurityAndAnonymous)` |
| `clientConfig` | `ReverseConnectClientConfigFactory` or `Function<EndpointDescription, OpcUaClientConfig>` | Builds a config from the selected endpoint + discovery endpoint list, with `setSessionEndpointValidationEnabled(false)`. Identity is not set; anonymous activation is a downstream consequence of the default endpoint selector picking an Anonymous-capable endpoint. |
| `productionSelector` | `BiFunction<discovery, endpoint, ReverseConnectSelector>` | `matchDiscoveryRoutingHints(discovery.candidate())` with missing-hint guard |
| `discoveryTransport` | `Consumer<OpcTcpClientTransportConfigBuilder>` | no-op |
| `productionTransport` | `Consumer<OpcTcpClientTransportConfigBuilder>` | no-op |

Two defaults conspire to produce the common "no-security anonymous" shape:
the default `endpointSelector` picks the first endpoint that is no-security
*and* advertises an Anonymous user token policy, and the default
`clientConfig` factory hands that endpoint to `OpcUaClientConfig.builder()`
without setting an identity (which is Anonymous by default). Overriding
just one of these will not change the other, so applications that need
secured-with-anonymous, or no-security-with-X509, should override both.

`setSessionEndpointValidationEnabled(false)` is set explicitly even though
it matches `OpcUaClientConfig`'s default — the explicit assignment is the
"opt-in default" reminder for callers who override the factory.

### 7.3 `ReverseConnectAcceptor.Builder`

Same defaults as `DiscoveryFirstReverseConnectClient.Builder` plus:

| Property | Type | Default |
| --- | --- | --- |
| `keyFunction` | `Function<ReverseConnectCandidateSnapshot, Object>` | `serverUri ?? endpointUrl ?? candidateId` |
| `clientListener` | `ReverseConnectAcceptorClientListener` | no-op |
| `errorListener` | `ReverseConnectAcceptorErrorListener` | no-op |

### 7.4 `ReverseConnectTarget.Builder`

| Property | Type | Default | Description |
| --- | --- | --- | --- |
| `id` | `UUID` | `UUID.randomUUID()` | Stable lifecycle id |
| `clientListenerUrl` | `String` | *(required)* | `opc.tcp` URL of the client listener |
| `endpointUrl` | `String` | *(required)* | Local `opc.tcp` endpoint advertised in RHE |
| `registrationPeriod` | `UInteger` (ms) | 30,000 | Default retry delay |
| `connectTimeout` | `UInteger` (ms) | 5,000 | TCP connect timeout per attempt |
| `enabled` | `boolean` | `true` | Disabled targets are never scheduled |
| `paused` | `boolean` | `false` | Paused targets remain observable but unscheduled |
| `retryPolicy` | `ReverseConnectRetryPolicy` | `registrationPeriod()` | Delay after a failed attempt or a client error |

### 7.5 `OpcTcpServerTransportConfig` (Reverse-Connect-Related)

Two knobs:

| Property | Type | Default | Description |
| --- | --- | --- | --- |
| `reverseConnectBootstrapCustomizer` | `Consumer<Bootstrap>` | no-op | Customize the outbound Netty `Bootstrap` built inside `OpcTcpServerReverseConnector.connect(...)` |
| `openSecureChannelDeadline` | `UInteger` (ms) | `10_000` | Maximum time from `Hello` to initial `OpenSecureChannelResponse` write completion on reverse channels |

The connect timeout is per-attempt (`parameters.connectTimeoutMillis()`)
rather than a config knob. The channel pipeline is shared with the
passive path via `getChannelPipelineCustomizer()`. Passive `helloDeadline`
applies only to passive listener channels; reverse channels skip it and
enforce `openSecureChannelDeadline` once `Hello` arrives.

### 7.6 `OpcUaServerConfig` (Reverse-Connect-Related)

One new method:

```java
default Set<ReverseConnectTarget> getReverseConnectTargets() {
  return Set.of();
}
```

Builder additions: `setReverseConnectTargets(Set)`,
`addReverseConnectTarget(ReverseConnectTarget)`. Stored as an immutable
copy in the inner `OpcUaServerConfigImpl`. The existing
`getExecutor()` and `getScheduledExecutorService()` are reused; no new
executor knobs.

### 7.7 `OpcUaClient` (Reverse-Connect-Related)

| Property | Type | Default | Description |
| --- | --- | --- | --- |
| `OpcUaClient.disconnectCloseSessionTimeoutMillis` | `long` (ms) | 5,000 | Max wait for `sessionFsm.closeSession()` before forcing `transport.disconnect()`. Package-private; test-overridable. |

* * *

## 8. Testing

### 8.1 Wire Format

```bash
mvn -q verify -pl opc-ua-stack/stack-core -am -Dtest=ReverseHelloMessageTest
mvn -q verify -pl opc-ua-stack/stack-core -am -Dtest=MessageTypeTest
```

`ReverseHelloMessageTest` covers round-trips, null and empty fields,
oversize rejection (`Bad_EncodingLimitsExceeded`), truncated headers
(parameterized 0-7), invalid length encodings (`Bad_DecodingError`),
non-`RHE` types, non-final chunk types. `MessageTypeTest.testExistingMessageTypeOrdinalsRemainStable`
pins `ReverseHello = 6` so future enum reordering cannot silently break
persisted state.

### 8.2 Transport Unit Tests

```bash
mvn -q verify -pl opc-ua-stack/transport -am -Dtest=OpcTcpServerReverseConnectorTest
mvn -q verify -pl opc-ua-stack/transport -am -Dtest=OpcTcpServerTransportTest
mvn -q verify -pl opc-ua-stack/transport -am -Dtest=OpcTcpClientChannelInitializerTest
mvn -q verify -pl opc-ua-stack/transport -am -Dtest=OpcTcpServerChannelInitializerTest
```

`OpcTcpServerReverseConnectorTest` exercises the per-attempt FSM end-to-end:
successful handoff, connect failure, peer close before Hello, oversized /
non-final / wrong-type Hello headers, throwing pipeline customizer, close
and cancel before Hello, cancel-from-event-loop, observer reentrancy,
terminal-state stickiness under concurrent transitions
(50-iteration stress), and synchronous `Bootstrap.connect()` exceptions not
leaking attempts.

### 8.3 Client SDK Unit Tests

```bash
mvn -q verify -pl opc-ua-sdk/sdk-client -am -Dtest=ReverseConnectManagerTest
mvn -q verify -pl opc-ua-sdk/sdk-client -am -Dtest=ReverseConnectAcceptorTest
mvn -q verify -pl opc-ua-sdk/sdk-client -am -Dtest=ReverseConnectEndpointSelectorsTest
mvn -q verify -pl opc-ua-sdk/sdk-client -am -Dtest=ReverseConnectProductionSelectorsTest
mvn -q verify -pl opc-ua-sdk/sdk-client -am -Dtest=ReverseConnectEndpointSelectionFailureTest
mvn -q verify -pl opc-ua-sdk/sdk-client -am -Dtest=DiscoveryFirstReverseConnectClientCancellationTest
mvn -q verify -pl opc-ua-sdk/sdk-client -am -Dtest=ReverseTcpClientTransportTest
mvn -q verify -pl opc-ua-sdk/sdk-client -am -Dtest=OpcUaClientReverseConnectTest
```

`ReverseConnectManagerTest` exercises bind/unbind ordering (no orphan
`unbound` on partial startup failure), malformed-first-message rejection,
late first-message timeout, the first-message-vs-decode race, verifier
rejection, refcount safety on error close, forced-close timeout
cancellation, bounded snapshot history, the verifier-outside-lock channel
race, claim/reject lifecycle, and concurrent arrivals into a single
selector. It also holds the lifecycle contract:

- no startup deadlock when a connection reaches one listener while another
  binds;
- no listener left open by an interrupted startup, or by one whose listener a
  concurrent shutdown closes;
- blocking calls that refuse on the manager's own event loops and its own
  thread, the asynchronous forms working from another Netty executor's
  thread, concurrent starters that share one outcome, and callers that cannot
  complete each other's futures;
- managers that share an event-loop group and stop each other from its loops;
- a stop that forces a refused listener close and goes on, waits for a socket
  still registering on another loop, retires a socket whose registration a
  full loop refused, forces a refused close of an accepted socket, completes
  only once the listener socket is released, even from a full loop, closes an
  undelivered claim past a refusing pipeline, and a cancelled claim whose
  delivery is still queued, even before the manager's completion action runs,
  closes a socket whose earlier
  close was refused, ends on an event loop that has shut down, and completes
  while a refused verifier still runs;
- a stop that observes a close finishing after its loop has ended, as with
  `SO_LINGER`, alone or overlapping another close, and closes a deregistered
  listener or accepted socket that outlives its loop;
- a startup that refuses a customizer replacing the child handler, and fails
  at once on a shut-down group of the wrong kind;
- refused registration deliveries run one at a time, no callback and no hold
  expiry's cancellation runs on Netty's global executor, a rejection closes a
  socket deregistered from its loop, and a registration closed before it is
  active, cancelled while its selector is matched, or whose future is done
  before the manager hears of it, does not claim;
- sockets accepted after a failed stop retired, not kept, a listener's
  address bound again at once while an accepted socket lingers, outside
  Windows, and `SO_REUSEADDR` left at its default on Windows;
- every caller of a failed startup told its failure, during its rollback and
  after;
- no callback, and no error from a late verifier, after the stop completes;
- claimed heard after pending, and `Bad_ServerTooBusy` at the pending limit;
- user code kept off the event loop, even when the executor refuses a task,
  and a claim delivered at most once;
- the hold expiry scheduled outside the state lock;
- the `KEEP_NEWEST_PER_SERVER` hold policy.

`ReverseTcpClientTransportTest` drives the transport through its public API,
over an `EmbeddedChannel` or a started manager that a plain socket dials. It
covers direct-mode terminal stickiness, the `Bad_TcpEndpointUrlInvalid` rearm
path, transition-listener ordering when a callback disconnects the transport,
the rearm-before-disconnect-notification ordering guarantee, also with a
joining `connect()`, the selector running off the event loop when the
transport rearms, attempts that end before they register or while their
selector decides claiming nothing, each `connect()` answering for its own
attempt, channel-bound requests around a lost channel, CloseSecureChannel for
a disconnect during the handshake or on the channel's own loop, a
disconnect that lands while the manager commits a claim, overlapping
disconnects, timed-out requests leaving their attempt, and a disconnect
settling after the channel's event loop has terminated.

`DiscoveryFirstReverseConnectClientCancellationTest` covers cancellation
of the public future, cancellation of the production-stage future, and
the race where production completes after cancellation arrives.

### 8.4 Server SDK Unit Tests

```bash
mvn -q verify -pl opc-ua-sdk/sdk-server -am -Dtest=OpcUaServerReverseConnectTargetTest
mvn -q verify -pl opc-ua-sdk/sdk-server -am -Dtest=ReverseConnectTargetManagerTest
mvn -q verify -pl opc-ua-sdk/sdk-server -am -Dtest=ReverseConnectTargetSnapshotTest
```

`OpcUaServerReverseConnectTargetTest` exercises reverse-only startup, the
startup guard, a pause that races a real client's `Hello`, and starting and
stopping the server from a task on its own single-threaded executor.

`OpcUaServerLifecycleParticipantTest` covers the server's shutdown sequence:
a teardown that waits for a held TCP channel close before it stops a
participant, a channel that refuses its close and is closed anyway, a
session listener on the server executor's only worker that waits for the
shutdown it requests, a startup callback that waits for the shutdown that
abandoned the startup, a transport whose unbind throws, and callers whose
lifecycle futures are their own.

`ReverseConnectTargetManagerTest` plays the stack's side of each attempt
with a fake transport, a manual clock, a scheduler whose timers the test
fires, and an executor that runs each task at once, so a race becomes an
order of events the test chooses. It covers the rule from Section 1.4 (a
spare once a SecureChannel opens, at most one unfinished handshake, an
immediate redial after a close without error, a retry delay that a close
does not cut short, and pacing of rule-driven dials and of retries), what
pause, update, removal and shutdown close and keep, a dial cancelled before
its connect starts and one whose handle arrives after the change, removal
and shutdown completing only once their sockets have closed (handed off or
not), a channel that refuses its close and is closed anyway, one shared
shutdown that a restart waits out, a re-added id announced after its old
removal, snapshots that match each listener event, blocking forms refusing
on the lane and on the transport's event loops but waiting on an unrelated
one, retry-policy failures, and executor rejection, including a refused retry
evaluation.

`ReverseConnectTargetSnapshotTest` verifies the defensive `Throwable` copy
through mutation of the original stack trace, cause chain, and suppressed
list.

### 8.5 Integration Tests

```bash
mvn -q verify -pl opc-ua-sdk/integration-tests -am \
    -Dtest=OpcUaClientReverseConnectTest
mvn -q verify -pl opc-ua-sdk/sdk-client -am \
    -Dtest=DiscoveryClientReverseConnectTest
mvn -q verify -pl opc-ua-sdk/sdk-client -am \
    -Dtest=OpcUaClientDisconnectTest
```

Only `OpcUaClientReverseConnectTest` lives under
`opc-ua-sdk/integration-tests`. `DiscoveryClientReverseConnectTest` and
`OpcUaClientDisconnectTest` are end-to-end in nature but currently live in
the `sdk-client` test source set. Note that there are two test classes
named `OpcUaClientReverseConnectTest`: a unit-level one in `sdk-client`
(Section 8.3) and the integration-level one in
`opc-ua-sdk/integration-tests/.../stack/transport/server/tcp/`. They cover
different layers despite sharing a name.

The integration-level `OpcUaClientReverseConnectTest` is the full
end-to-end suite: pre-configured client + server target, secured connection,
shared-listener routing across two servers, dynamic claim by application
code, discovery-first flow, acceptor key release, acceptor pre-start
candidate pickup, acceptor stop racing endpoint selection, direct-vs-manager
mode rearm difference, concurrent-arrival selector behavior, and
CloseSecureChannel on disconnect. The full acceptance criteria are best read
as the test names — each describes one guarantee of the feature.
`EccSessionIntegrationTest.activatesSessionOverReverseConnect` opens a Session
over reverse connect on an ECC policy, whose signatures cover the channel
thumbprint, and
`ServerCertificateRotationTest.reverseConnectReactivationAfterRotationKeepsSession`
keeps that Session across a rotation of the Server's certificate.

### 8.6 Examples

The `milo-examples/client-examples/` module contains three end-to-end
examples:

- `ReverseConnectExample.java` — Single Milo server + Milo client, all in
  one JVM. Shortest demonstration of the discovery-first path.
- `ReverseConnectSharedListenerExample.java` — Two servers sharing one
  client `ReverseConnectManager`, driven by a `ReverseConnectAcceptor`.
- `prosys/ProsysReverseConnectExample.java` — Discovery-first client
  waiting for a real Prosys Simulation Server's reverse connection.

* * *

## 9. Key Design Decisions

### Shared Listener, Many Selectors

The client uses a single `ReverseConnectManager` per application — typically
one binding several ports — that serves many concurrent
`ReverseConnectSelector` registrations. This avoids the "one listener
socket per server" anti-pattern and lets a single firewall hole accept
inbound connections from N servers. The trade-off is that an application
multiplexing many servers must supply selectors precise enough to avoid
cross-pollination; the
`sharedListenerRoutesEndpointSpecificClientsWithoutCrossHandoff`
integration test pins this contract.

### Candidate State Machine in the Manager (Not the Transport)

The candidate FSM lives in `ReverseConnectManager`, not in the transport
layer. The rationale: the lifecycle from accept to claim is policy
(verifier, selector, hold time, pending limit), not protocol. The transport
layer only deals in claimed channels and the standard UASC pipeline.
Keeping the FSM in the SDK means the policy can be inspected and observed
through snapshots and listeners without exposing transport internals.

The alternative — pushing the verifier and pending pool into a new
transport-layer Netty handler — was rejected because it would have
required exposing transport-internal channel handles through the SDK
listener API to support `claim(UUID)` and reject-on-snapshot, and because
the hold-time timer and pending-limit semantics are application policy
rather than protocol concerns. Keeping the FSM in the SDK keeps the
transport package focused on the bytes-on-wire path.

### A Short Lock and Ordered Lanes in the Client Manager

The client manager keeps a short state lock, and sends events through a lane
filled in commit order, rather than running on a serial lane that owns its
state. Listeners call `claim()` and `reject()` synchronously from their
callbacks and expect them to take effect at once; on a lane those calls would
have to wait for the lane, and with a shared single-thread executor they would
wait for themselves. The lock makes those calls immediate. The events lane
gives the property a serial owner would: events in the order of the state
changes. The rule that keeps the lock safe is that it is never held across a
wait, user code, Netty I/O, or a call to the application's scheduler.

The lifecycle is asynchronous at its core, and the blocking forms wrap it for
independent callers. No thread-local marker decides whether a caller may wait:
a callback that hands its work to another executor would escape any such
marker. Netty's own threads are known, and never wait; everything else that
the manager runs is documented as not blocking on it.

The stop promises free ports for the listeners alone. Waiting for every
accepted socket's release as well took a check on each child's event loop,
which a loop that is full or shutting down can refuse, and a cleanup path that
had to outlive a stop that had already ended. `SO_REUSEADDR` on the listeners,
on Linux and macOS, gives a new listener its address without that wait. On
Windows the JDK's exclusive binding is the safer default, and is kept.

The client manager closes its sockets by the server transport's rule,
`OpcTcpServerTransport.closeOrForce()`, rather than a rule of its own. Earlier
revisions waited for the result of each close they asked for, retried a close
that failed, and kept a deadline for a result that never came; each round of
review found another Netty path where a close went unobserved, and faults in
the deadline itself. Forcing a refused or stalled close past the pipeline
makes every close end with the socket closed, so the stop waits only for what
it can always observe: a socket's close, and a listener's release. It needs no
deadline, and no state that retries a close.

### Capability-Based Transport SPIs

`ChannelStateObservable` and `CurrentChannelProvider` replace the previous
direct dependency from `SessionFsm` on `ChannelFsm` (which was
`OpcTcpClientTransport`-specific). The alternatives considered were:

- *Move `ChannelFsm` to a shared layer* — would force the reverse transport
  to model its lifecycle as a `ChannelFsm`, which it cannot (no outbound
  connect attempt).
- *Add `instanceof` branches for each transport type* — does not scale and
  was the pattern being explicitly avoided.

The capability interfaces are minimal (one method + a listener interface;
one accessor) and explicit so any future transport can opt in. The
`SessionFsm` rename to `KEY_CHANNEL_STATE_TRANSITION_LISTENER` reflects
this generality.

### `strict-machine` Not Used Here

The example doc in the writing-architecture-documents skill mentioned
`strict-machine` for the FSMs. The actual implementation does not use
`strict-machine` — the candidate FSM lives in `ReverseConnectManager` as a
direct state field guarded by the manager's lock, and the per-attempt
server FSM is an `AtomicReference<State>` in
`OpcTcpServerReverseConnectAttempt` with a CAS loop and a
`pendingTransitions` queue. The reasoning is locality: both FSMs are
sufficiently small (4-6 states, a handful of events) that the cost of
adding the dependency is higher than the cost of writing the transitions
inline, and the inline form gives finer control over what runs inside the
lock vs. outside (a strict requirement for the manager's verifier-outside-lock
contract).

### Per-Attempt Connector Objects, Not Per-Target

`OpcTcpServerReverseConnector` is multi-attempt: every call to
`OpcTcpServerTransport.connectReverse(...)` builds a fresh
`OpcTcpServerReverseConnectAttempt` against the same connector. The SDK
manager decides when each target dials (Section 1.4) and keeps a record for
each of a target's sockets. The alternative — one long-lived connector per
target — was rejected because the connector's bookkeeping (open channels,
in-flight attempts) is most naturally per-transport, and the SDK already
has the per-target model. The transport layer knows nothing of a target's
other sockets; the SDK's idle-connection invariant is the single source of
truth.

### One Serial Lane and a Record per Socket

`ReverseConnectTargetManager` keeps its state on one serial lane, an
`ExecutionQueue` on the server executor. Stack callbacks, timers and API
calls post tasks to it, so no lock guards the state, and no stack callback
waits for anything on a Netty thread. A socket's record exists from the
moment its dial starts, and each callback for that socket reaches it by
identity, so nothing needs a generation counter to tell a stale callback
from a current one.

Each socket's state is explicit, and one admission step, reading only those
states, the target's one timer and its pacer, decides every automatic dial.
Races resolve through the stack's own outcome: a pause or update that closes
a socket the client's `Hello` has just handed off does nothing in the stack,
and the socket's record moves on to `NEGOTIATING` when the handoff is
reported. The one race the lane cannot see, between deciding a dial and its
connect task starting, is settled by a single flag that the task and the
lane claim. A socket closes on one transition, once the stack has reported
the attempt's end and its close future; removal and shutdown wait for that.
Each change is published before listeners hear of it, so a listener's view
of the registry is never older than its event.

The lane runs on the server executor rather than the scheduler, so timers
stay cheap, and `connectReverse()` runs outside the lane because resolving
the client listener's host can block.

### Two Transport Modes (Manager-Bound vs Direct)

`ReverseTcpClientTransport` exposes both a manager-bound mode (rearmable
selector) and a direct mode (one-shot connection). The reason for both:
manager-bound is the natural choice for long-lived clients that need to
survive transient reverse-connect failures; direct mode is the natural
choice for one-shot discovery flows (`DiscoveryClient.getEndpoints`) and
application code that owns the claim itself. The
`directReverseConnectionDoesNotRearmAfterFailedHandshake` and
`connectAsyncRearmsAfterFailedClaimedReverseConnection` tests pin the
behavioral contract.

### Defensive Throwable Copy in Snapshots

`ReverseConnectTargetSnapshot.lastError()` returns a defensive copy of the
exception on every read. The trade-off is explicit type loss — callers
cannot `instanceof UaException` the returned `Throwable`. The
`lastStatusCode` field is provided to recover the UA status. The
alternative — sharing the original exception with listeners — would let a
buggy listener that mutates the stack trace corrupt the manager's stored
state, which had been a real risk identified during hardening.

### Retry Policy as Functional Interface, Not Class Hierarchy

`ReverseConnectRetryPolicy` is a single-method interface returning a
delay given `(target, event)`. Two stock policies cover the common cases.
The alternatives — a class hierarchy with abstract methods for each event
type, or a builder-driven policy with exponential/jitter/cap knobs — were
rejected as more complex than needed for a feature where:

1. Most callers want a constant cadence.
2. Callers who need adaptive policy already have all the inputs
   (`event.state()`, `event.statusCode()`, `target.getRegistrationPeriod()`)
   and can express any algorithm directly.
3. The interface lives entirely in user code; nothing in the manager
   depends on a particular policy shape.

The manager's `try/catch` around policy invocation, with a
`registrationPeriod()` fallback, ensures a broken policy degrades
gracefully.

### Discovery-First as a Helper, Not a Required Path

`DiscoveryFirstReverseConnectClient` and `ReverseConnectAcceptor` are
helpers. The primitive (`ReverseConnectManager` + `ReverseConnectSelector`
+ `OpcUaClient.createReverseConnect`) supports applications that already
know the endpoint and want a direct manager-bound connection. The
two-pass discovery flow is opt-in. This matches the layering principle
that the SDK provides composable primitives and helpers; it does not
force a particular workflow.

### No Rate Limiting or Passive Hello Deadline on Reverse Server Channels

`OpcTcpServerChannelInitializer.initializeReverseChannel` deliberately
skips `RateLimitingHandler` and marks the channel with an internal attribute so
`UascServerHelloHandler` skips the passive `Hello` deadline. Both protections
exist for inbound connections from untrusted peers; reverse-connect channels
are initiated by the server itself, and OPC 10000-6 §7.1.3 Table 78 allows a
client to hold an idle socket after `ReverseHello` until it needs a
SecureChannel. Once the client sends `Hello`, `UascServerAsymmetricHandler`
enforces `getOpenSecureChannelDeadline()` so a stalled handshake cannot wedge
the target indefinitely. Passive listener channels keep their existing
`helloDeadline` behavior unchanged, including `uint(0)` closing immediately.

### Production-Selector Default Is Loose

`ReverseConnectProductionSelectors.matchDiscoveryRoutingHints` treats
absent hints as "no constraint": a discovery candidate with only a
`ServerUri` matches any production candidate carrying that `ServerUri`,
regardless of endpoint URL. This is deliberately permissive because real
identity verification happens in the production SecureChannel handshake.
Applications needing strict identity binding (a load balancer fronting
multiple instances sharing one endpoint URL) can supply a custom
`productionSelectorFactory` via the acceptor / discovery-first builder.
The default's missing-hint guard prevents the most dangerous
mis-configuration — a discovery candidate with neither hint would match
*anything*, so the helper short-circuits with `Bad_ConfigurationError`
instead.
