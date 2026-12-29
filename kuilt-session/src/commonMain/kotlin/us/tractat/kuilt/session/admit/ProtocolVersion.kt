package us.tractat.kuilt.session.admit

import us.tractat.kuilt.identity.VersionRange

/**
 * The admit-handshake protocol versions this build speaks.
 *
 * Two peers running incompatible kuilt builds otherwise complete the handshake and then fail
 * later, opaquely, on the first frame neither side can decode. So a joiner states the oldest and the
 * newest version it speaks in its [AdmitMessage.Hello], and the host lets it in when that range meets
 * its own ([SUPPORTED]). Otherwise it refuses it at admit time with [RejectCode.ProtocolMismatch]
 * (#1569, #4572). Nobody picks a version from the two ranges, and none turns anything on: a range says
 * what its holder understands.
 *
 * **Never a magic number scattered across call sites.** Both sides read [SUPPORTED].
 *
 * Each section below describes its version as it was when that version was [CURRENT]. A line there
 * saying an older joiner "is still admitted", or that something holds "until version 1 is dropped",
 * was true of its own time; since version 20 no older joiner is.
 *
 * ## Version 2 — the star relay (#1994), and why `null` is no longer tolerated
 *
 * Version 2 relays frames between spokes of a star fabric. Version 1 does not, so a v1 peer
 * admitted to a v2 room would have every relayed frame black-holed — the failure the gate exists
 * to prevent, arriving later and more opaquely than a refusal.
 *
 * A peer that predates the version field sends no version, decoding as `null`. Before v2 that was
 * treated as legacy and admitted. It no longer is: `null` means "predates #1569", i.e.
 * *definitionally* incapable of relaying — exactly the population this bump exists to exclude. A
 * version-less peer is locked out of rooms, and that is the intended cost.
 *
 * ## Version 3 — the device key (#3210)
 *
 * Version 3 adds the joiner's device key and a fresh joiner nonce to the Hello, a key to every
 * Welcome, and the Challenge and Proof frames that prove the key. A v2 peer sends no key, so it
 * cannot take part in that proof, and the spec rules out mixed versions: v2 is refused like every
 * older peer. A Hello that declares v3 but omits the key or the nonce is refused with the same
 * [RejectCode.ProtocolMismatch], by the same host-side gate.
 *
 * ## Version 4 — the key must be proved (#3211)
 *
 * Version 4 sends the Challenge and Proof frames that version 3 only defined: a host admits a joiner
 * only once it has answered the host's signed challenge with a proof signed by the key its Hello
 * named. A v3 joiner sends no proof, so a v3 joiner admitted by a v4 host would wait out its deadline
 * instead of hearing why; the gate refuses it with [RejectCode.ProtocolMismatch] instead.
 *
 * ## Version 5 — a proven key restores its held seat (#3212)
 *
 * Version 5 decides every verified proof against the seats the host holds: the same peer id under
 * the same key gets its seat back, marked on the direct Welcome as [ReturnKind.Restored], and the
 * same peer id under a different key is refused [RejectCode.KeyConflict] while that seat's member
 * is connected. A v4 joiner reads neither, so the gate refuses it.
 *
 * ## Version 6 — a known key under a new peer id supersedes its old seat (#3213)
 *
 * Version 6 lets a proven key under a new peer id take over that key's **partitioned** seat: the old
 * member leaves with [us.tractat.kuilt.session.LeaveReason.Superseded], and every other member is
 * sent a `Farewell` whose `supersededBy` names the new id, ahead of its roster Welcome.
 * The superseded member is sent the same Farewell and ends its room rather than saying Hello again.
 * A v5 member would read that Farewell as a clean leave and, if superseded, reconnect, so the gate
 * refuses it.
 *
 * ## Version 7 — a return is a Hello, and every answer names its Hello (#3215)
 *
 * Version 7 retires the `Resume` and `ResumeAck` frames: a joiner coming back after a dropped link
 * says Hello again, and its device key proves the seat is its own. The direct Welcome and every
 * Reject carry the nonce of the Hello they answer, so a joiner acts only on an answer to its latest
 * Hello, and the direct Welcome carries the id of the membership it admits, so a returning joiner
 * can tell its own seat from a fresh admission. The rest of the admission burst, a Welcome per
 * existing member and the host's intro, carries the same nonce (#3615), so a joiner drops a late
 * frame of a burst answering an older Hello and rebuilds its roster only on the latest burst. A v6
 * joiner reads neither, so it would still take an answer to an older Hello as the answer to its
 * latest one; the gate refuses it.
 *
 * The burst's nonce arrived after the rest of v7, under the same number: #3641 added
 * [AdmitMessage.Welcome.answers] to the bootstrap Welcomes and the host intro without a bump. No
 * release tag carries the earlier form (v0.7.6 speaks v2), so no peer in the field speaks it.
 *
 * **A Hello from a superseded id, under the key that was superseded, is refused, not challenged.**
 * While the id that took the seat over is seated, the host answers it with a [AdmitMessage.Reject]
 * that names it, under [RejectCode.Superseded], whose `supersededBy` names the successor (Decided
 * 32). Under any other key the id is challenged and decided like any Hello. The host remembers at
 * most 64 superseded ids, oldest forgotten first, and a forgotten id is challenged too. Because the
 * refusal names the Hello, a joiner acts on it with or without an identified host: a superseded
 * process whose link has healed, and a new process of the same device reusing the id, both end with
 * `Left(self, Superseded(by))`. This arrived after the rest of v7, under the same number, like the
 * burst's nonce above.
 *
 * **One answer may name no Hello.** A host older than v7 cannot name one, and what it sends a v7
 * Hello is [RejectCode.ProtocolMismatch]. So before its first admission a joiner acts on a
 * `ProtocolMismatch` that names no Hello, and fails the join with it; ignoring it would turn the old
 * host's answer into an admit timeout. Every other code, and the same code once the joiner has been
 * admitted (a reconnect included), counts only when it names the latest Hello.
 *
 * ## Version 8 — a pass back in, and a refusal's retryability (#3221)
 *
 * Version 8 has the host issue every member it admits a pass back in: a signed grant on the direct
 * Welcome ([AdmitMessage.Welcome.grant]), renewed while the member stays connected
 * ([AdmitMessage.GrantRenewal]). Every Reject also says whether its code is retryable
 * ([AdmitMessage.Reject.retryable]), so an app's own terminal refusal stays terminal at a joiner that
 * does not know the code (Decided 25). A v7 joiner keeps no pass, and retries a refusal its host
 * meant as final until its deadline, so the gate refuses it.
 *
 * ## Version 9 — a device inside its pass comes back unvetted (#3222)
 *
 * Version 9 reads the pass. A joiner puts in its [AdmitMessage.Proof] the passes it holds from the
 * challenging host that are good in the room the challenge named, and a host that finds one good lets a device whose seat is gone back in
 * without asking its admission policy. The direct Welcome and its roster copy say so
 * ([ReturnKind.Returning]) and name the id the device last held ([AdmitMessage.Welcome.previousPeerId]),
 * so every member present hears the same device return. A v8 joiner sends no pass, and is vetted on
 * every return its host meant to let it skip, so the gate refuses it.
 *
 * ## Version 10 — the lobby carries an election priority (#3951)
 *
 * Version 10 adds a lobby frame, [us.tractat.kuilt.session.election.LobbyMessage.Priority], in which
 * each peer of an election lobby tells the others the priority it was given, so the highest priority
 * hosts. The frame travels before any admission, so this gate never sees it, and nothing a joiner
 * sends to be admitted changed. A v9 peer drops the frame and elects by peer id alone; a v10 lobby
 * counts a peer that sent none as priority 0, so the two agree whenever every priority is 0. When one
 * is not, the lobby elects nobody until the v9 peer leaves, and this gate, which runs only after the
 * election, cannot help. v9 stays admitted: the personas epic keeps [MIN_SUPPORTED] at 9 (Decided 30).
 *
 * ## Version 11 — a joiner admitted as a persona (personas Task 5.2)
 *
 * Version 11 lets a joiner be admitted as one of its personas. The host's challenge is the signed
 * version-2 `Challenge`, which echoes the target room the joiner's Hello named, inside the signed
 * bytes; the joiner answers with a version-2 `AdmissionProof`, which signs the persona it asks to be
 * admitted as, and shows beside it, in [AdmitMessage.Proof.personaStatements], the statements that
 * make its key one of that persona's keys now. The host admits it as that persona only when they
 * do ([RejectCode.PersonaUnproven]), refuses a persona's list over 256 KiB unread
 * ([RejectCode.ProofTooLarge]), and names the persona on the member's every Welcome
 * ([AdmitMessage.Welcome.persona]), so every member's roster carries it.
 *
 * A joiner refuses a version-2 challenge whose signed target is not the one its own Hello named,
 * since the Hello's target travels unsigned (ProVerif finding F4). It answers a version-1 challenge
 * as before when it joins as its device, and never when it joins as a persona, which a version-1
 * exchange cannot carry.
 *
 * So **F4 is not enforced for `ActAs.Device` against an active attacker until version 1 is
 * dropped.** The Hello's protocol version travels unsigned too: an attacker on the path can rewrite
 * a v11 device joiner's Hello to say v10, draw a version-1 challenge, which signs no target, and the
 * joiner answers it. A persona joiner is safe, since it never answers version 1.
 *
 * A v9 or v10 joiner still gets the version-1 challenge it reads, and is admitted as before: the
 * personas epic keeps [MIN_SUPPORTED] at 9 (Decided 30), and its last wire change drops version 1.
 * A host refuses a v11 Hello whose target is too long to echo (more than 65 534 bytes of UTF-8)
 * with [RejectCode.RoomMismatch]. A v11 joiner must answer a version-2 challenge with a version-2
 * proof, or the host refuses it with [RejectCode.BadProof].
 *
 * ## Version 12 — a host proves its persona in the Welcome (personas Task 5.3)
 *
 * Version 12 has the host sign the direct [AdmitMessage.Welcome] to a joiner that declared 12 or
 * later ([AdmitMessage.Welcome.hostWelcome]), with the key that signed its challenge, over the room,
 * both keys, both personas and both nonces (ProVerif finding F3). Before it, the `Welcome` was
 * unsigned and answered a nonce the `Hello` sends in the clear, so anyone who could forge a frame on
 * the joiner's link could tell it it was admitted. A host acting as a persona shows its own persona
 * statements beside it ([AdmitMessage.Welcome.hostPersonaStatements]), under the joiner's 16 KiB
 * budget and 256 KiB ceiling (spec Decided 32), and only once the joiner's proof has verified, so a
 * `Hello` never gets a graph back. The host intro names the host's persona, so every member's roster
 * shows it.
 *
 * A joiner that answered a version-2 challenge refuses a direct `Welcome` the challenge key did not
 * sign, and, from a host acting as a persona, one whose statements do not hold that key valid for the
 * persona now. A refused `Welcome` is dropped, never answered: the joiner keeps waiting, so a forged
 * one cannot end a join. A version-1 exchange keeps the unsigned `Welcome` (Decided 30).
 *
 * The host also refuses a version-2 proof naming another host persona than its own, with
 * [RejectCode.BadProof] (F1).
 *
 * A v11 joiner is challenged with version 2, as before, and admitted on the unsigned `Welcome`, which
 * is all it reads. A v12 joiner never meets a v11 host: that host refuses a Hello declaring 12 with
 * [RejectCode.ProtocolMismatch]. A joiner's Hello is unsigned, so an attacker on the path can rewrite
 * a v12 Hello to say 11 and draw an unsigned `Welcome`; the v12 joiner refuses it after its version-2
 * challenge, so that rewrite costs the join, not the check.
 *
 * A rewrite to 9 or 10 is another matter. It draws a version-1 challenge, which a device joiner
 * answers, and a version-1 exchange keeps the unsigned `Welcome` (Decided 30), which that joiner
 * accepts. So **F3 is not enforced for `ActAs.Device` against an active attacker until version 1 is
 * dropped**, as F4 is not (see Version 11 above). A persona joiner is safe, since it never answers
 * version 1.
 *
 * A signed `Welcome` admits once: the joiner takes it only against the challenge that answered its
 * latest Hello, only when it signs the nonce it answers, and only the first time for that Hello from
 * that sender. A challenge for a Hello that sender's `Welcome` already admitted, such as the host's own
 * replayed, goes unanswered, so it cannot make the exchange new. One recorded from an earlier exchange
 * cannot be replayed under a later Hello. A host that cannot sign a `Welcome`
 * refuses the joiner with [RejectCode.HostFailed] before it seats it.
 *
 * ## Version 13 — a persona hosts, and the signed Welcome covers what rides beside it (personas Task 5.5)
 *
 * Three changes ride this bump.
 *
 * - **The signed `Welcome` covers its outer fields** (spec § Crypto agility A9, #4094). To a joiner
 *   that declared 13 or later, the host signs [AdmitMessage.Welcome.hostWelcome] as version 2: the
 *   seven fields of version 1, then the membership, the return kind, the previous peer id, and the
 *   SHA-256 digest of the pass the `Welcome` carries, or none. The joiner refuses a version-2
 *   challenge's direct `Welcome` that is not signed as version 2, or whose outer fields differ from
 *   the signed ones, so nobody on the path can flip a joiner between resumed and readmitted, nor
 *   strip or swap its pass. A v12 joiner still gets version 1, which is all it reads. Because the
 *   membership and the pass are made only once the seat is decided, a version-2 `Welcome` is signed
 *   then, after seating, rather than before it as version 1 is. A host that cannot sign it refuses
 *   the joiner with a retryable [RejectCode.HostFailed], as for version 1, and first releases the
 *   seat it had just given.
 * - **A new reject code**, [RejectCode.UnsupportedAlgorithm] (spec § A1): a host refusing a persona
 *   joiner whose proof fails and holds a statement with a key or signature in an algorithm this build
 *   cannot read says so. An older peer reads it as [RejectCode.Unknown], terminal.
 * - **A persona hosts.** A host acting as a persona issues passes in the persona's name, signed by
 *   the device hosting now ([us.tractat.kuilt.identity.GrantAuthority.Persona]), and to a member
 *   admitted as a persona it issues a pass naming the persona
 *   ([us.tractat.kuilt.identity.GrantSubject.Persona]), so any valid device of either comes back on
 *   it. A joiner that declared 12 cannot keep a pass naming its persona, nor one in a persona's name,
 *   so a host issues it the pass to its key, as itself, that it always has.
 *
 * As with version 12, a v13 joiner never meets a v12 host, which refuses a Hello declaring 13 with
 * [RejectCode.ProtocolMismatch], and a rewrite of a v13 Hello down to 12 draws a version-1 signed
 * `Welcome`, which the v13 joiner refuses.
 *
 * ## Version 14 — a hub link proves a persona (personas Task 7.2)
 *
 * Nothing a room's joiner sends or reads changes. The wire that changes is a hub link's: a device
 * dialling a hub as a persona proves its key with a `DeviceProof` that names the persona, then sends
 * the persona's statements as the link's first frame, before its Hello, and the hub's
 * principal for the link carries the persona with the key. The bump records that change on this line,
 * as every wire change in the personas epic does. It gates nothing on a hub link: a hub link speaks
 * no admission protocol, and the only version on it is the mesh wire's own. A v13 joiner is still
 * admitted, and a v14 joiner still meets a v13 host only to be refused with
 * [RejectCode.ProtocolMismatch], as each bump before it.
 *
 * ## Version 15 — a hub tells a persona dialer to back off (personas Task 7.2)
 *
 * Again nothing a room's joiner sends or reads changes. A hub proving personas gains a close code,
 * `Busy` (4503), for a persona link it judged nothing of: one whose proof it refused for holding as
 * many spent nonces as it can, which closed `PersonaUnproven` (4403) at version 14, and one whose
 * graph frame came but waited past the hub's deadline for a judgement permit, which closed
 * `GraphTimeout` (4408). A dialer reads it as "back off and dial again", where 4403 said its persona
 * failed. Like version 14 it gates nothing on a hub link. A v14 joiner is still admitted.
 *
 * ## Version 16 — a hub room presents its chosen id (#3954)
 *
 * Again nothing a room's joiner sends or reads changes. A hub link gains control frames, mux frames
 * with an empty channel name. Each end of a hub link sends one HELLO, `00 01` and a capability
 * bitset, `00 01 01` at 16: a `MuxClientLoom`'s mux sends its own before its first room frame and
 * never waits for an answer, and a `MuxServerLoom` answers a HELLO that is a link's first frame once,
 * before any other frame it sends there. Bit 0 says the client reads a room's chosen id, and the hub
 * then tells it the id each room presents as before admitting it, so the client presents the hub
 * under that id rather than under the server's own. A peer older than 16 drops a control frame
 * unread, and the hub sends none to a client that sent no HELLO, so a room hosted as the server's
 * own id works with an older client byte for byte as before.
 *
 * Later hub features grow the same way: a new capability bit, and a new control type if the feature
 * needs bytes, sent only to a peer whose HELLO set the bit. Unknown bits, trailing bytes and unknown
 * types are ignored, never refused, so a v17 peer and a v16 one read each other's HELLO.
 *
 * **A client older than 16 is refused by a room hosted as a chosen id.** It cannot say it reads the
 * room's id, so the hub does not admit it rather than let it credit the room's frames to the wrong id.
 * The refusal is silent, as an authorizer's is, so an older `SeamRoom` joiner of such a room waits
 * out its admit deadline, until a later slice of the personas epic sends it a typed refusal on the
 * room's channel. It is not a link close: the client's other rooms on the same link stay live. That
 * is a hub-link refusal, not an admission one: like versions 14 and 15, 16 gates nothing at
 * admission, and an older joiner of any room it reaches is still admitted.
 *
 * ## Version 17 — version 1 is dropped (personas Task 10.1)
 *
 * The personas epic's last wire change (Decided 30). This build neither writes nor reads version 1 of
 * the `Challenge`, the `AdmissionProof` or the `DeviceProof`, and [MIN_SUPPORTED] moves up to
 * [CURRENT]: every joiner older than 17 is refused [RejectCode.ProtocolMismatch] before it is
 * challenged. A v16 joiner would still answer a version-1 challenge, which signs no target, and take
 * the unsigned `Welcome` after it, so the gate refuses it with every older peer.
 *
 * That closes the two downgrades versions 11 and 12 left open for `ActAs.Device`. A joiner's Hello
 * travels unsigned, so an attacker on the path could rewrite a device joiner's declared version to 9
 * or 10 and draw a version-1 challenge, which the joiner answered (F4), then admit it on an unsigned
 * `Welcome` (F3). Now a rewritten Hello is refused, and a version-1 challenge does not decode at the
 * joiner, so it is never answered. Every host challenges with version 2 and signs version 2 of the
 * `Welcome`, and every joiner reads only those.
 *
 * A hub link drops version 1 too: a device dialling a hub or a WebSocket upgrade as itself signs a
 * version-2 `DeviceProof` with an empty persona, and a server refuses a version-1 one as malformed.
 * Like every bump, 17 meets no older joiner: a v16 host refuses a Hello declaring 17 with
 * [RejectCode.ProtocolMismatch]. A server from version 10 on reads the version-2 device proof a v17
 * device signs as itself; an older one reads only version 1, and refuses it as malformed.
 *
 * ## Version 18 — the host signs every roster entry (#4123)
 *
 * A host tells each member who else is in the room in a `Welcome` naming that other member: a roster
 * copy, fanned out to the members present when it seats someone, and a bootstrap `Welcome` per member
 * in a joiner's admission burst. Until 18 neither was signed. The member took one only from its
 * identified host's peer id, but a peer id authenticates nothing on a fabric that lets a peer say who
 * sent a frame, nor against someone on the path, so a forged one added a roster entry the host never
 * made. Rewriting a direct `Welcome`'s `assignedPeerId` turned it into one, too.
 *
 * Now the host signs each member's entry once, when it seats the member, with the key that signs its
 * challenges ([AdmitMessage.Welcome.rosterEntry], version 1 of a signed roster entry), over
 * the room, its own key, and everything a member writes into the entry: the peer id, the key, the
 * persona, the display name, session id and device id, and the returning mark with its previous peer
 * id. Every `Welcome` naming that member after it carries the same entry. A member refuses a
 * `Welcome` naming another member that is unsigned, signed by another key or for another room, or
 * whose fields are not the ones signed, and its roster is unchanged. The entry's tag is its own, so a
 * direct `Welcome`'s signature cannot stand in for one. A v17 joiner is refused
 * [RejectCode.ProtocolMismatch], as at every bump: it would take a forged entry, and a v17 host,
 * which refuses a Hello declaring 18, sends none a v18 member would take.
 *
 * The entry names no time. An entry signed while a member was seated can be shown again after it has
 * left, and what that replay adds is a member the host really seated in this room, as it really was
 * (#4425), until version 20. The key and room id entries are checked against are the ones the member's first direct
 * `Welcome` proved, for the life of its room: at a re-Hello it answers no challenge naming another
 * (#4427). That is the member's own check, not a change to the wire, so it took no version.
 *
 * ## Version 19 — a delegation comes into the room (#4261)
 *
 * An agent joining as its own persona can show the host a person's delegation beside its proof
 * ([AdmitMessage.Proof.delegation]), with the person's statements behind it, and a person who has
 * delegated carries the list of agents it revoked ([AdmitMessage.Proof.revocations]). The host checks
 * the delegation when it decides the joiner.
 *
 * The pass an agent let in on a delegation is given says so, in the parent field every earlier pass left
 * empty ([us.tractat.kuilt.identity.Grant.basis]): the person, and a hash of the scopes. The host lets it
 * back in unasked only beside a good delegation that matches. No other pass changes, and no pass already
 * issued is ambiguous: no build before 19 let anyone in on a delegation, so an empty field means the
 * member was let in as itself. A v18 host refuses to decode the new form and asks its policy, and a v18
 * joiner shows no delegation, so it is never given one.
 *
 * All of it is optional, so [MIN_SUPPORTED] stays 18: a v18 joiner sends none of it and is admitted as
 * the persona or device it is. As at every bump, a v18 host refuses a Hello declaring 19 with
 * [RejectCode.ProtocolMismatch], so a host upgrades first.
 *
 * ## Version 20 — what a host says is signed, and numbered (#4425, #4426)
 *
 * A host tells its members who left, whose phone went quiet and who came back. Until 20 nothing signed
 * that: anyone who could write the host's peer id on a frame could drop a member from every roster, or show
 * it as away. A roster entry was signed, but an old one could be shown again after its member had left. And
 * anyone could say `Goodbye` in another's name.
 *
 * Now the host numbers each admission in its run, and each thing it says about one, and signs both. One
 * frame, [AdmitMessage.Notice], replaces `Farewell`, `Paused` and `Unpaused`. The direct `Welcome` signs who
 * is in the room, so a member that was away drops whoever left meanwhile; the host's intro and
 * `Welcome.membership`, which did that work, are gone. A [RejectCode.Superseded] refusal carries the signed
 * notice of who has the seat, and a member signs its [AdmitMessage.Goodbye]. The rules are
 * `docs/architecture/host-statements.md`.
 *
 * Every one of those is a frame an older build does not read, or reads as unsigned, so [MIN_SUPPORTED] moves
 * up to [CURRENT]: a v19 joiner is refused [RejectCode.ProtocolMismatch] before it is challenged, and a v19
 * host refuses a v20 joiner the same way. No v20 member reads the entry or the `Welcome` a v19 host signed,
 * though its key and room be the same, so an upgraded host's old statements bring nobody back.
 *
 * ## Version 21 — how bonded paths greet, and number their frames (#4518)
 *
 * Nothing in the handshake above changes. What changes is below it, in `CompositeSeam`, which joins several
 * paths into one: its frames have new tags, a path is used only once the two ends have greeted on it, and
 * each peer's frames are numbered for that peer alone. The rules are `docs/architecture/composite-order.md`.
 *
 * Over bonded paths, a v20 and a v21 build cannot read each other's frames. Neither lists the other, no
 * Hello gets through, and the join times out. [MIN_SUPPORTED] moves up all the same, so that a v20 joiner that
 * comes over a single plain path is refused with [RejectCode.ProtocolMismatch], and a room's devices
 * upgrade together.
 *
 * ## Version 22 — how two nearby devices choose between two links (#4372)
 *
 * Nothing in the handshake above changes here either. What changes is the first frame on a link of `:kuilt-nw`, the
 * Apple Network.framework fabric: it also says how many peers the device has dropped. A phone that wakes holding a
 * dead link then moves to the new one at once. The rules are `docs/architecture/nw-rejoin.md`.
 *
 * Over that fabric, a v21 and a v22 build close each other's links at that first frame, so neither lists the other
 * and the join times out. [MIN_SUPPORTED] moves up all the same, so that a v21 joiner that comes over another fabric is
 * refused with [RejectCode.ProtocolMismatch], and a room's devices upgrade together.
 *
 * ## Version 23 — how a mesh opens its links (#4572)
 *
 * Nothing in the handshake above changes. What changes is the first two frames on a link of a mesh: over TCP or
 * WebSocket, and between a hub and its clients. The rules are `docs/architecture/link-layer.md`.
 *
 * On such a link a v22 and a v23 build refuse each other at the first frame, so neither lists the other. Every other
 * link works as before, which is why [MIN_SUPPORTED] stays: a v22 joiner that comes over TCP between two peers, say, is let in.
 * As at every bump, a v22 host refuses a Hello declaring 23 with [RejectCode.ProtocolMismatch], so a host upgrades first.
 *
 * ## Version 24 — how a WebRTC link opens (#4572)
 *
 * Nothing in the handshake above changes. What changes is every frame on a data channel of `:kuilt-webrtc`: the two
 * ends greet, and then send frames in pieces that the far end counts. The rules are `docs/architecture/link-layer.md`.
 *
 * On such a link an older build is refused by name at its first frame, and neither end can talk to the other. Every
 * other link works as before, which is why [MIN_SUPPORTED] stays.
 *
 * ## Version 25 — a joiner says which versions it speaks (#4572)
 *
 * Until 25 a Hello named one version, and a host refused any number above its own, so each step shut new builds out of
 * older hosts' rooms. Now the Hello also carries [AdmitMessage.Hello.oldestVersion], and the host lets a joiner in when
 * its range meets [SUPPORTED]. The Hello is unsigned, so version 3 of the `Challenge` signs the range the host heard and
 * the host's own, and a joiner answers only a challenge that repeats what it said. What a later change may be, so that an
 * older member can miss it, is in `docs/architecture/session.md`.
 *
 * No older build reads that `Challenge`, so [MIN_SUPPORTED] moves up to 25: a v24 joiner, which names one
 * version, is refused with [RejectCode.ProtocolMismatch], and a v24 host refuses a v25 joiner the same way.
 *
 * ## Version 26 — how a TCP link between two peers opens (#4572)
 *
 * Nothing in the handshake above changes, and no link breaks. A `:kuilt-tcp` Hello now offers to pace the link, and where
 * both ends offer it they go on as a WebRTC link does. An older build does not offer it and gets the link it knows. The
 * bytes are in `docs/tcp-wire.md`. So [MIN_SUPPORTED] stays, and a v25 and a v26 build let each other in.
 *
 * ## Version 27 — how a WebSocket link between two peers opens (#4565)
 *
 * Nothing in the handshake above changes. `KtorClientLoom` and `KtorServerLoom` now open their link with the same Hello as
 * `:kuilt-tcp`, where they used to say nothing. A v26 build cannot open that link, at either end, and is refused there
 * before its Hello is read. Over every other link a v25, a v26 and a v27 build let each other in, so [MIN_SUPPORTED] stays.
 *
 * ## Version 28 — shared data that can be read across versions (#4572)
 *
 * Nothing in the handshake above changes. What changes is every message of `Quilter`, which keeps shared data equal
 * between members: the data in it is now a byte string, and a field that a member does not know is skipped. From here on this line
 * counts those messages too. What a later change to them may be is in `docs/architecture/session.md`.
 *
 * An older build reads none of the new messages, and this one reads none of the old, so two such members would share a room
 * and never share data. So [MIN_SUPPORTED] moves up to 28, and a v27 joiner is refused with [RejectCode.ProtocolMismatch].
 *
 * ## Version 29 — a list keeps the place of what it threw away (#4750)
 *
 * Nothing in the handshake above changes. What changes is the record in which a `Fugue` or an `Rga` names the elements that it
 * compacted: each keeps its whole place, in a packed form. The arrays of a `JsonCrdt` are such lists. The rules are
 * `docs/architecture/list-compaction.md`.
 *
 * An older build cannot read a list that this one compacted, and this one refuses a `Fugue` that an older one compacted. Where one
 * member reads the list and another does not, they stop sharing it. So [MIN_SUPPORTED] moves up to 29, and a v28 joiner is
 * refused with [RejectCode.ProtocolMismatch].
 *
 * ## Version 30 — a relayed message is a byte string (#2747)
 *
 * Nothing in the handshake above changes. What changes are the two envelopes in which the servers of a `:kuilt-cluster` hand on what is
 * for somebody else, a Raft message or a unicast: the message in it is a byte string, where it used to be a list of numbers.
 *
 * An older client joins a server's room, but neither reads what the other relays, so it would never get the log. So [MIN_SUPPORTED]
 * moves up to 30, and a v29 joiner is refused with [RejectCode.ProtocolMismatch]. Between two servers there is no room and nothing
 * checks this number, so the servers of a cluster upgrade together.
 *
 * ## Version 31 — a `ByteArray` in shared data is a byte string (#2747)
 *
 * Nothing in the handshake above changes. What changes is the default format of a `Quilter`: a `ByteArray` in the state is a byte
 * string, where it used to be a list of numbers. Of kuilt's own types a `HyperLogLog` holds one, and an app's value may. The default
 * format of `:kuilt-game`'s `TurnSequencer` changes in the same way, for a `ByteArray` in an action.
 *
 * An older member joins the room, and the two refuse each other's sketches for as long as both are there. An action that one of them
 * cannot read ends its game. So [MIN_SUPPORTED] moves up
 * to 31, and a v30 joiner is refused with [RejectCode.ProtocolMismatch].
 *
 * ## Version 32 — a room's heartbeats get through a gossip overlay (#4853)
 *
 * Nothing in the handshake above changes. What changes is a frame that goes to one member over a `GossipSeam` and starts like one of the
 * overlay's own, as a room's ping and pong do: it now has four bytes in front, and the far overlay takes them off.
 *
 * An older build hands such a frame to the app, bytes and all, and never answers the ping. And this one hears none of the older one's
 * pings. So in a quiet room this one would lose the older after 75 s. The older one counts any frame as a sign of life, so it would
 * lose this one only a minute or so after that. So [MIN_SUPPORTED] moves up to 32, and a v31 joiner is refused with
 * [RejectCode.ProtocolMismatch].
 *
 * ## Version 33 — how a mesh chooses between two links to one peer (#4572)
 *
 * Nothing in the handshake above changes. What changes is the second frame on a link of a mesh: each end says whether it has a link
 * to the other that it trusts, where it used to say how often it had let a peer go. So a peer whose link died is back at its next
 * dial. The rules are `docs/architecture/link-layer.md`.
 *
 * On such a link a v32 and a v33 build refuse each other at that frame, so neither lists the other. This comes before the first
 * release that has to be readable by later ones, so [MIN_SUPPORTED] moves up as well: a v32 joiner that comes over another link is refused with
 * [RejectCode.ProtocolMismatch], and a room's devices upgrade together.
 *
 * ## Version 34 — a Raft voter names the leader that it follows (#4899)
 *
 * Nothing in the handshake above changes. What changes is a Raft voter's answer to a pre-vote. It has one field more, the leader that
 * the voter follows, so that a member that was away learns of a leader that its own voter set does not name.
 *
 * A v33 build does not read the field and does not send it. So where only v33 voters could tell, such a member stays outside, as it did
 * before. Nothing else differs between the two, so [MIN_SUPPORTED] stays at 33.
 *
 * ## Version 35 — how a link of the Apple mesh opens (#4572)
 *
 * Nothing in the handshake above changes. What changes is every frame on a link of `:kuilt-nw` and `:kuilt-nw-sockets`: such a link now opens and
 * goes on as every other link of a mesh does, and not in a way of its own. The rules are `docs/architecture/link-layer.md`.
 *
 * On such a link a v34 and a v35 build refuse each other at the first frame, so neither lists the other. Every other link works as before,
 * which is why [MIN_SUPPORTED] stays.
 *
 * ## Version 36 — how a link over Nearby opens (#4572)
 *
 * The same for `:kuilt-nearby`: a link opens and goes on as every other link of a mesh does. Before, a phone sent its id with nothing else, and
 * cut a large frame in a way of its own. In front of each payload there is also its number, four bytes, because Nearby can lose one and go on.
 *
 * So a v35 and a v36 build cannot talk over Nearby. They do not find each other there either, since this one advertises and looks for a service
 * name of its own. That matters to the older one: if it were dialled, it would list a peer with a garbled name, and its session would end as
 * this one hung up. Every other link works as before, and [MIN_SUPPORTED] stays.
 *
 * ## Version 37 — a Raft message says what its reader has to know (#4572)
 *
 * Nothing in the handshake above changes. What changes is every message of Raft. An entry, a snapshot and a forwarded proposal can now
 * say that their reader has to know something newer, and a node that does not gives its app nothing from there on. An older
 * build would skip that and hand its app what it cannot read, so every message has a new tag as well.
 *
 * An older member joins the room, but neither reads any Raft message of the other, so the two would never share a game. So [MIN_SUPPORTED]
 * moves up to 37, and a v36 joiner is refused with [RejectCode.ProtocolMismatch]. Between two servers of a `:kuilt-cluster`
 * nothing checks this number, so they upgrade together.
 *
 * ## Version 38 — a Raft leader says that it is too old for its log (#4572)
 *
 * Nothing in the handshake changes. A leader that is too old for its own log says so in what it sends the others, and whether any of them can take over. An older member
 * skips that, and shows its app a leader that takes no proposals. No release speaks 37, so nobody needs to put up with that: [MIN_SUPPORTED]
 * moves up to 38, and a v37 joiner is refused with [RejectCode.ProtocolMismatch].
 *
 * Every later change to what a joiner must send to be admitted, or must read to be admitted on the
 * terms its host meant, bumps this line again.
 *
 * ## The limit of this gate, stated plainly
 *
 * The gate lives **host-side**, in `SeamRoom.handleAdmitFrame`. A **pre-#1569 host** has no gate at
 * all: it will admit a v2 joiner and then black-hole every relayed frame. Nothing on this side can
 * defend that case — it is documented, not fixed.
 */
public object ProtocolVersion {
    /** The newest version this build speaks. It goes up with each wire change. */
    public const val CURRENT: Int = 38

    /** The oldest version this build speaks. Raising it turns older builds away. */
    public const val MIN_SUPPORTED: Int = 38

    /**
     * The versions this build speaks, from [MIN_SUPPORTED] to [CURRENT]. A joiner states it in its Hello,
     * and a host lets a joiner in when the joiner's range meets it.
     */
    public val SUPPORTED: VersionRange = VersionRange(MIN_SUPPORTED, CURRENT)
}
