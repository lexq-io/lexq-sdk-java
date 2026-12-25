# Client contract

`io.lexq:lexq-sdk` follows v0.3.0 of the LexQ SDK specification. The specification's
version numbers are separate from this library's. [spec/SPEC.md](spec/SPEC.md) is an
unchanged copy of that version and says what the client must do when it calls LexQ.
This file lists where the client does not yet do what that version says, and it maps the
specification onto Java.

## Not followed yet

Until an item is closed, the client does what the item says instead.

- **Informational responses** ([Reading a response](spec/SPEC.md#reading-a-response)): on
  JDK 17 updates before 17.0.13, JDK 18, and JDK 19, the JDK's HTTP client skips none. The
  client reads one as the final response, and the attempt fails. An attempt that gets an
  unrequested `101` fails as `response` there, not as `connection`.
- **Connections over HTTP/1.1** ([Connections](spec/SPEC.md#connections)): the JDK's HTTP
  client picks the connection for each request and reads the answer itself. So the client
  falls short in three ways where the server, or a proxy on the way, does not take HTTP/2.
  - After a connection is lost, other calls can still use one that was open then. A retry
    can too, in the cases that [When LexQ is silent](#when-lexq-is-silent) names.
  - The client sends the whole request before it reads the answer. An answer that comes
    earlier can be lost when the server closes the connection behind it, and the attempt
    then fails as `connection`. When the server neither closes the connection nor reads the
    rest of the request, and the rest is more than the operating system's buffers hold, the
    attempt times out.
  - What arrives together with the end of an answer goes unnoticed. If it is the start of an
    answer that nobody asked for, the next call on that connection takes that answer for its
    own, or fails as `connection`.
- **Early answers over HTTP/2** ([Connections](spec/SPEC.md#connections)): when the server
  answers before the whole request has gone out, and then neither takes the rest nor closes
  the stream, the attempt times out. On some JDKs before 21, such as 17.0.13, it also times
  out when the server does close the stream.
- **Where the client starts** ([Sending a request](spec/SPEC.md#sending-a-request)): the
  client recognizes a mobile app only by `java.vm.name`, which is `Dalvik` on Android. In
  a mobile app or a web page whose Java runtime reports another name, the client starts.

## Language mapping

| What the specification leaves to each SDK | The Java client |
|---|---|
| The shape of a call | Each call has a blocking form, `execute`, and an asynchronous form, `executeAsync`, and both take the fallback, a `Function` that receives the error, as their last parameter. The blocking form returns an `ExecuteResult`: a `DecisionResult` with LexQ's decision, or a `FallbackResult` with the fallback's value and the error. The asynchronous form returns a `CompletableFuture` of that result. The blocking form runs the fallback on the calling thread, and the asynchronous form on one of the client's threads. If the fallback throws, the blocking form throws that exception, and the asynchronous form's future completes exceptionally with it. |
| The error type, and how a programming error is reported | The fallback receives a `LexqException`, an unchecked exception. A programming error throws before anything is sent, from the builder method that takes the argument or from the call: `NullPointerException` for a `null` argument, the fallback included, and `IllegalArgumentException` for an argument out of range, such as a deadline that is not positive or is longer than `Long.MAX_VALUE` nanoseconds, or a group ID that the specification rules out. The asynchronous form throws these instead of returning a future. A call without a fallback does not compile in Java, Kotlin, or Scala, and a test runs the JDK's compiler on such a call and fails if the call compiles. Where the client refuses to start, `LexqClient.Builder.build()` throws an `IllegalStateException`. |
| How it writes the reasons and the two values of `source` | As the constants of two enums, named as the specification names them but in upper case: `Reason` has `BREAKER_OPEN`, `INVALID_INPUT`, `DEADLINE`, `TIMEOUT`, `CONNECTION`, and `RESPONSE`, and `Source` has `LEXQ` and `FALLBACK`. When a version of the specification adds a reason, the client adds a constant to `Reason`, and [CONTRIBUTING.md](CONTRIBUTING.md) counts that as a breaking change. |
| The exact decimal type, and how to compare two numbers by value | `java.math.BigDecimal`, which keeps the digits and the scale, so `1.50` stays `1.50`. Compare two numbers with `compareTo`: `equals` is false between `20` and `20.0`, and so is `==` in Kotlin, which calls `equals`. `totalProcessingTimeMs` is a `long`. |
| The text it writes for a number that carries no text of its own | A `BigDecimal` goes out as its `toString()` writes it, so `0.0000001` goes out as `1E-7`, and `1E+400` keeps its exponent. A `BigInteger`, `long`, `int`, `short`, or `byte` goes out as its decimal digits. For a `double` or a `float`, the client starts from the text that `Double.toString` or `Float.toString` writes in JDK 19 and later, drops the trailing zeros after its decimal point and before any `E`, and writes the resulting number as `BigDecimal.toString()` does. So `0.1` goes out as `0.1`, not as the 55 decimal places of `new BigDecimal(0.1)`; `100.0` goes out as `100`; `0.0001`, which `Double.toString` writes as `1.0E-4`, goes out as `0.0001`; `0.0000001` goes out as `1E-7`; and `10000000.0`, which `Double.toString` writes as `1.0E7`, goes out as `1E+7`. `Double.toString` and `Float.toString` changed in JDK 19, and earlier JDKs write some values differently, such as `2e23` as `1.9999999999999998E23` instead of `2.0E23`. On those JDKs the client does not call them but computes the text that JDK 19 and later write, so every Java version it supports sends the same text for the same value, and `2e23` goes out as `2E+23`. |
| The cancellation mechanism | Interrupting the thread that waits in the blocking form, or canceling the future that the asynchronous form returns. Canceling a future made from that one, such as with `thenApply`, does not cancel the call. The client stops the attempt in flight. An interrupted call leaves the thread's interrupt status set and throws `CancellationException`, the exception `join()` throws for a canceled `CompletableFuture`. |
| Where it refuses to start | `LexqClient.Builder.build()` throws on Android, where `java.vm.name` is `Dalvik`. A desktop app's JVM looks like a server's, so the client starts there, and the documentation says to keep the client out of desktop apps. |
| How a field LexQ adds later reaches the caller | `DecisionResult.data()` keeps every field of `data` in a map, nested objects and lists included, so a field LexQ adds, even one inside a trace, reaches the caller before the client's types name it. When the types name such a field in a later release, its type accepts `null`, so it is never a primitive such as `long` or `boolean`. A field that holds a LexQ enum value, such as `status` in `decisionTraces`, is a `String`, so `null` and a value LexQ adds later both arrive. |
| Which collections it refuses because it cannot rely on their order | Every `Collection` that is not a `List`, such as a `Set` or the `values()` of a map. The `Collection` interface promises no order, and the client accepts only a `List`, so it refuses even a `TreeSet` or a `LinkedHashSet`, whose classes define one. `Set.of` and the `values()` of `Map.of` can iterate in a different order each time the JVM starts. |
| Which key names could change how its own objects behave or which types its parser creates, and how it keeps them ordinary keys | `@class`, `@type`, and every other key stay ordinary keys. The client's JSON reader creates only maps, lists, strings, `BigDecimal` values, booleans, and `null`, and never picks a class from a key. |
| How one client is shared across concurrent calls | A service creates one client and shares it. The client is safe to call from many threads at once, and those calls share its breaker. They also share its connections, as [Connections](#connections) says. |
| The version of HTTP it uses with LexQ, and how it follows [Connections](spec/SPEC.md#connections) | HTTP/2, and HTTP/1.1 where the server, or a proxy on the way, does not take HTTP/2. See [Connections](#connections). |
| Any rule that only its language has | An attempt's timeout covers the whole response, but a timeout set with `HttpRequest.Builder.timeout()` in the JDK's HTTP client can stop counting once the headers arrive, so that setting cannot be the attempt timeout on its own. The JDK's HTTP client neither throws on an error status nor follows a redirect by default. One built with `Redirect.NORMAL` sends `x-api-key` to the new address, even on another host, and after a `307` or `308` it sends the body too, so the client keeps the default policy, `Redirect.NEVER`. JDK 17.0.13, 21.0.5, and 23.0.1 and their later updates, and JDK 24 and later, skip at most 8 informational responses in one attempt by default, and an attempt that gets a 9th fails as `connection`. `URLEncoder.encode` writes a space as `+`, so it cannot encode the group ID. In place of an unpaired surrogate, `String.getBytes(StandardCharsets.UTF_8)` silently writes `?`, and `URLEncoder.encode` writes `%3F`, so the client checks the group ID for one before it encodes the ID. The facts and contexts take only a `Map` with `String` keys, a `List`, a `String`, a `Boolean`, `null`, a `BigDecimal`, a `BigInteger`, a `Long`, an `Integer`, a `Short`, a `Byte`, a `Double`, and a `Float`. Any other value, such as an array, an enum, a `Character`, an `Instant`, an `AtomicLong`, or a subclass of `BigDecimal` or `BigInteger`, fails the call as `invalid_input`. |

## Connections

The client sends its attempts with the JDK's `HttpClient`, which keeps connections open for
later calls and, over HTTP/2, sends every request on one connection. The client works
around four things that the `HttpClient` does. LexQ is called silent here while attempts
wait on an open connection and get no answer. These times add up until an answer comes. An
attempt that hangs while LexQ answers later ones does not count, and neither does one that
took a fiftieth of its time or longer to get its connection, because LexQ may only need more
time than was left.

- It goes on sending on a connection that a firewall has forgotten without telling either
  end, and it has no method that closes one. When LexQ is silent for too long, the client
  tries a second `HttpClient`, as [the next section](#when-lexq-is-silent) says.
- It fails the requests past the number that the server takes at once on an HTTP/2
  connection. The client lets these attempts wait, and each answer makes room for the one
  that has waited longest. When some still wait after 100 ms and LexQ has been silent for
  less than 200 ms, one of them opens the connection of a second `HttpClient`, and once
  that has brought a decision, both connections are used. LexQ can still answer too slowly
  for all the calls that come in, or not at all, and then failed calls have to open the
  breaker. So an attempt fails at once, as `connection`, when another one has already waited
  for 2 seconds, or for a quarter of the time that the new one has if that is shorter. While
  LexQ takes more than half of an attempt's time for an answer, an attempt that gets no place
  fails at once too, and a full connection is no reason to use the second one: LexQ may have
  too much to do then, and more requests at once could make it slower. The last answer shows
  how long LexQ takes, but a slow one raises that time by at most a quarter and 1 ms. When
  LexQ has been silent for a second, at most 10 of the attempts that wait try the second
  `HttpClient`, and the others fail in the same way.
- It can come to refuse every request. It shuts down for good when its executor or its own
  thread throws, such as when no thread can start or the heap is full, and over HTTP/2, it
  goes on counting a request that was canceled before it went out. The executor that the
  client gives it never throws, and runs a task on the current thread when no other can
  start. When an `HttpClient` has shut down, or refuses a request at once although no other
  one is on its HTTP/2 connection, that attempt uses a second one. The next ones wait until
  LexQ has answered there, for a second at most.
- It closes a connection that is still opening when the request for it is canceled, so calls
  whose deadline is shorter than the opening would never find one open. Over HTTP/2, the
  client lets one go on opening for up to 10 seconds after its attempt has ended, and sends
  no body on it for that attempt.

A request that got no place or no connection and is sent again is still the same attempt,
because LexQ cannot have run it.

### When LexQ is silent

The connection may be lost, but LexQ may also hang or be slow, and a new connection may be
worse than the open one. So calls stay where they are until LexQ has been silent there for a
second and an attempt has ended without an answer, or until it has been silent for 9 seconds.
Then one call at a time tries a second `HttpClient`. So does each call that has just lost an
attempt on the first one, unless LexQ has been silent on the second one for a second too. An
attempt is lost when its connection breaks, or when it times out after it took less than a
fiftieth of its time to get its connection.

- When a decision comes there, every call moves there, unless decisions come on the first one
  again by then. Attempts that still wait on the first one can still get their answers. Once
  the calls have moved, the `HttpClient` that they left counts as the second one.
- When an error comes there, something other than LexQ may have sent it. Calls move there
  only if the first one refuses every request, or if LexQ has been silent on the first one
  for 9 seconds, because an error at once is better than waiting. Until a decision comes
  there, one call at a time still tries the first one, and any answer on the first one brings
  the calls back. No call tries the first one again when it refuses every request, or when
  its last 5 answers were errors that the breaker does not count, such as a `403` after the
  quota is used up.
- When LexQ does not answer there, or an error moves no calls, the calls stay on the first
  one for a second, and until an attempt on the first one has an answer or has ended. An
  attempt that took a fiftieth of its time or longer to get its connection and then timed out
  or was canceled counts here when it was on the second one, but not when it was on the first
  one.
- When no connection opens there, the attempt goes back to the first one, unless that one
  refuses every request: at once when the connection fails, and otherwise after 2 seconds, or
  after three quarters of the time that the attempt has left if that is shorter. The next call
  tries again a second later at the earliest, or once that connection has opened after all.
- An attempt with less than 3 times the time that the last connection took to open goes back
  sooner, because the first one may work and answer before another one opens: at once, or
  after a tenth of its time if one has been open there. That connection goes on opening, and
  the next attempts with so little time stay on the first one until it has opened or failed.
  The `HttpClient` does not tell how long an opening takes. So the client notes how long an
  attempt waits for its connection when that is a fiftieth of its time or longer, or when no
  connection has been open there before.

Over HTTP/1.1, a firewall can forget many open connections at once. There, when a call has
lost an attempt on the first one, its next attempt uses an `HttpClient` made no earlier than
a second before that, when there is one or the client may make it. An attempt with less than
3 times the time that the last connection took to open stays on the first one.

The client makes the second `HttpClient` when it needs one and has none. It makes another
when LexQ has been silent there for a second too, or when no attempt uses it and its last
answer is 20 seconds old. Over HTTP/1.1, these 20 seconds count from when its first
connection opened. From one time to the next, the client waits for 1 second, 2 seconds, 4
seconds, and so on up to 10 minutes. It starts over at 1 second after the longest wait and
once a new one has brought a decision, and it waits for at least 30 seconds while the last
one has a connection and no answer. For a full connection, it makes another only if the
second one is at least 20 seconds old, whatever this wait is. A try that fails, such as when
no thread can start, leaves files open. So after one, the same waits hold until a try
succeeds, also for a full connection.

The client lets a replaced `HttpClient` go. It also lets the second one go when LexQ answers
and no attempt has used the second one for 20 seconds, unless an error has moved the calls
and no decision has come since. On Java 21 and later, it shuts down the one that it lets go,
which first lets the requests there end. Java 17 to 20 have no method for that, so there it
keeps its thread and its connection until the garbage collector finds it. While 6 of them are
left, the client reuses the one that it let go first instead of making another. A firewall
may have forgotten that one's connection, so until LexQ has answered there, the one call at a
time that tries it does so only after 9 seconds of silence.

Each `HttpClient` trusts the certificates that the JVM trusted by default when the client was
built, and asks the `ProxySelector` that was the JVM's default then.
