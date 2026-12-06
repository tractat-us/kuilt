# Fair share with Heddle

A roomful of devices shares a pile of work. Now add a wrinkle: Team A paid
for twice Team B's share. Heddle honours those shares and lends spare
capacity to whoever needs it.

> **Beta.** Heddle is built and heavily tested; its API can still change.
> Use it on its own, or to give [Warp](warp.md) jobs a fair share.
> [Scheduling](scheduling.md) is the way in.

## Give each team a budget

Both teams want to resize photos. Heddle gives each an allowance to spend
on work. A team can split its share between quick previews and full-size
exports, so a background job need not starve someone's next click.

Your app chooses the unit: a small job, or a measure of its cost. Twice the
share does not promise twice the photos per second. Some photos take more work.

## Follow one photo

A device reserves ten units before it starts a photo. The job costs seven.
Heddle charges seven and frees the other three for more work.

![Ten units are reserved for one job; seven are spent and three become free again.](heddle-budget.svg)

Report that finish twice to the same node, and Heddle charges once.
Without enough allowance to start, the job waits.
Each device spends only the share it holds.

## Wait in line instead of asking again

A device short of allowance need not keep asking. It can say "run this
when I can pay for it" and wait. Waiters at one team form a line, so a
small job cannot slip past a big one that asked first.
[Waiting for budget on a peer](heddle-waiting.md) shows the call.

## Give each team its turn

Heddle tracks work as it hands out allowance. An eligible team that is
behind on its share gets the next turn. An idle team sits out.

Asking fastest should not mean taking every turn. Shares settle over time;
each small batch need not have the exact ratio.

## When the network splits

A device can keep spending the allowance it already holds. It cannot spend
another device's share just because that device has gone quiet.
When its share runs out, work waits.

This is the trade: keep the budget safe, even if part of it sits unused.
When the devices can talk again, they share their records and catch up.

Creating more allowance, or changing who belongs to which team, is different.
Two halves of a split must not both add budget. So those changes wait until
most devices agree, and a small cut-off group cannot make them.
[Changing the budget and the teams](heddle-changes.md) covers them.

## Where to go next

| You want to… | Read |
|---|---|
| Follow ten units through the books | [Inside Heddle](heddle-accounting.md) |
| Wait for allowance instead of asking again | [Waiting for budget on a peer](heddle-waiting.md) |
| Add allowance or teams while it runs | [Changing the budget and the teams](heddle-changes.md) |
| Decide whether to trust it | [What Heddle promises](heddle-guarantees.md) |
| Connect a Warp job to its allowance | [Follow a Warp job](warp-jobs.md) |

Is everything in one program, with no network at all?
[Fair share in one program](heddle-local.md) shares a build farm's agents
between two teams, one build at a time.

Getting back a crashed device's allowance is still future work. Until it
comes back, its share sits unused.
