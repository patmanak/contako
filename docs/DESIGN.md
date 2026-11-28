# User-interface contracts

Routine screens MUST use concise labels and prioritize the user's data and
actions. Explanations of implementation or interoperability SHOULD be available
on demand, rather than repeated beside every field. Inline text SHOULD identify
a current error or a decision the user needs to make.

## Contact-directory filters

Contacts MUST offer a sheet with a separate draft, explicit Apply and Cancel.
Removable chips, count and list MUST reflect one result. Clearing criteria MUST
preserve search text. A filtered-empty state MUST offer distinct reset actions;
loading/failed local reads MUST NOT look like zero matches. Options and actions
MUST work at 200% text size. The sheet MUST fit its content without a forced
viewport-height fraction, keep actions reachable with the keyboard visible and
remain stable after repeated upward drags. Only constrained options scroll.
Accessible descriptions MUST name removable criteria without announcing every
search keystroke. The sheet MUST use short labels without explanatory paragraphs.
Company names remain part of ordinary search, without a duplicate company filter.
Recent changes MUST offer a positive configurable day count, defaulting to seven;
invalid or empty input MUST NOT apply an older valid draft silently.

Filters MUST affect only the directory, including its tablet pane. Detail and
group-member resolution MUST use complete owned data. Preserve compatible scroll
position on return; applying different criteria MAY reset to the beginning.
State MUST stay in the owner-scoped ViewModel rather than persisted preferences
or diagnostics. Fresh sessions/owner cleanup MUST clear criteria and drafts,
including the chosen recent-change duration.

## Deleted-contact recovery

Sync MUST expose retained local work when an original Proton contact was deleted.
Inspection MUST remain local and read-only. The named confirmation for keeping a
draft, creating a new contact or discarding local edits MUST explain the scope;
no choice is preselected. Draft editing MUST use the existing field validations
while saving only independent local content, with an explicit local-only label.

The view MUST distinguish unverified absence, review, queued choice, unresolved
cleanup, saved draft and locally prepared recreation. It MUST NOT call a queued
CREATE a confirmed Proton contact. New native edits, reappearing source identities,
unsafe Android-only data and unresolved groups MUST have explanations without
technical identifiers or raw errors. Drafts MUST remain discoverable from Sync
and normal sign-out MUST direct the user to their review rather than promise
that another synchronization will upload a local-only draft.

## Contact synchronization details

A saved contact MUST offer an on-demand synchronization panel in its overflow
menu. Current contact/Android issues MUST also permit inspection of their local
target, including retained deletion summaries. Unimported remote targets with no
canonical contact retain their separate import-recovery actions.

The scrollable panel MUST distinguish the committed local version, last known
Proton evidence and last known Android evidence. Proof source, covered version
and known time MUST remain distinct from editing dates and global success. Text
MUST explain unknown or historical evidence and representation limits without
using color alone. Refresh and review of issues MUST be explicit actions; merely
opening, dismissing or restoring the panel MUST NOT start synchronization or
read a peer. Account cleanup MUST cancel observations and erase panel identity.

## Shared synchronization presentation

Synchronization issues MUST share one closed cause-to-action presentation
policy. Scope and known impact MUST remain visible, independent issues MUST NOT
be hidden by the account banner, and a generic failure MUST NOT acquire a guessed
field or authentication cause. A saved-operation claim requires explicit durable
intent. Reading a card or returning from settings MUST NOT acknowledge it.
Historical diagnostics MUST remain distinct from current errors; diagnostics
generation/export/erasure remain explicit actions.
Known local validation families MUST retain their specific explanation in Sync
and Actions. A generic remote refusal MUST NOT inherit a guessed local field.
The latest scoped recovery failure MUST be distinguishable from the original
import problem and supply its own admissible action.

The first-import overview MUST be dismissible and keep committed contacts
accessible. Its persistent Sync summary MUST show a fixed first-synchronization
title, one status (in progress, completed, completed with errors) and three counts:
Proton contacts, contacts available in Contako and acknowledged system copies.
Unknown counts MUST display as pending, distinct from a confirmed zero. Errors
MAY add short scoped counts and a link to details, without explanatory paragraphs.
Completed MUST require remote acquisition and acknowledged current system copies;
the copy count MUST NOT be inferred by subtracting backlog from local contacts.
Only live activity may animate progress; unknown totals MUST remain unknown.
Dismissal/navigation restoration MUST NOT cancel or restart durable work.
Android availability MUST distinguish permission, unestablished context,
unavailability and an unknown or verified prerequisite state. Permission alone
MUST NOT imply an available provider. Observations from an invalidated runner
MUST NOT qualify a subsequent owner/session, and consultation MUST NOT start
a new prerequisite check or synchronization.

The application uses Material 3, Contako's own palette and existing original
octopus assets. Current packaged assets are the baseline; abandoned image studies
are not production masters. Proton branding retains the independent-project notice
and MUST remain replaceable. No asset ownership is reassigned by repository cleanup.

## Navigation and directory

Contacts, Groups and Sync are the primary destinations. The menu provides current
account context, Settings, Birthdays, About, Usage and Sign out. Do not restore a
redundant contacts-requiring-action menu: actionable problems belong in Sync.
The account address MUST share the menu items' text alignment and wrap inside a
bounded menu width, including at large font sizes. Information MUST provide a
direct link to the project's GitHub page using the system URL handler.
Information MUST separate project identity, attribution, privacy and licensing
(About) from concise features, synchronization behavior and limitations (Usage).
About and Usage MUST have separate menu entries that open their page directly,
without intermediate tabs. Back MUST return to the underlying directory context.
Birthdays opens a read-only page from the menu. It lists contacts by their next
birthday with a short relative label (today, tomorrow, in a number of days), the
weekday and date, and the age only when the date has a stored year. Loading and
failed reads reuse the directory status and never look like an empty list. A row
uses the 64 dp minimum; touching it opens the contact.
Settings gains a Birthday reminders entry that opens a rules page. Two status
rows state whether notifications and exact timing are allowed and offer the
matching Android setting: an allowed fact is a short label with a check, a
missing one a warning with an action. Rules are listed as days before and a
24-hour time with a remove action. Add reminder opens a dialog with a number
field and a 24-hour clock; invalid or duplicate drafts cannot be saved and
say why. A reminder that could not be shown is explained on this page.
The About privacy section MUST link to the publicly readable
[Privacy Policy](PRIVACY_POLICY.md) using the system URL handler. This policy and
the Play Store privacy URL MUST describe the same data practices.
License details link to the maintained repository documentation; internal audit
status and duplicated field-help cards do not belong on this screen.

Keep the locale-aware alphabet fast-scroller. Do not reintroduce
the separate “go to section” control. Search and results must not overlap.
Contact rows show a readable avatar/logo, preferred secondary value and useful
pending state. Group rows use the stored Proton color and member count.

Back uses a back-arrow icon with an accessible label. Creation and destructive
actions must remain distinct. Search state and selection survive normal navigation.
Under D-138, returning from detail MUST restore the directory's visible row and
pixel offset when its contents are unchanged, including after an alphabet jump.
Contacts and Groups retain independent positions when switching tabs. Opening a
directory MUST NOT replay a previous tab reselection; a new tap on the active tab
still explicitly returns its list to the top.
Directory state and unsaved editors belong to one account lifetime. Rotation
preserves that state; logout cleanup resets it. A new process starts with fresh
navigation rather than restoring a previous account's view.

Under D-136, directory search starts collapsed. The top-bar magnifier before the
account menu MUST reveal and focus the search field, opening the keyboard. Its
cross MUST clear the query, collapse the field and dismiss the keyboard, including
when the query is empty. The keyboard Search action dismisses the keyboard while
retaining results. Returning from a contact or switching tabs MUST preserve each
directory's search context without forcing the keyboard open again.

Contact rows use a 64 dp minimum and reduced text padding while preserving the
56 dp avatar and 26 dp logo. Rows MUST grow for wrapped names, additional values
and large text. Bottom navigation uses 64 dp plus system insets at ordinary font
size and retains 80 dp at font scale 1.3 or greater. Labels and touch targets MUST
remain readable and usable; the alphabet rail stays available.

## Contact and group editing

Contact detail retains the display name as its heading and shows each provided
first/family name with its own label beneath it, even if the heading is different.
These values wrap and MUST NOT be inferred by splitting the display name. Under
D-137, Save fills an empty display name from first/family names; a user-supplied
display name remains unchanged.

Present identity/media, email/groups, communication, organization/relationships,
addresses, dates, notes and advanced information progressively. Users can edit
group assignments for each email, including multiple groups on a secondary email.
Changing one occurrence MUST preserve other values and their assignments.
Creation starts with identity, email and phone controls. Other populated fields
remain available on edit; empty optional families are added through a grouped
field picker. The avatar opens photo selection. Email-group assignment remains
reachable directly from the email section. Field labels, preference and ordering
controls expand on demand; deletion remains directly available. These display
choices MUST NOT change draft contents, validation or preservation semantics.

Contact lists, detail and editors MUST prioritize contact values and useful actions.
Compatibility notices and per-occurrence help buttons MUST NOT interrupt ordinary
fields. One Information entry at the bottom of detail/editor opens a separate
scrollable page, grouped by Proton/Android support for the actual occurrences.
Shared fields SHOULD start collapsed; special cases and local labels remain
inspectable there. Generic field-picker help MAY use an icon without a caption.
Explanations MUST be opt-in, preserve drafts and navigation, and distinguish format
support from actual delivery. Unknown or ambiguous support MUST remain unknown.

The Information page MUST show actual unsupported property names and values as
selectable read-only content. Whole source cards in the preservation envelope
MUST NOT be counted or rendered as additional properties. The detail screen MUST
NOT describe an otherwise idle contact as Android-compatible: pending edits,
conflicts and actionable reasons are the useful status information there.

Save shows progress, rejects repeated submission, preserves the draft on failure
and reveals invalid fields even inside collapsed sections. Unchanged dismissal
needs no warning; a real unsaved edit requires confirmation. Delete uses a named
confirmation and a busy/error state with a safe retry.

Detail actions use short labels such as Message. Primary badges align with their
value text; actions must remain usable on narrow screens and at 200% font size.
When the measured labels fit three columns, Call, Message and Email MUST occupy
one row. Pixel rounding MUST NOT push the final action onto another row; larger
text may deliberately reduce the column count to preserve legibility.
Groups use Proton's available palette and accessible foreground contrast.

## Synchronization status

Sync MUST distinguish pending local mutations from an incomplete pass with an
empty outbox. The latter displays an incomplete-synchronization message and a
retry action; it MUST NOT claim successful convergence from a zero count alone.
Specific permission, projection and other action-required reasons retain priority.

Pending Android copies MUST remain ordinary queued work until a partial-projection
failure is reported. Their presence alone MUST NOT populate the attention list or
its warning count, including during initial sync. Explicit conflicts and blocked
uploads MUST remain visible while synchronization is active.

An identified Android ingestion or projection failure MUST retain its contact
independently of the last successful projection state and the overall sync reason.
The attention list MUST show the affected contact/group and applicable boundary,
including pending deletions outside the active directory. Search filters MUST NOT
hide these items. Contact navigation opens read-only details; displaying an item
MUST NOT acknowledge or retry it. Only verified recovery clears the corresponding
failure. Generated technical report text SHOULD remain collapsed until requested;
export and clearing local history remain separate explicit actions.

## Images, language and accessibility

Retain preferred-image selection, gallery/LOGO distinction, fallbacks and bounded
Android image-picker decoding. Replacing an image source must not display stale
async results. HTTPS PHOTO/LOGO references are preserved but not fetched
automatically. Light/dark launcher assets and the monochrome icon remain supported.
Under D-139, contact consultation MUST hide the separate identity gallery when
there is only one image (PHOTO/LOGO combined). The header badge opens that image's
existing preview, including the unavailable-image fallback. Multiple images keep
the gallery; creation/editing retains all image controls.

Language selection shows a visual flag cue plus the language name; the text
remains authoritative and accessible. The sign-in screen stays concise: logo,
necessary fields and the independent-project notice. Do not add long introductory copy.

Check contrast, touch targets, screen-reader labels, keyboard navigation, portrait/
landscape and large text on physical devices. Adaptive layouts must account for
font scaling. Implemented UI is not proof of every accessibility/OEM configuration.
