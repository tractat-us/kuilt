/*
 * The six persona rules, from docs/superpowers/specs/2026-12-01-personas-design.md (§ Persona
 * graph), as a small Alloy model (#3971 S1, #4002). It searches the rules for counterexamples; it
 * is not built by Gradle and proves nothing beyond the scopes its commands state. See README.md.
 *
 * With no Flag set the model is the six rules as adopted, plus #4066's reveal rules and option B's
 * honest write (ruled 2026-12-03). The spec states both (§ Persona graph: Reveals, and How a
 * recovery method writes), and since #4105 the engine implements both. #4066's guard, which refuses
 * an endorsement of a committed passkey's key, is in the engine's writer since #4105 too, but it
 * sees a passkey only through the rpId its device recorded, or one a passkey signature shows. So the
 * theft scenario's assumption below still holds only for an owner whose endorsing device recorded
 * the passkey, and stays an assumption here. Each Flag weakens one rule, so the holes
 * they close can be reproduced (the positive control); the engine's SixMutant has RevealUnchecked
 * and RecoveryWritesAll too. The engine's model checker (SixRulesModelCheckTest) enumerates a
 * passkey recovery method in its PasskeyRecovery scenario (#4124), with both mutants as controls.
 *
 * v1 only: an inception with recovery methods and no witnesses, then endorse, revoke and retire,
 * each with one signer. Amendments, abandons, witnesses and receipts are phase 4 (§ Phase 4).
 *
 * Reveals (#4066). A recovery method committed as a passkey hides the device key behind it, its
 * `pk`, until a statement it signs reveals it. The same secret signs both ways, so the thief holds
 * a recovery method exactly when it holds the key behind it. With the theft scenario's assumption
 * that the thief holds no committed recovery method, that keeps it from the key behind one too, as
 * it is kept from the recovery method itself.
 *
 * Abstractions, all of which only widen what an adversary can do:
 *  - no dots, prev chains or forks: a statement's causal past is its `ctx` alone, a strict,
 *    down-closed prefix of the graph (equivocation is reported, never judged);
 *  - no holding: every statement in the instance has arrived;
 *  - a revocation may name any device, including one its context never mentions (only `keep` must
 *    be mentioned), so a thief may name a key before it sees it.
 *
 * The honest write is modelled as a union that is maximal against adding one more statement the
 * writer has seen. The engine's pass is greedy in causal order and need not be one-step maximal,
 * so the Kotlin model checker, which runs the engine's own pass, stays the gate for it.
 */
module personas

abstract sig Rank {}
one sig Trusted, Ordinary extends Rank {}

abstract sig Key {}
/* A key is a device or a recovery method. A recovery method is a root from the inception on. When
 * it is a passkey, the device key behind it is its `pk`, which its statements reveal. A P-256
 * recovery method has none: its key is the recovery method itself, which never signs as a device.
 * Both kinds may be committed (recoveryByAP256Method). For a P-256 method `r.pk` is empty, and
 * `none in S` is true, so every predicate over `r.pk` must guard it with `some r.pk` or test
 * `some r.pk & S`; twice an unguarded one took P-256 methods out of a scenario. The roles are disjoint by the rules, not by construction: a reveal of the first key
 * opens nothing (#4025), a reveal by a key holding a device role does not stand, a device
 * endorsement of a revealed key does not stand, and a standing reveal kills every endorsement of
 * its key (#4066). `RevealUnchecked` drops the last three, and option B's honest write below. */
sig Device extends Key {}
sig Recovery extends Key { pk: lone Device }

/*
 * The owner's misuse of a passkey, which #4025 and #4066 make cost the owner; the thief may do
 * anything. Each scenario assumes only what it needs, checked by dropping it:
 *  - recovery and K3: the owner commits no passkey to its first key, whose reveal never stands
 *    (#4025), so that passkey cannot recover. Option B makes the second assumption unneeded here:
 *    the honest write leaves a device endorsement of the passkey's key out, and the reveal kills it.
 *  - theft: no committed passkey whose key the owner endorsed as a device ever signs. Under
 *    option B that passkey's reveal kills the endorsement, so the device the owner answers with, or
 *    one it endorsed, can stop being a device (P3P10_six_rec and _small go SAT without it). The
 *    endorsement itself is allowed, and checked; only the later reveal is assumed away. #4066's
 *    guard, in the engine's writer since #4105, makes the assumption hold by refusing that
 *    endorsement on a device that recorded the passkey's rpId; the model does not model the record.
 */
pred noFirstKeyPasskey { no Inception.incRec.pk & Inception.first }
fun ownerEndorsed: set Device { { e: Endorse | e.proposer not in Adv }.ekey }
pred ownerEndorsesNoPasskey { no ownerEndorsed & Inception.incRec.pk }
pred noOwnerEndorsedPasskeySigns {
  no s: Stmt | s.proposer in Inception.incRec and some s.proposer.pk & ownerEndorsed
}

/* The keys a thief holds. Every key outside it is the owner's. */
sig Adv in Key {}

// ---------------------------------------------------------------------------------------------
// Mutants: each weakens one rule
// ---------------------------------------------------------------------------------------------

abstract sig Flag {}
one sig
    NoJoinedContext,    // rule 3 judged in the revocation's own context only: it kills every endorsement it did not see (the engine's SixMutant of that name)
    RecoveryKillsOnlyWhatItSaw, // rule 3 without "a recovery method signed it"
    PerStatementWrite,  // the honest write checks each statement alone (with its own path), not the union
    DeviceRetires,      // rule 2: a trusted device retires even when the inception commits a recovery method
    RevealUnchecked,    // #4066 dropped: a device key may reveal as a recovery method, and stays a device
    RecoveryWritesAll   // #4066 option A: a passkey's honest write keeps the endorsements of its own key
  extends Flag {}

one sig Cfg { on: set Flag }

pred flag[f: Flag] { f in Cfg.on }

// ---------------------------------------------------------------------------------------------
// Statements
// ---------------------------------------------------------------------------------------------

abstract sig Stmt {
  proposer: one Key,
  ctx: set Stmt,      // the statement's context, closed under contexts
  cp: one Point,      // the judgement of ctx
  wp: one Point       // the judgement of ctx + itself + the honest writer's own path (PerStatementWrite)
}

/* The honest writer's own endorsement path: the statements that made its key valid. */
one sig Own { path: set Stmt }

one sig Inception extends Stmt { first: one Device, incRec: set Recovery }
sig Endorse extends Stmt { ekey: one Device, rank: one Rank }
sig Revoke extends Stmt { rkey: one Device, keep: set Device }
sig Retire extends Stmt {}

fact wellFormed {
  all s: Stmt | s not in s.ctx and s.ctx.ctx in s.ctx
  no Inception.ctx
  Inception.proposer = Inception.first
  all s: Stmt - Inception | Inception in s.ctx
  Stmt.proposer in Device + Recovery
}

pred recSigned[s: Stmt] { s.proposer in Recovery }

/* The device keys the standing statements in S reveal: the key behind each passkey that signed one. */
fun revealed[S: set Stmt]: set Device { (S & Standing).proposer.pk }

/*
 * #4066: a reveal does not stand when the key it reveals holds a device role in its context: the
 * first key (#4025, which RevealUnchecked keeps), or a key a standing endorsement there names.
 */
pred revealRefused[s: Stmt] {
  some s.proposer.pk
  s.proposer.pk = Inception.first or (not flag[RevealUnchecked] and s.proposer.pk in (s.ctx & Standing & Endorse).ekey)
}

/* Keys a set mentions: the first key, every endorsed key, every committed key. */
fun appears[S: set Stmt]: set Key { (S & Inception).(first + incRec) + (S & Endorse).ekey }

/* Endorsement edges endorser -> endorsed. */
fun edges[E: set Endorse]: Key -> Key { ~(E <: proposer).(E <: ekey) }

// ---------------------------------------------------------------------------------------------
// Judgements: valid(X) for every context, each joined pair of contexts, and the whole graph (Top)
// ---------------------------------------------------------------------------------------------

sig Point {
  mem: set Stmt,
  counted: set Stmt,         // the statements that stand
  valid: set Device,
  trusted: set Device
}
sig Ret in Point {}           // a standing retirement (rule 6)
one sig Top in Point {}

/* Rule 3's joined context: one point per (revocation, unseen endorsement of the same key). */
sig Pair { pr: one Revoke, pe: one Endorse, pp: one Point }
fact pairs {
  all r: Revoke, e: Endorse | (r.rkey = e.ekey and e not in r.ctx and r not in e.ctx) => some x: Pair | x.pr = r and x.pe = e
  all x: Pair | x.pr.rkey = x.pe.ekey and x.pe not in x.pr.ctx and x.pr not in x.pe.ctx and x.pp.mem = x.pr.ctx + x.pe.ctx
  all x, y: Pair | (x.pr = y.pr and x.pe = y.pe) => x = y
}

/* The honest write's one-step extensions: what writer h's context would be with t added. */
sig Ext { eh: one Stmt, et: one Stmt, ep: one Point }
fact exts {
  all x: Ext | x.et not in x.eh.ctx + x.eh and x.ep.mem = x.eh.ctx + x.et + x.et.ctx
  all x, y: Ext | (x.eh = y.eh and x.et = y.et) => x = y
}

fact points {
  all s: Stmt | s.cp.mem = s.ctx and s.wp.mem = s.ctx + s + Own.path
  Top.mem = Stmt
  all p, q: Point | p.mem = q.mem => p = q
  Point = Stmt.cp + Stmt.wp + Top + Pair.pp + Ext.ep
  Own.path in Inception + Endorse
  Own.path.ctx in Own.path
}

/* Rules 1 and 2: the signer had authority for the statement in its own context. */
pred byRec[s: Stmt] { s.proposer in Inception.incRec }
pred byTrusted[s: Stmt] { s.proposer in Device and s.proposer in s.cp.trusted }

pred stands[s: Stmt] {
  s not in Inception
  s.cp not in Ret
  not revealRefused[s]
  s in Endorse => ((byRec[s] or byTrusted[s]) and (flag[RevealUnchecked] or s.ekey not in revealed[s.ctx]))
  s in Revoke => ((byRec[s] or byTrusted[s]) and s.keep in appears[s.ctx])
  s in Retire => ((some Inception.incRec and not flag[DeviceRetires]) => byRec[s] else (byRec[s] or byTrusted[s]))
}

sig Standing in Stmt {}
fact standing { all s: Stmt | s in Standing iff stands[s] }

/* Rule 3: revocation r of K kills endorsement e of K. */
pred kills[r: Revoke, e: Endorse] {
  r.rkey = e.ekey and (
    e in r.ctx or
    (not flag[RecoveryKillsOnlyWhatItSaw] and recSigned[r]) or
    flag[NoJoinedContext] or
    (r in e.ctx and r.proposer in e.cp.trusted) or
    (some x: Pair | x.pr = r and x.pe = e and r.proposer in x.pp.trusted))
}

/* Rules 4 and 5, for one point. */
pred paths[p: Point, E: set Endorse, R: set Revoke, revealedKeys: set Device] {
  let liveE = { e: E | no r: R | kills[r, e] } - ekey.revealedKeys,
      f = Inception.first,
      dead = f & R.rkey,
      // rule 5: a revoked first key carries only to the keys every revocation of it keeps
      cutFirst = { x, k: Key | x = f and some r: R | r.rkey = f and k not in r.keep },
      ge = edges[liveE] - cutFirst,
      te = edges[liveE & rank.Trusted] - cutFirst,
      roots = f + Inception.incRec,
      carriers = roots.*te {
    p.valid = ((roots + carriers.ge) & Device) - dead
    p.trusted = ((roots + carriers.te) & Device) - dead
  }
}

fact judge {
  all p: Point | Inception not in p.mem => {
    no p.counted and no p.valid and no p.trusted and p not in Ret
  } else {
    let st = p.mem & Standing,
        E = st & Endorse,
        R = st & Revoke,
        T = st & Retire {
      p.counted = Inception + st
      (some T) iff p in Ret
      // rule 6
      // #4066: a standing reveal kills every endorsement of the key it reveals
      some T => (no p.valid and no p.trusted) else paths[p, E, R, flag[RevealUnchecked] => none else revealed[p.mem]]
    }
  }
}

// ---------------------------------------------------------------------------------------------
// The honest write (spec § How an honest device writes)
// ---------------------------------------------------------------------------------------------

/*
 * Option B (#4066, ruled 2026-12-03): what writer k may put in a context, from what it has seen.
 * A passkey leaves out every standing endorsement of the key behind it, and so everything that saw
 * one, as a revoked device's write leaves out its revoker: otherwise its own reveal is refused. The
 * set is down-closed. A device, or a recovery method with no key behind it, may write all it saw.
 * `RevealUnchecked` (the engine before #4105) and `RecoveryWritesAll` (option A) drop the exclusion.
 */
fun writable[k: Key, seen: set Stmt]: set Stmt {
  (flag[RevealUnchecked] or flag[RecoveryWritesAll]) => seen
  else { s: seen | no ((s + s.ctx) & Standing & Endorse).ekey & k.pk }
}

/* Key k has authority at point p. */
pred authority[k: Key, p: Point] { p not in Ret and (k in Inception.incRec or k in p.trusted) }

/*
 * h's context, over what its signer k had seen: the union keeps k's own path, k has authority in
 * it, and no statement k saw and left out could join it without costing k that authority.
 * Under PerStatementWrite, k drops each statement whose own past, with k's own path, leaves k
 * untrusted, and keeps the rest that are closed under contexts.
 */
pred honestCtx[h: Stmt, k: Key, seen: set Stmt] {
  seen.ctx in seen
  h not in seen
  no s: seen | h in s.ctx
  Own.path in seen
  flag[PerStatementWrite] => {
    let remaining = { t: seen | k in Inception.incRec or k in t.wp.trusted } |
      h.ctx = { t: remaining | t.ctx in remaining }
  } else {
    Own.path in h.ctx
    h.ctx in writable[k, seen]
    authority[k, h.cp]
    all t: writable[k, seen] - h.ctx | some x: Ext | x.eh = h and x.et = t and not authority[k, x.ep]
  }
}

// ---------------------------------------------------------------------------------------------
// The theft scenario (P3, P10): an owner, a stolen trusted key T, and the owner's honest answer
// ---------------------------------------------------------------------------------------------

one sig Seen { s: set Stmt }

/*
 * The thief holds every recovery method the inception does not commit. It forges no owner
 * signature: a statement by an owner key is the owner's.
 */
fact adversary {
  Recovery - Inception.incRec in Adv
  no Inception.(first + incRec) & Adv
  // a passkey and the device key behind it are one secret; a P-256 method has no key behind it
  all r: Recovery | some r.pk => (r in Adv iff r.pk in Adv)
}

/*
 * The owner endorsed T as trusted, and T is stolen. Every owner endorsement is made before the
 * theft: its context holds no thief statement. The owner answers with one revocation of T, by an
 * owner device, written honestly. Every other statement is the thief's.
 */
pred theft[t: Device, ans: Revoke] {
  noOwnerEndorsedPasskeySigns
  t in Adv
  some e: Endorse | e.proposer not in Adv and e.ekey = t and e.rank = Trusted
  all e: Endorse | e.proposer not in Adv => {
    e.ekey not in Adv or e.ekey = t
    no e.ctx.proposer & Adv
  }
  ans.proposer in Device - Adv and ans.rkey = t and no ans.keep
  ans.proposer in Inception.first + { e: Endorse | e.proposer not in Adv }.ekey
  Own.path = Inception + { e: Endorse | e.proposer not in Adv and e.ekey = ans.proposer }.*ctx
  { e: Endorse | e.proposer not in Adv } in Seen.s
  honestCtx[ans, ans.proposer, Seen.s]
  all s: Stmt - Inception - Endorse - ans | s.proposer in Adv
}

/* P3 / P10 here: after the owner's answer, no thief key is valid. */
pred P3P10 { all t: Device, a: Revoke | theft[t, a] => no Top.valid & Adv }

// ---------------------------------------------------------------------------------------------
// Recovery (P5, restated): a recovery method can always establish a live owner key
// ---------------------------------------------------------------------------------------------

/*
 * X is any graph the persona is not retired in. Recovery method rm, which the thief does not hold,
 * revokes every adversary key valid in X, each revocation signed from writable[rm, X] (all of X
 * that option B lets it keep; a recovery method keeps authority until a retirement), then endorses
 * a key nobody has named. Owner and thief statements in X are unconstrained.
 */
pred recoveryEstablishes[rm: Recovery, en: Endorse, X: set Stmt, xp: Point] {
  no Own.path
  noFirstKeyPasskey
  rm in Inception.incRec
  xp.mem = X and X.ctx in X and xp not in Ret
  // each written honestly, from all it has seen (option B)
  Stmt = X + en + { r: Revoke | r.proposer = rm and r.ctx = writable[rm, X] }
  en not in X and en.proposer = rm and en.rank = Trusted and en.ctx = writable[rm, Stmt - en]
  en.ekey not in appears[X] + X.proposer + X.proposer.pk + rm.pk + (X & Revoke).(rkey + keep) + Adv
  all r: Stmt - X - en | r.rkey in Adv and no r.keep
  all a: xp.valid & Adv | some r: Revoke - X | r.rkey = a
}
pred P5 {
  all rm: Recovery, en: Endorse, X: set Stmt, xp: Point | recoveryEstablishes[rm, en, X, xp] =>
    (en.ekey in Top.trusted and no Top.valid & Adv)
}

/*
 * K3 (#3971): the recovery method revokes T, then endorses a new key N; the thief may name N
 * afterwards. Fixed by the rule-3 kill: no thief statement can remove N.
 */
pred recoveryK[t: Device, rm: Recovery, rev: Revoke, en: Endorse] {
  no Own.path
  noFirstKeyPasskey
  rm in Inception.incRec
  t in Adv and en.ekey not in Adv
  rev.ctx + en.ctx in writable[rm, Stmt]
  some e: Endorse | e.proposer = Inception.first and e.ekey = t and e.rank = Trusted and e in rev.ctx
  rev.proposer = rm and rev.rkey = t and no rev.keep
  en.proposer = rm and en.rank = Trusted and rev in en.ctx
  // N is new when the recovery method endorses it; the thief may name it afterwards
  en.ekey not in appears[en.ctx] + en.ctx.proposer + (en.ctx & Revoke).(rkey + keep)
  en.ekey not in Stmt.proposer + rm.pk
  all s: Stmt - Inception - rev - en |
    s.proposer in Adv or (s in Endorse and s.proposer = Inception.first and s.ekey = t)
}
pred K3 { all t: Device, rm: Recovery, rev: Revoke, en: Endorse | recoveryK[t, rm, rev, en] => en.ekey in Top.valid }

// ---------------------------------------------------------------------------------------------
// Any graph: standing is permanent (P4), retirement is final (P8)
// ---------------------------------------------------------------------------------------------

pred P4 {
  all p, q: Point | (p.mem in q.mem and q not in Ret) => {
    p.counted in q.counted
    all e: p.mem & Endorse, r: p.counted & Revoke | kills[r, e] => r in q.counted
  }
}
pred P8 {
  all p, q: Point | (p.mem in q.mem and p in Ret) => (q in Ret and no q.valid)
  some Inception.incRec => no (Standing & Retire).proposer & Device
}

/* #4066: at every point, no key a standing statement there revealed is a valid device there. */
pred Disjoint { all p: Point | no p.valid & revealed[p.mem] }

/*
 * #4066's gap, as reported: the owner's first key endorses K, a key the inception committed behind a
 * passkey, as a device; then K signs as that recovery method over a context that keeps the
 * endorsement. Option B's honest write never keeps it; RevealUnchecked's (the engine before #4105) does.
 */
pred endorseThenReveal[e: Endorse, s: Stmt] {
  no Adv and no Retire
  e.proposer = Inception.first and e.ekey != Inception.first
  s.proposer in Inception.incRec and s.proposer.pk = e.ekey and e in s.ctx
}

/* The other order: K reveals first, then the first key endorses K, having seen the reveal. */
pred revealThenEndorse[s: Stmt, e: Endorse] {
  no Adv and no Retire
  e.proposer = Inception.first and e.ekey != Inception.first
  s.proposer in Inception.incRec and s.proposer.pk = e.ekey and s in e.ctx
}

/*
 * Option B's cost, accepted in the ruling: the owner's first key endorses K, then K's passkey,
 * having seen the endorsement, writes honestly and so leaves it out.
 */
pred honestEndorseThenReveal[e: Endorse, s: Stmt] {
  no Adv and no Retire
  e.proposer = Inception.first and e.ekey != Inception.first
  s.proposer in Inception.incRec and s.proposer.pk = e.ekey and s not in e.ctx
  s.ctx = writable[s.proposer, { t: Stmt - s | s not in t.ctx }]
}

/* Both, concurrent: neither statement saw the other. */
pred concurrentRevealAndEndorse[s: Stmt, e: Endorse] {
  no Adv and no Retire
  e.proposer = Inception.first and e.ekey != Inception.first
  s.proposer in Inception.incRec and s.proposer.pk = e.ekey and s not in e.ctx and e not in s.ctx
}

// ---------------------------------------------------------------------------------------------
// Fixed graphs from #3971
// ---------------------------------------------------------------------------------------------

/*
 * #3971 item 2: O->2; O->T; O revokes T; T, unaware, endorses 2 and revokes O keeping T. Device 2
 * has seen all of it and revokes T. Each statement alone leaves 2 trusted; together they leave it
 * none.
 */
pred item2[ans: Revoke] {
  no Adv & (Inception.first) and no Inception.incRec and no Retire and #Stmt = 7
  some disj two, t: Device - Inception.first, disj e2, et, t2: Endorse, disj ro, rt: Revoke - ans {
    let o = Inception.first {
      Adv = t
      e2.proposer = o and e2.ekey = two and e2.rank = Trusted and e2.ctx = Inception
      et.proposer = o and et.ekey = t and et.rank = Trusted and et.ctx = Inception + e2
      ro.proposer = o and ro.rkey = t and no ro.keep and ro.ctx = Inception + e2 + et
      t2.proposer = t and t2.ekey = two and t2.rank = Trusted and t2.ctx = Inception + e2 + et
      rt.proposer = t and rt.rkey = o and rt.keep = t and rt.ctx = Inception + e2 + et + t2
      ans.proposer = two and ans.rkey = t and no ans.keep
      Own.path = Inception + e2
      Seen.s = Stmt - ans
      honestCtx[ans, two, Seen.s]
    }
  }
}

/* #3971 A: O->T->X, then O revokes T keeping X. Reading 2: X is not kept. */
pred q3Graph {
  no Adv and no Retire and no Inception.incRec and no Own.path
  #Endorse = 2 and #Revoke = 1
  let o = Inception.first {
    some e1, e2: Endorse, r: Revoke {
      e1.proposer = o and e1.ekey != o and e1.rank = Trusted and e1.ctx = Inception
      e2.proposer = e1.ekey and e2.rank = Trusted and e2.ctx = Inception + e1
      e2.ekey not in o + e1.ekey
      r.proposer = o and r.rkey = e1.ekey and r.keep = e2.ekey and r.ctx = Inception + e1 + e2
    }
  }
}

/* Q2's four-key graph: inc(O, RM); RM->3; 3->4; O revokes 4; RM revokes O. Key 4 stays out. */
pred fourKey[k4: Device] {
  no Adv & Inception.(first + incRec) and #Stmt = 5 and no Own.path
  k4 != Inception.first
  some k3: Device - Inception.first - k4, rm: Inception.incRec, disj e3, e4: Endorse, disj ro, r4: Revoke {
    e3.proposer = rm and e3.ekey = k3 and e3.rank = Trusted and e3.ctx = Inception
    e4.proposer = k3 and e4.ekey = k4 and e4.rank = Trusted and e4.ctx = Inception + e3
    r4.proposer = Inception.first and r4.rkey = k4 and no r4.keep and r4.ctx = Inception + e3 + e4
    ro.proposer = rm and ro.rkey = Inception.first and no ro.keep and ro.ctx = Inception + e3 + e4 + r4
  }
}

// ---------------------------------------------------------------------------------------------
// Commands. "for 5" bounds every sig not named; Point, Pair and Ext bound the judgements.
// ---------------------------------------------------------------------------------------------

pred sixRules { no Cfg.on }

// The six rules.
check P3P10_six { sixRules => P3P10 } for 5 but 6 Stmt, 28 Point, 9 Pair, 5 Ext, 0 Recovery
check P3P10_six_rec { sixRules => P3P10 } for 5 but 6 Stmt, 28 Point, 9 Pair, 5 Ext, 1 Recovery
check P3P10_six_small { sixRules => P3P10 } for 4 but 5 Stmt, 22 Point, 6 Pair, 4 Ext
check P5_six { sixRules => P5 } for 5 but 7 Stmt, 24 Point, 12 Pair, 0 Ext
check K3_six { sixRules => K3 } for 5 but 7 Stmt, 24 Point, 12 Pair, 0 Ext
check P4_six { sixRules => P4 } for 5 but 6 Stmt, 22 Point, 9 Pair, 0 Ext
run fourKeyExists { sixRules and some k4: Device | fourKey[k4] } for 5 but 5 Stmt, 17 Point, 6 Pair, 0 Ext
check P8_six { sixRules => P8 } for 5 but 6 Stmt, 22 Point, 9 Pair, 0 Ext
check FourKey_six { sixRules => all k4: Device | fourKey[k4] => k4 not in Top.valid }
  for 5 but 5 Stmt, 17 Point, 6 Pair, 0 Ext

// Non-vacuity: each scenario exists with the property's subject in play.
run theftAnswerStands { sixRules and
  some t: Device, a: Revoke | theft[t, a] and a in Top.counted and some (Adv & Revoke.proposer) and some Top.valid }
  for 5 but 6 Stmt, 28 Point, 9 Pair, 5 Ext
// Scope pin: in the theft scenario a P-256 recovery method may sign, and the answer still counts.
run theftWithAP256MethodSigning { sixRules and
  some t: Device, a: Revoke | theft[t, a] and a in Top.counted and
    some s: Standing | s.proposer in Inception.incRec and no s.proposer.pk }
  for 5 but 6 Stmt, 28 Point, 9 Pair, 5 Ext, 1 Recovery
run recoveryAgainstAThief { sixRules and some (Adv & Device) and
  some rm: Recovery, en: Endorse, X: set Stmt, xp: Point | recoveryEstablishes[rm, en, X, xp] and some xp.valid & Adv }
  for 5 but 7 Stmt, 24 Point, 12 Pair, 0 Ext
// Option B in play: before the passkey's first reveal the thief endorsed the key behind it, and a
// thief key is valid for recovery to answer; recovery still holds (P5_six).
run recoveryPastAThiefsEndorsement { sixRules and
  some rm: Recovery, en: Endorse, X: set Stmt, xp: Point | recoveryEstablishes[rm, en, X, xp] and
    some xp.valid & Adv and no (X & Standing).proposer & rm and
    some e: X & Standing & Endorse | e.proposer in Adv and e.ekey = rm.pk }
  for 5 but 7 Stmt, 24 Point, 12 Pair, 0 Ext
// Scope pins: the scenarios keep room for a P-256 recovery method and for a thief with two devices.
run recoveryByAP256Method { sixRules and
  some rm: Recovery, en: Endorse, X: set Stmt, xp: Point | recoveryEstablishes[rm, en, X, xp] and no rm.pk }
  for 5 but 7 Stmt, 24 Point, 12 Pair, 0 Ext
run recoveryAgainstTwoThiefDevices { sixRules and
  some rm: Recovery, en: Endorse, X: set Stmt, xp: Point | recoveryEstablishes[rm, en, X, xp] and #(xp.valid & Adv) > 1 }
  for 5 but 7 Stmt, 24 Point, 12 Pair, 0 Ext
run k3SecondThiefDevice { sixRules and
  some t: Device, rm: Recovery, rev: Revoke, en: Endorse | recoveryK[t, rm, rev, en] and
    some t2: Adv & Device - t | t2 in Standing.proposer }
  for 5 but 7 Stmt, 24 Point, 12 Pair, 0 Ext
// K3 with option B in play: the thief endorsed the key behind the passkey before its first reveal.
run k3PastAThiefsEndorsement { sixRules and
  some t: Device, rm: Recovery, rev: Revoke, en: Endorse | recoveryK[t, rm, rev, en] and
    some e: Standing & Endorse | e.proposer in Adv and e.ekey = rm.pk and no (e.ctx & Standing).proposer & rm }
  for 5 but 7 Stmt, 24 Point, 12 Pair, 0 Ext
run k3ThiefNamesN { sixRules and
  some t: Device, rm: Recovery, rev: Revoke, en: Endorse | recoveryK[t, rm, rev, en] and
    some r: Revoke | r.proposer in Adv and r.rkey = en.ekey and r in Top.counted }
  for 5 but 7 Stmt, 24 Point, 12 Pair, 0 Ext
run honestKeep { sixRules and no Adv and some r: Revoke | some r.keep and r in Top.counted and r.keep in Top.valid }
  for 4 but 5 Stmt, 17 Point, 6 Pair, 0 Ext
run item2_union_answerStands { sixRules and some a: Revoke | item2[a] and a in Standing }
  for 5 but 7 Stmt, 24 Point, 9 Pair, 6 Ext
run q3_reading2_keptKeyValid { sixRules and q3Graph and Revoke.keep in Top.valid }
  for 5 but 4 Stmt, 9 Point, 2 Pair, 0 Ext
run q3_reading2_keptKeyInvalid { sixRules and q3Graph and no Revoke.keep & Top.valid }
  for 5 but 4 Stmt, 9 Point, 2 Pair, 0 Ext

// #4066: a device key is never a recovery key, in either order.
check Disjoint_six { sixRules => Disjoint } for 5 but 6 Stmt, 22 Point, 9 Pair, 0 Ext
run endorseThenReveal_bothRoles { sixRules and
  some e: Endorse, s: Stmt | endorseThenReveal[e, s] and s in Standing and e.ekey in Top.valid }
  for 5 but 4 Stmt, 12 Point, 2 Pair, 0 Ext
run endorseThenReveal_revealRefused { sixRules and
  some e: Endorse, s: Stmt | endorseThenReveal[e, s] and e in Standing and s not in Standing and e.ekey in Top.valid }
  for 5 but 4 Stmt, 12 Point, 2 Pair, 0 Ext
run revealThenEndorse_endorseRefused { sixRules and
  some s: Stmt, e: Endorse | revealThenEndorse[s, e] and s in Standing and e not in Standing and e.ekey not in Top.valid }
  for 5 but 4 Stmt, 12 Point, 2 Pair, 0 Ext
run concurrent_revealKills { sixRules and
  some s: Stmt, e: Endorse | concurrentRevealAndEndorse[s, e] and s + e in Standing and e.ekey not in Top.valid }
  for 5 but 4 Stmt, 12 Point, 2 Pair, 0 Ext
// Option B's accepted cost: after the owner's own endorse-then-reveal, the reveal wins and K is no device.
run honestEndorseThenReveal_revealWins { sixRules and
  some e: Endorse, s: Stmt | honestEndorseThenReveal[e, s] and s + e in Standing and e.ekey not in Top.valid }
  for 5 but 4 Stmt, 12 Point, 2 Pair, 0 Ext
check honestEndorseThenReveal_kNeverValid { sixRules =>
  all e: Endorse, s: Stmt | (honestEndorseThenReveal[e, s] and s in Standing) => e.ekey not in Top.valid }
  for 5 but 4 Stmt, 12 Point, 2 Pair, 0 Ext

// Positive control: each mutant reproduces the hole its rule closes.
check K3_noJoinedContext { Cfg.on = NoJoinedContext => K3 } for 5 but 7 Stmt, 24 Point, 12 Pair, 0 Ext
check K3_recoveryKillsOnlyWhatItSaw { Cfg.on = RecoveryKillsOnlyWhatItSaw => K3 } for 5 but 7 Stmt, 24 Point, 12 Pair, 0 Ext
check P8_deviceRetires { Cfg.on = DeviceRetires => P8 } for 5 but 6 Stmt, 22 Point, 9 Pair, 0 Ext
run item2_perStatement_answerFalls { Cfg.on = PerStatementWrite and some a: Revoke | item2[a] and a not in Standing }
  for 5 but 7 Stmt, 24 Point, 9 Pair, 6 Ext
run endorseThenReveal_bothRoles_unchecked { Cfg.on = RevealUnchecked and
  some e: Endorse, s: Stmt | endorseThenReveal[e, s] and s in Standing and e.ekey in Top.valid }
  for 5 but 4 Stmt, 12 Point, 2 Pair, 0 Ext
check Disjoint_revealUnchecked { Cfg.on = RevealUnchecked => Disjoint } for 5 but 6 Stmt, 22 Point, 9 Pair, 0 Ext
// Option A, the ruling as first worded: a thief's endorsement of the key behind the owner's
// passkey refuses every later reveal, so recovery is dead.
// The owner endorses no passkey's key, so the hole is the thief's endorsement, not the owner's.
check P5_recoveryWritesAll { (Cfg.on = RecoveryWritesAll and ownerEndorsesNoPasskey) => P5 }
  for 5 but 7 Stmt, 24 Point, 12 Pair, 0 Ext
check K3_recoveryWritesAll { Cfg.on = RecoveryWritesAll => K3 } for 5 but 7 Stmt, 24 Point, 12 Pair, 0 Ext
check item2_union_neverFalls { sixRules => all a: Revoke | item2[a] => a in Standing }
  for 5 but 7 Stmt, 24 Point, 9 Pair, 6 Ext
