# BMS Modules

This directory is the default source location for modules developed in the
official repository.

The official module repository URL is:

```text
https://github.com/alexcalbri/BMS/tree/master/modules
```

The server accepts that normal GitHub URL and converts it internally to the
GitHub Contents API. The server owner can point `MODULE_CATALOG_URL` to another
GitHub repository when they want to install non-official modules. A direct
Contents API URL also works, for example
`https://api.github.com/repos/owner/repository/contents/modules?ref=main`.

The server lists every folder in that directory and treats a folder as
installable only when it contains a valid `module.json` manifest. Removing a
module folder from the remote repository prevents new installations, but it does
not break servers that already installed the module.

## Module layout (required)

Every module follows this layout. `./gradlew :server:validateModules` checks it
and runs automatically before the server compiles, so a module that breaks the
rules fails the build with a list of the problems.

```text
modules/<id>/
├── README.md                     required: purpose, data, routes, permissions, setup
├── .development                  optional: module still in development (not released)
├── module.json                   required: catalog entry (id, displayName, description, version, bundled)
├── api-surface.txt               optional: the frozen signatures of the module's `api` package (modules with extensions that use it: crm, hotspot)
├── migrations/                   optional: tenant database migrations
│   ├── README.md                 optional
│   └── VNNN__description.sql     e.g. V001__create_orders.sql
└── server/                       required when the module has code
    └── src/
        ├── main/kotlin/com/ideasdeveloper/bms/modules/<id>/
        │   ├── <Id>Module.kt             id and display name constants
        │   ├── <Id>ServerModule.kt       ServerModule: definition, migrations, routes
        │   └── ...                       other server code of the module
        ├── main/resources/modules/<id>/  optional resources
        │   └── web/                      pages of a web-UI module (index.html, js, css)
        └── test/kotlin/com/ideasdeveloper/bms/modules/<id>/
                                          optional tests, run with :server:test
```

Rules:

- `<id>` is the folder name, the module id and the last part of the Kotlin
  package. It must match `[a-z][a-z0-9_]{0,62}`.
- Only `README.md`, `module.json`, `api-surface.txt`, `extension.sig.json` (the signature of the package, written by `scripts/dev/sign-release.sh`), `migrations/` and `server/` are allowed at the
  module root (hidden files are ignored). There is no `shared/` or client folder:
  **modules never contain app code**. The app draws modules from the server
  (native pieces) or shows their web pages (see *Module user interface*).
- All Kotlin code uses the package `com.ideasdeveloper.bms.modules.<id>` and lives
  under the matching folder.
- A module that implements `ServerModule` must declare
  `class <Id>ServerModuleProvider : ServerModuleProvider`, where `<Id>` is the id
  in PascalCase (`ventas_online` -> `VentasOnlineServerModuleProvider`). The build
  registers it automatically; without it the server never loads the module.
- Resources live under `resources/modules/<id>/` so two modules cannot overwrite
  each other's files. Web-UI modules call `route.moduleWebResources("<id>", javaClass.classLoader)` in
  `routes` to serve `resources/modules/<id>/web/` at `/modules/<id>/web/`.
- Migrations are named `VNNN__description.sql`, wrap all statements in one
  `BEGIN;` ... `COMMIT;`, are listed in the module's `migrationPaths` and are never
  edited after release (the checksum is verified); add a new version instead.
- Tables created by migrations that the backend reads or writes are listed in
  `runtimeTables` so the runtime role receives access when the module is enabled.
- Module routes live under `/modules/<id>/` and check access with
  `requireModulePermission` or `requireModuleAccess`. The server registers the
  routes of every compiled module at startup, installed or not, so installing or
  removing a module takes effect without a restart; those helpers reject modules
  the server owner has not installed. Public routes without a session (such as
  the hotspot portal) must check `access.isInstalled("<id>")` themselves.

- A module in development carries an empty `.development` file at its root. It
  stays on `develop`: `scripts/release-to-master.sh` removes it from `master`
  together with the tests. Delete the file when the module is ready; the next
  release includes it.

Empty scaffold folders (only directories, as Git leaves them) are ignored by the
check.

## Installable module manifest

Every module has `module.json`. Base modules (`"bundled": true`, today Clientes
and Empresa) are compiled into the server and never offered by the catalog; every
other module is optional and is listed only by the catalog URL configured on the
server. The `version` must equal the `ModuleDefinition` version (the build checks
it).

```json
{
  "id": "example",
  "displayName": "Example",
  "description": "Example business module.",
  "version": "0.1.0",
  "packageUrl": "https://example.com/modules/example.zip",
  "packageSha256": "64_hex_characters_when_available",
  "views": [],
  "permissions": []
}
```

Validation rules:

- `id` must match the folder name (and therefore `[a-z][a-z0-9_]{0,62}`, see
  *Module layout*).
- `displayName`, `description` and `version` must not be blank.
- `packageUrl`, when present, must start with `http://` or `https://`.
- `packageSha256`, when present, must be a 64-character SHA-256 hex digest.
- `locked` is ignored for remote modules; base locked modules belong to Core.
- `placement` (optional, Core 0.28.3): `"sidebar"` (default) or `"settings"`. A
  module with `"settings"` is not shown in the app's sidebar but in its settings
  menu, under its display name, with the same permissions and per-company rules
  (`UiSidebar.settings`, only for the session's company). Read from the installed
  package's `module.json`; a module compiled into the server for `:server:run`
  keeps the sidebar. A settings module opens ONE screen (its home): it cannot
  declare `navigation` (`validateModules` and the package build reject it), and if
  it still shows more than one function it stays in the sidebar. Apps before
  0.22.2 do not show the settings menu entry: there the module is not reachable.

## How optional modules reach a server

The server distribution contains the core and the base modules only. Optional
modules come from the **catalog URL** configured in *Modulos del servidor*
(default `.../tree/master/modules`; use `.../tree/develop/modules` to try modules
still in development). The installed branch does not matter.

When the server owner installs an optional module, the server:

1. downloads that branch from GitHub and extracts `modules/<id>/`;
2. checks the module layout;
3. **verifies the package** before compiling (Core 0.7.2): the same gate the
   optional extensions use (`ModulePackageBuilder.verify`, reusing
   `ExtensionSignatureVerifier` and `BMSPublicKeys`). A signed package must
   carry a valid Ed25519 signature (`extension.sig.json`) that matches the tree
   hash; an unsigned package is only built if its SHA-256 tree hash is authorized
   in the module authorization store (pinned hash plus a 40-hex commit). Anything
   unsigned and unauthorized, or with an invalid signature, is rejected before the
   compiler runs;
4. compiles the module with the Kotlin compiler shipped in the distribution
   (`compiler/`) against the core it is running. If the module does not fit this
   core version, the installation fails with the compiler error and nothing changes;
5. stores the package in `MODULE_PACKAGES_ROOT/<id>/<id>-<version>.jar` (code,
   migrations, resources and `module.json`) and records it in `server_modules`;
6. restarts itself (systemd brings it back in a few seconds) and loads the
   package in its own class loader.

The module list shows the progress (`installing`, `restarting`, `failed`). When
the catalog offers a newer version of an installed module, *Actualizar* rebuilds
it. Removing a module deletes its package; its routes reject requests at once.
A package that cannot be loaded after a core update is skipped at startup (the
server still starts) and must be installed again.

Locally, `./gradlew :server:run` loads optional modules from the source tree, and
every build compiles them to catch errors early.

## Versions and updates

- Publishing a new version means raising `version` in `module.json` and in the
  `ModuleDefinition` (the build requires both to match) on the catalog branch.
  Changing the code without raising the version is invisible to servers.
- When the server owner opens *Modulos del servidor*, the server compares the
  installed version with the catalog's. Versions compare numerically
  (`0.10.0` > `0.9.0`; `1.0.0-beta` < `1.0.0`). *Actualizar* appears only when the
  catalog version is newer; an older catalog version (for example after switching
  from `develop` to `master`) is reported but never installed, so a module is never
  downgraded.
- Updating rebuilds the module from the catalog branch. If the new version does not
  compile against the installed core, the update fails and the current version keeps
  running.
- New migrations of a module version are applied to every company that already uses
  the module when the server starts with that version; companies that enable the
  module later receive them on activation. Applied migrations are recorded and never
  run twice. A failing migration is logged and shown on the module as needing
  attention; other companies continue.
- Never edit a released migration; add `V00N__...sql`. The server and
  `scripts/ubuntu/migrations.sh` reject an applied migration whose content changed.
- Base modules (Clientes, Empresa) are updated with the server (`update.sh`).

## Server workspace

Server owners can use modules without creating a company. Ticking *Usar en el
servidor* on an installed module in *Modulos del servidor* enables it in the
**server workspace**: a company-like tenant database (`bms_servidor`, company
code `servidor`) created on first use and hidden from company administration
(it cannot be listed, edited, deactivated or deleted as a company). Base modules
are always enabled there.

- Server owners use the workspace with their normal session and every permission;
  their dashboard shows the modules enabled in it.
- *Personal del servidor* creates workspace users with per-module permissions,
  like a business owner does for a company. Staff sign in with their username,
  password and the company code `servidor`.
- Modules need no changes: the workspace is a regular tenant for them, so their
  routes, migrations and permissions work as in any company.

## Background jobs

A module declares periodic work in `ServerModule.jobs` (polling an external
API, sending scheduled emails, archiving records):

```kotlin
override val jobs = listOf(
    ModuleJob("welcome-emails", Duration.ofMinutes(15)) { context ->
        // context.companyCode, context.tenant (open connection), context.access
    },
)
```

- The server checks once a minute and runs each job for every active company
  (the server workspace included) that has the installed module enabled, the
  first time after startup and then every `interval`.
- Jobs run one after another on a single background thread. Keep every run
  short and bounded: process a batch and continue on the next run.
- A failing run is logged and retried at the next interval. Runs are not
  persisted: after a restart every job runs again once, so jobs must be
  idempotent (store what was already sent or imported in the tenant).

## Email

`MailSender.sendText` and `MailSender.sendHtml` send through `SmtpSettings`
(the server SMTP is `access.serverMail`; modules may let a company configure
its own). `sendHtml` takes the HTML and a plain-text alternative; the module
builds the HTML and must escape every value that comes from users or
customers.

## Files

Modules never write files to the disk themselves. `access.files(companyCode, moduleId)` gives
the module's file storage for that company (`ModuleFiles`): `put(name, contentType, stream,
maxBytes)` streams a file and returns a `StoredFileRef(backend, ref, size)` that the module keeps
in its own table (store both `backend` and `ref`), `open(ref)` reads it back and `delete(ref)`
removes it. Today every company stores on the server disk under `COMPANY_FILES_ROOT`; a company
may later use another backend (e.g. its own Google Drive), and files written before keep working
because each one records its backend. Delete stored files only after the transaction that
dropped their rows has committed (the CRM marks rows and a job deletes them). The files of a
company are removed when the company is deleted.

## Money and taxes

Package `server.money` (no database). `Money` reads, checks and formats amounts for a currency:
`currency(text)` ("usd" -> "USD"), `scale(currency)` (decimals of the currency: USD 2, JPY 0),
`parse(text, currency)` (accepts "1,234.50" and "1.234,50"; blank gives `null`), `check(amount, currency)`
and `format(amount, currency)` ("USD 1,234.50"). Amounts are always `BigDecimal` with the scale of the
currency, never `Double`; a bad value throws `MoneyException` with a message that can be shown.

`TaxMath.compute(lines, pricesIncludeTax, currency)` is a pure function that gives the net, the taxes and
the gross of each `TaxableLine` and the totals. Each line is rounded to the scale of the currency and the
totals are the sum of the lines, so the result equals what the module copies into each sale line. With
prices that include tax, net = gross / (1 + sum of the rates) and the last tax of the line absorbs the
residual cent, so net + taxes = gross exactly. Taxes are not compounded. Each line carries the rates in
force for it: an empty list means no tax (a rate that is switched off or exempt is simply not passed). The
module stores the rates, and copies the result into each document line (code, name, percent, base and
amount) without recomputing it later. `discount` is an amount off the whole line, not per unit.

## Numbering

Package `server.numbering`. `access.documentNumbersFor(moduleId)` gives the module its own numbering (a
`ModuleDocumentNumbers`); it only sees its own series (table `document_sequences`, tenant migration
`V032__create_document_sequences.sql`, one per company database, including the server workspace). A
series has a `key`, a `prefix` (up to 16 characters, with the marks `{YYYY}`, `{YY}` and `{MM}`), a
`padding` (1 to 12 digits), a `ResetPolicy` (`Never`, `Yearly`, `Monthly`, `Daily`) and a time zone that
decides when the period changes.

- `define(tenant, spec)` creates the series if it is missing and never overwrites its configuration; call
  it when the module is enabled and at startup.
- `next(tenant, key)` returns a `DocumentNumber(seriesKey, period, value, formatted)`. It needs an open
  transaction (`autoCommit` off) and throws otherwise: it locks the series row (`SELECT ... FOR UPDATE`)
  until the caller commits, so numbers are never duplicated, and a rollback leaves no gap. Ask for the
  number at the end of the transaction that saves the document, to hold the lock as little as possible.
  It is refused while the app is viewed as another user. Add `UNIQUE (series_key, period, number)` to the
  document table as a second defense.
- `list(tenant)` and `configure(tenant, key, prefix, padding, reset, timeZone, nextValue)` read and change
  the series. `nextValue` can only go up (a lower one is refused); changing the reset or the time zone does
  not restart the counter by itself.

## Printing: print targets and UiPrint

Core 0.29.0. The server never connects to a printer and stores nothing about printing: a module describes the ticket and the app of the
device prints it. Everything below is shared contract in `core/` (`com.ideasdeveloper.bms.printing`, `ui/UiPrint.kt`, `ui/UiPrintTargets.kt`,
`PrintingContracts.kt`), so the server, the web app, Android, desktop and iOS compile the same classes.

- **The ticket** is a `TicketDocument(lines, cut = true, openDrawer = false)`. Lines are `TicketText(text, align, bold, size)`
  (`"left"|"center"|"right"`, `"normal"|"double"`), `TicketColumns(left, right, bold)` (a name and an amount on one line),
  `TicketSeparator(char)`, `TicketFeed(lines)` and `TicketQr(data)` (at most 300 characters). A line type the reader does not know is read as
  `TicketUnknownLine` and ignored, like the nodes of the UI. `TicketLayout.layout(doc, columns)` wraps the words and aligns the two columns;
  `TicketLayout.plainText(doc, columns)` gives the same ticket as text, which is what module tests assert on. `EscPosEncoder.encode(doc, columns,
  codepage, copies)` is what the app sends (`TicketCodepage`: `cp858` with the euro, `cp850`, `ascii` without accents; an unknown character is `?`).
  Pass the data already calculated to your ticket builders: do not recompute amounts while drawing.
- **Print targets** say where a ticket goes ("Recibos", "Cocina"). Override `ServerModule.printTargets` with a getter returning a
  `ModulePrintTargets` (`server.printing`): `targets(tenant, access)` gives the `UiPrintTarget(key, label)` the user may print to **in that company**
  (reuse the permission check of the screens). `key` follows `[a-z][a-z0-9_:-]{0,60}` (`PrintingIds.TargetKeyPattern`); the app keeps it as
  `<moduleId>.<key>`, so two modules never clash. `GET /modules/print-targets` (read only, session and `X-Company-Code`) gathers the targets of the
  active modules the user can use, with the rule and the 2 s per module limit of the sidebar; a module that fails or takes longer is left out and
  logged. It answers `UiPrintTargets(groups, canConfigure)`.
- **`canConfigure`** is `true` when the user holds `empresa.printers.manage` ("Configurar las impresoras de este equipo", declared by Empresa,
  `PrintingIds.ManagePrinters`), read live on every request. The printers live on each device, so the app enforces it: without it the user prints
  with what is already configured but cannot change it.
- **`UiPrint(route, method = "POST", params, formId)`** is a `UiAction`: the app calls the module route and expects a `UiPrintResult(jobs, notice,
  screen, reportRoute)`. Each `UiPrintJob(id, target, document, copies)` has the module's reference (at most 120 characters), the target key of the
  module, the ticket and 1 to 3 copies. The app finds the printer assigned to the target (or the device default; otherwise the job is `no_printer`),
  sends the bytes and, when `reportRoute` is set, posts a `UiPrintReport(results)` with one `UiPrintOutcome(jobId, outcome, errorCode)` per job
  (`sent`, `no_printer`, `failed`, `browser`; codes only, never free text). `sent` means the bytes left, not that paper came out. In a browser the
  jobs go through the print dialog. Older apps decode `UiPrint` as an unknown action and disable the control, so a module that prints needs
  `minCoreVersion` 0.29.0 and says so in its README.
- Check the `reportRoute` and the test route with the permission of the module; print targets and tickets carry no secrets and no free text of customers
  beyond what the ticket itself shows.

## Duplicating a company

Only the server owner duplicates a company (Empresas > Duplicar), giving the new code and
choosing whether the copy keeps the business owner (same user and password, same owner group) or
gets a new one (own user, own group). The copy gets the same profile and enabled modules; staff
users and data are not copied. The server owner can also link companies of the same owner
(Empresas > Vincular) or unlink them. The business owner of a company of a group (control V008)
switches to the others from the company name in the dashboard without signing in again.

Each module decides what of its configuration travels with `duplicatedSettings`: a list of
`SettingsTable(name, reset)` in parent-first order. The rows are copied as they are, replacing the
ones its migrations seeded, and the `reset` columns get the given value. Leave out data and
per-user rows, and reset credentials and anything that ties the copy to the original outside the
server (domains, webhook secrets, API keys): integrations are connected again in the copy.
`DuplicatedSettingsTest` checks that every table and column exists in the module migrations.

## Public webhooks

External services (Meta, a WordPress plugin, a PMS) call
`/modules/<id>/hooks/<company>/...`. These routes have no session:

- Open the tenant with `access.tenantConnectionForWebhook(company, "<id>")`. It
  returns null when the company is inactive or does not use the installed
  module; answer 404 then.
- Authenticate the request before trusting or storing anything, typically by
  checking a signature (HMAC) with a secret the company saved in the module.
- Answer quickly; do slow work in a job.

## AI agent tools (MCP)

With the `agentes` module, each user connects their own AI agent, which is
limited to that user's permissions. Each module has its own MCP: it overrides
`ServerModule.mcp` with a `ModuleMcp` (`server/.../modules/McpTools.kt`) that
holds what the module tells agents about itself:

```kotlin
override val mcp: ModuleMcp
    get() = VentasMcpTools.mcp   // in VentasMcpTools.kt: ModuleMcp(Instructions, tools)
```

- `instructions`: what the module is for, how its tools fit together and the
  rules to follow, written for the model. Agents receive it only while they
  can use some tool of the module.
- `tools`: `McpTool`s, each a function of the module:

- Every tool declares the `permission` it needs. The endpoint lists and runs
  it only when the module is enabled for the company and the user holds that
  permission at the moment of the call.
- The handler receives `call.tenant`, `call.permissions` and `call.arguments`
  and must apply the same rules as the module's routes and screens (visibility
  scopes, ownership, finer permissions). Throw `McpToolException` with a
  message the agent can act on.
- Mark tools that only read with `readOnly = true` (read-only tokens use only
  those) and irreversible ones with `destructive = true`.
- `agentes` is only the bridge: it holds no tool and knows no module (and no
  module depends on it). It reads the installed modules' `mcp` on every
  agent request, so a module update that adds or changes tools reaches agents
  once that module is updated, without updating `agentes` or other modules.
  MCP clients refresh their tool list when they reconnect (for example a new
  conversation in claude.ai).
- Offering tools is optional: the agent sees `<moduleId>_<name>` as soon as the
  module is installed, and stops seeing it when the module is removed or
  disabled. Put them in a `<Module>McpTools.kt` next to the module's server
  code. A tool that needs a new permission is used only after the business
  owner grants it, like any screen.
- Credentials (API keys, tokens, secrets, passwords) never pass through an
  agent: no tool takes them as arguments or returns them; return only whether
  they are configured, and when saving other settings send the stored values
  back server side. `ModuleRegistryTest.noModuleToolTakesCredentials` fails
  for an argument named like a credential.
- Override `mcp` with a getter as above: it is built when first read, after
  the module object initialized. A module whose `mcp` throws is skipped (and
  logged once) without affecting the others.
- The registry ignores (and logs once) a tool whose name does not match
  `[a-z][a-z0-9_]*`, whose `<moduleId>_<name>` is longer than 64 characters, or
  whose permission the module does not declare in its `ModuleDefinition`; a
  repeated name keeps the first. `ModuleRegistryTest` fails for any module
  compiled with the server that breaks these rules.
- Server owners: their agent can run any module's tools in any company of the
  server. The bridge adds an `acting_company` argument to every tool for them
  and runs the handler with that company's `tenant` and full permissions
  (`call.permissions.serverOwner = true`: a central user, not in the
  company's `application_users`, as in the server workspace). Do not name an
  argument `acting_company`, and do not assume `serverOwner` means the server
  workspace; compare `companyCode` with `ServerWorkspace.Code` for that.
- The server itself has an MCP too (`ServerMcpTools`, id `servidor`, server
  owners only): companies and modules. No module may use the id `servidor`.

See `modules/agentes/README.md` for the endpoint and an example.

## Customer history

A module can add events to a customer's history in Clientes (the shared customers) by overriding
`ServerModule.customerTimeline` with a getter that returns a `CustomerTimeline`
(`server/.../modules/CustomerTimeline.kt`):

```kotlin
override val customerTimeline: CustomerTimeline
    get() = VentasCustomerTimeline.timeline   // CustomerTimeline(permission = "ventas.view") { query -> ... }
```

- `permission` must be declared by the module; entries are shown only when the module is enabled
  for the company and the user holds it (`ModuleRegistryTest` checks the declaration).
- The function receives `query.customerId`, `query.tenant`, `query.permissions` and `query.limit`;
  it only reads, applies the same visibility rules as the module's screens and returns at most
  `limit` `CustomerTimelineEntry` (date, kind, title, detail, author), newest first. Set
  `entry.link` (for example `UiOpenModule("ventas", "pedido", mapOf("id" to id))`) so the entry
  opens the record that has the details.
- Clientes shows every module's entries together in the company's tab of the customer's profile
  (and in `GET /customers/{id}/history` and `clientes_get_customer_history`) without knowing any
  module; a module that fails is left out and logged. Use it for reservations, stays, purchases...

### Writing events in the customer's history

What the customer bought or hired is written when it happens, instead of being computed: call
`access.recordCustomerEvent(tenant, CustomerHistoryEvent(...))` with the customer id, the module
id, a `kind` (`[a-z][a-z0-9_]*`), a title, a detail, the author, a `link` to the record (usually
`UiOpenModule`) and a `sourceRef` that identifies the event in the module ("lead:<id>:won"):
writing the same `sourceRef` again keeps one entry. Clientes stores it (`customer_history`, its
`ServerModule.customerHistoryWriter`) in the company of `tenant`. The call never breaks the caller:
inside a transaction it runs in a savepoint, and without Clientes it does nothing and returns false.
Keep the details (requirements, documents, notes) in the module's own record; the event only says
what happened and links to it. The CRM writes "Venta convertida en {empresa}" when a lead is won.

### Changing a customer from another module

A customer is one record for the companies it is shared with. A module that writes the customer's
name, email, phone or custom fields directly must call `access.customerChanged(tenant, customerId)`
after committing, so Clientes copies the change to the other companies at once.

### The customer's notes

`access.customerNotes(tenant, customerId, limit)` returns the customer's notes (tastes, preferences,
general information) newest first, to show them where the customer is attended; the CRM shows them
in the lead with a button that opens the profile (`UiOpenModule("clientes", "customer", id)`). It
returns null without Clientes: hide them then. Write notes of a single deal in the module's record.

### Companies of the same business owner

`access.groupCompanies(companyCode)` returns the active companies of the business owner's group
(the company itself first) and `access.companyOf(tenant)` the company of a database connection,
with code and name. Use them only for features the business owner shares between their companies,
like the Clientes profile; each company's data stays in its own database.

### Opening another module

`UiOpenModule(moduleId, screen, params)` is an action that opens a screen of another native module
of the company (the app goes to that module and shows the screen instead of its home). Older apps
show the control disabled.

## Notifications

The Core has a notification center: the bell in the app's top bar lists each user's notifications
(title, text, module and date) and a click opens the screen they point to. A module creates them
with its own **notifier**, bound to its module id so it can never notify as another module, and
never touches the table (`notifications`, core migration `V005__create_notifications.sql`, one per
company database, including the server workspace):

```kotlin
// Final signature (ModuleNotifier). Three ways to get the module's notifier:
access.notificationsFor("crm")        // anywhere you have the ModuleAccessService (routes, webhooks)
context.notifier                       // ModuleJobContext, inside a ServerModule job
call.notifier                          // McpToolCall, inside an MCP tool handler

notifier.notify(
    tenant: Connection,                // the company's connection (route, tool or job)
    userId: UUID,                      // who receives it (ModulePermissions.userId, UserIdentity.userId...)
    title: String,                     // required, up to 160 characters
    text: String = "",                 // optional, up to 1000 characters
    target: NotificationTarget? = null // NotificationTarget(screen, params), optional
): UUID

access.notificationsFor("crm").notify(tenant, leadOwnerId, "Te asignaron un lead", "Ana Perez", NotificationTarget("lead", mapOf("id" to leadId)))
```

- `target.screen` and `target.params` are the same screen id and parameters as a `UiOpenModule`
  action: the app opens the module that created it and shows that screen (`ModuleDeepLinks`).
  Without a target the click only marks the notification as read.
- `access.notifications` (`NotificationService`) is the generic Core API (create with any module id,
  list, count, mark, purge). It is for the Core and the agent bridge only; modules must use their
  notifier. Each user sees only their own notifications, inside their company.
- Notify inside the same flow that causes the event and do not fail it when the notification cannot
  be created (catch and log): a notification is never required for the data change.
- Notifications older than 90 days are deleted by a daily Core job, in batches (5000 rows, at most
  20 batches per run); nothing to do in modules.
- HTTP routes of the app (any signed-in user, `X-Company-Code` header): `GET /notifications?limit=&offset=&unread=`,
  `GET /notifications/unread-count`, `POST /notifications/{id}/read` and `POST /notifications/read-all`.
- AI agents list and mark them with the `agentes` tools `agentes_list_notifications` and
  `agentes_mark_notifications_read` (own notifications only).
- Phase 1 has no push: the app refreshes when the panel opens and every 60 seconds.

## Who made a change

Every user (business owner, server owner and staff) has a name and an email
(`application_users.display_name` and `email`; users created before they were
required complete them at their next sign-in). To record who made a change,
use `access.userIdentity(tenant, permissions)`: it returns the name (or the
username when still missing), the email and the username, reading server
owners from the central database. Do not read `application_users.postgres_role`
for display.

## Module user interface

Modules are independent of the app: the app never contains module-specific
code. Each module declares in its `ModuleDefinition` how clients show it:

```kotlin
ui = ModuleUiEntry(type = "native", entry = "/modules/example/ui", home = "home")
// or
ui = ModuleUiEntry(type = "web", entry = "/modules/example/web/")
```

### Option 1: native pieces (`type = "native"`)

Best performance and native look on Android, iOS, desktop and web. The app
requests `GET {entry}/{screen}?params` and the server answers a `UiScreen`
(shared contract in `core/src/commonMain/kotlin/com/ideasdeveloper/bms/ui/ModuleUi.kt`).
The server builds every screen with the current data; the app only draws it.

| Piece | Purpose |
| --- | --- |
| `UiText` | Text: `title`, `subtitle`, `body`, `caption`, optional tone. |
| `UiColumn`, `UiRow` | Vertical / horizontal groups; non-`fill` rows wrap on narrow screens. |
| `UiGrid` | Responsive grid: as many columns as fit with `minItemWidth` dp. |
| `UiCard` | Surface with optional title and header actions. |
| `UiMetric`, `UiStatus` | KPI value with caption; colored status dot. |
| `UiBarChart`, `UiTable` | Bar chart; horizontally scrollable table. |
| `UiForm` | Fields (`text`, `email`, `phone`, `url`, `number`, `password`, `select`, `textarea`, `color`, `date`, `boolean`, read-only) grouped by section. A field with `suggest` (`UiSuggest(route, minLength)`) asks `GET route` with the form values plus `q` and `field` while the user types, and expects `UiSuggestions`; choosing an item writes its `values` into the form (keys that are not fields, such as a hidden id, are cleared again if the user edits the field). A `dropdown` with `multiple = true` lets the user check several options; its value is a JSON array (`UiFieldValues.options`). A `files` field (with `UiFiles(upload, download, folders)`) lets the user attach files or whole folders: each file is sent to `POST upload` (raw body, `X-File-Name`/`X-File-Path` URL-encoded) and answered with a `UiFileRef`; the value is the JSON array of refs (`UiFieldValues.files`), downloaded from `GET download/{id}`. Older apps show these fields as plain text. |
| `UiImage` | Image from an `https://` URL or a module route (`/modules/...`, sent with the session). Web clients need CORS on external hosts. |
| `UiButton`, `UiDivider`, `UiSpacer` | Actions and spacing. |

Long screens: use accordions for what is not needed every time (forms set up
once, secondary lists). `UiCard(collapsible = true, expanded = false)` opens and
closes the whole card from its title; `UiForm(collapsibleSections = true)` makes
each named section an accordion that starts closed, except the ones listed in
`openSections`. Keep open what is used every time (the CRM lead keeps Contacto
and Seguimiento open; the hotspot keeps the controller and the networks open).

Actions: `UiNavigate` (another screen), `UiRequest` (call a route, the response
is the next `UiScreen`; optional confirmation), `UiDownload` (text file such as
CSV; saved to Downloads on Android and desktop, to Files > On my iPhone > BMS on
iOS, downloaded by the browser on web), `UiOpenUrl`, `UiOpenModule` (a screen of another module). Any action with `formId` carries that form's values.
`UiScreen.navigation` adds module sections (sidebar on wide screens, top bar on
phones). Screens carry no colors: see [Colors and themes](#colors-and-themes).

Compatibility: clients skip pieces and actions they do not know, so a newer
server never breaks an older app. New piece types are added to the shared
contract and only need an app update for clients to draw them.

Protect each screen with `requireModuleAccess` (returns all the user's module
permissions) and show only the sections the user may use. See
`modules/hotspot` for a complete example.

### Option 2: own web interface (`type = "web"`)

For views the pieces do not cover. The module serves HTML/JS under its `entry`
(which must start with `/modules/{moduleId}/`). The app calls
`POST /modules/{moduleId}/web-session`, receives a one-time link (60 seconds)
and opens it inside the app: WebView on Android, WKWebView on iOS and an iframe
in the web app, and embedded Chromium (JCEF, jcefmaven) on desktop. The desktop
app downloads Chromium the first time a web module is opened (about 100 MB
download, about 370 MB installed in ~/.bms/jcef) and shows the progress; the
one-time link is requested only after the browser is ready. If Chromium cannot
start, the app offers to open the module in the system browser. `/modules/{moduleId}/web-entry` sets HttpOnly, SameSite=Strict
cookies limited to `/modules/{moduleId}/`, so the module's pages and API calls
pass the same `requireModulePermission` / `requireModuleAccess` checks without
handling tokens. The session token never appears in a URL.

The first page also receives the app theme as query parameters, so it can
draw itself with the same colors: `bms-theme=light|dark` and
`bms-background`, `bms-surface`, `bms-surfaceAlt`, `bms-border`, `bms-text`,
`bms-muted`, `bms-accent`, `bms-onAccent`, `bms-success`, `bms-warning`,
`bms-danger` as `#RRGGBB`. Keep them (for example in CSS variables) for the
rest of the session.

### The app's sidebar (`ServerModule.navigation`, Core 0.19.0)

The app draws a sidebar with one group per module that is installed, enabled in the company and usable by the user, and the module's functions
inside. It asks `GET /modules/navigation` (see `UiSidebar` in `core/.../ui/UiSidebar.kt`) and never names a module. A module
without anything declared appears with one item, its home screen. To list its own functions, override `navigation` with a getter:

```kotlin
override val navigation: ModuleNavigation
    get() = ExampleNavigation   // items(tenant, access): the same UiNavItem list the module puts in its UiNavigation
```

`items(tenant, access)` gets the connection and the permissions of the company being read (`access.permissions("example")`), and returns the items
the user may open now, with the same rules as the screens: reuse the function that builds the menu of the screens, do not copy its checks. An
empty list leaves the module out (no empty groups). A module that throws or takes more than 2 seconds is left out and logged; it never breaks
the other modules. Return only names and screens (no business data). Set `minCoreVersion` to 0.19.0: an older Core does not know the member.

### The summaries of the main view (`ServerModule.summaries`, Core 0.20.0)

The main view of the app shows numbers at a glance ("Leads nuevos", "Tareas vencidas"). Each module declares the ones it offers, each user chooses which
ones to see and in which order, and the app (`GET /home/summaries`, `UiHomeSummaries`) never names a module. Override `summaries` with a getter:

```kotlin
override val summaries: ModuleSummaries
    get() = ExampleSummaries
```

- `definitions(access)` returns the `ModuleSummaryDefinition`s (`id` local to the module: lowercase letters, digits and `_`, at most 40; `label` through
  `tr`; `default`: shown until the user chooses; optional `color` of `UiLabelColor` and `icon`) the user may see **in that company**. A summary the user
  may not see because of permissions is not declared: reuse the check of the screen it leads to. The app sees the global id `<moduleId>.<id>`.
- `values(tenant, access, ids)` returns, for the requested local ids, a `ModuleSummaryValue(id, value, action)`: the number (never negative) and where
  the click leads, a `UiNavigate` of the module with its filter (the same format as the functions of the navigation). It gets the connection and the
  permissions of ONE company and must count only what the user's data scope shows in the list the click opens. Counting only: no business data.
- With a company chosen the value is that company's; with «Todas» the Core sums the companies the user can see (the same rule as the sidebar), one
  connection per module and company, and returns each company's value and destination; the app opens the screen once per company, after switching to it.
  A module that throws or takes more than 2 s is left out and logged (the answer says `partial`), and so is a company that takes more than 2 s.
- The user's choice (`PUT /home/summaries/selection`, `{"ids":["crm.leads_new",...]}`) is a preference of the person (`ModulePreferences`, key `home.summaries`,
  at most 200 characters) kept in the company of their session; ids that no longer exist are ignored. Set `minCoreVersion` to 0.20.0.

## Colors and themes

The app has two built-in themes that every user picks in **Ajustes >
Apariencia** (saved on the device; **Automatico** follows the system):

- **Claro**: the core palette, white cards over the company brand gradient.
- **Oscuro**: the hotspot panel palette (`#05060B` background, `#11121B` cards).

The company brand colors (Empresa > primary and secondary) are always the
accent: buttons, highlights and the gradient.

Modules must respect the app colors. Native pieces are drawn with the active
theme, so a module never sets colors on its screens (`UiScreen.theme` is
ignored and only kept so older packages still load). Use tones (`success`,
`warning`, `danger`, `info`) to give meaning to texts, metrics and statuses.
Web modules read the theme from the query parameters above.

A module can add themes to the app. They appear in Ajustes next to Claro and
Oscuro while the module is installed on the server (`GET /modules/themes`,
public), and they paint the whole app, not only the module:

```kotlin
object ExampleServerModule : ServerModule {
    override val themes = listOf(
        UiAppTheme(
            id = "ocean",
            name = "Oceano",
            dark = true,
            colors = UiTheme(
                background = "#04131F",
                surface = "#0B2233",
                surfaceAlt = "#12304A",
                border = "#1E4560",
                text = "#EAF6FF",
                muted = "#8FB3C9",
                success = "#3DD6A0",
                warning = "#FFB454",
                danger = "#FF6B6B",
            ),
        ),
    )
}
```

Colors are `#RRGGBB`; a missing one comes from the built-in theme of the same
mode (`dark`). `accent` and `onAccent` are ignored because the accent is the
company brand. `brandBackground = true` paints the screen background with the
brand gradient, as Claro does. The server publishes the theme as
`<moduleId>.<id>` and skips themes with invalid colors.
