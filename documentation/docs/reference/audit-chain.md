# Audit chain: canonical form and hashing

Regulus links audit events into a hash chain. This page writes down exactly how an event is
turned into bytes and hashed today, so that a verifier outside the JVM (the Python, Go and
TypeScript adapters, or an auditor's own script) can reproduce the hashes.

The form is described as it is, not as RFC 8785 (JSON Canonicalization Scheme) would have it.
The [differences from RFC 8785](#differences-from-rfc-8785) are listed below.

## The hash

```
eventHash = lowercase hex of SHA-256( previousEventHash + "|" + canonicalBytes )
```

- `previousEventHash` is written as ASCII text (64 hex characters), followed by the character `|`
  (0x7C), followed by the canonical bytes of the event.
- The first event of a chain uses 64 zeros (`"0" * 64`) as its `previousEventHash`.
- Only the event is hashed. The other fields of a sealed event (`chainId`, `chainIndex`,
  `previousEventHash`, `eventHash`, `signature`, `keyId`) are not part of the canonical bytes.

A chain verifies when, for every sealed event in order:

1. its `chainId` equals the first event's `chainId`,
2. its `chainIndex` is the expected next index (0, 1, 2, …),
3. its `previousEventHash` equals the previous event's `eventHash` (64 zeros for the first),
4. the hash recomputed from its event equals its `eventHash`.

## The canonical bytes of an event

The canonical form is one JSON object, encoded as UTF-8, with no whitespace between tokens.

The fields are written in this order (record order, not sorted):

| # | Field | JSON type | Notes |
|---|---|---|---|
| 1 | `eventId` | string | |
| 2 | `type` | string | the name of the event type, for example `LLM_CALL` |
| 3 | `timestamp` | string | see [Timestamps](#timestamps) |
| 4 | `correlationId` | string | |
| 5 | `userId` | string | |
| 6 | `agentId` | string | |
| 7 | `operation` | string | |
| 8 | `resource` | string | |
| 9 | `outcome` | string | `SUCCESS`, `FAILURE`, `BLOCKED` or `PARTIAL` |
| 10 | `message` | string | |
| 11 | `details` | object | any JSON values |
| 12 | `metadata` | object | string values |

A field that is not set is written as `null`. An empty `details` or `metadata` is written as `{}`.

### Map keys

The keys of `details`, `metadata` and every object nested inside them are sorted in ascending
order of their UTF-16 code units, at every depth, including objects inside arrays. Arrays keep
their order. This is not the same as sorting by code point: a key containing U+1F600
(UTF-16 `D83D DE00`) sorts before a key containing U+FF5E, because `D83D` is less than `FF5E`.

### Timestamps

An ISO-8601 instant in UTC, ending in `Z`. There is no fractional part when the nanoseconds are
zero. Otherwise the fraction has 3, 6 or 9 digits (the smallest of those that holds the value):

```
2026-12-25T03:00:00Z
2026-12-25T03:00:00.120Z
2026-12-25T03:00:00.123456Z
2026-12-25T03:00:00.123456789Z
```

### Strings

- `"` is written `\"` and `\` is written `\\`.
- Backspace, tab, line feed, form feed and carriage return are written `\b`, `\t`, `\n`, `\f`, `\r`.
- Every other character below U+0020 is written `\u00XX` with **uppercase** hex digits
  (`\u0001`, `\u001F`).
- A character above U+FFFF is written as its two UTF-16 halves, each as `\uXXXX` with uppercase hex
  (U+1F600 is `\uD83D\uDE00`).
- Everything else is written as the character itself in UTF-8, including `/`, DEL (U+007F),
  U+2028 and non-ASCII letters.

The same rules apply to object keys.

### Numbers and other values

- Integers are written in decimal with no fraction or exponent (`1`, `-5`, `10000000000`).
- Doubles are written the way Java's `Double.toString` writes them: `100.0`, `0.5`, `1.0E21`,
  `1.0E-7`, `-0.0`.
- Booleans are `true` and `false`.
- Other number types and values of other Java types in `details` are written by Jackson's
  default rules and are not specified here. Keep `details` to strings, integers, doubles,
  booleans, nulls, lists and maps if another language has to reproduce the hash.

## Differences from RFC 8785

| # | Regulus today | RFC 8785 (JCS) |
|---|---|---|
| 1 | The event's own fields are in record order (`eventId`, `type`, `timestamp`, …) | all keys sorted |
| 2 | Doubles as Java writes them: `100.0`, `1.0E21`, `1.0E-7`, `-0.0` | `100`, `1e+21`, `1e-7`, `0` |
| 3 | Control characters with uppercase hex: `\u001F` | lowercase: `\u001f` |
| 4 | Characters above U+FFFF as an escaped pair: `\uD83D\uDE00` | the character itself |

Everything else matches JCS: no whitespace, the short escapes, raw `/`, map keys sorted by UTF-16
code units, and integers below 2^53.

The form is not versioned. Changing it would change the hashes of events that are already
written, so any move towards RFC 8785 has to be decided separately (see
[#261](https://github.com/esploro-group/regulus/issues/261)).

## Test vectors

[`vectors.json`](https://github.com/esploro-group/regulus/blob/main/platform/core/regulus-ai-observability/src/test/resources/audit-chain/vectors.json)
holds 13 events with their exact canonical strings, and a chain of three sealed events with
their hashes. Each event vector says which of the differences above it shows. The Java test
`AuditChainVectorsTest` checks every value, so the file and the code cannot drift apart. A
verifier in another language should reproduce all of them.

A reader in Python needs to sort keys by UTF-16 code units, for example
`sorted(keys, key=lambda k: k.encode("utf-16-be"))`, not by code point, and to write doubles and
escapes as described above.
