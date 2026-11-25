# Aspirational GAPL

What the roadmap's applications look like once the planned GAPL work is done — written overnight
(2026-11-01) as `.gapl` files assuming every feature we want exists, to see whether the settled design
decisions hold up when real applications are written against them. **None of this compiles.** The value is
in the comments, and above all in the 49 numbered issues they raise, collected at the end of this file.

## How to read the files

Unmarked syntax is today's GAPL or decided in `../type-system.md` (views §3, datatypes §4, protocols §5,
combinators §6, the 3a–3c records in §1). Everything else is marked where it first appears in a file:

| marker | meaning |
|---|---|
| `// PROPOSED (doc §n):` | proposed in a design doc but not decided — mostly `fsm-sugar.md`'s `priority`, `enum`/`match`, and runtime expressions in binding position |
| `// INVENTED:` | made up while writing these files; not in any doc |
| `// ISSUE n:` | a problem with a settled decision, or a gap in a planned one — listed below |

**Basic inference** is assumed in one form only: a call may omit type arguments that follow from its function
arguments or the connected channel (`map(op)` for `map(D, U, op)`, `scan(step, init)`), while every declaration
stays fully typed. **`map` is overloaded** (§1, 3c design): `map(op)` on beats, `map(F)` on lifecycles
(`map_lifecycles`). Everything else assumed — the whole 3c–3e combinator set, `seq`/`choice` compiled,
stage-generic functions, lambdas, static `if` on types — is as recorded in `type-system.md`.

## The files

| file | application | roadmap | exercises |
|---|---|---|---|
| `prelude.gapl` | shared beat, views, datatypes, combinator catalogue | — | the vocabulary; `network` views, `external`, `parse_as`/`erase`, `to_stream` |
| `md5.gapl` | MD5 of each frame's UDP payload, payload replaced by the digest | existing | `regroup`, `scan_with_tail`, `fold`, fork/realign/concat; the `loop` alternative core |
| `sha256.gapl` | SHA-256, HMAC-SHA-256 | new | shared Merkle–Damgård padding; HMAC's key-derived init |
| `crc32.gapl` | Ethernet FCS append and check | #2 | `fold` with partial beats; a tail split across two beats; dropping bad frames |
| `aes.gapl` | AES-128 CTR with an in-frame IV; GCM | #3 | configured key; two ways to get the IV to the counter; GHASH |
| `header_parser.gapl` | 5-tuple extraction | #1 | `split` + join at an island; `fold_until` |
| `cms.gapl` | count-min sketch per frame | existing, **3c target** | `scan` with a constant init, `map` over lifecycles |
| `regex.gapl` | "does this frame contain an email?" | existing, **3c target** | `fold`, `to_stream`; migrating count-min and email-with-opt |
| `hyperloglog.gapl` | distinct flows over the whole run | #7 | per-frame summary lifted, then `standing_scan` |
| `token_bucket.gapl` | single-rate policer | #6 | state that advances on cycles, not beats |
| `l4_load_balancer.gapl` | hash 5-tuple, pick backend, rewrite destination | #4 | split → rewrite → concat; configured table |
| `classifier.gapl` | ternary match-action | #5 | `priority`/`match`; dropping frames |
| `bloom_filter.gapl` | per-flow membership | #8 | `keyed_scan` (memory by construction); a raw memory primitive |
| `stencil.gapl` | 3×3 Sobel over images | #9 | lookahead; `repeat`; a `window` combinator |
| `arbiter.gapl` | N-port merge, and the router | #10 | `merge` producing a `choice`; `route` |
| `multi_protocol_parser.gapl` | VLAN / IPv4 / IPv6 / ARP | multi-protocol | `choice`, producing and consuming it |
| `switch.gapl` | the files composed into a 4-port datapath | — | composition: datatypes and protocols at the joints |

**What held up.** The two 3c targets (`cms`, `regex`) are expressible exactly as 3c will build them, and each
is shorter and more obviously correct than today's version. MD5's and SHA's hash cores, the FCS check and
HyperLogLog compose cleanly from decided features. HyperLogLog confirms `applications.md`'s claim: lift a
per-frame summary, then `standing_scan` over the summaries; no flatten, no duplicated storage. Every
application whose state lives *within* a lifecycle is a single combinator call with an ordinary `@pure` step.

## Headline findings

The issues worth reading first, in rough order of how much they would change the plan.

1. **ISSUE 25: forking turns header-derived seeds back into joins.** The 2026-11 seed survey concluded that
   per-packet values from earlier in the same packet (AES-CTR's IV, the load balancer's hash) need no seed,
   because "one scan over the whole packet whose header stage writes the state" handles them. That holds only
   while the frame is never forked. The split → transform → concat architecture recorded as the author's
   intent (§10 item 2) puts the header on one channel and the body on another. Payload realignment (ISSUE 5)
   is a fork too. Then every header-derived value used by the body is a cross-channel join. So §10 item 25's
   clock analysis is needed by the first application that splits a frame (AES, MD5, the load balancer), not
   only "when memories arrive". The joins it needs are the provably safe kind: a value on `stage(i, h1)`
   feeding beats that come after it. **Suggests qualifying the seed record, and possibly admitting seeds
   whose clock is provably earlier than the scan's first beat.**
2. **ISSUES 18, 21, 22: configuration is one missing feature, needed three ways.** Standing values (keys,
   tables, rates) are needed:
   - as **operands** on every beat (AES round keys, LB table);
   - as **inits** (HMAC's key-derived state, which 3c's constant `init` cannot express);
   - as ports that **stay un-lifted** when their function is mapped over lifecycles (`map_lifecycles` would
     demand one key per frame).

   And because a `@valid` function has one input port, any configured function is forced to `@ready_valid`
   even when nothing in it can stall. All of these are "a value on the `always` clock" (§10 item 25). A
   standing-value port kind — sticky latch, `always`-clocked, exempt from lifting and from `@valid`'s
   one-input rule — would resolve all three. Rekeying remains §10 item 4 (control plane).
3. **ISSUE 10: rate-increasing combinators need `@ready_valid`.** `scan_with_tail` (MD5/SHA padding, FCS
   append) and `window`'s end-of-image flush emit beats when no input arrives. Under `@valid` the next input
   may arrive in that cycle and nothing can hold it off. Back-to-back lifecycles each add a beat, so no finite
   buffer fixes it. This is the mirror of §6's "extent forces at least `@valid`", and it isn't stated anywhere.
4. **ISSUES 5 and 44: protocol boundaries are not beat boundaries.**
   - **Payloads start mid-beat.** UDP payload starts at byte 42, the AES IV at 42, L3 after a VLAN tag at
     byte 18. Every application that touches a payload needed byte-granular realignment (`drop_front` /
     `take_front`) and a byte-packing `concat`. §6's stage-level split/concat (3e) do neither.
   - **`seq` stages can't be header boundaries.** `seq` stages model "same wires, new meaning, per beat", but
     real headers end mid-beat and at different offsets per branch.

   So a realistic parser is a **chain** of realign + `parse_as` steps, one per header (P4's extract model),
   not one datatype per frame. That is worth settling before 3d/3e: it changes what `split`, `concat` and
   `map_stages` are for.
5. **ISSUE 8: views at the boundary.** §3 bans views on external ports; §4 says structure above the
   delimiters is free at a boundary. Since datatypes are built from views, every boundary function must take
   flat `frames` and convert with something like `parse_as` / `erase`. Either relax the ban for views nested
   in a datatype, or make those conversions part of the design.
6. **ISSUES 33, 35, 49: state that advances with time.** The policer's refill must happen every cycle, so its
   step must see idle cycles as data. That's the one legitimate crossing of the layer-2/3 line; the lean is a
   narrow combinator that may rewrite beats but never `valid`/`last`. Worse, its timer must never freeze, but:
   - **coercion C** (a `@valid` function inside `@ready_valid`) exists to freeze the callee;
   - a **`@valid` external function** silently assumes a downstream that never stalls.

   Neither the coercion matrix nor the boundary rules can say "must not be frozen".
7. **ISSUE 26: splitting a frame and rejoining its stages deadlocks without a buffer.** `split` offers h0 a
   beat before h1 exists, and the island joining them won't take h0 alone. The fix is a one-beat buffer,
   whose size is exactly what item 25's clocks compute. This affects the parser, classifier, load balancer
   and router. Decide whether the compiler inserts it or the user writes it and the compiler checks the size.
8. **ISSUE 4: decide `scan_stages`' binding.** *(Decided 2026-11-25: per-stage — see the table below.)* If a stream stage's instantiation receives the whole
   sub-stream (as `map_stages` does), the state arriving at that stage is a data seed again. If every
   instantiation runs per beat, state threads through all beats and no seed appears anywhere. AES-CTR option B
   and the parser's `fold_until` both want per-beat.

## All issues, by theme

Each item gives the file(s) where it arises. *Tier* is how deep it cuts:
- **A:** contradicts or qualifies a settled decision.
- **B:** a gap in a planned feature.
- **C:** small or ergonomic.

### Joins, timing and the seed decision

| # | tier | issue | files |
|---|---|---|---|
| 25 | A | Forking makes header-derived seeds cross-channel joins; qualifies the 2026-11 seed survey (headline 1) | aes |
| 18 | A | Standing (configuration) values needed as operands and as inits; 3c's `init: null => S` can't take one (HMAC) | sha256, aes, token_bucket, arbiter, switch |
| 21 | B | Lifting a function over lifecycles must leave its standing ports un-lifted | sha256, aes, l4_load_balancer, switch |
| 22 | A | A configuration port counts against `@valid`'s one-input rule, forcing `@ready_valid` | sha256, aes |
| 40 | B | `@valid` bodies need joins of equal-clock channels (three parallel lookups of one input); item 25 would allow it | bloom_filter |
| 26 | B | split → join of the same frame's stages needs a buffer of statically known depth; who inserts it | header_parser, l4_load_balancer, classifier, arbiter |
| 17 | B | A channel used twice, 64 cycles apart around a `loop`: a join whose skew is a static latency | md5 |
| 14 | B | Reconvergence after a fork (fork → … → concat) is safe only with `fork_eager`; §5's deferred check | md5 |
| 23 | B | A decision about a lifecycle known only at its end (FCS drop, size policing) needs store-and-forward | crc32, classifier, token_bucket, switch |
| 39 | B | Dropping frames: a lifecycle filter is legal only after any rejoin, and ends every 1:1 rate contract downstream | classifier, arbiter |
| 28 | B | "Emit the state when stage X ends" (`fold_until`): the key's natural combinator, missing from the list | header_parser |
| 41 | B | A raw memory's read and write ports have unrelated clocks; ordering between them *is* the semantics | bloom_filter, arbiter, stencil |

### Protocols

| # | tier | issue | files |
|---|---|---|---|
| 10 | A | Rate-increasing combinators (`scan_with_tail`, `window`'s flush) need `@ready_valid` (headline 3) | md5, sha256, crc32, aes, stencil |
| 29 | B | `map_lifecycles` of a `@valid` function inside `@ready_valid` must coerce it; state the "implicit coercion inside an explicit combinator" rule (as `map`'s island already does) | cms |
| 33 | A | Time-based state (policer refill) needs idle cycles as data; lean: a narrow `police_scan` that cannot change `valid`/`last` | token_bucket, switch |
| 35 | B | A `@valid` function at an external boundary silently assumes a downstream that never stalls | token_bucket |
| 49 | A | Coercion C freezes its callee, which is wrong for a callee with time-based state | switch |

### Structure, boundaries and alignment

| # | tier | issue | files |
|---|---|---|---|
| 5 | A | Protocol boundaries fall mid-beat: realignment (`drop_front`) and byte-packing `concat` needed everywhere (headline 4) | md5, aes, multi_protocol_parser |
| 44 | A | `seq` stages can't be header boundaries; a parser is a chain of realign + `parse_as`. **Deferred 2026-11-25:** status quo (beat-layout views) for now; type-system.md §10 item 26 | multi_protocol_parser |
| 8 | A | Views banned on external ports vs. structure free at boundaries; `parse_as` / `erase` needed (headline 5) | prelude, md5, switch |
| 6 | C | Fields straddling beats (dst_ip) are reassembled by hand; header-parser-sketch finding 5's stdlib `parse` | prelude |
| 7 | B | TCP and UDP diverge at byte 38, so one view of beat 1 can't serve both; minimum-size frames are truncated. `choice` is needed earlier than §10 item 24 says. **2026-11-25:** the truncation half is moot for the target applications, which guarantee three or more beats (type-system.md §1, "3d design"); the TCP/UDP half stands | prelude, header_parser, md5, l4_load_balancer |
| 36 | B | Rewriting anything past the IP header (L4 checksum) needs per-protocol layouts, i.e. `choice` | l4_load_balancer |
| 3 | B | `single(T)` → one-beat `stream(T)` (`to_stream`) is a missing rung-1 combinator | prelude, regex |
| 27 | C | Dropping a channel (decapsulation) needs an explicit `discard` sink, since unconsumed channels are errors. **Resolved 2026-11-25:** `discard(T)`, a protocol-polymorphic built-in (type-system.md §1, "3d design") | header_parser |
| 38 | B | Lookahead needs a static bound; `repeat(T, n)` rows provide it, so `repeat` as a scan input has its use | stencil |
| 42 | C | `merge` of whole lifecycles needs a depth parameter once streams nest | arbiter |
| 43 | B | `route`'s pick is a third kind of function argument: a function of a lifecycle's first beat | arbiter, multi_protocol_parser |
| 45 | B | A `choice`'s tag type: the producer's pick must return the branch names as an enum; unify with fsm-sugar's `enum` | multi_protocol_parser |
| 46 | B | Dispatching on anonymous `choice` branches: dispatch by type fails; by branch name needed (item 23, sooner) | multi_protocol_parser |
| 47 | C | No generic-arity `choice` (N ports); also `choice` isn't allowed as a constructor argument | arbiter |
| 48 | B | Carrying a `choice` tag through a tag-agnostic stage instantiates it once per branch; area multiplies silently | switch |

### The combinator set and state

| # | tier | issue | files |
|---|---|---|---|
| 4 | A | `scan_stages`: per-stage binding reintroduces data seeds; per-beat binding doesn't (headline 8). **Decided 2026-11-25:** per-stage, with seeds as channels and `scan_stages` `@ready_valid` only (type-system.md §1, "3d design") | prelude, aes, header_parser |
| 30 | B | Scan state is all-registers by construction; memory-backed state is a different combinator | cms, hyperloglog, bloom_filter |
| 37 | B | `keyed_scan` (one indexed entry per step, forwarding built in) covers CMS / HLL / Bloom; design it before a raw memory | bloom_filter |
| 16 | B | A time-multiplexed `loop` can't reuse static-parameter rounds; it needs runtime-indexed ones (ROM, barrel rotator) | md5 |
| 9 | C | The hash fold's Fmax floor (known: md5-lifecycle-sketch finding 3); SHA-256's is worse; GCM's GHASH has one too | md5, sha256 |
| 2 | C | The `map` overload's two readings coincide over `infinite(T)`: harmless to the compiler, easy to misread | prelude, regex |
| 34 | B | Exporting state (HLL, CMS) wants a register-read interface: the control plane (§10 item 4), for reads | hyperloglog |

### Ergonomics and migration

| # | tier | issue | files |
|---|---|---|---|
| 1 | C | No imports: hashing apps copy MD5's helpers wholesale | all |
| 11 | C | No hexadecimal literals; every hash constant is decimal | md5, sha256, crc32, multi_protocol_parser |
| 12 | C | Runtime expressions in binding position need a width rule (fsm-sugar §6 covers literals only) | md5 |
| 24 | C | …and arithmetic beyond its list (`min`, `max`, shifts, signedness) | crc32, token_bucket |
| 15 | B | Overriding a few fields of a pass-through needs the record transformer (unimplemented) or `overlay` | md5, header_parser, regex, classifier, l4_load_balancer, token_bucket |
| 31 | C | No record defaults (`zeros(T)` plus overrides): fsm-sugar §3.3 | regex |
| 19 | C | View fields can't reshape (`w: word[16]` from `[0:511]`); every big-endian user chunks by hand | sha256 |
| 20 | C | Output ports are write-only, so schedules that extend their own output need intermediates | sha256 |
| 32 | B | Removing the wrapper's byte reversal moves every byte position; migrated apps' vectors need re-mapping | regex |
| 13 | C | Application-level: MD5/SHA padding needs an "owed marker" bit (the double-count bug class md5-stream warns about) | md5, sha256 |

## Suggested follow-ups

- **Before 3d:** settle ISSUE 4 (`scan_stages` binding) and ISSUE 44 (are `seq` stages headers, or is a parser
  a chain of realignments?). Both change what 3d builds.
- **Before 3e:** byte-granular `concat` / `drop_front` (ISSUE 5), `to_stream` (3), `discard` (27); and whether
  `split` → join needs compiler-inserted buffers (26).
- **Record now:** ISSUE 10 as a protocol rule; ISSUE 25 as a qualification of the 2026-11 seed survey in §1;
  ISSUE 8's conflict between §3 and §4.
- **One design session:** standing values (18, 21, 22). They are one feature, they unblock AES, HMAC, the load
  balancer and the classifier, and they're the narrowest useful slice of §10 item 25.
