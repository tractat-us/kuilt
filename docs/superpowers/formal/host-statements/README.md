# What a member believes its host

A host tells each member who joined, who left and whose link is down. The host's signature says who
spoke. It does not say when, so an old message shown again is still a true message. This TLA+ model asks
what a member may conclude when messages come late, twice or out of order (#4425, #4426).

The design is [`host-statements.md`](../../../architecture/host-statements.md).
[`host-statements.pv`](../host-statements.pv) proves the other half: who said a statement, and about whom.

## What is modelled

- **One watcher.** The host does nothing because of what a member believes, so one member is enough. Its
  first Hello may come late (the newcomer), and it may say Hello again (a dropped link).
- **The host's story:** it seats, pauses, unpauses and loses members, two of whom may use one peer id,
  and it may restart under the same key and room.
- **Two networks.** In the `attacker` scopes, anything the host ever said may be shown at any time, again,
  or never. In the `fifo` scopes the host behaves as built, with one lane per member and a burst that
  interleaves with it, and a link that drops loses what it carried. The first shows the rules are safe.
  The second shows they refuse nothing an honest host says.
- **A Hello that the host reads twice,** in the `…Copies` scopes: the host may answer each Hello twice, with a
  `Welcome` and a burst each time (#4917). The watcher takes the first `Welcome` that comes and refuses the
  other, in every scope.
- **The attacker cannot sign.** It forges only where a variant leaves the notices unsigned.

| Property | Says |
|---|---|
| `NoReturn` | an admission the member has seen leave is never on its roster again (ruling on #4425) |
| `NoGhost` | nor is one that ended before the member's latest `Welcome` was made |
| `NoFalseLeave` | the member drops nobody the host still holds |
| `NoStaleNotice` | a pause or unpause it takes is about the admission it lists, and never older than one it took or than its latest `Welcome` |
| `NoForgery` | it takes no notice the host did not make |
| `AtRest` | `fifo` only: with everything delivered, its roster is the host's, pauses included |
| `Safe` | the first five together |

## Results (2026-12-25, TLC 2.19 from tla2tools v1.7.4)

`expected.txt` holds every verdict.

| Variant | Result | Meaning |
|---|---|---|
| `v19` | the first five VIOLATED | protocol 19, the positive control: every hole on record is found |
| `signedOnly` | `NoReturn`, `NoFalseLeave`, `NoStaleNotice` VIOLATED | signing the notices stops forgery and no replay |
| `ruling2` | `NoReturn` holds, `NoGhost` VIOLATED | the ruling on #4425 as worded, with numbered notices and runs: it protects a member that saw the departure, and not a newcomer |
| `design` | everything holds, in every scope | adds the signed list of live admissions, which the newcomer needs |
| `noNoticeNumbers` | `NoStaleNotice` VIOLATED | an old `Paused` counts after the `Unpaused` |
| `noRun` | `NoGhost`, `NoFalseLeave`, `NoStaleNotice` VIOLATED | after a restart the numbers begin again, and the old run's statements fit the new one's |
| `noHold` | `NoReturn` VIOLATED under attack, `AtRest` holds | a `Farewell` that overtakes the `Welcome` is forgotten, and the entry is then taken off its list. An honest host never causes this |
| `noResend` | `AtRest` VIOLATED | protocol 19's gap, with no attacker: a newcomer shows a paused member as connected |
| `design`, the `Never…` rows | VIOLATED, as wanted | controls: a member back under its old peer id, an entry off the list, an ended pause and a new run are all reached |

Scopes are two or three admissions, up to two pauses or unpauses of each, two Hellos and at most two
runs. `holds` means none within the scope, not a proof. The largest, `design fifoCopies AtRest`, has 6.3
million states. `fifoWide` (two peer ids and two notices together, 7.5 million states) held for `AtRest`
too, and is left out of the matrix because it takes a minute and a half. So did `fifoTwoCopies` (14.5
million, three minutes) on 2026-12-30, when the `…Copies` scopes were added.

## Running it

```bash
gh release download v1.7.4 -R tlaplus/tlaplus -p tla2tools.jar -D "$SCRATCH"
shasum -a 256 "$SCRATCH/tla2tools.jar"
# 936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88

export TLA2TOOLS=$SCRATCH/tla2tools.jar OUT=$SCRATCH/tlc JAVA_HOME=<a JDK 11 or later>
docs/superpowers/formal/host-statements/run-tlc.sh ruling2 attacker NoGhost
docs/superpowers/formal/host-statements/run-tlc.sh --matrix
```

The matrix took about four minutes with two runs at once, on two workers each. The `…Copies` rows add a minute or two. Neither Gradle nor CI
runs it. A `VIOLATED` run leaves its trace in the log under `OUT`.

## What it leaves out

- **A frame that never comes.** An attacker on the path can always hold a `Farewell` back, and the member
  goes on listing the departed until its next `Welcome`. No signature changes that.
- **A pause's deadline.** A refined deadline is one more numbered notice, so it is ordered as any other.
- **Clocks, budgets and a signer that fails.** A statement the host could not sign is one never sent.
- **The overflow of the held statements,** which costs a new Hello ([the design](../../../architecture/host-statements.md#how-a-member-judges)).
- **What the member itself says to the host.** The model's host says only true things. A forged or late
  `Goodbye` would make it say a false one, and `host-statements.pv` covers both (N7).
- **That a member was replaced,** in a notice or a refusal. A replaced admission never comes back, so that
  is true for good, and only whom it is about matters (N2, N6).
