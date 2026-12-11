# Hotspot Module

Status: in development (marked with `.development`; not released to `master`). Captive WiFi portal per company. The network
controller is an extension that implements the `NetworkController` contract of `hotspot.api`; the one that ships is `extensions/unifi`
(UniFi networks managed through the UniFi Site Manager cloud API, `api.ui.com`), and other ecosystems can add theirs without changing
session expiry logic.

## What it does

- Serves a configurable portal at `https://<company domain>/guest/s/default/`.
- Shows a different screen depending on the **WiFi network** the guest joined:
  UniFi sends the SSID in the redirect (`ssid`) and *Configuracion → Redes WiFi*
  sets, per SSID, the access type:
  - **Formulario** (also every SSID not listed): the registration flow below.
  - **Codigo de usuario** (needs the *Usuarios* integration): the user types the
    code shown with their user details in *Empresa → Usuarios* or *Mi perfil*. It has the same
    eight-character body as a guest code, prefixed with lowercase `us`.
    Core stores it in `application_users`; Hotspot keeps only revocable WiFi-access state.
    For example: `us23456789`. Accepted: active users of this company; a
    business owner may use their code from any active company in the same owner
    group; in the server company also the server owners; and users of the server
    company that a server owner authorized for that network. Reconnection is
    counted per user, and access can be revoked per company.
  - **Codigo de cliente**: available only when the CRM integration is enabled
    and a pipeline stage is selected in *Configuracion*. The guest types the
    `customer_code` shown in Clientes (also visible read-only in the CRM lead).
    The customer must belong to the database where the portal runs and have a
    lead in the selected stage. If that lead has `target_start` and/or
    `target_end`, access starts one day before `target_start` and ends after
    `target_end` (using the server time zone). Since CRM 0.22.0 those two columns
    are a copy of the date fields the company chooses in the CRM under
    *Configuracion > Integraciones > Fechas de estadia* (check-in and check-out;
    the CRM migration chooses "Fecha de ingreso" and "Fecha de salida" for companies
    that already had dates). Without that mapping the leads have no dates and the
    window is not limited by dates. The configurable CRM check runs
    daily at the selected time (default 07:00) or at the selected interval
    (default 60 minutes), and disconnects devices when the lead leaves the
    selected stage or its date window ends. Failed disconnections are retried
    on the next scheduled run. With CRM disabled, customer-code networks cannot
    be configured or used.

    Ordinary customers never get in. Wrong codes are limited to 5 per device
    every 15 minutes and 30 per company per minute; unknown codes and customers
    the network does not let in get the same answer. A customer whose passes are
    expired or used up is told the access is not current.
  - The network form only shows the access sources for *Codigo de cliente*
    (`UiField.visibleWhen`); every access type can override the access and
    reconnection times.
- Registers each guest (name, email, phone, optional birthday) and creates the
  guest in **Clientes** with `customer_type = 'hotspot'`. An existing customer
  with the same email is linked without changing their data or type.
- Emails a one-time 6-digit code. The code expires after the configured minutes,
  allows 5 attempts and is consumed when used.
- After a valid code, authorizes the guest MAC in UniFi
  (`AUTHORIZE_GUEST_ACCESS`) for the configured time, data and speed limits.
- An email can connect again only after the **reconnection time** since its last
  successful access; after that it receives a new code.
- **Integraciones** (business owner or server owner only), defined by the module
  in `hotspot_integrations`:
  - *Controlador de red*: exactly one network ecosystem authorizes guests
    (`NetworkController`). Controllers are supplied by installed extensions
    through `NetworkControllerProvider` (`HotspotModuleExtensions`), so the module
    itself no longer carries any controller code. UniFi ships as the deployable
    extension `extensions/unifi` (installed per company, like Cloudbeds for the
    CRM); MikroTik or others plug in as further extensions. A company that has not
    installed a controller extension sees no network controller to enable.
  - *Usuarios*: enables the "Codigo de usuario" access mode.
- **Accesos WiFi** (`hotspot.view`): every user sees their own WiFi code; the
  business owner and server owner can revoke or restore users' WiFi access.
  User-code sessions do not expire automatically; revoking a code disconnects
  its devices, with failed disconnections retried by the scheduled job. In the
  server company, server owners grant users access to "Codigo de usuario"
  networks of other companies. The code belongs to Core and is stored in
  `application_users.user_code`; Hotspot stores only whether WiFi access is
  enabled for that user.
- *Configuracion* only shows the settings of the enabled network controller:
  with UniFi, the connection card (**Buscar consolas** appears only while no
  console is saved; clearing the console id and saving brings it back). Access
  times and email are separate cards that work with any controller.
- *Redes WiFi*: the SSID is a dropdown with the networks of the controller's
  console (`/wifi/broadcasts`, UniFi Network 10+, cached for a minute), leaving
  out the ones already configured. Without a configured controller it is typed.
- Administration uses **native UI pieces** (`ui.type = "native"`): Dashboard,
  Visitantes, Reportes, Portal cautivo and Configuracion, modeled on the
  Conectiva panel and responsive (sidebar on wide screens, top bar on phones).
  The app contains no hotspot-specific code.

## Data

Since 0.12.0 the portal ignores hidden customers (copies of an unlinked company) when matching by email or code, and `V013` indexes `hotspot_registrations.customer_id` for the Clientes link and unlink.

Tenant migrations through `V013__registrations_customer_idx.sql`
(customer codes come from the Clientes migration `V004__add_customer_code.sql`):

| Table | Purpose |
| --- | --- |
| `hotspot_settings` | Singleton portal configuration (domain, UniFi, limits, email subject, appearance; the old `smtp_*` columns are unused since 0.10.0). The portal's colors are `portal_primary_color`, `portal_secondary_color` and `portal_text_color` (Hotspot > Diseño, V011); a NULL one uses the company's (central `companies` primary, secondary and accent colors, BMS's until changed). The old `primary_color`/`text_color` columns are no longer used. |
| `hotspot_registrations` | One row per form submission or code access (`access_mode`), linked to `customers`; `roamed_from` (V009) marks a continued access from a linked company. |
| `hotspot_codes` | One-time codes (SHA-256 only), expiry, attempts, use. |
| `hotspot_accesses` | Every UniFi authorization attempt; successful rows drive reconnection. |
| `hotspot_networks` | SSIDs with their access type, access sources (`access_sources`, V004), optional times (V002) and `shared` (V009). |
| `hotspot_pass_sources` | Modules that give access passes (V004); written by those modules. |
| `hotspot_access_passes` | Access passes of customers (V004); written by the source modules, `minutes_balance` spent by the portal. |
| `hotspot_code_attempts` | Wrong customer/user codes, for the guessing limits; kept one day (V002). |
| `hotspot_ip_throttle` | Portal requests per source IP (IPv6 grouped by /64) and action (`register`, `code`) in 10-minute windows, for the per-IP limits; survives restarts, old windows are deleted (V012). |
| `hotspot_integrations` | Integrations of the module and whether they are enabled (V003). |
| `hotspot_user_codes` | Hotspot-specific WiFi access state only; user codes live in Core (V003, V006, V007, V008). |
| `hotspot_user_network_grants` | Server company only: networks of other companies its users may join (V003). |
| `hotspot_code_sessions` | One shared session per customer or user code (V005); `hotspot_accesses.session_id` links each device. |

Central table `public_domains` (control migration V005) maps each portal domain
to its company. The API key of the network controller is stored in the
tenant database, sealed with the company's data key since 0.18.0 (see below), and never returned to the client.

## Shared sessions per code

Access by customer code or user code is one session per code, shared by every device that uses it:

- The first device opens the session with the network's access time (or the pass's minutes).
- Another device that enters the same code while the session is open joins it: it is authorized only
  for the time left, skips the reconnection wait and spends no pass balance (`joined = true`).
- On each scheduled run, the `code-sessions` job finds expired sessions and disconnects each device (MAC) that
  used the code (`UNAUTHORIZE_GUEST_ACCESS` in UniFi); `hotspot_accesses.disconnected_at` records it.
  The job runs on the CRM schedule configured by the company (daily at a selected time or at an
  interval). A device that could not be disconnected is retried at the next scheduled run.
- User-code sessions have no automatic expiry. The business owner or server owner can revoke a
  user's access from *Accesos WiFi*, which expires the sessions and disconnects their devices.
- The reconnection wait counts from the access that opened the session, never from devices that
  joined it. Form access (email code) is per device and does not use sessions.

## Shared networks between linked companies

One SSID can exist on the gateways of two linked companies (same owner group),
for example created with a UniFi Fabric. Each gateway counts guest time from its
own authorization, so moving between them would add a fresh period each time.
Mark the network *Compartida con empresas vinculadas* in *Redes WiFi* of **both**
companies; then:

- When a device opens the portal on that SSID, the portal looks for live access of
  its MAC on the same SSID in this company and the linked ones (only original
  accesses, `roamed_from IS NULL`, and only where the SSID is also shared).
- With one, it authorizes the device without form or code for the time left of
  that access (code sessions follow their session; `0` minutes = no expiry) and
  shows "Bienvenido de nuevo" with the time left. Both gateways end at the same time.
- The continuation is a registration with `roamed_from` = the source company and
  an access with `joined = true`: it does not move the reconnection wait, spends no
  pass balance and is never a source itself, so going back and forth never extends
  the access. The guest is linked to this company's customer with the same email
  if there is one; none is created.
- User codes also open a session here, and revoking that user's WiFi access ends
  the continued sessions in the linked companies too.
- Recognition is by MAC: a phone with a rotating private MAC must log in again.
- The network check above still applies to the continuation.

## Access passes

The contract through which any other module (plugin) gives WiFi access to its
customers: a hotel stay, a membership, hours bought in a cowork... The hotspot
defines the rules; each module decides how it fills them (for example, a hotel
writes the stay from 00:00 of the check-in day to 23:59 of the check-out day).
Tables live in the company database (migration `V004__add_access_passes.sql`);
the source module writes them with plain SQL and never needs hotspot code.

1. **Register once** (on install, or when its own integration is turned on).
   Check first that the hotspot is in that database:

   ```sql
   SELECT to_regclass('public.hotspot_pass_sources') IS NOT NULL;

   INSERT INTO hotspot_pass_sources (id, name, description)
   VALUES ('hotel', 'Hotel', 'Los huespedes se conectan durante su estancia.')
   ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name, description = EXCLUDED.description,
       updated_at = CURRENT_TIMESTAMP;
   ```

   `id`: lowercase, digits and `_`, up to 32 characters; `hotspot`, `usuarios`,
   `unifi` and `mikrotik` are reserved. The source then shows in *Hotspot →
   Integraciones*, where the business owner or a server owner enables it, and
   in the *Codigo de cliente* networks, which choose whether it lets customers in.

2. **Keep the passes up to date**, one per own reference (reservation,
   membership...), upserting on `(source_id, source_ref)`:

   ```sql
   INSERT INTO hotspot_access_passes (source_id, source_ref, customer_id, rule, valid_from, valid_until)
   VALUES ('hotel', 'reservation-123', :customer_id, 'periodo', :check_in, :check_out)
   ON CONFLICT (source_id, source_ref) DO UPDATE SET valid_from = EXCLUDED.valid_from,
       valid_until = EXCLUDED.valid_until, updated_at = CURRENT_TIMESTAMP;
   ```

   To end a pass early, set `valid_until` to now or delete the row. Deleting the
   source deletes its passes.

3. **Rules** (`rule`), enforced by the portal:

   | Rule | Columns | Behavior |
   |------|---------|----------|
   | `periodo` | `valid_from`, `valid_until` (both required) | Connects while now is in `[valid_from, valid_until)`; **no reconnection wait**. Each session lasts the network's access time but never goes past `valid_until`. Extending the dates extends the access right away. |
   | `saldo` | `minutes_balance` (required); `valid_from`/`valid_until` optional | Each session spends its authorized minutes (the network's access time, at most the balance and the time left until `valid_until`); **no reconnection wait**; balance 0 = no access. The minutes are spent when the controller authorizes the device (they are given back if it refuses), not by actual use. |

   With several usable passes, a `periodo` ending last wins over balances; among
   balances, the one expiring first is used. Each access stores the pass in
   `hotspot_accesses.pass_id`.

4. Passes only count while the source is **enabled in Integraciones** and the
   network lists it. The customer must also be active (not `inactive` or
   `archived`). New rules are added here, in `HotspotPasses`, and in the
   `hotspot_access_passes_rule` constraint.

## Endpoints

| Route | Access |
| --- | --- |
| `GET /guest/s/default/` | Public, resolved by `Host`. UniFi passes `id` (MAC), `ap`, `ssid`, `url`. |
| `POST /guest/s/default/register` | Public. Validates, applies reconnection rule, emails code. |
| `POST /guest/s/default/verify` | Public. Checks code and authorizes in UniFi. |
| `POST /guest/s/default/code` | Public. Customer- or user-code access on networks configured for it. |
| `GET /modules/hotspot/ui/{screen}` | Native screens: `dashboard`, `visitors`, `reports` (`hotspot.reports.view`), `portal`, `settings` (`hotspot.settings.view`). Sections without permission are hidden. |
| `POST /modules/hotspot/ui/portal`, `/ui/settings` | `hotspot.settings.manage`; returns the screen with a notice. `/ui/settings?network=save\|delete&id=` saves or deletes WiFi networks; `?unifi=consoles\|console\|site&id=` picks the UniFi console and site (only while UniFi is enabled). |
| `POST /modules/hotspot/ui/integrations?integration=&enabled=` | Business owner / server owner. |
| `POST /modules/hotspot/ui/access?usercode=revoke\|restore&id=` | Business owner or server owner; revocation disconnects active user-code sessions. |
| `POST /modules/hotspot/ui/access?grant=add\|delete&id=` | Server owners in the server company. |
| `GET /modules/hotspot/report/export?from=&to=` | `hotspot.reports.export` (CSV) |

## AI agent tools

With the `agentes` module, agents can use (`HotspotMcpTools.kt`), with the same permissions and
validations as the screens:

| Tool | Permission | Does |
|---|---|---|
| `hotspot_summary` | `hotspot.reports.view` | Registrations, unique visitors, authorized and failed connections in a date range (up to 366 days), connections per day and emails collected. |
| `hotspot_search_visitors` | `hotspot.reports.view` | Portal registrations searched by name, email or phone, newest first. |
| `hotspot_get_settings` | `hotspot.settings.view` | Domain and its status, appearance, legal texts, times, limits, email and integrations. Secrets only as "configured". |
| `hotspot_update_settings` | `hotspot.settings.manage` | Changes only the fields sent (same `merge` validation as the forms). Changing the domain registers it for Nginx/HTTPS like the portal form. |
| `hotspot_list_networks` | `hotspot.settings.view` | Configured SSIDs with id, access type, who gets in and times, plus the access sources that can be chosen. |
| `hotspot_save_network` | `hotspot.settings.manage` | Creates a network, or edits one by id changing only what is sent. |
| `hotspot_delete_network` | `hotspot.settings.manage` | Deletes a network (marked destructive); its guests go back to the form. |
| `hotspot_set_integration` | `hotspot.settings.manage` + business owner | Turns an integration on or off, like *Integraciones*. |
| `hotspot_my_wifi_code` | `hotspot.view` | The connected user's WiFi code (created on first use, like *Accesos WiFi*). |
| `hotspot_export_report` | `hotspot.reports.export` | The CSV of *Reportes* for a date range. |
| `hotspot_list_user_codes` | `hotspot.view` + business owner | Every user's WiFi code. |
| `hotspot_list_access_grants`, `hotspot_add_access_grant`, `hotspot_remove_access_grant` | `hotspot.view` + server owner in the server company | Access of server-company users to user-code networks of other companies. |
| `hotspot_unifi_list_consoles`, `hotspot_unifi_choose_console`, `hotspot_unifi_choose_site` | `hotspot.settings.manage` | Offered by the `unifi` extension (not by the module): pick the UniFi console and site with the API key saved in the app (like *Buscar consolas*). Without the extension the hotspot offers none of the three. |
| `hotspot_list_controller_ssids` | `hotspot.settings.view` | SSIDs of the network controller, to create networks. |

Not offered, so credentials never pass through an agent: the UniFi API key
(typed only in the app; the UniFi tools use the stored key server side). Read-only agent tokens
only get the reading tools. The module's own agent instructions are in `HotspotMcpTools.kt`.

## Domains and HTTPS

Saving a domain stores it in `public_domains` with status `pending`. The root
helper `scripts/ubuntu/domains-sync.sh` (installed as
`/usr/local/sbin/bms-domains-sync`, timer every minute):

1. refuses domains that another Nginx site already serves;
2. in HTTPS installs, obtains a Let's Encrypt certificate by webroot and writes
   an Nginx site that proxies only `/guest/` to Ktor;
3. in HTTP installs, writes the HTTP site directly;
4. marks the domain `active` or `error` (shown in the configuration screen);
5. removes sites and certificates of domains that are no longer registered.

Log: `/var/log/bms-domains.log`. After fixing DNS, saving the
configuration again retries a domain in `error`.

## Email

Since 0.10.0 Hotspot has no SMTP of its own. Codes are sent with the company SMTP
(`company_mail_settings`, read with `CompanyMail.read`; the company owner sets it) and, when
the company has none, with the server SMTP from `/etc/bms/server.env`
(`SMTP_HOST`, `SMTP_PORT`, `SMTP_USERNAME`, `SMTP_PASSWORD`, `SMTP_FROM`,
`SMTP_SECURITY` = `starttls`|`ssl`|`none`; restart `bms` after editing).

A company that had its own SMTP in Hotspot is migrated once by the job `mail-migration`: the
SMTP is copied to the company SMTP only if the company has none yet (the CRM one has priority),
and the old plain-text password is sealed with the company key. The `smtp_*` columns of
`hotspot_settings` are then cleared (`smtp_mode` back to `servidor`); a later SQL migration will drop
them. Without `BMS_MASTER_KEY` the job waits.

## Setup checklist

1. Update the server (`update.sh`) so it has the module builder and current migrations.
2. Server owner: *Modulos del servidor* → catalog URL
   `https://github.com/alexcalbri/BMS/tree/develop/modules` while Hotspot is in
   development → install or update **Hotspot** (the server builds it and
   restarts) → *Empresa* → enable it for the company. Install/update **CRM** and
   enable it in the same company to validate customer codes against a selected
   CRM pipeline stage. Cloudbeds is not required for this integration.
3. Create a DNS A/AAAA record for the portal domain pointing to the server.
4. Company: *Hotspot → Integraciones* → enable UniFi; *Configuracion* → UniFi
   API key → Buscar consolas (console and site), times, email and CRM review
   schedule; *Configuracion* → select the CRM stage when CRM is enabled; *Portal
   cautivo* → domain and appearance. Wait for domain status **Activo**.
5. UniFi Network → Hotspot / guest portal:
   - authentication: **External portal server**, address
     `https://<domain>/guest/s/default/`;
   - add the portal domain (and the server IP) to the **pre-authorization
     allowance** so unauthorized guests can reach the portal and the email
     provider if needed.
6. Optional: *Configuracion → Redes WiFi* → pick each SSID that should ask for
   the customer or user code instead of the form.
7. Test with a phone: connect to the guest SSID, register, enter the code.

## Custom HTML (Diseño)

*Diseño* lets the company replace the entry views of the portal with its own
whole HTML page: the registration form and the customer-code and user-code pages
(table `hotspot_portal_templates`, V010; no row = BMS's design). Saving validates
the page (`HotspotTemplates.validate`) and keeps nothing until it passes:

- One form posting (`method="post"`) to the view's address: `/guest/s/default/register`
  for the form, `/guest/s/default/code` for the code views. No other form may post elsewhere.
- Inside it, the fields the backend reads: `name`, `email`, `phone` and
  `<input type="checkbox" name="terms" value="si">` (form) or `code` (code views),
  and `{{campos_ocultos}}` (MAC, AP, SSID and destination of the guest).
- `{{error}}` somewhere, for the portal's messages.
- No `<script>`, frames, `<svg>`, `<math>`, `<link>`, `on*=` handlers, `javascript:` / `vbscript:` / `data:` URLs (HTML entities
  such as `&#106;avascript:` or `&Tab;` are decoded first), `formaction` or meta refresh. `<style>` is allowed but not
  `expression(`, `@import` or `url()` with those schemes. Since 0.11.1 this is checked on the whole HTML, comments included
  (`<!-->`, `<!--->`, `--!>` and a comment never closed are rejected because the browser closes them differently).
- Only the placeholders of that view: common `{{titulo}}`, `{{subtitulo}}`, `{{red}}`,
  `{{logo_url}}`, `{{pie}}`, `{{color_primario}}`, `{{color_secundario}}`,
  `{{color_texto}}`; form `{{nombre}}`, `{{correo}}`, `{{celular}}`, `{{cumpleanos}}`,
  `{{consentimiento}}`, `{{terminos_url}}`, `{{privacidad_url}}`; code views `{{tipo_codigo}}`.

Values are escaped; `{{error}}` renders `<div class="bms-error" role="alert">` or
nothing. The other pages (emailed code, success, messages) keep BMS's design with
the portal colors. "Cargar un ejemplo" fills the editor with a valid page.
Every portal answer carries a `Content-Security-Policy` (0.11.1, `HotspotPortalPages.ContentSecurityPolicy`): `script-src` only
allows the SHA-256 of the portal's own inline script (submit-once button), `form-action 'self'`, `base-uri 'none'`,
`frame-ancestors 'none'`, `object-src 'none'`, `img-src 'self' data: https: http:` (the logo may be http) and
`style-src 'self' 'unsafe-inline'`. It is a second barrier behind the template validation.

The "Colores del portal" card at the top of Diseño sets the primary, secondary and
text colors (`#RRGGBB`, `HotspotSettingsRepository.saveColors`). Each blank one
uses the company's color, and BMS's when the company has none (`PortalBrand.with`).

## Network check before authorizing

The SSID in the redirect URL picks the screen, but the redirect is not signed:
a guest could edit it to get the form on a code network, or use a user code
granted for another SSID. So before authorizing, the controller confirms the
device is on that SSID (`NetworkController.authorizeGuest(settings, mac, ssid)`).
UniFi does it with the Network application's station API through the cloud
connector (`/proxy/network/api/s/{site reference}/stat/sta/{mac}`, field
`essid`; wired guests have none and must come with an empty `ssid`), because
the Integration API does not report a client's SSID. The site reference
(`default`) is read once from the Integration API sites list. A different
network shows "Red WiFi distinta" and the access is kept as rejected; when
UniFi cannot be asked the device is not let in.

UniFi keeps a guest authorized on every SSID of the site, so a device let in on
one network could switch to another (for example from a customer network to the
staff one) without the portal. The `network-guard` job (every minute) reads the
connected guests (`stat/sta`) and removes the authorization of any authorized
guest whose SSID differs from the SSID of its latest access in the company; the
new network's portal then asks for its own method. Coming back to the network it
was let in on, the portal lets it in again without form or code for the time it
has left ("Bienvenido de nuevo", the same continuation as shared networks). Until
the next run (up to about a minute) the device may still browse on the new
network. Devices the company never let in are left alone.

The success pages show the session length only for form access: code accesses
last for the customer's stay or until a user is revoked. UniFi's "URL cifrada" option
does not apply to external portals: the redirect keeps `ap`, `id`, `ssid` in
clear text.

## Not implemented yet

- Other network controllers (MikroTik, ...).
- Local UniFi controller API (only the cloud connector).
- Uploading the logo file (the logo is a URL; the Portal cautivo section shows a
  preview).

Clearing the domain field and saving unpublishes the portal; the helper removes
its Nginx site and certificate on the next run.

## Languages (0.13.0, needs Core 0.10.0)

Every text the module shows (admin screens, errors, permissions and the captive-portal pages and the access-code
email that guests receive) is available in Spanish (source) and English: the code writes `tr("Texto en espanol")`
and the English catalog is `server/src/main/resources/modules/hotspot/i18n/en.json`. The portal pages follow the
guest's browser language (`Accept-Language`); the admin screens follow the user's language. Company data (portal title,
subtitle, consent text, footer, email subject, network and pass-source names), the company's own HTML templates,
the CSV export (headers and values stay in Spanish) and the MCP tools are not translated. Option values and ids the app
posts back never change with the language.

## Activity log (0.14.0, needs Core 0.12.0)

Every change made by staff or by the configuration is written to the company activity log
(`activity_log`, in the same transaction as the change): WiFi networks (create, edit, delete), the portal
settings and colors, the captive-portal templates, the integrations on and off, UniFi (console, site and API
key, masked), the revocation and restoration of user codes, the grants to networks of other companies, CSV
exports of the visitors' report, and the CRM check and the SMTP migration when they change a setting or an
expiry. Guest traffic (registrations, sessions that end on their own, the network guard's disconnects) is not
logged; the access history stays in `hotspot_accesses`. See `ACTIVITY_LOG_MODULE_GUIDE.md`.

## Form access: one code, one session (0.15.0, migration V014)

- The guest is a customer in Clientes from the moment the form is sent (an existing customer with that email is reused, untouched).
  A new one starts with email state "unverified" (Clientes 0.14.0, V012) and becomes "verified" when the emailed code is entered; a
  customer that was verified or had no state is never downgraded. The verification is logged as made by "Portal WiFi" (never the code).
  Without the Clientes columns the portal works as before, with no state.
- The emailed code is one session shared by up to 2 devices. It starts at the first device that enters it and lasts the network's access
  time; a second device that enters the same code (it opens the portal, sends the form with the same address, and types the code it got by
  email on the first device) ends at the same moment, for the minutes left (rounded up to a whole minute). A third device is
  refused. The two slots are the primary key of `hotspot_code_devices` and the code's row is locked, so devices activating at the same time
  never make three.
- When the time is over the code cannot connect again, and the address cannot start a new session until the reconnection time of the network
  (a day by default) has passed, counted from the first activation; devices that joined do not move it. 0 means no wait.
- The code page never says whether an address already has a session: an address with a usable code gets the same page as a first submission
  (and no new email). The page carries no code id; the code typed is looked up among the newest codes of the submitted address.
- Wrong codes: one attempt is reserved atomically BEFORE the code is compared (a right code gives it back). Counters: 8 per (address, origin) in
  15 minutes, 1500 per origin in 15 minutes (a flood brake: guests of a venue share one NAT address), and 30 per address in an hour from
  anywhere. Reaching the last one does not lock the address: its unused codes expire and the count starts over, so the guest asks for a new
  code (the running session's code keeps working for the second device). The typed code is compared only with the address's valid codes, and
  a new send expires the previous unused code.
- Other brakes: 6 codes per hour per device and 12 per destination address, 1000 registrations and 2000 code/verify requests per origin in
  10 minutes, 2000 new customers per hour per origin, a company ceiling of new customers per hour (setting `newCustomersPerHour`, 300 by
  default): beyond it NEW addresses get "Intentalo mas tarde" (existing customers keep working) and users with *Configurar hotspot* get one
  notification per hour. 16 KB bodies.
- The email is marked verified only while the customer still has the address the code was sent to.
- `hotspot_my_wifi_code` is not declared read-only (it creates the user's code the first time): read-only agent tokens cannot call it.

## 0.15.1 (needs Core 0.14.0)

Confirmation card of the Core's in-app assistant (GLOBAL_AGENT.md): delete_network has a `preview` (the SSID). `list_user_codes` (declared read only) no longer writes: it reads the users' codes and WiFi-access state as they are instead of creating a missing Core code or `hotspot_user_codes` row; same answer as before (a user with no code yet shows "sin codigo" in this tool only). Nothing changes for people: the screen, `my_wifi_code` and the portal create codes and rows exactly as before.

## 0.15.2 (needs Core 0.14.0)

Review fixes of the Core's in-app assistant: `update_settings` (visitor redirect, text of the code mail, portal address and texts),
`set_integration`, `unifi_choose_console` and `unifi_choose_site` are marked `outbound` and have a `preview` that says in plain words what
changes and where the portal sends visitors' authorizations (settings before -> after, the console and site, the controller that is
replaced). The previews read the saved settings only: they never ask UniFi anything.

## 0.16.0 (needs Core 0.15.0)

The portal uses the Core's HTTP helpers (`server.http`): `ClientAddresses` for the address of the guest and `receiveBoundedBytesOr413` for the
form (same 413 answers as before). The address behind the proxy is now trimmed and limited to IP characters, and a proxy on `::1` is also
trusted; nothing changes behind the shipped Nginx. The grouping of addresses in the stored limits (`ipGroup`) is unchanged. Needs Core 0.15.0
(`server.http`), so `minCoreVersion` is now 0.15.0.

## 0.17.0 (needs Core 0.17.0): the controller leaves the module

Coordinated release (BOUNDARY_CLEANUP.md, L7 and L8). The module no longer has code, screens, steps or tools of UniFi: they are in the
`unifi` extension 2.0.0, which needs hotspot 0.17.0. The columns, the setting keys, the screens and the tool names do not change.

- **`hotspot.api`** (`HotspotApiBoundaryTest`: the extensions of the hotspot import only this package; `HotspotApiSurfaceTest` freezes its signatures in `api-surface.txt`). It holds `NetworkController`, `NetworkControllerProvider`, `HotspotControllerHost`, the settings fields the controller
  declares (`ControllerSettingField`, each one a column `<id>_...` of `hotspot_settings` and a form key), the console/site picker steps and the
  models. The module checks every call to the controller with a guard: a controller that fails or does not link is logged and the portal keeps answering.
- **Duplicating a company** copies only the module's own columns (`SettingsTable.copyOnly`), so the controller's console, site and API key are never
  inherited, with or without the extension installed.
- **Without the extension**: the *settings* screen shows a notice instead of the connection card, saving does not fail, and the three `unifi` tools
  are not offered. The 1.x extension is refused (`extensionApiSince` is 0.17.0).
- **What stays here on purpose** (closed list, `BoundaryExceptions`, checked by `PackageBoundaryTest`): the `unifi_message` column of `hotspot_accesses` (`ControllerMessageColumn`; the
  schema keeps its historic name) and two help texts that say "UniFi" in `HotspotScreens` ("(UniFi u otro)" and "UniFi Fabric"): changing them would change
  visible text, so they stay.

## 0.18.0 (needs Core 0.17.0): secrets of the network controller sealed at rest

The API key of the network controller (UniFi's `unifi_api_key`) was stored in plain text. Now every `settingFields` entry that the extension
declares with `secret = true` is sealed by the hotspot with the data key of the company (`SecretBox`, `BMS_MASTER_KEY`), in the **same column**
(no SQL migration). The hotspot does not name UniFi; the extension needs no code of its own to seal or open (`unifi` 2.1.0 only raises its
`minModuleVersion` to 0.18.0, and 2.0.0 keeps working on this hotspot).

- **Format**: `enc:v1:<base64>` (the format of `SecretBox`, also used by the CRM and monday), so it cannot be confused with a plain key.
- **Save** (`HotspotSettingsRepository.save`): a secret is sealed before it is written; a plain value saved before is re-sealed on the next save.
  Without the master key a new secret is refused with a clear message (nothing is saved in plain text); an unchanged plain one stays as it is.
- **Read** (`load`): a sealed value is opened; a plain value (saved before 0.18.0) is used as it is. The controller receives the opened value
  only inside `ControllerSettings`, whose text never shows values. A sealed value that cannot be opened (no master key, or another one) fails
  closed: the controller reads it as empty (the portal does not authorize, the settings form shows a notice instead of the key, and the log says
  so without the value, at most every five minutes), and a save of other settings writes the stored sealed value back instead of erasing it.
- **One-time pass**: the job `secrets-seal` (every 5 minutes, idempotent, nothing to do once sealed) seals what is still in plain text. It does
  nothing without the master key and never stops the module if it fails (it logs the error class, not the value).
- **Never shown**: not in screens (the form shows the mask or empty), agent tools, the activity log (masked), `toString` or error messages.
  A duplicated company still does not copy it (`copyOnly`).
- **Rolling back to 0.17.0** reads the column as it is: a key already sealed is not a valid key for UniFi, so the portal stops authorizing until
  the key is typed again in *Configuracion*. Plain keys keep working. `hotspot.api` only changed in documentation (`extensionApiSince` stays 0.17.0).
- **A typed value that already starts with `enc:v1:` is refused** when it is typed (`merge`, before the domain or anything else is saved): the
  form, the agent tool and `HotspotHost.store` of an extension all go through it, and `save` checks it again. The form and the tool turn a
  refused save into a message (never a 500) and, if the domain had been registered already, put the previous one back. The answer of a failed
  form never sends the typed key back.
- **Another master key** (`BMS_MASTER_KEY` that does not open the company data key): a plain key saved before is kept as it is so other
  settings still save; a new key is refused with a clear message.
- **Older copies keep the plain key.** Backups, WAL and dead tuples from before 0.18.0 still hold it: rotate the key in UniFi if it ever lived
  in plain text. A controller whose extension is no longer linked is not sealed by `secrets-seal` (it only knows the linked ones' columns).
- The jobs `secrets-seal`, `code-sessions` and `network-guard` wait until `routes()` has handed the hotspot its secret box (they start earlier).

## 0.19.0 (needs Core 0.20.0): a summary for the main view

`HotspotServerModule.summaries` (`HotspotSummaries`) offers one summary to the main view of the app (`GET /home/summaries`), not shown by default and
needing `hotspot.reports.view`: **Personas que usaron el formulario gratuito**, the distinct emails that registered with the portal form (access mode
`formulario`, the free WiFi) in the **last 30 days** (counted by registration date, today included). The click opens *Visitantes* with `days=30` and
`access=formulario`, two new optional parameters of that screen that narrow the list to the same window and access mode (the list shows each
registration, so a person who registered twice appears twice there). Without them the screen is as before. No table or route changes.

## 0.19.1: shorter MCP tool texts

The descriptions, schemas and guide (`instructions`) of the MCP tools were shortened so the assistant sends less fixed text: shared rules (notices, confirmations, permissions) are said once in the module guide and properties no longer repeat their name or "optional". No change in behavior, tool names, properties or migrations.

## 0.19.2: safer access-code email

When the code goes out through the server's own mail relay (third level), the guest's name, which anyone can type in the portal, is cleaned before it enters the body: only letters, spaces, apostrophes and hyphens stay (no `.`, `/`, `:`, `@` or digits, 40 characters at most; "guest" if nothing is left), so the email cannot carry a link. With the company's SMTP the body is as before. If the server reached its mail limit the guest is told to wait and try again (the code is discarded) instead of being asked to check the address. The log no longer writes the guest's address. `HotspotMail.resolveSmtp` was removed (`HotspotMail.smtp` and `CompanyMail.resolveUsable` replace it).
