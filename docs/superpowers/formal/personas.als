/*
 * The six persona rules, from docs/superpowers/specs/2026-12-01-personas-design.md (§ Persona
 * graph), as a small Alloy model (#3971 S1, #4002). It searches the rules for counterexamples; it
 * is not built by Gradle and proves nothing beyond the scopes its commands state. See README.md.
 *
 * With no Flag set the model is the six rules as adopted. Each Flag weakens one of them, so the
 * holes they close can be reproduced (the positive control).
 *
 * v1 only: an inception with recovery methods and no witnesses, then endorse, revoke and retire,
 * each with one signer. Amendments, abandons, witnesses and receipts are phase 4 (§ Phase 4).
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
/* Disjoint by construction: no key is both a device and a recovery method. The implementation
 * enforces it for the first key only: an inception that commits its own first key as a recovery
 * method is refused (ruling on #4019, option a), and a passkey assertion by the first key opens no
 * commitment (#4025). An endorsed key whose passkey the inception commits can still be both (#4066).
 * Reveals are not modelled: a recovery method is a root from the start. */
sig Device, Recovery extends Key {}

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
    DeviceRetires       // rule 2: a trusted device retires even when the inception commits a recovery method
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
  Point = Stmt.cp + Stmt.wp + Top + Pair.pp + Ext.ep + Short.sp
  Own.path in Inception + Endorse
  Own.path.ctx in Own.path
}

/* Rules 1 and 2: the signer had authority for the statement in its own context. */
pred byRec[s: Stmt] { s.proposer in Inception.incRec }
pred byTrusted[s: Stmt] { s.proposer in Device and s.proposer in s.cp.trusted }

pred stands[s: Stmt] {
  s not in Inception
  s.cp not in Ret
  s in Endorse => (byRec[s] or byTrusted[s])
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
pred paths[p: Point, E: set Endorse, R: set Revoke] {
  let liveE = { e: E | no r: R | kills[r, e] },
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
      some T => (no p.valid and no p.trusted) else paths[p, E, R]
    }
  }
}

// ---------------------------------------------------------------------------------------------
// The honest write (spec § How an honest device writes)
// ---------------------------------------------------------------------------------------------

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
    h.ctx in seen
    authority[k, h.cp]
    all t: seen - h.ctx | some x: Ext | x.eh = h and x.et = t and not authority[k, x.ep]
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
}

/*
 * The owner endorsed T as trusted, and T is stolen. Every owner endorsement is made before the
 * theft: its context holds no thief statement. The owner answers with one revocation of T, by an
 * owner device, written honestly. Every other statement is the thief's.
 */
pred theft[t: Device, ans: Revoke] {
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
 * revokes every adversary key valid in X, each revocation signed from all of X (its authority
 * context: a recovery method keeps authority until a retirement), then endorses a key nobody has
 * named. Owner and thief statements in X are unconstrained.
 */
pred recoveryEstablishes[rm: Recovery, en: Endorse, X: set Stmt, xp: Point] {
  no Own.path
  rm in Inception.incRec
  xp.mem = X and xp not in Ret
  Stmt = X + en + { r: Revoke | r.proposer = rm and r.ctx = X }
  en not in X and en.proposer = rm and en.rank = Trusted and en.ctx = Stmt - en
  en.ekey not in appears[X] + X.proposer + (X & Revoke).(rkey + keep) + Adv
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
  rm in Inception.incRec
  t in Adv and en.ekey not in Adv
  some e: Endorse | e.proposer = Inception.first and e.ekey = t and e.rank = Trusted and e in rev.ctx
  rev.proposer = rm and rev.rkey = t and no rev.keep
  en.proposer = rm and en.rank = Trusted and rev in en.ctx
  // N is new when the recovery method endorses it; the thief may name it afterwards
  en.ekey not in appears[en.ctx] + en.ctx.proposer + (en.ctx & Revoke).(rkey + keep)
  en.ekey not in Stmt.proposer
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
// #4068: a short reason that a seen key is dead (option 2), a candidate rule, not adopted
// ---------------------------------------------------------------------------------------------

/*
 * A host that has seen key H learns that H is dead from a revocation `sr` of H, carried with only
 * part of its context: `smem`, closed under contexts and holding the inception, the rest of
 * sr.ctx left out. The host judges sr in smem alone. Every other statement is judged as always.
 *
 * The presenter picks smem; the host checks only that smem is closed and that sr's signer has
 * authority in it. Nothing forces smem to be the signer's endorsement path, which widens what a
 * lying presenter can do. A short reason kills only an endorsement it shows it saw (one in smem),
 * or every endorsement of H when a recovery method signed it; it never claims rule 3's joined-
 * context kill, so leaving that arm out can only cost the host a kill, never add one.
 *
 * In the engine a statement is judged in its context's closure (`ctx` in PersonaRules.kt), never
 * its `prev` chain, which only decides when it stops being held. So a short reason elides from
 * sr.ctx: when the signer's context names its own head, its whole history is in sr.ctx and smem
 * leaves it out; this is what Short models. With no Short, every verdict is the six rules'. Every
 * command before this section has scope 0 Short, so this section costs them nothing.
 */
sig Short {
  sr: one Revoke,
  smem: set Stmt,
  sp: one Point
}
fact shortReason {
  lone Short
  all x: Short {
    x.smem in x.sr.ctx
    x.smem.ctx in x.smem
    Inception in x.smem
    x.sp.mem = x.smem
  }
}

/* What the short reason leaves out of sr's context. */
fun elided: set Stmt { Short.sr.ctx - Short.smem }

/* Rules 1 and 2 for sr, judged in smem. */
pred standsShort {
  let r = Short.sr, p = Short.sp {
    p not in Ret
    byRec[r] or (r.proposer in Device and r.proposer in p.trusted)
    r.keep in appears[Short.smem]
  }
}

/* Rule 3 for sr as the host applies it: what it shows it saw, or all if a recovery method signed. */
pred killsShort[e: Endorse] {
  Short.sr.rkey = e.ekey and (e in Short.smem or recSigned[Short.sr])
}

/* The short reason never makes the host count more than the whole graph does. */
pred shortSound {
  standsShort => (Short.sr in Standing and all e: Endorse | killsShort[e] => kills[Short.sr, e])
}

/*
 * A sufficient condition, read from the left-out statements: none of them is a standing
 * retirement, and none is a standing revocation of a key smem mentions (so of no key on the
 * signer's chain, and not of the first key). Holds in #4068's attack, where the thief's left-out
 * statements revoke only the junk keys it endorsed itself.
 */
pred shortCondition {
  no elided & Standing & Retire
  no (elided & Standing & Revoke).rkey & appears[Short.smem]
}

/*
 * #4068's shape: the signer T is a device the first key endorsed as trusted, shown in smem, and it
 * revokes another key.
 */
pred issueShape {
  let t = Short.sr.proposer {
    t in Device - Inception.first
    Short.sr.rkey != t
    some e: Short.smem & Endorse | e.proposer = Inception.first and e.ekey = t and e.rank = Trusted
  }
}

/*
 * H is valid in the whole graph, and the short reason shows its revocation standing and killing
 * every standing endorsement of H: a host holding only those believes H dead.
 */
pred hostBelievesLiveKeyDead {
  let h = Short.sr.rkey {
    h in Top.valid
    standsShort
    some e: Endorse & Standing | e.ekey = h
    all e: Endorse & Standing | e.ekey = h => killsShort[e]
  }
}

// ---------------------------------------------------------------------------------------------
// Commands. "for 5" bounds every sig not named; Point, Pair and Ext bound the judgements.
// ---------------------------------------------------------------------------------------------

pred sixRules { no Cfg.on }

// The six rules.
check P3P10_six { sixRules => P3P10 } for 5 but 6 Stmt, 28 Point, 9 Pair, 5 Ext, 0 Recovery, 0 Short
check P3P10_six_rec { sixRules => P3P10 } for 5 but 6 Stmt, 28 Point, 9 Pair, 5 Ext, 1 Recovery, 0 Short
check P3P10_six_small { sixRules => P3P10 } for 4 but 5 Stmt, 22 Point, 6 Pair, 4 Ext, 0 Short
check P5_six { sixRules => P5 } for 5 but 7 Stmt, 24 Point, 12 Pair, 0 Ext, 0 Short
check K3_six { sixRules => K3 } for 5 but 7 Stmt, 24 Point, 12 Pair, 0 Ext, 0 Short
check P4_six { sixRules => P4 } for 5 but 6 Stmt, 22 Point, 9 Pair, 0 Ext, 0 Short
run fourKeyExists { sixRules and some k4: Device | fourKey[k4] } for 5 but 5 Stmt, 17 Point, 6 Pair, 0 Ext, 0 Short
check P8_six { sixRules => P8 } for 5 but 6 Stmt, 22 Point, 9 Pair, 0 Ext, 0 Short
check FourKey_six { sixRules => all k4: Device | fourKey[k4] => k4 not in Top.valid }
  for 5 but 5 Stmt, 17 Point, 6 Pair, 0 Ext, 0 Short

// Non-vacuity: each scenario exists with the property's subject in play.
run theftAnswerStands { sixRules and
  some t: Device, a: Revoke | theft[t, a] and a in Top.counted and some (Adv & Revoke.proposer) and some Top.valid }
  for 5 but 6 Stmt, 28 Point, 9 Pair, 5 Ext, 0 Short
run recoveryAgainstAThief { sixRules and some (Adv & Device) and
  some rm: Recovery, en: Endorse, X: set Stmt, xp: Point | recoveryEstablishes[rm, en, X, xp] and some xp.valid & Adv }
  for 5 but 7 Stmt, 24 Point, 12 Pair, 0 Ext, 0 Short
run k3ThiefNamesN { sixRules and
  some t: Device, rm: Recovery, rev: Revoke, en: Endorse | recoveryK[t, rm, rev, en] and
    some r: Revoke | r.proposer in Adv and r.rkey = en.ekey and r in Top.counted }
  for 5 but 7 Stmt, 24 Point, 12 Pair, 0 Ext, 0 Short
run honestKeep { sixRules and no Adv and some r: Revoke | some r.keep and r in Top.counted and r.keep in Top.valid }
  for 4 but 5 Stmt, 17 Point, 6 Pair, 0 Ext, 0 Short
run item2_union_answerStands { sixRules and some a: Revoke | item2[a] and a in Standing }
  for 5 but 7 Stmt, 24 Point, 9 Pair, 6 Ext, 0 Short
run q3_reading2_keptKeyValid { sixRules and q3Graph and Revoke.keep in Top.valid }
  for 5 but 4 Stmt, 9 Point, 2 Pair, 0 Ext, 0 Short
run q3_reading2_keptKeyInvalid { sixRules and q3Graph and no Revoke.keep & Top.valid }
  for 5 but 4 Stmt, 9 Point, 2 Pair, 0 Ext, 0 Short

// Positive control: each mutant reproduces the hole its rule closes.
check K3_noJoinedContext { Cfg.on = NoJoinedContext => K3 } for 5 but 7 Stmt, 24 Point, 12 Pair, 0 Ext, 0 Short
check K3_recoveryKillsOnlyWhatItSaw { Cfg.on = RecoveryKillsOnlyWhatItSaw => K3 } for 5 but 7 Stmt, 24 Point, 12 Pair, 0 Ext, 0 Short
check P8_deviceRetires { Cfg.on = DeviceRetires => P8 } for 5 but 6 Stmt, 22 Point, 9 Pair, 0 Ext, 0 Short
run item2_perStatement_answerFalls { Cfg.on = PerStatementWrite and some a: Revoke | item2[a] and a not in Standing }
  for 5 but 7 Stmt, 24 Point, 9 Pair, 6 Ext, 0 Short
check item2_union_neverFalls { sixRules => all a: Revoke | item2[a] => a in Standing }
  for 5 but 7 Stmt, 24 Point, 9 Pair, 6 Ext, 0 Short

// #4068: a short reason (option 2). Every instance is the solver's own; none is hand-built.
// Question 1: does judging sr in what the short reason shows ever count more than the whole graph?
check short_sound { sixRules and some Short.sr => shortSound } for 4 but 5 Stmt, 17 Point, 6 Pair, 0 Ext, 1 Short
// The counterexamples, one per kind of left-out statement. The first is the one that matters.
run short_selfCut { sixRules and no Own.path and some Short.sr and issueShape and
  elided.proposer = Short.sr.proposer and no elided & Retire and Short.sr not in Standing and
  hostBelievesLiveKeyDead }
  for 4 but 5 Stmt, 17 Point, 6 Pair, 0 Ext, 1 Short
run short_revokedSignerElided { sixRules and no Own.path and some Short.sr and issueShape and
  (some r: elided & Standing & Revoke | r.rkey = Short.sr.proposer and r.proposer = Inception.first) and
  Short.sr not in Standing and hostBelievesLiveKeyDead }
  for 4 but 5 Stmt, 17 Point, 6 Pair, 0 Ext, 1 Short
run short_ownRetirement { sixRules and no Own.path and some Short.sr and issueShape and
  elided.proposer = Short.sr.proposer and some elided & Standing & Retire and
  standsShort and Short.sr not in Standing }
  for 4 but 5 Stmt, 17 Point, 6 Pair, 0 Ext, 1 Short
// Question 2: the condition, and a control for each of its halves.
check short_underCondition { sixRules and some Short.sr and shortCondition => shortSound }
  for 4 but 5 Stmt, 17 Point, 6 Pair, 0 Ext, 1 Short
check short_condition_noRetireHalf { sixRules and some Short.sr and
  no (elided & Standing & Revoke).rkey & appears[Short.smem] => shortSound }
  for 4 but 5 Stmt, 17 Point, 6 Pair, 0 Ext, 1 Short
check short_condition_noRevokeHalf { sixRules and some Short.sr and no elided & Standing & Retire => shortSound }
  for 4 but 5 Stmt, 17 Point, 6 Pair, 0 Ext, 1 Short
// Non-vacuity: #4068's attack meets the condition, with a thief revocation left out and H dead.
run short_attackShape { sixRules and some Short.sr and issueShape and shortCondition and
  (some r: elided & Standing & Revoke | r.proposer = Short.sr.proposer) and
  Short.sr in Standing and standsShort and Short.sr.rkey not in Top.valid and
  (some e: Short.smem & Endorse & Standing | e.proposer = Inception.first and killsShort[e]) }
  for 4 but 5 Stmt, 17 Point, 6 Pair, 0 Ext, 1 Short
// A short reason is judged exactly as a fork its signer could write from what it shows.
check short_isAFork { sixRules and some Short.sr => all f: Revoke - Short.sr |
  (f.proposer = Short.sr.proposer and f.rkey = Short.sr.rkey and f.keep = Short.sr.keep and f.ctx = Short.smem) =>
    ((standsShort iff f in Standing) and (all e: Endorse | killsShort[e] => kills[f, e])) }
  for 4 but 5 Stmt, 17 Point, 6 Pair, 0 Ext, 1 Short
run short_forkInPlay { sixRules and some Short.sr and Short.sr not in Standing and
  some f: Revoke & Standing - Short.sr | f.proposer = Short.sr.proposer and f.rkey = Short.sr.rkey and
    f.keep = Short.sr.keep and f.ctx = Short.smem }
  for 4 but 5 Stmt, 17 Point, 6 Pair, 0 Ext, 1 Short
