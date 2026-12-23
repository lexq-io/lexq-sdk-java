# LexQ Java SDK

The Java client for the [LexQ](https://lexq.io) execution API, published on Maven Central
as `io.lexq:lexq-sdk`. It needs Java 17 or later, and it works from Kotlin and Scala as
well.

Your backend sends facts, such as an order's amount, and LexQ evaluates your rules and
returns the decision. This library makes that call, with four safeguards:

- Every call has a deadline that covers its retries.
- An attempt that times out or hits a temporary error is sent again with the same
  `Idempotency-Key`. Attempts that LexQ may have run, such as one that timed out, and
  attempts that could not connect share one retry per call. If LexQ has already finished
  an earlier attempt successfully, it returns that result instead of running the
  decision again, unless a fault on LexQ's side keeps it from finding that result. In an
  organization that uses
  [Fail-open](https://docs.lexq.io/glossary#billing-and-infrastructure), LexQ keeps
  running calls through some outages in its own infrastructure. If the first attempt or a
  retry arrives during an outage that keeps LexQ from checking whether the key is already
  in use, a retry that arrives before LexQ has finished an earlier attempt may run the
  decision again and be billed as a new call.
- A circuit breaker stops calling LexQ for a while when calls keep failing.
- Every call requires a fallback, which returns the value your service uses when the call
  fails.

[spec/SPEC.md](spec/SPEC.md) spells out each safeguard and how the library reads
LexQ's responses. It is an unchanged copy of one version of the LexQ SDK specification.
[CONTRACT.md](CONTRACT.md) says which version that is, where the library does not yet do
what that version says, and how the specification maps onto Java.

## Install

With Maven:

```xml
<dependency>
  <groupId>io.lexq</groupId>
  <artifactId>lexq-sdk</artifactId>
  <version>0.2.1</version>
</dependency>
```

With Gradle:

```kotlin
implementation("io.lexq:lexq-sdk:0.2.1")
```

The library has no runtime dependencies.

## Usage

Run the client on a server. It refuses to start on Android, where the API key would reach
every user who installs the app. Keep it out of a desktop app, or any other app that runs
on its users' own machines, for the same reason. The client starts there, because it
cannot tell such an app from a server. The item "Where the client starts" in
[CONTRACT.md](CONTRACT.md#not-followed-yet) lists other places where the client starts but
should refuse to.

```java
import io.lexq.sdk.DecisionResult;
import io.lexq.sdk.ExecuteRequest;
import io.lexq.sdk.ExecuteResult;
import io.lexq.sdk.FallbackResult;
import io.lexq.sdk.LexqClient;
import java.math.BigDecimal;
import java.util.Map;
import java.util.stream.Stream;

// Create one client and share it: the circuit breaker belongs to it.
LexqClient lexq = LexqClient.builder(System.getenv("LEXQ_API_KEY")).build();

BigDecimal amount = new BigDecimal("150000");
ExecuteRequest request = ExecuteRequest.builder(Map.of("paymentAmount", amount, "customerTier", "VIP"))
        // A/B routing reads trafficKey from the contexts. In the facts it is ignored.
        // Make it a surrogate key or a keyed hash, never an email address or a phone number.
        // Send it as a string: as JSON numbers, 109 and 109.0 can get different versions.
        .contexts(Map.of("trafficKey", customerKey))
        .idempotencyKey("checkout-" + orderId)
        .build();

// What your service does when the call fails: here, charge the full amount.
ExecuteResult<BigDecimal> result = lexq.execute(groupId, request, error -> amount);

if (result instanceof DecisionResult<BigDecimal> decision) {
    // Store decision.traceId() with the order.
    // A rule that changed paymentAmount put the new value in mutatedFacts.
    BigDecimal charge = (BigDecimal) decision.mutatedFacts().getOrDefault("paymentAmount", amount);
    // A BLOCK action does not fail the call. It sets isBlocked: true in one of the layers.
    boolean blocked = Stream.of(decision.generatedVariables(), decision.mutatedFacts(), decision.inputFacts())
            .anyMatch(layer -> Boolean.TRUE.equals(layer.get("isBlocked")));
    // decision.decisionTraces() says why each rule LexQ evaluated fired or did not.
} else if (result instanceof FallbackResult<BigDecimal> fallback) {
    // fallback.value() is what the fallback returned, and fallback.error() says why.
}
```

A `DecisionResult` carries LexQ's `data` as it came back. `data()` holds every field,
including any that LexQ adds later, and each field that the
[Execution API reference](https://docs.lexq.io/api/execution) shows in `data` for
single-group execution has its own method. The facts come in three layers: `inputFacts()`
as LexQ received them, `mutatedFacts()` with the new value of each fact the request sent
that a rule changed, and `generatedVariables()` with the keys the request did not send,
such as a `SET_FACT` target. A `MUTATE_FACT` that changes `paymentAmount` also adds
`paymentAmount__delta` to `generatedVariables()`: the net change from the value the
request sent, not the new value. A layer, the contexts, or a trace list that LexQ leaves
out or sends as `null` is empty, so you can read it without checking for `null`, and none
of the maps and lists can be changed.

To send a decision's facts in a later call, take each value from `mutatedFacts()` or
`generatedVariables()` when it is there and from `inputFacts()` otherwise, and leave out
`isBlocked` and the keys that end in `__delta`. LexQ answers `400` (`P-068`) when a key
that ends in `__delta` is directly under `facts`, and the fallback runs. Send an earlier
block under another key, such as `previouslyBlocked`: a request that sends
`isBlocked: true` looks blocked whether or not a rule blocked it.

Every number in a decision's facts, contexts, and traces is a `BigDecimal` with the digits
and the scale LexQ wrote, so `1.50` stays `1.50`. Compare two numbers with `compareTo`:
`equals` is false between `20` and `20.0`, and so is `==` in Kotlin, which calls `equals`.
To send an exact amount, pass a `BigDecimal`. For a `double`, the client takes the text
`Double.toString` writes in JDK 19 and later, drops the trailing zeros of its fraction, and
writes the result as `BigDecimal.toString()` does: `0.1` goes out as `0.1`, `100.0` as
`100`, and `0.0001`, which `Double.toString` writes as `1.0E-4`, as `0.0001`.
[CONTRACT.md](CONTRACT.md#language-mapping) gives the text for every number type. A string
such as `"150000"` stays a string, and when an enabled rule reads a fact registered as
NUMBER, LexQ can answer it with `400` (`P-060`).

To send a fact you have no value for, put `null` in a map that accepts it, such as a
`HashMap`: `Map.of` throws `NullPointerException` on a `null` value. LexQ keeps the key,
but a condition on a `null` value does not match, even in a rule that blocks. Make sure
such a request still gets a decision, as
[When an input is null](https://docs.lexq.io/guides/policy-rules#when-an-input-is-null)
shows. If an enabled rule reads a key that the facts leave out, LexQ answers `400`
(`P-015`) and the call uses the fallback.
[Required vs Optional Facts](https://docs.lexq.io/guides/fact-definitions#required-vs-optional-facts)
says which keys a request must send, and what happens when a `MUTATE_FACT` target is
`null`.

By default a call has a 15-second deadline and 10 seconds per attempt. Set a shorter
deadline with `ExecuteRequest.Builder.deadline` for a request that cannot wait that long.
The deadline covers every attempt and every wait between them, but not the fallback. When
the deadline runs out after a request was sent, LexQ may still finish and bill that
decision. If it succeeded, repeating the call within 24 hours with the error's
`idempotencyKey()` returns it instead of running it again, unless a fault on LexQ's side
keeps LexQ from finding it.
[Retrying a Failed Call](https://docs.lexq.io/api/execution#retrying-a-failed-call) says
what a repeat gets otherwise.

Interrupting the thread that waits in `execute`, or canceling the future that
`executeAsync` returns, cancels the call: the client stops the attempt in flight, and the
fallback does not run. Canceling a future made from that one, such as with `thenApply`,
does not cancel the call. A canceled call does not report its idempotency key, so pass
your own with `ExecuteRequest.Builder.idempotencyKey` when you may cancel a call but still
want its decision.

A call that makes an attempt counts toward the circuit breaker when it ends with the
reason `DEADLINE`, `TIMEOUT`, or `CONNECTION`, or with a 5xx that does not carry `P-003`.
`P-003` means an action of one of your rules failed, not that LexQ is down. By default,
after 5 counted calls in a row, calls go straight to the fallback for 10 seconds, and then
one trial call goes through while the others still get the fallback. If the trial counts,
the breaker opens again. If the trial ends with an answer that does not count, the breaker
closes. If the trial makes no attempt or is canceled, the next call is the trial.

The fallback receives a `LexqException`. `reason()` says why the call ended without
LexQ's decision, and `status()` and `errorCode()` hold the HTTP status and `errorCode` of
the answer that ended the call, if an answer did. When that answer reports a failed
execution that LexQ recorded, such as one that got `P-015`, `traceId()` holds the trace ID
of its record: store it as you would a decision's `traceId()`. A `500` with `C-004`
carries no trace ID. `attempts()` lists every attempt, and
`idempotencyKey()` holds the key the call used, unless the key itself was refused. The
message is one line and can include LexQ's own message, but never the API key or a raw
response body. When the client refuses a value in the facts or the contexts, the message
names it by its key path, such as `facts.items[3]`, instead of quoting it. The library
logs nothing itself.

`execute` waits and runs the fallback on the calling thread. `executeAsync` returns a
`CompletableFuture` without waiting and runs the fallback on one of the client's threads.
One client is safe to call from many threads at once, and those calls share its circuit
breaker. The options and their defaults are documented on `LexqClient.Builder` and
`ExecuteRequest.Builder`.

## Development

To check that the copies in `spec/` match the SHA-256 values in `spec/spec.lock`, and
that `CONTRACT.md` names the version the lock records, run `java scripts/CheckSpec.java`
from the repository root.

To build the library and run its tests, run `./mvnw verify` (`.\mvnw.cmd verify` on
Windows) from the repository root with Java 17 or later. The first time it runs, the
wrapper downloads the Maven version that `.mvn/wrapper/maven-wrapper.properties` pins and
checks its SHA-256. `./mvnw` needs `unzip`: without it, the wrapper downloads a `.tar.gz`
archive, which fails that check. To write `src/main/java/io/lexq/sdk/Contract.java`
again from `spec/values.json`, run `java scripts/GenerateContract.java` from the
repository root.

## Maintenance

I'm Sanghyun Park, and I maintain this library. I write most of it with AI coding
tools, mainly Claude Code. I decide each change, read every commit and diff before I
push it, and merge every pull request myself. Dependabot pushes its own branches to
propose new versions of the CI actions, of Maven itself, and of the Maven plugins and
libraries, and I read those changes before I merge them.
The rules for changing the library are in [CONTRIBUTING.md](CONTRIBUTING.md).

## Security

Report a vulnerability privately, as described in [SECURITY.md](SECURITY.md).

## License

[Apache-2.0](LICENSE)
