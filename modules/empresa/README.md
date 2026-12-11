# Empresa Module

Status: implemented core module foundation.

Empresa owns company administration, company identity, tenant provisioning
and company-level configuration. It is part of Core and is always active for
server-owner and business-owner dashboards.

Company SMTP (Core 0.8.0): the outgoing mail server of a company lives in the
Core, not in any optional module. Table `company_mail_settings` in each tenant
database (tenant migration V007, a single row `id = 1`; the password is stored
sealed as `password_enc` with the company `SecretBox` and is never returned).
Routes for the business owner (or the server owner in the server workspace):

- `GET /companies/me/mail` returns `{host, port, username, from, security, passwordSet}`.
- `PUT /companies/me/mail` receives `{host, port, username, from, security, password}`
  (`password`: absent/null keeps the stored one, `""` deletes it, a value replaces it).
  It rejects ports outside `MailHostGuard.AllowedPorts` and private hosts with 400
  before saving. An empty `host` clears the configuration.

Modules read it with `CompanyMail.read(tenantConnection, secretBox)`, which returns
`SmtpSettings?` (always `trusted = false`; `MailSender` repeats the anti-SSRF check
when sending). `CompanyMail.load` / `CompanyMail.save` serve the routes.

Initial visibility rule:

- `server_owner` can see Empresa from the dashboard.
- `business_owner` can see Empresa from the dashboard.
- Other roles must not see Empresa in the dashboard.

Scope rules:

- `server_owner` can administer any company, install/remove server modules and
  enable/disable installed modules for any company.
- `business_owner` can administer only its own company profile, backups and
  company users/permissions inside its own tenant database.
- `business_owner` cannot install modules on the server or enable/disable
  modules for its company.
- `business_owner` can install, enable, disable and remove extensions for its
  own company, only for modules the server owner has already installed on the
  server. Extensions can also be applied to linked companies that share the same
  business owner (see `EXTENSIONS.md`).
- `server_owner` can install extensions in any company that has the required
  module, and can create or remove linked groups.

Implemented screens and routes cover company provisioning for `server_owner`,
company self-management and tenant users/permissions for `business_owner`, and
server module administration for `server_owner`.

## Languages

Bilingual Spanish/English since 0.2.0 (needs Core 0.10.0). Its only texts are the module name and description; the English catalog is `server/src/main/resources/modules/empresa/i18n/en.json`.

## AI assistant permission (0.4.0 to 0.5.2; removed in 0.6.0)

0.4.0 declared `empresa.assistant.use` ("Usar el asistente de IA"): which users of the company saw and used the Core's in-app
assistant. Since 0.6.0 (needs Core 0.27.0) the permission is gone: every active user of the company uses the assistant, and
its tools are only the ones that user's permissions allow (GLOBAL_AGENT.md). Core's tenant migration V030 deletes the
permission and its grants. The assistant itself (settings, conversations, tools) belongs to Core.

## 0.5.2: shorter MCP tool texts

The descriptions, schemas and guide (`instructions`) of the MCP tools were shortened so the assistant sends less fixed text: shared rules (notices, confirmations, permissions) are said once in the module guide and properties no longer repeat their name or "optional". No change in behavior, tool names, properties or migrations.

## 0.6.0: the assistant needs no permission

`empresa.assistant.use` is no longer declared (and its English texts are gone): with Core 0.27.0 every active user uses the
in-app assistant with the tools of their own permissions, and the business owner can still turn it off for the company.
Needs Core 0.27.0. No routes, tools or module migrations change.

## 0.7.0: permission to configure the printers of a device

Declares `empresa.printers.manage` ("Configurar las impresoras de este equipo", constant `PrintingIds.ManagePrinters` in
`core/.../PrintingContracts.kt`). The app keeps the printers of each device on the device itself, so the server has nothing to protect:
`GET /modules/print-targets` answers `canConfigure` from this permission (read live for the user, as for everyone) and the app shows
"Ajustes > Impresoras de este equipo" only when it is true. Without it the user prints with what is already configured but cannot change it.
The business owner holds it like every permission. Needs Core 0.29.0. No routes, tools or module migrations change.
