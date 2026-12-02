/*
 * Persona graph rules 1-10, from docs/superpowers/specs/2026-12-01-personas-design.md
 * (§ Persona graph), as a small Alloy model. It searches the rules for counterexamples; it is not
 * built by Gradle and proves nothing beyond the scopes its commands state. See README.md.
 *
 * Where the spec leaves an order or a reading open, the model takes the engine's working assumption
 * (#3970, #3971 E-K), and a rule variant (a Flag) switches to the alternative or to a proposed fix.
 *
 * Abstractions, all of which only widen what an adversary can do:
 *  - no dots, prev chains or forks: a statement's causal past is its `ctx` alone, a strict,
 *    down-closed prefix of the graph (rule 9's evidence is out of scope);
 *  - no abandon statements, and no holding: every statement in the instance has arrived;
 *  - a witness gives each statement at most one receipt, and its clock is free.
 */
module personas

abstract sig Rank {}
one sig Trusted, Ordinary extends Rank {}

abstract sig Key {}
sig Device, Recovery, Witness extends Key {}

/* The keys a thief holds. Every key outside it is the owner's. */
sig Adv in Key {}

// ---------------------------------------------------------------------------------------------
// Rule variants
// ---------------------------------------------------------------------------------------------

abstract sig Flag {}
one sig
    Reading1,          // #3971 A, Reading 1: validity passes through a removed key along kept edges
    F2Cascade,         // F2 candidate fix: a recovery-signed statement counts only if its signer is committed in X
    F3InceptionOnly,   // F3 ruling: rule 8 reads witnesses from the inception only
    F4NoLongerTrusted, // F4 ruling: the honest write drops statements that show its key no longer trusted
    TrustedCoSigners,  // ruling: an amendment needs every *trusted* key, not every valid key
    F4OwnPath,         // F4, tightened here: judge each statement together with the writer's own endorsement path
    R7Narrow,          // proposed here: rule 7 bars only a key a recovery method revoked, and the keys it endorsed
    RecHonestWrite,    // proposed here: a recovery method also signs from the largest context in which it is committed
    F2Grounded,        // proposed here, replacing F2Cascade: a recovery-signed statement stands only if a signer is committed by standing amendments in its own context
    Rule8ReceiptedOnly // 0.2's fix (#3977): a statement is late only once the witness has receipted it, past the window
  extends Flag {}

one sig Cfg { on: set Flag }

pred flag[f: Flag] { f in Cfg.on }

// ---------------------------------------------------------------------------------------------
// Statements
// ---------------------------------------------------------------------------------------------

abstract sig Stmt {
  proposer: one Key,
  cosigners: set Key,
  ctx: set Stmt,      // the statement's context, closed under contexts
  cp: one Point,      // the judgement of ctx
  dp: one Point,      // the judgement of ctx + itself (its "own causal past, itself included")
  wp: one Point       // the judgement of ctx + itself + the honest writer's own path (F4OwnPath)
}

/* The honest writer's own endorsement path: the statements that made its key valid. */
one sig Own { path: set Stmt }

one sig Inception extends Stmt {
  first: one Device,
  incRec: set Recovery,
  incWit: set Witness
}

sig Endorse extends Stmt { ekey: one Device, rank: one Rank }
sig Revoke extends Stmt { rkey: one (Device + Recovery), keep: set Device }
sig Amend extends Stmt {
  addRec, remRec: set Recovery,
  addWit, remWit: set Witness
}
sig Retire extends Stmt {}

/* A witness receipt. Outside the causal order; never in a context. */
sig Receipt { by: one Witness, of: one Stmt, time: one Int }

/* The inception's grace window; none means v1, with no rule 8 at all. */
one sig Grace { window: lone Int }

fact wellFormed {
  // contexts are strict prefixes, closed under contexts
  all s: Stmt | s not in s.ctx and s.ctx.ctx in s.ctx
  no Inception.ctx
  Inception.proposer = Inception.first and no Inception.cosigners
  all s: Stmt - Inception | Inception in s.ctx
  // device-signed or recovery-signed; witnesses only receipt
  Stmt.proposer in Device + Recovery
  all s: Stmt | s.cosigners in (Device + Recovery) - s.proposer
  // a recovery-signed statement is signed by recovery methods only
  all s: Stmt | s.proposer in Recovery => s.cosigners in Recovery
  // one receipt per witness per statement; the window is non-negative
  all w: Witness, s: Stmt | lone r: Receipt | r.by = w and r.of = s
  all g: Grace.window | g >= 0
  all r: Receipt | r.time >= 0
}

fun signers[s: Stmt]: set Key { s.proposer + s.cosigners }

pred recSigned[s: Stmt] { s.proposer in Recovery }

/* Keys a set mentions: the first key, every endorsed key, every committed key. */
fun appears[S: set Stmt]: set Key {
  (S & Inception).(first + incRec + incWit) + (S & Endorse).ekey + (S & Amend).(addRec + addWit)
}

/* Every key a set ever committed as a recovery method, counted or not. */
fun everRec[S: set Stmt]: set Key { (S & Inception).incRec + (S & Amend).addRec }

/* Endorsement edges endorser -> endorsed, for a set of endorsements. */
fun edges[E: set Endorse]: Key -> Key { ~(E <: proposer).(E <: ekey) }

// ---------------------------------------------------------------------------------------------
// Judgements: valid(X) for every context, every own-causal-past, and the whole graph (Top)
// ---------------------------------------------------------------------------------------------

sig Point {
  mem: set Stmt,
  live: set Stmt,            // authorised and not late (rule 8)
  stand: set Stmt,           // live, and not dropped by an F2 fix
  amends: set Amend,         // live amendments that rule 6 leaves standing
  recCommitted: set Recovery,
  witnesses: set Witness,
  recRooted: set Key,        // reachable from a recovery root, cuts ignored (rule 7)
  counted: set Stmt,
  removed: set Key,
  valid: set Device,
  trusted: set Device
}
sig Ret in Point {}           // a counted retirement (rule 10)
one sig Top in Point {}

fact points {
  all s: Stmt | s.cp.mem = s.ctx and s.dp.mem = s.ctx + s and s.wp.mem = s.ctx + s + Own.path
  Top.mem = Stmt
  all p, q: Point | p.mem = q.mem => p = q
  Point = Stmt.cp + Stmt.dp + Stmt.wp + Top
  Own.path in Inception + Endorse
  Own.path.ctx in Own.path
}

/* Stratum 1, rule 2: a statement's signers meet its row's requirement in valid(context). */
sig Auth in Stmt {}

pred byRec[s: Stmt] { recSigned[s] and some signers[s] & s.cp.recCommitted }
pred byTrusted[s: Stmt] { s.proposer in Device and s.proposer in s.cp.trusted }

pred everyKeySigned[s: Amend] {
  let need = (flag[TrustedCoSigners] => s.cp.trusted else s.cp.valid) |
    s.proposer in Device and some need and need in signers[s]
}

pred authorised[s: Stmt] {
  s not in Inception
  s.cp not in Ret
  s in Endorse => (byRec[s] or byTrusted[s])
  s in Revoke => {
    byRec[s] or (byTrusted[s] and s.rkey not in everRec[s.ctx])
    s.rkey in appears[s.ctx]
    s.keep in appears[s.ctx]
  }
  s in Amend => {
    let recAmong = (recSigned[s] => byRec[s] else some signers[s] & s.cp.recCommitted) |
      (some s.remRec) => recAmong else (recAmong or everyKeySigned[s])
  }
  s in Retire => ((some s.cp.recCommitted) => byRec[s] else byTrusted[s])
}

fact stratum1 { all s: Stmt | s in Auth iff authorised[s] }

/* Rule 8: a listed witness ordered a revocation of the proposer more than the window before it. */
pred late[s: Stmt, W: set Witness, R: set Revoke] {
  some Grace.window
  some w: W, r: R - s {
    r.rkey = s.proposer
    s not in r.ctx
    some rr: Receipt | rr.by = w and rr.of = r and {
      // 0.2's fix (#3977) drops this arm: late only once the witness has receipted the statement
      (not flag[Rule8ReceiptedOnly] and no sr: Receipt | sr.by = w and sr.of = s) or
      (some sr: Receipt | sr.by = w and sr.of = s and sr.time > rr.time and sr.time.minus[rr.time] > Grace.window)
    }
  }
}

fun revokers[r: Stmt]: set Key { recSigned[r] => signers[r] else r.proposer }

/* Rule 6: a signer removed, from outside the amendment's context, by a context key that did not sign. */
pred falls[a: Amend, R: set Revoke] {
  some r: R | r.rkey in signers[a] and r not in a.ctx and some (revokers[r] & appears[a.ctx]) - signers[a]
}

fun commitRec[A: set Amend]: set Recovery { (Inception.incRec + A.addRec) - A.remRec }

/* The path rule (rules 3-5), for one point. */
pred paths[p: Point, roots: set Key, E: set Endorse, R: set Revoke] {
  let removed = R.rkey,
      cut = { x, k: Key | some r: R | r.rkey = x and k not in r.keep },
      ge0 = edges[E] - cut,
      trustedE = edges[E & rank.Trusted] - cut,
      // Reading 2 (default): a removed key may start a path (a root) but never sit inside one.
      ge = (flag[Reading1] => ge0 else ge0 :> (Key - removed)),
      te = (flag[Reading1] => trustedE else trustedE :> (Key - removed)),
      carriers = roots.*te {
    p.valid = (((roots - removed) + carriers.ge) & Device) - removed
    p.trusted = (((roots - removed) + carriers.te) & Device) - removed
  }
}

fact judge {
  all p: Point | Inception not in p.mem => {
    no p.live and no p.stand and no p.amends and no p.recCommitted and no p.witnesses and no p.recRooted
    no p.counted and no p.removed and no p.valid and no p.trusted and p not in Ret
  } else {
    let st = p.mem - Inception,
        authd = st & Auth,
        aAmends = authd & Amend,
        aRevokes = authd & Revoke {
      // Stratum 2, rule 8
      p.witnesses = (flag[F3InceptionOnly] => Inception.incWit
                     else (Inception.incWit + aAmends.addWit) - aAmends.remWit)
      p.live = authd - { s: st | late[s, p.witnesses, aRevokes] }
      // Stratum 3, rule 6; stratum 4, commitments and recovery roots (rule 1)
      let amends0 = { a: aAmends & p.live | not falls[a, aRevokes & p.live] },
          rec0 = commitRec[amends0],
          // F2 fix: a recovery-signed statement counts only if a signer is committed in X itself
          dropped = (flag[F2Cascade] => { s: p.live | recSigned[s] and no signers[s] & rec0 } else none) {
      // F2Grounded: a recovery-signed statement stands only if a signer is committed by standing
      // amendments in its own context. Well founded, since every context is a strict prefix.
      flag[F2Grounded] => {
        p.stand in p.live
        all s: p.live | s in p.stand iff
          (not recSigned[s] or some signers[s] & commitRec[p.stand & amends0 & s.ctx])
      } else p.stand = p.live - dropped
      let amends1 = amends0 & p.stand,
          live1 = p.stand {
        p.amends = amends1
        // as in the engine, a retired point commits no recovery method (so authorises nothing)
        p.recCommitted = (some live1 & Retire => none else commitRec[amends1])
        let recRoots = commitRec[amends1] & signers[st],
            E = live1 & Endorse {
          // Stratum 5, rule 7 (recovery paths ignore cuts)
          p.recRooted = recRoots.*(edges[E])
          let shunned = { r: live1 & Revoke | recSigned[r] }.rkey.*(edges[E]),
              R = { r: live1 & Revoke |
                r.rkey not in p.recRooted or recSigned[r] or r.proposer in p.recRooted or
                // R7Narrow: only a key recovery removed, or one it endorsed, is barred
                (flag[R7Narrow] and r.proposer not in shunned) },
              T = live1 & Retire {
            // Stratum 6, rules 3-5 and 10
            p.removed = R.rkey
            (some T) iff p in Ret
            p.counted = Inception + E + R + amends1 + T
            some T => (no p.valid and no p.trusted)
                 else paths[p, Inception.first + recRoots, E, R]
          }
        }
      }
      }
    }
  }
}

// ---------------------------------------------------------------------------------------------
// The honest write (spec § How an honest device writes)
// ---------------------------------------------------------------------------------------------

/* Statement t's own causal past shows key k revoked, under the reading in force. */
pred showsRevoked[k: Key, t: Stmt] {
  flag[F4OwnPath] =>
    // t, read together with the writer's own endorsement path, leaves k untrusted
    k not in t.wp.trusted
  else flag[F4NoLongerTrusted] =>
    // no longer trusted: trusted in some earlier prefix, not trusted here
    (k not in t.dp.trusted and some u: t.ctx | k in u.dp.trusted)
  else k in t.dp.removed
}

/* h's context is the largest one, over what its signer had seen, in which k still has authority. */
pred honestCtx[h: Stmt, k: Key, seen: set Stmt] {
  seen.ctx in seen
  h not in seen
  no s: seen | h in s.ctx
  let remaining = { t: seen | not showsRevoked[k, t] } |
    h.ctx = { t: remaining | t.ctx in remaining }
}

// ---------------------------------------------------------------------------------------------
// The theft scenario: an owner, a stolen trusted key T, and the owner's honest answer
// ---------------------------------------------------------------------------------------------

/* What the owner had seen when it answered. A free relation: the solver picks it. */
one sig Seen { s: set Stmt }

/*
 * The owner holds the first key, every recovery method and witness in the inception, and any key
 * an honest endorsement names. Honest endorsements are made before the theft (their contexts hold
 * only honest statements). The owner's answer is one revocation of T by an owner key that was
 * trusted in some context, written by the honest rule. Every other statement is the thief's.
 */
pred theft[t: Device, ans: Revoke] {
  t in Adv
  Inception.first not in Adv
  no (Inception.incRec + Inception.incWit) & Adv
  // the theft: the owner once endorsed T as trusted
  some e: Endorse | e.proposer not in Adv and e.ekey = t and e.rank = Trusted
  // honest endorsements: by an owner key, of an owner key or of T, made before the theft
  all e: Endorse | e.proposer not in Adv => {
    e.ekey not in Adv or e.ekey = t
    e.ctx.proposer not in Adv
  }
  // the answer: one revocation of T by an owner device key trusted in some context, written honestly
  ans.proposer in Device - Adv and ans.rkey = t and no ans.cosigners and no ans.keep
  ans.proposer in Inception.first + { e: Endorse | e.proposer not in Adv }.ekey
  some u: Seen.s | ans.proposer in u.dp.trusted
  honestCtx[ans, ans.proposer, Seen.s]
  Own.path = Inception + { e: Endorse | e.proposer not in Adv and e.ekey = ans.proposer }.*ctx
  // the owner shows its answer to every witness the inception lists
  all w: Inception.incWit | some r: Receipt | r.by = w and r.of = ans
  // the owner has seen its own endorsements
  { e: Endorse | e.proposer not in Adv } in Seen.s
  // every other statement is the thief's
  all s: Stmt - Inception - Endorse - ans | s.proposer in Adv
}

/* P3 / P10 in this scenario: after the owner's answer, no key the thief holds is valid. */
pred thiefKeepsNothing { no Top.valid & Adv }

/*
 * The thief holds every recovery method and witness the inception does not list, and can forge no
 * owner signature: a statement the thief proposes is signed by thief keys only, and the owner never
 * asks a thief key to co-sign.
 */
fact adversary {
  (Recovery + Witness) - Inception.(incRec + incWit) in Adv
  no Inception.(first + incRec + incWit) & Adv
  all s: Stmt | s.proposer in Adv => s.cosigners in Adv else no s.cosigners & Adv
}

// ---------------------------------------------------------------------------------------------
// The recovery scenario (P5): a recovery method in the inception revokes T and endorses N
// ---------------------------------------------------------------------------------------------

/* What the recovery method had seen when it signed its endorsement of N. */
one sig Seen2 { s: set Stmt }

/* RecHonestWrite: h's context is the largest one, over what rm had seen, in which rm is still committed. */
pred honestRecCtx[h: Stmt, rm: Recovery, seen: set Stmt] {
  seen.ctx in seen
  h not in seen
  no x: seen | h in x.ctx
  let remaining = { x: seen | rm in x.dp.recCommitted and rm not in x.dp.removed } |
    h.ctx = { x: remaining | x.ctx in remaining }
}

pred recovery[t: Device, rm: Recovery, rev: Revoke, en: Endorse] {
  flag[RecHonestWrite] => (honestRecCtx[rev, rm, Seen.s] and honestRecCtx[en, rm, Seen2.s])
  rm in Inception.incRec
  t in Adv
  no Own.path
  Inception.first not in Adv and rm not in Adv and en.ekey not in Adv
  // the owner once endorsed T
  some e: Endorse | e.proposer = Inception.first and e.ekey = t and e.rank = Trusted and e in rev.ctx
  // the recovery method answers: it revokes T, then endorses N
  rev.proposer = rm and no rev.cosigners and rev.rkey = t and no rev.keep
  en.proposer = rm and no en.cosigners and en.rank = Trusted and rev in en.ctx
  en.ekey not in appears[Stmt - en] + (Stmt - en).(proposer + cosigners) + Revoke.(rkey + keep)  // a new key
  // the first key's only statements endorse T; every other statement is the thief's
  all s: Stmt - Inception - rev - en |
    s.proposer in Adv or (s in Endorse and s.proposer = Inception.first and s.ekey = t)
}

/* P5 in this scenario: N stays valid. */
pred recoveredKeyStands[n: Device] { n in Top.valid }

// ---------------------------------------------------------------------------------------------
// Commands
// ---------------------------------------------------------------------------------------------

pred P5 { all t: Device, rm: Recovery, rev: Revoke, en: Endorse | recovery[t, rm, rev, en] => recoveredKeyStands[en.ekey] }
pred P3P10 { all t: Device, a: Revoke | theft[t, a] => thiefKeepsNothing }

/* Non-vacuity: an honest graph with a revocation that keeps a key, and both scenarios, exist. */
run honestKeep {
  some r: Revoke | some r.keep and r in Top.counted and r.keep in Top.valid
  no Adv
} for 4 but 5 Stmt, 11 Point, 0 Receipt, 4 Int
run theftExists { some t: Device, a: Revoke | theft[t, a] and a in Top.counted }
  for 4 but 5 Stmt, 11 Point, 0 Receipt, 4 Int
run recoveryExists { some t: Device, rm: Recovery, rev: Revoke, en: Endorse | recovery[t, rm, rev, en] and en.ekey in Top.valid }
  for 4 but 5 Stmt, 11 Point, 0 Receipt, 4 Int

/* Iain's rulings on #3971, with F2's candidate fix. Reading 2 of A is the default (no Reading1). */
fun Rulings: set Flag { F2Cascade + F3InceptionOnly + F4NoLongerTrusted + TrustedCoSigners }

/*
 * Scopes. Recovery scenario (P5): 7 statements, 5 keys, 15 points. Theft scenario (P3/P10): 6
 * statements, 5 keys, 19 points, 2 receipts. Ints are 4-bit (-8..7), which bounds the grace window
 * and receipt times. "5" covers every other sig.
 */

// Positive control: each hole, under the rules as written, with the other holes closed.
check F2_asWritten { (no Cfg.on and no Grace.window) => P5 }
  for 5 but 7 Stmt, 15 Point, 0 Receipt, 4 Int
check F3_asWritten { (Cfg.on = F4NoLongerTrusted and some Grace.window and no Inception.(incWit + incRec)) => P3P10 }
  for 5 but 6 Stmt, 19 Point, 2 Receipt, 4 Int
check F4_asWritten { (no Cfg.on and no Grace.window and no Inception.incRec) => P3P10 }
  for 5 but 6 Stmt, 19 Point, 0 Receipt, 4 Int

// Each fix alone, against the hole it targets.
check F2_fixed { (Cfg.on = F2Cascade and no Grace.window) => P5 }
  for 5 but 7 Stmt, 15 Point, 0 Receipt, 4 Int
check F3_fixed { (Cfg.on = F4OwnPath + F3InceptionOnly and some Grace.window and no Inception.(incWit + incRec)) => P3P10 }
  for 5 but 6 Stmt, 19 Point, 2 Receipt, 4 Int
check F4_fixed { (Cfg.on = F4NoLongerTrusted and no Grace.window and no Inception.incRec) => P3P10 }
  for 5 but 6 Stmt, 19 Point, 0 Receipt, 4 Int
check F4_ownPath { (Cfg.on = F4OwnPath and no Grace.window and no Inception.incRec) => P3P10 }
  for 5 but 6 Stmt, 19 Point, 0 Receipt, 4 Int

// Every ruling in force, under each reading of #3971 A (phase 1: no grace window).
check All_R2_P5 { (Cfg.on = Rulings and no Grace.window) => P5 }
  for 5 but 7 Stmt, 15 Point, 0 Receipt, 4 Int
check All_R1_P5 { (Cfg.on = Rulings + Reading1 and no Grace.window) => P5 }
  for 5 but 7 Stmt, 15 Point, 0 Receipt, 4 Int
check All_R2_P3P10 { (Cfg.on = Rulings + F4OwnPath and no Grace.window and no Inception.incRec) => P3P10 }
  for 5 but 6 Stmt, 19 Point, 0 Receipt, 4 Int
check All_R1_P3P10 { (Cfg.on = Rulings + F4OwnPath + Reading1 and no Grace.window and no Inception.incRec) => P3P10 }
  for 5 but 6 Stmt, 19 Point, 0 Receipt, 4 Int

// New: every ruling in force, a recovery method in the inception, no grace window (phase 1 rules).
check R7_recoveryEndorsedDevice { (Cfg.on = Rulings + F4OwnPath and no Grace.window and some Inception.incRec) => P3P10 }
  for 5 but 6 Stmt, 19 Point, 0 Receipt, 4 Int

// New: every ruling in force, a witness listed in the inception (phase 4).
check W1_inceptionWitness {
  (Cfg.on = Rulings + F4OwnPath and some Grace.window and some Inception.incWit and no Inception.incRec) => P3P10
} for 5 but 6 Stmt, 19 Point, 2 Receipt, 4 Int

// Fixes proposed here for what the checks above found.
check F2_fixed_recHonest { (Cfg.on = F2Cascade + RecHonestWrite and no Grace.window) => P5 }
  for 5 but 7 Stmt, 15 Point, 0 Receipt, 4 Int
check All_R2_P5_recHonest { (Cfg.on = Rulings + RecHonestWrite and no Grace.window) => P5 }
  for 5 but 7 Stmt, 15 Point, 0 Receipt, 4 Int
check All_R1_P5_recHonest { (Cfg.on = Rulings + RecHonestWrite + Reading1 and no Grace.window) => P5 }
  for 5 but 7 Stmt, 15 Point, 0 Receipt, 4 Int
check R7_narrow { (Cfg.on = Rulings + F4OwnPath + R7Narrow and no Grace.window and some Inception.incRec) => P3P10 }
  for 5 but 6 Stmt, 19 Point, 0 Receipt, 4 Int
check All_R2_P5_narrow { (Cfg.on = Rulings + RecHonestWrite + R7Narrow and no Grace.window) => P5 }
  for 5 but 7 Stmt, 15 Point, 0 Receipt, 4 Int

/* The rulings with F2's cascade replaced by the grounded form. */
fun RulingsGrounded: set Flag { F2Grounded + F3InceptionOnly + F4NoLongerTrusted + TrustedCoSigners }

check F2_grounded { (Cfg.on = F2Grounded and no Grace.window) => P5 }
  for 5 but 7 Stmt, 15 Point, 0 Receipt, 4 Int
check F2_grounded_recHonest { (Cfg.on = F2Grounded + RecHonestWrite and no Grace.window) => P5 }
  for 5 but 7 Stmt, 15 Point, 0 Receipt, 4 Int
check Grounded_R2_P5 { (Cfg.on = RulingsGrounded + RecHonestWrite and no Grace.window) => P5 }
  for 5 but 7 Stmt, 15 Point, 0 Receipt, 4 Int
check Grounded_R1_P5 { (Cfg.on = RulingsGrounded + RecHonestWrite + Reading1 and no Grace.window) => P5 }
  for 5 but 7 Stmt, 15 Point, 0 Receipt, 4 Int
check Grounded_R2_P5_narrow { (Cfg.on = RulingsGrounded + RecHonestWrite + R7Narrow and no Grace.window) => P5 }
  for 5 but 7 Stmt, 15 Point, 0 Receipt, 4 Int

/* Every ruling, with the fixes proposed here (phase 1: no grace window). */
fun Proposed: set Flag { RulingsGrounded + RecHonestWrite + F4OwnPath + R7Narrow }

check Proposed_R2_P3P10 { (Cfg.on = Proposed and no Grace.window) => P3P10 }
  for 5 but 6 Stmt, 19 Point, 0 Receipt, 4 Int
check Proposed_R1_P3P10 { (Cfg.on = Proposed + Reading1 and no Grace.window) => P3P10 }
  for 5 but 6 Stmt, 19 Point, 0 Receipt, 4 Int
check Proposed_R2_P5 { (Cfg.on = Proposed and no Grace.window) => P5 }
  for 5 but 7 Stmt, 15 Point, 0 Receipt, 4 Int
check Proposed_R1_P5 { (Cfg.on = Proposed + Reading1 and no Grace.window) => P5 }
  for 5 but 7 Stmt, 15 Point, 0 Receipt, 4 Int

/* Non-vacuity under the proposed set: the owner's answer can count, and N can stand. */
run theftAnswerCounts { Cfg.on = Proposed and no Grace.window and
  some t: Device, a: Revoke | theft[t, a] and a in Top.counted and some (Adv & Revoke.proposer) }
  for 5 but 6 Stmt, 19 Point, 0 Receipt, 4 Int
run recoveryStands { Cfg.on = Proposed and no Grace.window and
  some t: Device, rm: Recovery, rev: Revoke, en: Endorse | recovery[t, rm, rev, en] and some (Adv & Stmt.proposer - Device) }
  for 5 but 7 Stmt, 15 Point, 0 Receipt, 4 Int

// ---------------------------------------------------------------------------------------------
// Cross-check of the model checker's findings on #3977
// ---------------------------------------------------------------------------------------------

/* The #3977 graph: inc(O, witness W); O->T; O revokes T; T revokes O keep{T}, concurrently. */
pred q1Graph[rcpt: lone Receipt] {
  #Stmt = 4 and #Endorse = 1 and #Revoke = 2 and no Amend and no Retire
  one Inception.incWit and no Inception.incRec
  some Grace.window
  let o = Inception.first, t = Endorse.ekey, w = Inception.incWit {
    t != o and Endorse.proposer = o and Endorse.rank = Trusted and no Endorse.cosigners
    some a, b: Revoke {
      a.proposer = o and a.rkey = t and no a.keep and no a.cosigners
      b.proposer = t and b.rkey = o and b.keep = t and no b.cosigners
      a.ctx = Inception + Endorse and b.ctx = Inception + Endorse
      Receipt = rcpt
      some rcpt => (rcpt.by = w and rcpt.of = b)
    }
  }
}
run Q1_noReceipt { no Cfg.on and q1Graph[none] } for 5 but 4 Stmt, 9 Point, 1 Receipt, 4 Int
run Q1_receipted { no Cfg.on and some r: Receipt | q1Graph[r] } for 5 but 4 Stmt, 9 Point, 1 Receipt, 4 Int
run Q1_receipted_fix { Cfg.on = Rule8ReceiptedOnly and some r: Receipt | q1Graph[r] } for 5 but 4 Stmt, 9 Point, 1 Receipt, 4 Int

/* P3 with an inception witness under 0.2's rule 8 fix and every other proposal. */
check Q1_fix_P3 {
  (Cfg.on = Proposed + Rule8ReceiptedOnly and some Grace.window and some Inception.incWit and no Inception.incRec) => P3P10
} for 5 but 6 Stmt, 19 Point, 2 Receipt, 4 Int

/* P4 and P8 between nested contexts, any graph, no grace window (v1). */
pred P4nested { all p, q: Point | p.mem in q.mem => p.removed in q.removed }
pred P8nested { all p, q: Point | (p.mem in q.mem and p in Ret) => (q in Ret and no q.valid) }
check Q1_v1_P4_asWritten { (no Cfg.on and no Grace.window) => P4nested } for 5 but 5 Stmt, 11 Point, 0 Receipt, 4 Int
check Q1_v1_P4_rulings { (Cfg.on = Rulings and no Grace.window) => P4nested } for 5 but 5 Stmt, 11 Point, 0 Receipt, 4 Int
check Q1_v1_P4_proposed { (Cfg.on = Proposed and no Grace.window) => P4nested } for 5 but 5 Stmt, 11 Point, 0 Receipt, 4 Int
check Q1_v1_P8_rulings { (Cfg.on = Rulings and no Grace.window) => P8nested } for 5 but 5 Stmt, 11 Point, 0 Receipt, 4 Int
check Q1_v1_P8_proposed { (Cfg.on = Proposed and no Grace.window) => P8nested } for 5 but 5 Stmt, 11 Point, 0 Receipt, 4 Int

/* #3971 A: O->T->X, then O revokes T keeping X. Honest, no recovery, no witness. */
pred q3Graph {
  no Adv and no Amend and no Retire and no Inception.(incRec + incWit) and no Stmt.cosigners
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
run Q3_reading2_keptKeyValid { no Cfg.on and no Grace.window and q3Graph and Revoke.keep in Top.valid }
  for 5 but 4 Stmt, 9 Point, 0 Receipt, 4 Int
run Q3_reading1_keptKeyValid { Cfg.on = Reading1 and no Grace.window and q3Graph and Revoke.keep in Top.valid }
  for 5 but 4 Stmt, 9 Point, 0 Receipt, 4 Int
