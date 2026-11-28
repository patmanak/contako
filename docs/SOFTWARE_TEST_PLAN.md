# Software integration test plan

## Event checkpoint and group delta persistence

Migrate an existing populated checkpoint without inventing event readiness.
Cursor, strategy, full-scan time and occurrence/group baselines MUST survive
restart and share one account-scoped CAS transaction. Inject failures after
generation update, entry removal and insertion; no partial replacement may survive.

Apply partial group upserts/deletions in real Room transactions. Untouched groups,
their local drafts and foreign accounts MUST remain unchanged. Replayed tombstones
MUST NOT increment an already deleted clean group's revision, acknowledge a newer
intent or leave a partially committed delta. Verify real Proton/physical behavior
separately through FT-09E and FT-09R.

## Superseded writes and creation reconciliation

Use real Room transactions and reopen the database after an ambiguous CREATE,
then edit or delete the contact. The exact newer intent, tombstone, UID and last
attempt MUST survive. A late CREATE acknowledgement MUST bind the same aggregate
and leave its newer UPDATE/DELETE pending. A late UPDATE acknowledgement MUST
advance only the acknowledged remote baseline, without replacing newer local
fields or manufacturing a conflict. Foreign identities and incompatible provider
bindings MUST reject atomically.

For unbound creation verification, cover zero, one and multiple matching UIDs,
an empty attested inventory, unreadable/unverified cards, inventory changes,
cancellation, foreign owners and local changes during inspection. Only a complete
stable absence proof may permit retry. Count uploads through the production
orchestrator: delivered creations MUST NOT be posted twice; an absent creation
uploads the latest revision once. Legacy blocked intents may reopen verification
once per recovery generation without losing their attempt history.

Queue more than 100 older dependent group assignments before a contact write.
The contact MUST remain eligible; the assignments MUST resume afterwards without
changing their retry history while waiting. Repeat with delayed/blocked contacts,
another account and independent group operations.

Security-harness host tests MUST reject missing device selection, incorrect APK
identities and pre-existing candidate packages before destructive actions. Failed
installation MUST NOT authorize clearing/uninstalling that package. Native bundle
packaging MUST reject undersized ELF LOAD alignment and incompatible RELRO; check
the generated bundle across all ABIs and retain API/module/license equality.

## Contextual field compatibility

Compare compatibility descriptions against the actual pure Android mapper for
every family, linked name/phonetic/organization IDs, primary/secondary notes and
photos, and preferred versus secondary emails. Family help MUST NOT imply delivery
of a particular occurrence. Test URL/relationship/address labels independently
from value generation and preserve imported provenance/unknown data unchanged.
For imported URL/relation/address occurrences, compare unchanged, custom-label
edit and revert before Save against the original. Draft help MUST explain a
new local-only label immediately without writing its durable provenance marker;
standard address labels and already-local/new occurrences are separate controls.

Cached ASSIGN_EMAILS evidence MUST stay unknown after a successful LIST, become
available or refused only from that operation, and reset on context invalidation.
Opening help MUST NOT probe a gateway. Permission denial changes the copying
condition, never theoretical support or allowed local validation. Test live
capability changes, Back/rotation, picker state and exact draft preservation with
zero Save/scheduling calls, then owner cleanup with no stale help reappearance.
Exercise eight resource catalogs, long text and 200% scaling. OEM visibility and
peer delivery require independent physical evidence; help is not that evidence.

## Conflict comparison and consequence previews

Comparison MUST remain read-only and reuse one owned snapshot pair from a local
transaction. Exercise note-only changes, Unicode, components, labels, preference,
order, unknown properties and photo/logo separation. Repeated addresses with
distinct unique service identities MUST retain their own group edges; positional
keys, shared service identities and unresolved catalogs MUST NOT fabricate matches.
No source card or private identity may become a displayed property or diagnostic.

Compare each consequence preview with the actual engine preservation result using
Room, including local dates/phonetics/labels, opaque envelopes, pending groups and
collisions that make adoption unsafe. Local deletion is a deletion consequence.
Opening, toggling matching fields, previewing and closing MUST leave all intents,
snapshots and peers untouched. Only the final confirmation may record a choice.
Invalidate old previews after local/remote/context changes. Keep double taps,
blocked admission and owner cleanup safe. A disappeared conflict row MUST NOT be
presented as confirmed application. Test long text, scrolling and 200% font scale;
TalkBack and real peer convergence require separately attributed evidence.

## Directory filters and observation dates

Use isolated Room for atomic contact/value/date snapshots. Migration MUST retain
all existing contacts, values and outbox rows without inventing observation dates.
Compare local/native creation and field edits, first import, changed adoption
and unchanged wire-format/identity rebinding. Dates MUST commit or roll back with
canonical/outbox changes, never from acknowledgement, retry, projection or groups
alone. Preserve duplicates, real label/preference changes, foreign-owner and
unchanged-field witnesses. Verify FK/account cleanup and tombstone exclusion.
Dates MUST NOT enter conflict selection.

Compose cases MUST cover Apply/Cancel, chips, independent reset actions, day-count
editing/validation, repeated upward sheet drags, numeric keyboard use and actual
200% text. Include alias-only draft cancellation, application and independent chip
removal. View-model cases MUST keep an out-of-filter detail open,
secondary-email group search and complete Sync issues; distinguish local read
failures and clear private filter state on owner invalidation. These local cases
do not establish real Proton or OEM-editor convergence.

## Directory responsiveness and measurement integrity

Use the [performance protocol](QA.md#performance-measurements) with isolated rich
300/20 and 5,000/200 profiles. Compare identical minified variants and retain
failed/incomplete samples. Verify exact search identities, useful interactive
rendering and durable contact/outbox commit separately from editor closure.
Unchanged values, media, preservation envelopes, duplicate occurrences, per-email
groups and foreign-owner witnesses MUST survive Save. Reopened ViewModels MUST
release their collectors rather than accumulate subscriptions between samples.

Compare repository locale ordering against its previous comparator semantics,
including accents, non-Latin names, duplicate names, successive locales and
concurrent contact/group observers. A sort operation MUST NOT share a mutable
Collator across observers. No list optimization may substitute incomplete
canonical values into the editor or weaken revision/owner guards.
Compare the scoped transactional directory read against the relation-based
oracle beyond SQLite bind-batch boundaries, including empty-value contacts,
repeated occurrences and foreign owners sharing a contact ID. Value-only and
observation-date writes MUST invalidate one coherent snapshot without requiring
a revision bump. Reopen storage and verify fresh contents and preserved payloads.
Rows whose account, contact and owner identities disagree MUST NOT enter the
directory; verify the malformed rows and legitimate payloads remain stored.
Company-name search MUST preserve case/accent equivalence and all organization
occurrences without adding a separate company criterion.
Prepared search inputs MUST belong to their immutable directory snapshot, retain
Unicode matching and occurrence boundaries, and exclude private nonsearchable
fields. The same contact ID after a field edit MUST use refreshed search inputs.
An empty query MUST NOT prepare search inputs. The first nonblank query prepares
one index for its immutable snapshot; later queries MUST reuse it. Compare the
prepared result with ordinary matching. Replace contacts with the same IDs and
invalidate the owner: an older index MUST NOT restore old fields or visibility.
Preparing or consulting the index MUST NOT create pending work or require a
remote/provider read. Attribute the first-query cost separately from warm search.

With controlled remote gateways and real Room, assert no-change passes fetch no
full cards or provider writes; verify exact changed and unchanged fields for ten
remote changes and import. These timings do not qualify a native ten-contact
journey or real Proton. Test report classification independently: incomplete
series have no comparable P95, and failed warmups/samples remain failures even
when the nominal time ceiling is met.

## Durable remote-deletion recovery

`DeletedContactRecoveryCompositionDeviceTest` MUST exercise the production
cleanup, observation stage, Room recovery transactions and recreation guard
together with controlled peers. Interrupt after provider DELETE but before Room
completion, reopen storage and require the same prepared obligation/destination
without a second DELETE. Keep native DIRTY/version changes, epoch changes, opaque
rows, pending photo publication and unexpected group edges unresolved. A returning
old remote identity MUST suspend creation before the preparation delegate runs.
Foreign sources MUST remain intact. This composition does not qualify a system
provider, actual process death, positive OEM photo receipts or the whole upload
drain; those boundaries need their own evidence.

Use Room transactions and reopened storage for candidate discovery, verified
absence, each explicit choice, draft editing and cleanup. Check double taps,
revision/generation mismatch, failure rollback, exact group mappings, account
cleanup and conservative migrations. Retained snapshots MUST contain complete
canonical preservation and inline media. Draft saves MUST leave canonical,
outbox and provider state unchanged. Test provider version/DIRTY/source/epoch
guards and opaque rows; lost deletion acknowledgement requires a matching
prepared intent. Test ordinary and full-repair ordering before upload, plus
ambiguous CREATE reconciliation and the first-send source-presence guard.

## Contact confirmation details

Exercise the metadata-only one-contact read model against isolated Room with
foreign-owner canaries. Verify legacy unknown state, revision/context changes,
independent Proton conflict and Android proof, current issues, retained deletion
intent, timestamps only from proof boundaries and cleanup. Check every migration
to the current schema without inventing evidence for old contacts. Repeated
observation MUST leave contact, outbox, receipts and proof rows unchanged.

Use the production acknowledgement/readback transactions with controlled peers:
successful complete read/write/deletion records the exact revision/context;
rejection, cancellation and stale callbacks do not create current confirmation.
Include proof-insert failure rollback and a missing/excluded photo receipt.
Compose tests MUST distinguish version/time/peer sections, preserve read-only
behavior on restoration, and keep refresh explicit. Controlled provider seams
and Compose rendering do not qualify real Proton or an OEM photo transformation.

## Durable targeted recovery

Exercise request persistence/reopening, source generations, transaction rollback,
owner cleanup, stale revisions/epochs, duplicate confirmation and retry deadlines
against the real Room store. Validate the additive migration and isolation when
only request metadata remains. Test one target among 300 witnesses with a real
canonical reconciliation transaction, independently asserting changed/unchanged
fields, occurrence identities and surviving per-email group edges.

The targeted Android integration MUST call the original item executor seam and
require current contact/membership receipts before resolution. A synthetic
`Applied` without those receipts, a concurrent revision or a failed issue clear
MUST remain unresolved. Native ingestion MUST commit canonical intent/outbox
before projection; target-only page readers MUST not touch other contact rows.
`TargetedRecoveryCompositionDeviceTest` MUST compose the durable request,
executor and guarded projector/reconciliation through refusal, reopened storage
and lost return after commit. Compare complete contact and membership receipts,
encoded baseline integrity, target fields and independent obligations. Missing
or stale membership proof MUST prevent settlement even with a CLEAN contact row.
Unavailable offline photos MUST use the same omission policy in projection and
receipt validation, without fetching a remote image.
`TargetedRecoverySchedulingCompositionDeviceTest` MUST connect the durable
eligibility flow to the production waiter, account runner and executor. With a
controlled clock and reopened Room, require no request before Retry-After and
one eligible retry at/after the deadline, preserving attempts and untouched data.
These controlled seams and database cases do not qualify physical OEM photo
processing or Proton delivery.

## Issue navigation

`SyncIssueNavigationDeviceTest` checks that an unknown problem opens local
diagnostics without requesting synchronization, generating/exporting a report
or acknowledging the issue. Returning MUST still show the same current cause.

## Import availability

Exercise `InitialImportProgressDeviceTest` on an isolated local database:
committed partial batches before any inventory checkpoint, reopening without
double counting, confirmed empty inventory, deferred cards independent of
Android copies, transaction rollback and owner cleanup without touching a
foreign partition. Compare the pending-copy query with the existing ledger
predicate, including missing, clean-with-pending and unclean ledgers.
`InitialImportOverviewDeviceTest` verifies dismissal, saved-state restoration
and navigation to saved contacts without another synchronization request.
Neither test creates an Android account or qualifies Proton/OEM behavior.

This level checks several production components together: codec and preservation,
Room transactions/outbox, runner and ports, Android provider adapters, crypto and
UI. External faults MAY be controlled. These tests do not count as real Web
acceptance. Some need a physical Android runtime even without a Proton account.

## Execution

`HeterogeneousImportRecoveryDeviceTest` MUST combine real Room, inventory planning,
hydration obligations and import commits across a batch boundary. Place an
individually rejected card immediately before/on/after that boundary; healthy
cards after it MUST remain available with complete fields. Reopen storage, retry
only the outstanding card, correct it and require two no-change passes with zero
full-card reads. Interruption before the global checkpoint MAY replay already
committed cards: record that cost separately and retain identities/values without
claiming it is no-change work. Controlled remote outcomes do not qualify HTTP,
cryptographic verification or real rate-limit timing.

`HeterogeneousWireImportRecoveryDeviceTest` extends that composition through the
production public gateway and vCard decoder, with plaintext supplied at the
crypto seam. It MUST combine a parser-rejected card with an unavailable group
catalog, then restore the catalog and retry the rejected card alone. A structured
HTTP 429 at the controlled transport boundary after a durable batch MUST retain
that batch, withhold the global checkpoint and expose Retry-After. Reopening and
replaying MUST preserve identities and exact values without duplicates. Catalog
outages MUST preserve known groups and per-email references, including repeated
addresses with distinct groups; restoration and two unchanged passes MUST avoid
unnecessary full-card reads. These cases do not qualify real HTTP, encryption or
provider behavior.

JVM integration classes use `-PcontakoTestBuildType=debug :testDebugUnitTest`
with explicit `--tests` selectors.
Compile Android tests from app/ before a selected physical run:
```powershell
.\gradlew.bat --no-daemon --max-workers=2 -PcontakoTestBuildType=debug -PcontakoCandidatePackageSuffix=qatest -PcontakoTargetAbi=arm64-v8a :assembleDebug :assembleDebugAndroidTest
```
Add `--offline` only when the verified dependency cache is complete. The example
selects ARM64 for a physical target; select the matching ABI for another runtime.
Inspect the selected test's setup/cleanup before installation. Use a separate
package. Crypto tests using in-memory keys, packaged-schema checks and local
WebView boundary tests do not require Android account creation. Provider/account
tests require separate authorization for their invented accounts; leave these
cases NOT RUN when account creation is excluded. Do not use the connected personal
installation. Select one class/method with the instrumentation runner, never the
whole suite blindly. Controlled software checks MAY use an emulator when local
operator restrictions permit; physical OEM/provider acceptance still requires a
physical device. Debug instrumentation does not qualify R8;
repeat affected user paths on the minified build under the functional plan.

Room's migration test helper needs the serializer ABI declared by its migration
bundle. The selected instrumentation host includes that compatible runtime because
AGP aligns shared test dependencies to the host APK. This test-host dependency
does not change the release or preview dependency graph; migration tests MUST NOT
be reported as executed when schema loading fails before the migration itself.

## Coverage

| Case | Setup, stimulus and oracle | Executable anchors |
| --- | --- | --- |
| SW-01 | Commit create/edit/delete and outbox together; fail before/after commit and lose acknowledgement. Restart cannot discard or duplicate intent. | RoomOutboxStoreDeviceTest, RoomBackedMutationGatewaysDeviceTest, DurableMutationOrchestratorTest |
| SW-02 | Inventory/event pages fail/duplicate/reset or exceed budgets. A private-only event hydrates its contact despite an unchanged public index. Cursor advancement requires durable reconciliation; failed reads/transactions replay after restart. Public-directory omissions require an individual confirmed absence before deletion; errors and generic HTTP 404 responses MUST NOT prove absence. Unchanged entries avoid full hydration. | ProtonContactEventReaderTest, ContactInventoryPlannerCasTest, IncrementalRemoteContactStageTest, ProtonInventorySafetyTest, RoomContactInventoryCheckpointStoreTest |
| SW-03 | Native adoption and existing edit with per-email groups. Own contact save advances group revisions; real concurrent changes roll back the whole observation. | RoomAndroidCreatedContactCommitterDeviceTest, RoomObservedGroupMembershipTransactionDeviceTest |
| SW-04 | Decode dataset, edit note/email, encode and reread. Assert intended values, source boundaries, unknown multiplicity and groups independently. | RegressionDatasetTest, ProtonPendingPreservationTest, ProtonVCardMappingContractTest |
| SW-05 | Real maintained crypto: signed and unsigned encrypted cards, wrong key and fallback, forged signature, truncated/corrupted input, compressed plaintext at and beyond the contact budget. Read complete authenticated EOF; reject excess without truncated canonical content or clearing durable work. A native rebuild MUST verify all ABI runtime/module identities, retained Java API equality, source-lock and artifact checksums, source notices and minified physical vectors. Reject a stale source descriptor or altered AAR; never fall back to the old upstream runtime. Recheck SRP public handshake/password vectors and affected Web interoperability after runtime changes. | ProtonContactCardCryptoDeviceTest, GateCLocalIntegrationProbeTest, ContactCryptoSecurityTest; native/golib build and verifySourceBuiltCrypto |
| SW-06 | Provider owns only scoped rows. Inject arbitrary unmapped MIME text/BLOBs/claims, a standard photo, another source and aggregation. Supported creation/edit/projection MUST continue without decoding or rewriting opaque payloads. An opaque row with an exact existing ATTACHED managed binding MUST fail identity verification without dropping canonical values. Stale metadata still rejects writes; malformed recognized fields remain strict. | AndroidContactsProviderBoundaryDeviceTest, AndroidProviderRowCodecDeviceTest, ProductionAndroidContactObservationCoordinatorDeviceTest, RoomAndroidProviderIdentityResolverDeviceTest |
| SW-07 | Interrupt batch/photo journal before first baseline; resume with or without a genuine native edit. Check full/thumbnail bytes, relocated name/birthday/organization rows and atomic bindings. | RoomAndroidPhotoProviderWriteCoordinatorDeviceTest, RoomAndroidProviderIdentityResolverDeviceTest, AndroidInterruptedPhotoProjectionTest |
| SW-08 | Sign-out race, dirty contact/group/tombstone, unavailable provider, pending Room write and explicit discard. Failure preserves session/intent; cleanup is scoped. | AndroidAccountRemovalCoordinatorDeviceTest, AuthenticationScreenDeviceTest |
| SW-09 | Foreground/background/system triggers share one runner. Framework wait interruption is contained; repair refreshes context and resumes/cancels durably. | ProductionSharedSyncRuntimeDeviceTest, ContakoContactsSyncAdapterDeviceTest, ContakoSyncPassExecutorTest |
| SW-10 | Schema upgrade, provider reset, protected-state loss/session revocation. No destructive Room fallback or cross-account late callbacks. | ContakoMigrationDeviceTest, AndroidProviderResetRepairCoordinatorDeviceTest, GateCProtectedStorageLifecycleDeviceTest |
| SW-11 | UI Save/invalid-field feedback, date picker, image replacement, navigation and expandable report export with controlled state. Persist exact Android failure identities across restart, stale CLEAN status, authentication priority and deletion. Preserve blocked group/contact names outside the active/search-filtered directory; clear only the resolved origin. Migration MUST preserve existing intent. | LocalFoundationJourneyTest, ContactDateFieldDeviceTest, ContactImageStateDeviceTest, DiagnosticSettingsDeviceTest, RoomAndroidContactIssueStoreDeviceTest, RoomSyncStatusStoreDeviceTest, ContakoMigrationDeviceTest |
| SW-12 | Host/origin/TLS and bounded response handling, parser/crypto limits, release backup/logging/resource rules. | SecurityBoundaryDeviceTest, OriginBoundVerificationBridgeDeviceTest, ProtonRawResponseBoundaryTest, check-release.ps1 |
| SW-13 | A private remote change before upload retains both full snapshots and blocks the outbox. Restart retains the choice; newer local/remote state invalidates it. Selecting Proton adopts atomically without upload; selecting local requires a fresh remote check. Pending group assignments and remote deletion MUST NOT be discarded by either choice. | RoomContactConflictDeviceTest, RoomRemoteCanonicalReconciliationStoreDeviceTest, ContactConflictSnapshotCodecTest |
| SW-14 | Real Android notification service with a synthetic Room scope, without creating an Android account. Denied publication retains the delivery claim; allowed publication contains generic text and an immutable intent, survives database reopen without reposting, and recovery cancels the actual notification. | AndroidSyncActionNotifierDeviceTest |
| SW-15 | Reminder settings with a fake host: add, duplicate and invalid drafts, remove, empty state and access explanations; birthdays page states. Reminder notification delivery, lock-screen version, reboot re-arming and the settings permission flows need a device run (FT-28). | BirthdayReminderSettingsTest, UpcomingBirthdaysScreenTest |

SW-14 requires an isolated application ID ending in `.auditqa`. Run its denied
and granted methods separately, configuring `POST_NOTIFICATIONS` before each
instrumentation process starts, and restore the original permission afterwards.
Revoking a permission while instrumentation is running can terminate that process.
The synthetic clock qualifies the service boundary, not natural 24-hour delivery;
real notification taps and authenticated navigation remain FT-17 variants.

## Recovery and negative variants

Exercise exhausted transient writes with one explicit retry credit at the exact
revision. Repeated taps, stale requests, cooldown, restart and another failure
MUST preserve idempotency and the reconciliation flag. A blocked item MUST NOT
prevent independent eligible work in later bounded drains. Assignments MUST
retain an omitted invalid email membership while delivering other verified
members; no full ACK or false conflict is permitted. Controlled daily-clock probes
after fast-budget exhaustion MUST honor server delays and share durable cooldown
with manual requests; permanent failures and incomplete creation verification
remain excluded. Dependency waits MUST retain the previous real diagnostic cause.
Assignments MUST wait only on proven current/removed group edges; legacy incomplete dependencies
require verified membership before this narrower scheduling is used.

Inject HTTP 429 before event, inventory, card and deletion reads, and during
mutation preparation/upload. Restart and manually synchronize before the server
deadline: no remote request or untouched mutation attempt may be consumed.
An unknown unreadable remote card MUST NOT prove an ambiguous creation absent.
Reconcile identical delivered creations through the real signed-card codec,
including duplicate UIDs and a crash between processing two queued creations.

Invalid local email edits MUST retain the exact local occurrence while other
fields upload. Compare the last accepted remote email and all of its group
edges, a newly invalid occurrence, duplicate addresses with distinct identities,
acknowledgement, remote reimport and database reopen. Missing/ambiguous identity
proof MUST block replacement rather than guess by position. Correcting or
removing the invalid occurrence MUST clear its partial state.
Remote deletion of only the accepted email MUST retain the invalid local input
without resurrecting that email or its old groups. Remote deletion of the whole
contact MUST retain an accessible draft and require an explicit recovery choice.
An acknowledgement for an older in-flight revision MAY transfer proven occurrence
identities, never acknowledge the newer content. Remote group changes MUST remain
authoritative when no local group intent opposes them. A PARTIAL assignment MUST
retain authority only over its deferred links: after valid-member delivery,
remove one delivered member and add another remotely, reopen Room, correct the
invalid local member and verify that only this deferred link is added. A later
explicit group edit/removal MUST supersede the deferred scope. Cover legacy
PARTIAL state, revision changes, email identity remapping, group deletion and
interrupted preparation without resurrecting removed memberships.
Use a controlled peer that actually applies clear categories in a contact PUT.
Edit a delivered member before its card refresh, both with and without an
existing canonical category. Fresh negative membership MUST remove only the
stale deferred-group category from the outgoing occurrence; unrelated and
unknown categories MUST survive. Verify exact restoration after lost ACK and
email identity replacement, cancellation by explicit Proton choice or newer
group intent, and preservation of permanent refusals across repeated drains.
Separately inject a blocked assignment after the contact PUT is acknowledged,
remove that member remotely, reopen Room and resume. Compare exact memberships
through the wait and recovery. This characterizes the documented restoration
race; the nominal restoration tests MUST NOT count as proof of concurrent-removal
protection, and a reasserted removal remains a known limitation.
Change an imported category to a known partially delivered group's name. An
unchanged source header alone MUST NOT authorize removing that explicit edit;
verify retained values and blocked upload across retry and database reopen.
Initialize the same execution store before injecting a refusal; a new store's
first capability observation is a different recovery scenario.
For legacy unverifiable partial scope, cover the actual Room issue mapping,
concise Compose review action, account-safe navigation and explicit-save-only
replacement, including stale/deleted/foreign negative controls.
Migration 28-to-29 MUST retain dependency edges and event cursors with no invented
deferred-only proof; nullable scope and false edge flags are conservative defaults.
Generated fallback
names MUST follow their source after echo without inventing structured names or
turning an explicit display name into a generated one.

Post-write Android equivalence MUST use a bound write receipt and unchanged
provider version. Cover whitespace/order, same-digit phone formatting, phone
preference, token-preserving structured names/organizations and explicit equivalent
types. Changed accents/case, missing tokens/rows, email preference, dates and
concurrent edits MUST remain detectable. Store the actual provider observation;
a subsequent no-change ingest MUST NOT upload its normalization.

Diagnostics MUST retain errors and transitions despite a long successful import.
Verify transient failures, closed HTTP/service codes, current persisted causes,
unknown exceptions and schema compatibility. Export MUST exclude contact values,
private identities, paths, raw errors and credentials. Ignored signature failures
MUST leave unverified content outside canonical storage, upload and projection;
source changes MUST reopen the exact obligation.
Include a retained PARTIAL group and its invalid email as distinct banded current
causes, even when the group has no error code. Account filtering and cleanup MUST
remove only their owned evidence.
An incomplete shared creation scan MUST leave another intent's explicit
Create-anyway confirmation intact across reopen; concurrent edits, late
confirmations and UID collisions MUST retain their own revision/identity guards.

Room upgrade coverage MUST include the additive hydration-obligation schema.
Seed an obligation, reopen the database, verify the retry and remove the account;
neither upgrade nor failed sign-out may discard unresolved intent.
SW-02 MUST also exercise persistence failure before cursor acknowledgement,
healthy-card commits and targeted recovery/confirmed absence. An unfinished import
MUST NOT advance full repair past canonical reconciliation. Stage/orchestration
anchors are `IncrementalRemoteHydrationIsolationTest` and
`ContakoSyncPassExecutorTest`; `RoomRemoteHydrationObligationDeviceTest` covers
database reopen, rollback and scoped purge of the obligation itself.

Remote reconciliation MUST distinguish two Proton IDs with the same vCard UID.
Test both arrival orders, unrelated edits and a targeted deletion. UID matching
may attach only a unique unbound creation with durable ambiguity at its exact
revision. A generic DELETE 404 MUST retain intent until a targeted absence check
confirms convergence.
For a lost creation acknowledgement, obtain `IN_FLIGHT` through the real outbox
claim without manually setting the reconciliation flag. Reconstruct the pass
with that creation already present remotely. Both ordinary and repair ordering
MUST retain one canonical aggregate with its original local identity and a
recoverable intent; failure to recover durable state MUST precede hydration.
Include a repair whose projection phase was already checkpointed before the
create. Fail its first resumed inventory, restart again with the intent already
recovered, and verify convergence without relying on a nonzero recovery count.

For Android preferred-email transitions, cover first-email addition, last-email
removal, preferred removal and primary selection, with and without groups. The
new preferred email may already have different groups. Verify the canonical
contact, every email membership, outbox, native observation baseline, retry after
lost acknowledgement, database reopen and a second ordinary edit. After proven
scope/epoch/ownership, an interrupted baseline/photo failure affects only that
contact; later contacts and pages MUST still progress without acknowledging the
unverified row.
Preference-switch fixtures MUST change the canonical preference selected by the
production mapper, not only a secondary boolean flag. Exercise the native
observation through `applyControlledDelta` before committing the transition.

For local phonetic complements, ingest native given/middle/family changes, adopt
a remote note-only edit and repeat through an explicit Proton conflict choice.
Verify the exact local components and identities after Room reopen, Android
projection and a no-change observation, including a family-only phonetic name.
Anchor: `RoomPhoneticContactComplementsDeviceTest`.
Repeat adoption with local custom dates and URL/relation/address labels that
Proton cannot represent. Preserve only proven local labels on unchanged,
unambiguous occurrences. Remote value deletion or an explicit remote label MUST
remain authoritative; do not guess between identical repeated values. Anchor:
`RoomRemoteCanonicalReconciliationStoreDeviceTest`.

For authentication, cancel an initial TOTP attempt and reject an unsupported
method before signing in as another user on an empty partition. Contrast this
with cancellation of same-owner reauthentication with retained data. Reconstruct
orphan provisional reservations after interruption without releasing an
established owner. For sign-out, suspend after Core session deletion while the
session observer and composition run; `CONFIRM` and `DISCARD` MUST finish cleanup
or expose a retryable failure without losing checkpoints.
Reconstruct both provisioned and unprovisioned cleanup after session deletion,
including interruption after owner release. Only checkpoint finalization may
continue after ownership is gone; a new owner, session or local data MUST prevent
deletion. Pending cleanup MUST close runner admission before any startup request.
Contrast a refused pre-destructive cleanup with a retained partial-cleanup
checkpoint. Only the latter MUST enter exclusive recovery; the former MUST permit
dismissal, synchronization and a new sign-out attempt. `SignOutCompositionDeviceTest`
covers the corresponding screen transition.
Open contact and group drafts before cleanup and suspend a save at admission.
After logout and login as a different owner, no previous draft, cached contact,
dialog or delayed write may reappear. Recreate the activity during this journey.

`RoomSyncStatusStoreDeviceTest` MUST combine an old group/validation block with
a new authentication or interactive-unlock requirement. The publisher MUST expose
the reconnect action and immediate notification across restart while preserving
all mutations, import obligations and counters. After reconnecting, the original
unresolved problem MUST remain actionable.

`RoomMutationRecoveryGenerationDeviceTest` MUST reopen eligible session/capability
blocks once per recovery generation at the exact retained revision. Preserve
idempotency, attempt history and reconciliation intent; stale revisions,
validation, crypto and conflict failures MUST remain blocked. Invalidation during
the transaction MUST roll it back without consuming the new generation's retry.
Completion MUST still include blocked/ineligible mutations when no new write is
attempted, including their authentication category. A following successful pass
MUST NOT inherit the previous pass's failure counts or cause.

For provisioning recovery, refuse platform creation after the binding commits,
then accept it on an authenticated foreground return with unchanged permissions.
The bound name MUST be reused, projection scheduled and full import left intact.
Interleave a suspended provisioning attempt with sign-out in both orders. Account
selection and cleanup MUST observe the completed provisioning state, or reject
the queued provisioning attempt after cleanup wins. Neither a second cleanup
marker nor a late runner reactivation may be left behind.

For SW-01/03/07/09 stop before and after each relevant durable boundary, repeat the
operation and verify canonical/outbox/provider state. Different names, DIRTY
native intent, stale account/epoch/revision, occupied destination, a still-present
old row and forged primary/phonetic claims MUST NOT be accepted as benign
relocation. Photo recovery requires its own journal and actual byte proof.

SW-07 also covers atomic membership initialization and exact legacy seed recovery
with AndroidMembershipInitializationSeedTest and
RoomAndroidMembershipBaselineInitializerDeviceTest. Inject a baseline insertion
failure: neither half of a new pair may persist. Preserve completed or unmatched
states, reject stale account/contact context and verify the final projection
receipt separately from the initial marker. Photo aggregate preference comparison
MUST retain the actual raw snapshot fingerprint when completing a write.

SW-03/13 also cover repeated identical email occurrences with equal or different
group assignments. Fresh identity repair MUST reopen a proved assignment intent
even while an unrelated contact upload is pending; preparation still waits for
its dependencies. Removing one of two occurrences MUST NOT transfer its pending
assignments to the survivor without identity proof. Verify unchanged-inventory
retry after the other upload completes with RepeatedEmailRecoveryTest and
RoomRemoteCanonicalReconciliationStoreDeviceTest.

After an unavailable group catalog returns, verify that retained per-email
metadata selects only contacts with missing known memberships for hydration.
Check restored edges, untouched pending group intent and unknown references,
then a no-change pass without repeated hydration. An extra canonical edge alone
MUST NOT trigger repair from stale metadata. Anchor:
RoomRemoteCanonicalReconciliationStoreDeviceTest.

Cryptographic layout, provider RCS, aggregation, lost responses and process death
are scenario state: importing a .vcf alone cannot establish them. The dataset
catalog links those profiles to controlled setup and the live cases.
