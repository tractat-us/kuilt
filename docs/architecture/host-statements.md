# What a member believes its host

In a room on a star, the host is the only one who sees everybody. The other members learn who joined,
who left and whose phone went quiet because the host tells them. So two questions decide what a member
may believe: *did my host really say this*, and *is it still true*? A signature answers the first. It
can't answer the second: "Ann is here" was true when the host signed it, and Ann has gone home.

This doc is the truth for what a host says to its members about the room, and for how a member judges it.
How a member proves who its host is, is in the [personas spec](../superpowers/specs/2026-12-01-personas-design.md).

> **Status.** The design under [§ Future](#future) is ruled, and not in force. It is protocol 20, for #4425
> and #4426. Its layouts and its judge are built ([slices](#slices) 1 and 2); nothing sends or calls them yet.

## Invariants

1. **A member adds, to its roster, only a member its host signed for, in this room.** Enforcer: tests,
   `WelcomeSignedFieldsTest` and `KeyAdmission.checkRosterEntry`'s own; the model's
   [B7 and B8](../superpowers/formal/README.md#lemmas).
2. **A member acts on a host's statement about somebody only when the host signed it, about that very
   admission.** Not built: [§ Future](#future). Enforcer, once built: a type. The handlers take a checked
   statement, which only the check makes, and never the frame.
3. **A host ends a seat as left only when its member signed so, after the exchange that last gave it that
   seat.** Not built: [§ Future](#future). Enforcer, once built: the same type rule, on the host's side.
4. **A true statement shown again changes nothing.** Not built: [§ Future](#future). Enforcer, once built:
   tests, one per row of [the model](../superpowers/formal/host-statements/README.md) that fails today.

## Current design

Protocol 19. A frame's sender id proves nothing: on some fabrics a peer writes its own, and so does anyone
on the path. "Forged" below means sent by someone who can write the host's peer id.

| Host to member | A member acts on it | Signed | Bound to | Forged, replayed or reordered |
|---|---|---|---|---|
| `Challenge` | answers with its proof | yes | room, both peer ids, both nonces, the target | refused, unless it answers the latest `Hello`. Before the first `Welcome` anyone's key will do; after it, only the host's (#4427) |
| direct `Welcome` | it is admitted | yes, `HostWelcome` v2 | room, both keys and personas, both nonces, membership, pass | refused |
| roster copy, bootstrap `Welcome` | adds a member | the entry, v1 | room, host key, peer id, the member's identity | **a replay brings back a member that left** (#4425) |
| `answers` on a bootstrap `Welcome` or the intro | says which burst it is | **no** | nothing | **stripped, a member long seated is announced as joining now**, and a stale burst counts |
| host intro | names the host; ends the burst | **no**, though it must name the proven key | nothing | **a false host name**. **Early in a reconnect's burst, it drops everyone not yet named** |
| `Farewell` | drops a member | **no** | nothing | **drops anyone**. Naming the member itself, with a successor, **it ends that member's room** |
| `Paused` | shows a member as away until a deadline | **no** | nothing | **shows anyone as away, until any time**. An old one replayed does the same |
| `Unpaused` | shows a member as back | **no** | nothing | **hides a real absence** |
| `GrantRenewal` | keeps the pass | yes, the pass | issuer, subject, room, dates | harmless: the store keeps the newest |
| `Reject` | ends a join or a reconnect; as superseded, ends the room | **no** | the `Hello`'s nonce, which travels in the clear | **ends any join or reconnect, and as superseded, the room for good** |
| relayed app frame | delivers it as its origin's | **no** | nothing | **an app frame in any member's name**. Out of scope: this is app data, not the host's word about a member |
| `Goodbye`, member to host | the host drops the member, and tells the others | **no** | nothing | **drops anyone, by the host's own true-looking word** |
| heartbeat | counts the host as alive | **no** | nothing | keeps a dead host alive. Out of scope |

`Farewell`, `Paused`, `Unpaused` and `GrantRenewal` are read in `SeamRoom.dispatchIncoming`. The first three
check only that the sender id is the host's.

The early intro was not on either issue. After a reconnect a member drops everybody the burst did not name,
and the intro is what says the burst is over. Its fields are all public, so a forged one can say so first.

## Future

### Numbered, signed statements (protocol 20; #4425, #4426)

**The host counts.** It numbers each admission, 1, 2, 3, as it seats it, and numbers what it says about each
one. It draws a random id for itself when its room starts, the *run*, so that a restarted host's 1 is
not the old host's 1. "That particular admission" is then `(run, admission)`, and "is this still true" is
mostly a comparison of two numbers.

**A member signs one thing, its `Goodbye`.** The host passes that on to everybody, so the host's
signature is only as good as what the host was told.

**The Welcome carries the list.** The direct `Welcome` is the one frame that is certainly fresh, since it
signs the nonce of the joiner's own `Hello`. So it also signs which admissions are live. A newcomer that saw
nobody leave can then tell a member from a ghost.

#### What is signed

Each is a `Layout` with a signer list, as `HostRosterEntry` is today, and each has its own tag or version.
An admission's number is 8 bytes and a notice's is 4, both big-endian, from 1. A run id is 16 random bytes.

| Statement | Tag, version | Fields, in order |
|---|---|---|
| Roster entry | `kuilt/roster-entry`, 2 | the ten of version 1, then run, admission, person acted for (empty, or a persona's 32 bytes) |
| Notice | `kuilt/member-notice`, 1 | room, host key, run, admission, peer id, notice number, kind (1 byte), detail |
| Welcome | `kuilt/welcome`, 3 | the eleven of version 2 with *membership* replaced by run and the joiner's own admission, then the count of admissions so far, the live list, the host's display name and session id |
| Goodbye, by the member's key | `kuilt/goodbye`, 1 | room, host key, member key, the nonce of its latest `Hello`, run, admission (both empty if it leaves before its `Welcome`) |

- **Kinds of notice**, and each one's detail: `1` left (empty), `2` left because its window ran out (empty),
  `3` superseded (the successor's peer id), `4` paused (the deadline, 8 bytes), `5` unpaused (empty). A new
  deadline is another `4`.
- **The live list** is 12 bytes for each admission, sorted: its number, then the number of its last notice
  in 4 bytes, 0 for none. The joiner is not on it. A layout field holds 5,461 of them.
- **One frame, `AdmitMessage.Notice`, replaces `Farewell`, `Paused` and `Unpaused`.** It carries the signed
  bytes and nothing beside them, so there is no unsigned copy of a field to compare, or to forget to.
- **The superseded refusal is that notice too.** A `Reject` that says "another process of your device has
  this seat" carries the signed notice, of kind 3, about the seat that was replaced. The `Hello`'s nonce
  stays beside it, unsigned, as in every `Reject`. No other refusal is signed.
- **The intro and `Welcome.membership` go.** The direct `Welcome` names the host, and the same run and
  admission mean the same seat. The list, not the intro, says who is missing.
- **`answers` stays on the direct `Welcome` alone.** An admission on the list is one seated before the
  joiner; one past the count joined after it, and only then is a returning mark announced. So that is
  decided by signed numbers, and a stripped `answers` has nothing to change.

The room and peer id are signed in a notice as ruled. The model shows that the run and admission already
imply both (`NOTICE_SIGNS_ROOM`, `NOTICE_SIGNS_PEER`), as long as run ids do not repeat.

**Why a `Goodbye` names a `Hello`.** Its run and admission are not enough. A device keeps its peer id in a
room, so one that leaves and comes back before the host has heard is given the same seat, the same
admission. A `Goodbye` held back on the way would then drop it, though it is here. The nonce says after
which exchange it was said (`GOODBYE_SIGNS_EXCHANGE`), and also names the seat of a member that leaves
before its `Welcome` has told it which one it has.

#### How a member judges

It keeps the run, its own admission, the highest admission it has counted (*high*), and the list's
admissions it is still waiting for (*expected*). Beside each member on its roster it keeps the admission,
the last notice it took, and the last one its `Welcome` listed.

1. **Another run, room or host key: refuse.**
2. **An entry** is taken when its admission is expected, or is above *high*. Anything else has left, or is
   there already. An entry never replaces a later admission under the same peer id. It does replace an
   earlier one, which leaves as `Unobserved`.
3. **A notice** is taken when it names the admission on the roster, and its number is above the last taken
   and no lower than the listed one. One about an expected admission waits for its entry. A departure
   stops the admission being expected instead.
4. **A notice about the member itself** counts only as superseded, and only for its own admission. That
   holds in a `Notice` and in a `Reject` alike. A process that holds no admission takes the `Reject` as an
   ordinary refusal of this join, since it has no proven host whose word could end it.
5. **A Welcome that answers the latest `Hello`** drops each member at or below its count that is not on its
   list, as `Unobserved`, and sets *high* and *expected* again. A new run drops everyone from the old one.
6. **Between a `Hello` and the `Welcome` that answers it, statements are held**, in order, and judged after.
   So nothing is judged under a key no `Welcome` has proved, and `provisionalEntries` and its refuting go.

**The host judges a `Goodbye`** by the key it seated. It takes one that names the exchange that last gave
that seat, or the one now open with that member, and whose run and admission, if given, are the seat's.
Any other it drops, and the seat ends with the link, as when a `Goodbye` is lost.

**What it must remember is bounded by the room, not by its history.** Nothing is kept for a member that
left: *high* already covers it, because the host's lane to each member delivers admissions in order. The
held statements last at most as long as the join or reconnect, up to 256 of them or 1 MiB. Past that the
member drops them and says `Hello` again, since the next list makes them unnecessary.

**The burst sends each listed member's entry, then its last notice, if it has one.** Both are already
signed. So a newcomer is told who is paused. Today it is not, and shows them as connected, with no
attacker (`noResend` in the model).

#### What happens when

| | |
|---|---|
| A member leaves and comes back, same peer id and key | a new admission. The old `Farewell` and `Paused` name the old one, and miss |
| A newcomer is shown the entry of somebody who left | it is not on the list, and not above the count: refused |
| A member's link drops and heals | same run, same admission: `Resumed`. The list drops whoever left meanwhile, and raises the notices it missed |
| The host's own link drops | same process, same run: as above, for each member |
| The host restarts, same key and room | a new run. Each member is `Readmitted`, and drops what the old run said. With another key or room it is refused, as now (#4427) |
| An election moves the host | another key, so another room object with nothing carried over. A device elected again starts a new run |
| A seat is taken over under a new peer id | a new admission, and a superseded notice about the old one, to the others and to the old process |
| It was replaced, never heard, and says `Hello` again | a signed superseded refusal about its own admission: its room ends |
| A member leaves, its `Goodbye` is kept back, and it returns to its held seat | the old `Goodbye` names the earlier `Hello`, and is dropped |
| A statement can't be signed | it is not sent, and logged, as for an entry today. The next `Welcome`'s list repairs it |

#### Cost

| | Host signs today | Host will sign |
|---|---|---|
| A join: challenge, pass, entry, `Welcome` | 4 | 4 |
| A restored seat: challenge, pass, `Welcome` | 3 | 3 |
| A pause, an unpause, a departure | 0 | 1, whatever the room's size |
| A superseded refusal | 0 | 0 the first time, as the takeover's notice serves; 1 more each time that seat has passed on to another peer id since |

A member signs once when it leaves, and the host checks it once.

So a room that fills to N costs the host 4N signatures, as now, and nothing is signed per recipient. The list
adds 12 bytes per member to one frame. A joiner checks N − 1 entries, as now, and at most as many notices.

**No batching.** The worst case is the host's own link dropping: up to N pauses, N unpauses and the 3N
signatures of N restores, 5N where today it is 3N. Signing time on phones is unmeasured, so slice 3
measures it. If it hurts, the fix is a notice that names several members, which is a new version of one layout.

A notice takes its number and its place on every lane under the room's lock, and is signed outside it, as
a roster copy is (`enqueueFanOut`, `rosterSignBudget`).

#### Older peers

`CURRENT`, `MIN_SUPPORTED` and `MAX_SUPPORTED` all become 20. A v19 joiner is refused `ProtocolMismatch`
before any challenge, and a v19 host refuses a v20 joiner the same way, so a room's devices upgrade
together. No v20 member reads an entry of version 1 or a `Welcome` of version 2. That matters even with no
v19 peer about: a host that upgraded signed version-1 entries for the same room and key, and one of those
would bring back a ghost or strip `actingFor` (`READS_OLD_ENTRY` in the model).

#### Slices

One wire change, so slices 1 and 2 add types nothing sends, and slice 3 moves the wire in one PR.

1. **The layouts**, in `:kuilt-identity`: entry v2, `HostMemberNotice`, `HostWelcome` v3,
   `MemberGoodbye`. They stand beside the versions protocol 19 sends, which slice 3 removes. Tests: golden
   bytes, each field changed on its own, another tag or version refused, an unsorted list refused.
2. **The judge**, a class in `:kuilt-session` with no coroutines, holding rules 1 to 6. Tests: one per
   `VIOLATED` row of the model's `expected.txt`, by name, and a random walk against a plain reference.
3. **The wire.** The host numbers, signs and lists; the member asks the judge, and signs its
   `Goodbye`. `ProtocolVersion` 20. The old frames, the intro, `membership` and `provisionalEntries` go.
   Tests: each bold cell of the inventory as a forged or replayed frame at a real room; `WelcomeSignedFieldsTest` with `answers` and `actingFor`
   on the signed side; a pause storm, measured on a phone; `:examples:test`.
4. **`actingFor` on every member's roster**, and the docs: the personas spec and `identity-security.md`.

Slice 3 is the large one. It can't be halved without a second wire change.

## Settled — don't reopen

- **A nonce from each recipient, for a fresh copy of every entry.** A round trip per copy. (#4425)
- **`actingFor` beside the entry, unsigned, or an older version still admitted.** Either lets anyone on
  the path strip it. (#4425)
- **A random id per admission, as `Welcome.membership` is.** It has no order, so a member would have to
  remember every departure for the life of the room. (#4469)
- **A time in each statement.** It needs clocks that agree, and a window in which a replay works. (#4469)
- **The entry signed again for each joiner.** N signatures a join, for what one list says. (#4469)
- **A newcomer protected by what it has seen leave, and no more.** It has seen nothing, and one replay
  gives it a ghost (`ruling2`, `NoGhost` in the model). So the signed `Welcome` lists who is present.
  (Ruled 2026-12-25, #4469)
- **A newcomer left to show a paused member as connected.** The burst repeats each member's last notice.
  (Ruled 2026-12-25, #4469)
- **Every refusal signed.** A stranger's `Hello` could ask for signatures, and whoever is on the path can
  end a join by dropping frames. Nor none: a forged superseded refusal ends a room for good. Only that one
  is signed. (Ruled 2026-12-25, #4469)
- **A member's `Goodbye` signed later, in a wire change of its own.** It goes in this one. (Ruled
  2026-12-25, #4469)

## Open

Nothing.
