# Synchronization contract

The app-private Room store is canonical locally. Proton is the remote peer;
Android ContactsProvider is an editable interoperability projection.
Every foreground/background/system entry point MUST use one account-scoped engine.

## Ordered work

After remote reconciliation and before draining mutations, the shared executor
MUST process durable remote-deletion recovery choices. Merely discovering a
deleted source MUST NOT recreate it. A fresh structured presence check, native
ingestion and source/revision guards MUST precede the chosen local transition.
Pending cleanup MUST NOT be bypassed by an earlier generic Android projection.
If the source reappears or new native work is observed, the choice MUST stop for
review without PUT/DELETE of the old remote identity. An explicit recreation
uses the existing upload path and MUST NOT blindly repeat an ambiguous CREATE.

Keeping a draft MUST save its full supported content before any old-copy removal;
discard MUST target only the confirmed local revision. Provider failure leaves
cleanup pending, rather than claiming convergence. Other aggregated account
sources MUST remain untouched. The final UI state MUST distinguish a locally
queued creation from acknowledged Proton delivery.

Contact-level proof metadata MUST be committed at a complete verified remote
adoption, exact-revision write acknowledgement, confirmed absence, or verified
Android completion. It MUST NOT be inferred from last account success, public
inventory equality, a remote version token, CLEAN alone or mere visual presence.
The per-contact read model observes those local records without contacting any
peer. New revisions, outstanding intent and provider/source changes limit the
scope of previous proof; its date is a local observation marker, never an input
to conflict winner selection. Email-group confirmation remains independent.

### Ordinary pass

An ordinary pass checks prerequisites and session generation, ingests owned
Android changes, reads bounded contact/email/group events and the required
targeted data, reconciles remote changes and durable local intent,
drains eligible uploads, then converges Android projection and records outcomes.
Complete inventories remain required for bootstrap, repair and the documented
recovery/safety cases below.
Account/provider context MUST be revalidated after ingestion and reconciliation.
See [State contracts](SYNC_STATES.md) and [Architecture](ARCHITECTURE.md).

Local and Android-originated mutations MUST be committed to canonical state and
outbox before network writes. Lost acknowledgements, retries and process restarts
MUST NOT create duplicate intent or discard pending edits.
Both ordinary and repair passes MUST durably recover interrupted in-flight
intent before remote hydration can match an unbound creation. Recovering only
when draining uploads is too late: the remote create may already be present.
A resumed repair MUST perform a fresh incremental remote check and revisit
guarded projection obligations even after those phases were checkpointed.
Completed phases MUST NOT trigger another forced hydration of unchanged cards
or move checkpoints backward; new deferred cards MUST keep the repair open.

Group assignment reconciliation MUST wait for pending contact writes in the same
account, including blocked conflicts. Contact writes can restore email identities
and labels; desired memberships alone cannot identify removed-edge dependencies.
This conservative ordering retains group intent without consuming retry attempts.

## Targeted recovery

A user MAY request **Recheck this Proton card** for a durable rejected-card
obligation, or **Retry this Android copy** for a known native/copy obligation.
Preview MUST read local state only. Queueing MUST revalidate the actual owned
obligation, source generation, canonical revision and provider epoch, and MUST
persist the request before scheduling the existing account runner. An arbitrary
UI identifier MUST NOT authorize a read, adoption or provider write.

A targeted-only pass MUST NOT enumerate the remote directory, consume the event
cursor, drain unrelated uploads or project the whole Android directory. The
Proton action MUST use one bounded verified complete-card read and the normal
canonical reconciliation policy. A generic 404 MUST NOT become a deletion.
Existing native changes MUST be captured durably before reconciling an already
projected contact; required common ingestion is separate prerequisite work.
The Android action MUST ingest the exact owned source, then plan from the newly
committed canonical revision and use the normal writer/receipt guards. It MUST
NOT call Proton. A bounded Android group catalog MAY be needed as a shared
prerequisite; it MUST NOT cause whole-directory contact projection.

Missing ownership, epoch, identity, permission or group context MUST defer or
block the request with a closed reason, never start an implicit full repair or
provider reset. Repeated confirmation, internal replanning and process restart
MUST preserve retry eligibility and ambiguity receipts. A resolved request MUST
qualify only its scoped operation, retain independent problems and MUST NOT
advance the last successful whole-account synchronization timestamp. Ordinary
work already scheduled alongside the request remains ordinary work and MUST
not be suppressed or described as the cost of an isolated targeted pass.

A canonical deletion MUST NOT by itself resolve an Android recovery request.
Its owned copy's deletion MUST retain the current owner/epoch/source and
convergence proofs; an obsolete request without those proofs MUST remain
unresolved or stale. The latest targeted failure category and available closed
hydration detail MUST survive restart independently of the original import
failure. They MUST NOT replace unrelated account health or reset retry delays.

## Ordinary triggers and cost

A rejected individual full card MUST NOT block verified independent cards.
Before acknowledging its event cursor, the engine MUST persist either the
verified canonical card or an account-scoped hydration obligation. Ordinary
retries MUST include outstanding obligations even when public metadata is
unchanged. Failed verification MUST NOT produce a canonical card, deletion or
upload permission. An interrupted obligation absent from the next inventory
MUST still receive targeted absence verification. Session, ownership and local
durability failures remain pass-wide boundaries.

An unavailable group catalog MUST NOT be treated as an empty catalog. Retain its
existing groups and defer dependent group writes while independent contact work
continues. A resumed repair MUST refresh catalog availability before draining
group intent. Authentication failures MUST stop subsequent remote writes.
When a catalog becomes available, missing known per-email memberships MUST
trigger targeted verified hydration. Unknown labels, ambiguous group identities
and pending local intent MUST NOT authorize reconstruction from stale metadata.
After a new authenticated/capability generation, previously denied writes MAY
become eligible for fresh verification at their exact retained revision. This
MUST NOT acknowledge them or reopen validation, cryptographic or conflict failures.
Completion MUST account for durable blocked and pending work even when no new
command was eligible during the pass.

When Android changes the preferred email, contact intent, membership context and
the observed baseline MUST commit atomically. Preserve assignments of surviving
email occurrences; only the proven native membership delta applies to the new
preferred occurrence. A changed preference alone MUST NOT transfer all groups
from the previous preferred email.

Durable mutations and connectivity return schedule best-effort foreground work
and an Android background fallback. Respect master/account automatic-sync switches,
debounce, rate spacing and engine backoff. The periodic request is approximately
hourly; stale app-open refresh uses a 15-minute interval. Android may delay work;
a forced scheduler dispatch is not proof of natural execution timing.

An authenticated foreground return MUST retry a missing Android account even
when its durable binding was committed before a failed platform creation. Reuse
the bound name and revalidate ownership; a changed display address MUST NOT
silently rebind the account. This projection recovery MUST NOT restart a full
Proton import or recreate an already present bound account.

On foreground return, an empty Room outbox MUST NOT establish absence of native
intent. For the eligible current account, probe at most one owned RawContacts
DIRTY flag, including dirty tombstones, and schedule ANDROID_UPLOAD through the
same engine and platform fallback when present. This hint MUST NOT read contact
payloads/identities, clear DIRTY, bypass automatic-sync eligibility or acknowledge
an edit. A failed probe MUST preserve intent for a later lifecycle/system retry.
An unchanged probe alone MUST NOT request a new sync. Background-only timing is
subject to Android scheduling and requires separate physical evidence.

After a complete baseline, ordinary synchronization MUST use the authenticated
contacts-only Proton v6 event stream and targeted reads for Contacts,
ContactEmails and contact-group Labels. An empty delta MUST NOT enumerate the
contact/email directory, fetch the group catalog or hydrate unchanged cards.
Notifications contain opaque IDs and actions, not complete contact data.
Resolve email ownership by current/previous opaque occurrence identities or a
targeted read, never by address text. Preserve repeated identical occurrences
and tolerate replacement of their IDs during an ordinary card edit.

Initial import, an older checkpoint strategy, full repair, server Refresh,
unresolvable resource identity, invalid cursor and a safety scan after seven
days require complete acquisition. An incoherent scan clock also requires it.
Capture an event position before acquisition when establishing a new interval;
hydrate its complete baseline. A periodic safety scan retains the existing event
interval and reads the lightweight inventories, hydrating only affected contacts
and eligible obligations. It MUST NOT reopen unchanged ignored cards merely
because time elapsed. Keep acquisition and hydration bounded.
An unknown deleted email occurrence MAY have existed only between passes. It
requires a complete lightweight inventory, not unconditional hydration of every
card. Preserve active contact/email notifications and fingerprints when selecting
cards. An unresolved active email event still requires conservative verification.
Explicit contact tombstones MUST survive this fallback even when a locally
acknowledged creation is not in the previous checkpoint. Confirm absence before
deletion; outside a refresh baseline, an inventory contradicting a tombstone MUST
retain the old cursor.
A complete inventory MUST also check for locally bound contacts absent after
an interrupted first import. Confirm their absence by remote ID before advancing
the cursor. An empty event interval with no outstanding work MUST advance only
the checkpoint header. A targeted delta MUST write only affected entries.

Persist the remote ID returned by a successful contact creation before fetching
its card for content verification. If verification is interrupted or rate limited,
retry against that ID and retain the pending content until it is verified.
A successful batch delete MUST be followed by proof of absence for the requested ID.
Unexpected malformed or unclassified event responses MAY trigger one latest-position
read when the safety scan is due. A successful read requires complete acquisition
and the normal verified-card/durable-obligation checkpoint guards before committing
its cursor. Authentication, permission, rate-limit,
network, timeout, service and local-budget failures MUST NOT trigger that fallback.
This recovery does not establish the server's actual expired-cursor response.
An unknown newly discovered group requires a contact baseline acquisition to
cover members that may have been assigned during its creation.

Persist the account-scoped cursor and strategy with the contact checkpoint only
after all planned contact reconciliations or explicit hydration obligations and
the group reconciliation for that interval are durable. If the group catalog is
unavailable, advancing the contact cursor MUST atomically retain a durable full
group-rescan obligation in the checkpoint strategy. This state MUST require a
complete group catalog and lightweight contact inventory before delta mode can
resume; it MUST NOT discard group intent or claim the label work completed.
Retain card obligations and ignore/backoff dispositions independently. Drain all
event pages before advancing the cursor.
A failed read, cancellation or failed checkpoint transaction MUST retain the old
position for replay. A group deletion can arrive without individual contact or
email events; reconcile its known members using targeted verified contact reads.
Replayed group tombstones MUST be idempotent and retain newer local intent.
Successful delta reconciliation makes the cached group catalog usable; it MUST
NOT grant LIST or mutation permission. Capability evidence remains scoped to the
actual server operation and session generation, independently of cached data.
Targeted group responses MUST cover every requested ID; an omitted label MUST
trigger complete catalog verification, not an invented empty result.
Event positions MUST NOT be treated as contact revisions or logged.
A page or inventory failure cannot establish remote deletion,
including when a response appears empty. Public pagination is not a server
snapshot: confirm each absent ID with a targeted structured Proton absence before
committing canonical deletion; a generic HTTP 404 is insufficient.

Read-only hydration uses at most ten concurrent requests and durable canonical
commits of at most 25 contacts. Independent Android projections use at most
16 slots; account-wide changes and group operations remain exclusive. These caps
MUST NOT be raised without measured physical memory/provider evidence.
Writes to Proton remain serialized.

## Conflicts and deletion

Before each existing-contact update or delete of a present remote contact, the
serialized engine MUST read one verified full card and compare its contact-content
fingerprint with the durable
intent baseline. A divergence MUST preserve the local draft and the verified
Proton version in account-scoped Room storage and block the upload. Full repair
MUST NOT advance a conflicting upload baseline or choose a winner silently.
Clear email-group `CATEGORIES` are excluded from that fingerprint and reconciled
through the separate group-membership path; a group-only change does not by
itself establish a contact-content conflict.

The Sync panel compares Contako and Proton and queues a whole-contact choice.
The choice is bound to the conflict generation, local revision and remote version.
It cannot be changed while engaged. The engine reads Proton again before applying
it; a new local revision or remote contact-content change invalidates the choice.
Offline/cancellation
retains snapshots and intent. A local winner keeps its snapshots until confirmed
acknowledgement; a Proton winner adopts values, preservation data and projection
intent atomically with removal of only the selected local mutation.

Proton adoption MUST NOT silently drop independent group assignments to an email
absent from the selected version. Such assignments require resolution first.
A confirmed remote deletion invalidates an earlier update choice and retains the
local draft for deletion recovery; the old remote snapshot cannot authorize a
write. A pending delete converges only on confirmed absence. A delete queued after
an earlier remote deletion was reconciled MUST obtain fresh targeted absence
proof even when that ID no longer appears in the inventory checkpoint. A failed
full-card read or a retained conflict snapshot MUST NOT substitute for that proof.
Explicit local deletion MUST replace the previous edit/choice transactionally
with a new durable delete intent. It MUST NOT inherit that edit's conflict state
or acknowledge the deletion before fresh remote proof. Already blocked deletes
MAY resume after confirmed absence and revalidation of their exact local revision.

The API has no effective atomic version precondition. A remote change between
the final GET and PUT remains possible. For partial groups, a removal made after
the PUT while a positive restoration witness is pending can also be reapplied;
failure, process interruption or assignment refusal can prolong that interval.
See [Known limitations](KNOWN_LIMITATIONS.md). Public-directory fingerprints alone
cannot expose private-only Web changes; ordinary reconciliation uses the contacts
event feed to identify cards requiring a fresh read.
Full repair refreshes all cards; it MUST NOT be presented as proof of ordinary
private-change detection. Server-clock calibration remains diagnostic write
evidence, not a substitute for a remote version or proof of a winning edit.

Non-discard sign-out MUST include unconsumed dirty Android contacts/groups and
tombstones, not only Room outbox rows. Unavailable observation blocks cleanup.
The final clean provider assertion and deletion share a non-yielding batch; Room
intent is rechecked with local writes excluded. No session clearance precedes a
failed clean guard. Partial cleanup is checkpointed, and a retry MUST NOT imply
consent to discard newly created native intent. Explicit discard and Android
Settings account removal retain scoped local cleanup without remote deletion.
App sign-out attempts bounded best-effort session revocation before mandatory
local session cleanup; an unavailable network MUST NOT strand the local session.
The explicit sign-out operation MUST survive removal of its initiating screen.
Its own session-clear notification MUST NOT cancel the remaining cleanup or
hide a cleanup failure. Owner release remains conditional on committed local
deletion, with partial-cleanup checkpoints retained for retry. This recovery
MUST also survive process restart when no Android account was provisioned and
the Proton session was already cleared. Recovery MUST retain the original owner
fence, block new synchronization/login admission and expose an explicit retry.
A finalization checkpoint after owner release MUST NOT authorize another data
or session deletion.
Refusal before destructive cleanup, with no remaining checkpoint, MUST NOT force
exclusive cleanup recovery. UI mutations MUST share account lifecycle admission:
cleanup invalidates queued draft saves and waits for admitted writes before purge.
Drafts and cached contact views MUST NOT survive into a different owner's session.

Named deletion confirmation precedes a durable delete. A sync failure MUST retain
recoverable intent; cancellation is not success. Provider deletion/acknowledgement
must not resurrect a contact or replace an unrelated row. Contact and group
identities are stable identifiers, not display names.

## Android and rich data

Project only Contako-owned rows. Primary email determines Android group membership.
Android changes affect that email, not every email in a contact. A contact without
email cannot acquire a fabricated address to support a group.

Canonical revision, provider epoch, ownership, bindings and write receipts guard
against stale feedback and cross-account writes. Repeated or singleton-limited
Android fields MUST preserve hidden canonical occurrences and unknown vCard data.
See [Field mapping](CONTACTS.md).

Unified Android contact/membership ingestion MUST validate the planned canonical
group revision/deletion vector before mutating either aggregate. A contact write
may queue assignment reconciliation and advance group revisions itself. Within
the same Room transaction, membership validation MUST use that committed vector;
it MUST NOT mistake those own writes for concurrent changes. A stale initial
vector or later membership failure MUST still roll back the entire observation,
preserving Android DIRTY intent for retry and preventing premature acknowledgement.

For a display-only name, projection comparison MAY accept provider-generated
name parts only when their reconstruction matches the unchanged display value
and canonical name parts were empty. The actual provider snapshot MUST remain
the ingestion baseline; normalization MUST NOT mask native changes or replace
unconsumed DIRTY observations. This compatibility rule is deliberately narrower
than accepting arbitrary provider differences.

A reinserted Android structured-name row MAY regain its existing durable identity
only when the complete decoded projection matches the current pending write or
the integrity-checked last completed CLEAN baseline. Matching DATA_SYNC claims
alone MUST NOT authorize relocation. Account/source/epoch/revision, absence of the
old locator, vacancy of the new locator, exact primary/phonetic bindings and a
rechecked non-DIRTY observation MUST hold. All linked bindings MUST move atomically;
no canonical value or mutation intent is rewritten. Other non-photo rows, including
dates and linked organization/title/role bindings, MAY relocate only against the
matching pending whole-projection receipt, with the same guards and atomicity.
CLEAN-baseline recovery remains name-only. Historical PHOTO relocation MUST use
its separate committed stream journal; batch recovery MUST NOT bypass that
boundary. New synchronous photo writes retain a distinct durable representation
receipt under the ownership, version and readback guards in Contacts.
Baseline recovery MUST NOT skip normal planning or photo byte verification:
a decoded projection fingerprint alone is not proof of the current image bytes.

An existing organization or structured-name row MAY change its registered
companions only against a verified whole projection and its integrity-checked
previous binding baseline. The primary identity and physical row MUST remain
owned, and the replacement companions MUST match the current canonical projection.
Account, source, epoch, revision and a rechecked non-DIRTY provider observation
MUST hold; companion changes commit atomically. A fresh pending write with its
exact returned provider version MAY use the existing display-only name equivalence.
Without that receipt, only an unchanged, previously confirmed name decomposition
MAY accompany this recovery. A legacy detached copy that exactly matches the
current canonical projection MAY arm a guarded pending preparation and replan;
this MUST NOT confirm a baseline, skip normal planning or accept claims alone.

If a remote echo replaced companion IDs before an interrupted copy completed,
a surviving complete authorized projection commitment MAY prove only the older
provider state. Its entire decoded snapshot, including IDs, MUST match that
commitment under the same ownership, baseline, locator, source and epoch guards.
Already registered pending non-photo rows MAY attach under that same atomic proof.
Recording this older observed baseline MUST keep the copy detached, preserve the
current canonical version and intentions, and replan; it MUST NOT confirm their
delivery. Missing or mismatching proof remains a guarded failure.

A verified completed group deletion receipt is not an active group binding.
Contact ingestion and projection MUST both exclude it only after account,
identity, provider epoch, converged tombstone, absent locator and canonical
deletion checks pass, with no pending mutation/conflict. Missing active bindings
MUST still require recovery. Retained completed receipts MUST NOT block unrelated
native contact edits.

## Recovery and capabilities

Expected offline state is pending work, not an alarming failure. Retryable errors
use bounded backoff; authentication, permission, malformed-data and incomparable
conflict states provide specific user actions. Full repair is explicit and
cancellable at safe boundaries; it keeps cached browsing available. Starting
repair off Wi-Fi requires the existing per-pass confirmation.

Group capability is unknown/available/unavailable based on maintained signals or
classified API outcomes, independently for creation, update, deletion and email
assignment. Disable only the affected operations with an explanation; unknown
or transient failure MUST NOT imply a plan restriction. Unsupported groups MUST NOT stop contacts. A repaired
session or permission grant should make recoverable work eligible again.

Notification publication is generic and contains no contact/account payload.
The Sync screen offers Android notification permission/settings. Denial MUST NOT
block synchronization or consume a notification claim. Record delivery only after
successful publication, use a stable notification ID, and cancel obsolete alerts
under the same status transaction. Authentication alerts are immediately eligible;
other sustained blocks become eligible after 24 hours and are rechecked on sync
or foreground return. Android scheduling does not guarantee an exact deadline.

Performance targets remain 5 seconds for an ordinary no-change pass, 15 seconds
for a ten-contact delta and 90 seconds for a 300-contact initial import.
A completed import without a valid start timestamp is not a timing pass.
Current implementation limits are in [Known limitations](KNOWN_LIMITATIONS.md);
acceptance is defined by [the functional plan](FUNCTIONAL_TEST_PLAN.md).
