# Braify Web Services — API flows

How to use the API end to end, from registering an organization to each feature. Every step names the request in the Postman collection (`Braify-API.postman_collection.json`); the full list of all 324 endpoints is in [API-ENDPOINTS.md](./API-ENDPOINTS.md).

## 1. Setup

1. Start the backend (`mvn spring-boot:run`, port 8080). Swagger UI is at `/swagger-ui` in non-prod profiles.
2. In Postman, import `Braify-API.postman_collection.json` and (optionally) `Braify-Local.postman_environment.json`.
3. Set three variables: `baseUrl` (default `http://localhost:8080`), `email`, `password`.
4. Run **03 · Authentication → Login**. Everything else then works without copying tokens by hand.

### How the collection handles auth and ids

| Variable | Set by | Used for |
|---|---|---|
| `accessToken` | Login, Login step 2, email-code verify, sign-up step 2, refresh | `Authorization: Bearer {{accessToken}}` on every non-public request (collection-level auth) |
| `userId`, `orgId` | Same requests (from `userId` / `organizationId`) | `{orgId}` path segments and bodies |
| `mfaToken` | Login, when the reply is `mfaRequired: true` | Login step 2 |
| `apiKey`, `apiKeyId` | Create API key | `X-API-Key` on folder 18 |
| `templateId`, `emailTemplateId`, `esignDocumentId`, `signatoryId`, `storedFileId`, `fileId`, `bulkEmailJobId`, `pdfBulkJobId`, `webhookId`, `onboardingRequestId`, `targetUserId`, … | The matching *create* request | Follow-up requests on the same resource |

Notes:

- The **refresh token** is an httpOnly cookie (`refresh_token`, path `/api/auth`). Postman's cookie jar stores and sends it, so **Refresh access token** needs no body.
- Template HTML uses `{{placeholder}}` syntax, the same as Postman variables. Postman sends an unresolved `{{name}}` as literal text, so the samples work; just don't create a Postman variable with the same name as a template placeholder.
- A platform admin has no organization, so `orgId` stays empty after a PA login. Set it by hand, or run **06 · Organizations → Create** (stores the new id).
- Sample bodies for less common requests are generated from the DTO classes: every field is present with a placeholder value. Remove what you don't need.

### Conventions

- **Roles:** `PLATFORM_ADMIN` (PA) > `ORG_ADMIN` (OA) > `ADMIN` (A) > `USER` (U). A PA sees every organization; everyone else is limited to their own.
- **Errors:** `{ "status": 400, "message": "…", "timestamp": "…" }`. 400 bad input · 401 no/expired session · 403 not allowed · 404 not found · 409 conflict · 429 quota exceeded · 5xx carries a `Reference: ERR-XXXXXX` (a support ticket is opened automatically).
- **Dates:** UTC, ISO-8601 (`2026-12-31T10:00:00Z`).
- **Files:** never sent as base64 in normal use. Upload once (`POST /api/storage/upload`), then pass the returned id.
- **Features:** an organization has some of `PDF_TEMPLATES`, `EMAIL_TEMPLATES`, `E_SIGN`, `FILE_STORAGE`. API keys are limited to the features they were created with.

---

## 2. Registration — getting an organization

There are two routes. Both end with an `ORG_ADMIN` who can log in.

### 2a. Instant self-serve sign-up (folder 02)

| # | Request | Endpoint | Result |
|---|---|---|---|
| 1 | Sign-up · is it open? | `GET /api/auth/signup/status` | `{ "open": true }`. If false, use route 2b. |
| 2 | Sign-up · step 1 | `POST /api/auth/signup/start` | Validates `email`, `firstName`, `organizationName`, `password` and emails a verification code. 409 if the email is already registered. |
| 3 | Sign-up · step 2 | `POST /api/auth/signup/complete` | Same body plus `code`. Creates the organization on the FREE plan and its ORG_ADMIN, and signs them in — the reply is the same as a login. |

After step 3 you are logged in (`accessToken`, `orgId` are stored).

### 2b. Onboarding request, approved by a platform admin (folder 02)

| # | Who | Request | Endpoint | Result |
|---|---|---|---|---|
| 1 | Applicant (public) | Submit onboarding request | `POST /api/onboarding` | Creates a `PENDING` request. Returns `{ success, message, id }`. |
| 2 | PA | Login | `POST /api/auth/login` | — |
| 3 | PA | Get all / Pending count / Get by id | `GET /api/onboarding`, `/count/pending`, `/{id}` | Review queue. Filter with `?status=PENDING`. |
| 4 | PA | Review request | `PUT /api/onboarding/{id}/review` | `action`: `APPROVE` (with `approvedFeatures`), `REJECT` or `INFO_REQUIRED` (with `note`). Approve creates the organization and an ORG_ADMIN and emails an invite; the other two email the applicant. |
| 5 | Applicant | Validate invite token → Accept invite | `GET /api/auth/validate-token?token=…`, `POST /api/auth/accept-invite` | The token comes from the link in the invite email. Sets the password. |
| 6 | Applicant | Login | `POST /api/auth/login` | Now an ORG_ADMIN. |

The first platform admin is created by the server itself on an empty database, from `SEED_ADMIN_EMAIL` / `SEED_ADMIN_PASSWORD`.

A platform admin can also create an organization directly: **06 · Organizations → Create**, then **05 · Users → Create** with `role: ORG_ADMIN` and that `organizationId`.

---

## 3. Authentication (folder 03)

### 3a. Password login

```
POST /api/auth/login   { email, password, deviceInfo? }
```

Three possible outcomes:

| Reply | Meaning | Next step |
|---|---|---|
| `token` present | Session issued. `refresh_token` cookie set. | Use the API. |
| `mfaRequired: true`, `mfaToken` | Password correct, second factor needed. No session yet. | `POST /api/auth/login/mfa` with `{ mfaToken, code }` (TOTP or a recovery code). |
| `token` present and `mustSetupMfa: true` (or `mustChangePassword: true`) | Session issued, but the user must enrol in MFA (or change password) before doing anything else. | MFA setup (3c) / change password (section 4). |

The response also carries `role`, `organizationId`, `features` and `accountType` (`USER`, or `SIGNER` for a signer-portal session that may only call `/api/signer/**`).

Repeated wrong passwords lock the account for a while (platform setting); an admin can clear it with `POST /api/users/{id}/unlock`.

### 3b. Staying signed in and signing out

| Request | Endpoint | Notes |
|---|---|---|
| Current user (me) | `GET /api/auth/me` | 401 when the access token has expired. |
| Refresh access token | `POST /api/auth/refresh` | Cookie only, no body. Rotates both tokens. 401 = session gone, log in again. |
| Logout | `POST /api/auth/logout` | Revokes the session immediately, clears the cookie. 204. |

Every access token is tied to a server-side session, so logout and session revocation take effect at once.

### 3c. MFA (TOTP)

Whether MFA applies is decided per organization (`PUT /api/organizations/{id}/mfa-policy`: `DISABLED`, `OPTIONAL`, `REQUIRED`).

| # | Request | Endpoint | Result |
|---|---|---|---|
| 1 | MFA · status | `GET /api/auth/mfa/status` | Whether the user is enrolled. |
| 2 | MFA · start setup | `POST /api/auth/mfa/setup` | `{ secret, otpauthUri, qrDataUri }` — scan in an authenticator app. |
| 3 | MFA · enable | `POST /api/auth/mfa/enable` `{ code }` | Confirms the first code; returns one-time recovery codes. |
| – | MFA · regenerate recovery codes | `POST /api/auth/mfa/recovery-codes/regenerate` `{ code }` | New set, old ones stop working. |
| – | MFA · disable | `POST /api/auth/mfa/disable` `{ code }` | Also ends the user's other sessions. |

An admin can reset a user's MFA with `POST /api/users/{id}/mfa/reset`.

### 3d. Email-code sign-in (no password)

| # | Request | Endpoint | Result |
|---|---|---|---|
| 1 | Email code · request | `POST /api/auth/otp/request` `{ email }` | Always 200 with the same message, whether or not the email exists. |
| 2 | Email code · verify | `POST /api/auth/otp/verify` `{ email, code }` | Same reply as login. External e-sign recipients get a `SIGNER` session for the signer portal (section 11c). |

### 3e. Invite and password reset

| Request | Endpoint | Notes |
|---|---|---|
| Validate invite / reset token | `GET /api/auth/validate-token?token=` | Returns `{ email, firstName, type }` where type is `INVITE` or `PASSWORD_RESET`. |
| Accept invite | `POST /api/auth/accept-invite` `{ token, password }` | For users created with an invite. |
| Forgot password | `POST /api/auth/forgot-password` `{ email }` | Always 200. |
| Reset password | `POST /api/auth/reset-password` `{ token, password }` | Also unlocks the account and ends all of the user's sessions. |

Passwords must meet the platform password policy (length, complexity, reuse) or the call returns 400.

---

## 4. Profile and sessions (folder 04)

| Goal | Endpoint |
|---|---|
| Read / edit my profile | `GET`, `PUT /api/profile/me` (`firstName`, `lastName`, `bio`) |
| Change my password | `PUT /api/profile/me/password` `{ currentPassword, newPassword }` |
| Set avatar | Upload with `POST /api/storage/upload?purpose=AVATAR`, then `POST /api/profile/me/avatar` `{ fileId }` |
| My activity and summary | `GET /api/profile/me/audit`, `GET /api/profile/me/summary` |
| List my sessions | `GET /api/sessions` |
| End one session / all others | `DELETE /api/sessions/{id}`, `DELETE /api/sessions/me/others` |

---

## 5. Users (folder 05) — PA / OA / A

| # | Request | Endpoint | Notes |
|---|---|---|---|
| 1 | Create | `POST /api/users` | `role`: `ORG_ADMIN`, `ADMIN` or `USER`. Leave `password` out and keep `sendInvite: true` to email an invite. Subject to the plan's user limit. |
| 2 | Invitee | Accept invite (3e) | Sets their password. |
| – | List / search / get / summary | `GET /api/users`, `/search?q=`, `/{id}`, `/{id}/summary` | |
| – | Update / delete | `PUT`, `DELETE /api/users/{id}` | |
| – | Enable / disable | `PUT /api/users/{id}/enable`, `/disable` | |
| – | Resend invite | `POST /api/users/{id}/resend-invite` | |
| – | Unlock, reset MFA, end sessions | `POST /api/users/{id}/unlock`, `/mfa/reset`, `/sessions/revoke` | |
| – | Hand over e-sign documents | `POST /api/users/{id}/transfer-esign` `{ toUserId }` | PA / OA only. Use before removing a user who owns documents. |

---

## 6. Organizations (folder 06) — PA only

| Goal | Endpoint |
|---|---|
| List / search / get | `GET /api/organizations`, `/search?q=`, `/{id}` |
| Create / update / delete | `POST`, `PUT`, `DELETE /api/organizations[/{id}]` |
| Enabled features | `GET`, `PUT /api/organizations/{id}/features` |
| MFA policy | `PUT /api/organizations/{id}/mfa-policy` |
| Plan | `GET`, `PUT /api/organizations/{id}/subscription` |

---

## 7. Organization settings (folder 07) — PA / OA

Do these once per organization, before using the features that depend on them.

| Setting | Endpoints | Needed for |
|---|---|---|
| Cloud storage config | `GET`, `PUT /api/organizations/{orgId}/cloud-config`, `POST …/test` | **E-sign and the file library** when the org uses its own bucket (AWS, Azure or GCP). Secrets are stored encrypted and masked in responses. |
| Branding | `GET`, `PUT /api/organizations/{orgId}/branding` | Logo (upload first, pass `logoFileId`), colours, sender name, and which roles may use which feature. |
| Email provider config | `GET`, `PUT …/email-config`, `POST …/email-config/test` | Sending through the org's own provider (Resend, SendGrid, Mailgun, SMTP). |
| Sending domain | `GET`, `POST`, `PUT`, `DELETE …/email-domain`, `POST …/verify`, `/refresh`, `/test` | Sending from the org's own domain: add it, publish the DNS records, verify. |
| SMS config | `GET`, `PUT …/sms-config`, `POST …/sms-config/test` | SMS notices (Twilio, Vonage, or a generic HTTP provider). |
| E-sign reminder policy | `GET`, `PUT …/esign-reminder-policy` | Automatic signer reminders. |
| Quota and usage | `GET …/quota/config`, `GET …/quota/usage?months=`; `PUT …/quota/config` is PA only | Limits and month-by-month usage. |
| API keys | `GET`, `POST …/api-keys`, `PATCH …/{keyId}/toggle`, `DELETE …/{keyId}`, `GET …/usage` | The external API (section 15). The plain key is shown **once**, on create. Also open to ADMIN. |
| Webhooks | `GET …/webhooks/event-types`, `GET`/`POST …/webhooks`, `PUT`/`DELETE …/{id}`, `POST …/{id}/rotate-secret`, `/test`, `GET …/{id}/deliveries`, `POST …/deliveries/{deliveryId}/retry` | Outgoing event notifications. The signing secret is shown once on create. Empty `events` = all events. |

---

## 8. Uploading files (folder 08)

All uploads share one flow:

1. `POST /api/storage/upload` — multipart `file` plus `purpose` (`ESIGN_SOURCE`, `BRANDING_LOGO`, `AVATAR`, `TEMPLATE_IMAGE`, `BULK_EMAIL_ATTACHMENT`, …). Returns a stored file with an `id` (saved as `storedFileId`).
2. Pass that id to the feature (`sourceFileId`, `logoFileId`, `fileId`, `uploadedPdfFileId`, …).
3. To read it back: `GET /api/storage/{fileId}` (metadata), `GET /api/storage/{fileId}/url` (short-lived download URL). Public assets such as logos are served from `GET /api/public/files/{fileId}`.

---

## 9. PDF templates and generation (folder 09) — feature `PDF_TEMPLATES`

| # | Request | Endpoint | Notes |
|---|---|---|---|
| 1 | Create template | `POST /api/templates` | `htmlContent` with `{{placeholders}}`, optional `cssContent`, page size, orientation, margins. Stores `templateId`. |
| 2 | Preview | `POST /api/preview-pdf` `{ templateId, data }` | Inline, watermarked PDF. No quota charge. |
| 3 | Generate | `POST /api/generate-pdf` `{ templateId, data, filename? }` | Returns the PDF as a download. Counts against the monthly document quota (429 when exhausted). In Postman use *Send and Download*. |
| – | List / get / update / delete | `GET /api/templates`, `/{id}`, `PUT`, `DELETE` | Delete is a soft delete. |
| – | Clone | `POST /api/templates/{id}/clone` `{ name }` | |
| – | Versions | `GET /api/templates/{id}/versions`, `/versions/{version}`, `POST …/restore` | Every save creates a version. |

Related:

- **Global placeholders** — `GET`, `POST`, `PUT`, `DELETE /api/global-placeholders`. Org-wide values (company name, logo…) merged into every PDF and email.
- **Bulk PDF jobs** — `POST /api/pdf/bulk-jobs` `{ templateId, rows[], filenamePattern?, label? }` starts a background job; poll `GET /api/pdf/bulk-jobs/{id}`, then `GET …/{id}/download` or `…/{id}/zip`.
- **AI assist** — `GET /api/ai/status`; `POST /api/ai/template-assist` (`context` PDF or EMAIL, `mode` REWRITE or INSERT); `POST /api/ai/template-from-document` (multipart `file`, `kind`, optional `instructions`) drafts a template from a .docx, .pdf, .html or .txt file. Nothing is saved — create the template with step 1.

---

## 10. Email templates and campaigns (folders 10 and 11) — feature `EMAIL_TEMPLATES`

### 10a. Single emails

| # | Request | Endpoint | Notes |
|---|---|---|---|
| 1 | Create email template | `POST /api/email-templates` | `subject`, `htmlContent`, optional `cssContent`. Stores `emailTemplateId`. |
| 2 | Send | `POST /api/email-templates/{id}/send` `{ to, subject?, placeholders }` | One recipient. |
| 3 | Check delivery | `GET /api/email-logs` | PA / OA. Filters: `category`, `status`, `search`, `dateFrom`, `dateTo`. |
| – | List / get / update / delete / clone / versions | Same shape as PDF templates | |
| – | System templates | `GET /api/email-templates/internal`, `POST …/{id}/reset-default` | The built-in mails (invite, reset, e-sign notices) can be customised and reset. |

### 10b. Bulk campaigns

| # | Request | Endpoint | Notes |
|---|---|---|---|
| 1 | Create job | `POST /api/bulk-email/jobs` | `emailTemplateId`, `rows[]` (one object per recipient), `emailColumn`, `columnMapping` (placeholder → column). Optional `scheduledAt`, CC columns, and an attachment (`attachmentType`: `NONE`, `UPLOAD`, `PDF_TEMPLATE`, `EXTERNAL_API`, `EXCEL_SHEET`). Stores `bulkEmailJobId`. |
| 2 | Watch progress | `GET /api/bulk-email/jobs/{id}/status` | Poll until `COMPLETED`, `PARTIAL` or `FAILED`. |
| 3 | Results | `GET …/{id}`, `…/{id}/recipients?filter=&search=`, `…/{id}/analytics`, `…/{id}/audit` | |
| – | Fix-ups | `POST …/{id}/resend` (failed), `…/{id}/retry-pending`, `…/{id}/cancel` | |
| – | Follow-up campaign | `POST …/{id}/resend-segment?segment=UNOPENED\|UNCLICKED` | Creates a new job for people who didn't open or click. |
| – | Suppression list | `GET`, `POST`, `DELETE /api/bulk-email/suppressions` | Addresses that must never be mailed. |

The tracking endpoints (`/api/track/o|c|u/{token}`) are opened by recipients' mail clients — open pixel, click redirect, unsubscribe. They are in the collection for completeness.

---

## 11. E-sign (folder 12) — feature `E_SIGN`

### 11a. Creator: send a document for signature

| # | Request | Endpoint | Notes |
|---|---|---|---|
| 1 | (Upload source) | `POST /api/storage/upload?purpose=ESIGN_SOURCE` | Only for `sourceType: UPLOAD`. |
| 2 | Create document | `POST /api/esign/documents` | `sourceType` `TEMPLATE` (+ `templateId`) or `UPLOAD` (+ `sourceFileId`); `signatories[]`; `signingMode` `PARALLEL` or `SEQUENTIAL`. Status `DRAFT`. Stores `esignDocumentId` and the first `signatoryId`. |
| 3 | Place fields | `PUT /api/esign/documents/{id}/fields` | Array of fields: `page`, `x`, `y`, `width`, `height`, `fieldType` (`SIGNATURE`, `INITIALS`, `DATE`, `TEXT`, `STAMP`, `CHECKBOX`), `signatoryId`. |
| 4 | Send | `POST /api/esign/documents/{id}/send?tokenValidDays=` | Emails each signer a link. Counts against the e-sign quota. |
| 5 | Track | `GET /api/esign/documents/{id}`, `…/{id}/audit` | Status moves `PENDING` → `IN_REVIEW` → `PARTIALLY_SIGNED` → `COMPLETED`. |
| 6 | Download | `GET …/{id}/signed-pdf`, `…/{id}/source-pdf`, `…/{id}/attachments` | |

While a document is out:

| Goal | Endpoint |
|---|---|
| Remind / resend / extend an expired link | `POST …/{id}/remind`, `…/{id}/resend`, `…/{id}/reactivate`, `…/{id}/signatories/{signatoryId}/resend` |
| Turn automatic reminders on or off | `PUT …/{id}/reminders?enabled=` |
| Take a signer off / put them back | `POST …/{id}/signatories/{signatoryId}/remove` `{ reason? }`, `…/restore` |
| Cancel | `POST …/{id}/cancel` |
| Re-send the completed copy | `POST …/{id}/resend-copy`, `…/resend-copy/recipient?email=` |
| Revoke CC view links | `POST …/{id}/revoke-view-links` |
| Retry stamping the final PDF | `POST …/{id}/finalize` |

Also: `POST /api/esign/documents/render-source` (render a PDF template to use as the source), `GET /api/esign/contacts` (recipient autocomplete).

### 11b. Signer: the public signing link

The email link contains a token; that token in the path is the only credential (no `Authorization` header). Put it in `esignSignToken`.

| # | Request | Endpoint |
|---|---|---|
| 1 | Open the document | `GET /api/esign/sign/{token}` |
| 2 | Get the PDF | `GET /api/esign/sign/{token}/source-pdf` |
| 3 | Give consent to sign electronically | `POST /api/esign/sign/{token}/consent` |
| 4 | Fill each field | `PUT /api/esign/sign/{token}/fields/{fieldId}` `{ signingMethod: DRAW\|TYPE\|UPLOAD, value }` |
| 5 | (Optional) upload supporting files | `POST /api/esign/sign/{token}/attachments` |
| 6 | Submit | `POST /api/esign/sign/{token}/submit` |
| – | Stop / restart reminders | `POST /api/esign/sign/{token}/unsubscribe`, `/resubscribe` |

When the last signer submits, the server stamps the PDF, stores it with its SHA-256 hash and emails the completed copy.

- **CC recipients** get a read-only link: `GET /api/esign/view/{token}`, `GET /api/esign/view/{token}/pdf`.
- **Anyone** can check a signed document: `GET /api/esign/verify/{id}`.
- SMS links are short codes resolved by `GET /api/s/{code}`.

### 11c. Signer portal (inbox)

For recipients who sign in (email code, section 3d) instead of using a one-off link. Braify users can use it too, for documents sent to their own email.

| Goal | Endpoint |
|---|---|
| Who am I | `GET /api/signer/me` |
| Verify my email | `POST /api/signer/verify-email/request`, `POST …/confirm` `{ code }` |
| Set a password | `PUT /api/signer/me/password` |
| My documents and counts | `GET /api/signer/documents?tab=ACTION`, `GET /api/signer/documents/counts` |
| Open one to sign / to view | `POST /api/signer/documents/{id}/sign-session`, `…/view-session` — returns a token for flow 11b |
| Download signed copy | `GET /api/signer/documents/{id}/signed-pdf` |

### 11d. Reusable templates and bulk sends

- **E-sign templates** — save a prepared document (fields and roles) with `POST /api/esign/templates/from-document/{docId}`, then start new documents from it with `POST /api/esign/templates/{id}/use` `{ title, signatories[] }`. Manage with `GET`, `PUT`, `DELETE /api/esign/templates[/{id}]`, preview with `GET …/{id}/pdf`.
- **Bulk** — `POST /api/esign/documents/bulk` creates many documents in one call. For client-driven bulk: `POST /api/esign/batches/init` → create documents with that `bulkBatchId` → `PATCH /api/esign/batches/{batchId}/finalize`; review with `GET /api/esign/batches`, `/{batchId}`, `/{batchId}/documents`.

---

## 12. File library (folder 13) — feature `FILE_STORAGE`

| # | Request | Endpoint | Notes |
|---|---|---|---|
| 1 | Upload | `POST /api/organizations/{orgId}/files/upload` | Multipart `file`; optional `folder`, `documentType`, `documentExpiryDate`, `description`, `tags`. Checked against the org's allowed types, size limit and storage quota. |
| 2 | List / search | `GET /api/organizations/{orgId}/files?keyword=&documentType=&status=&page=&size=` | |
| 3 | Details | `GET …/files/{fileId}` | |
| 4 | Download | `GET …/files/{fileId}/download` | Returns a short-lived URL. |
| 5 | Delete | `DELETE …/files/{fileId}` | PA / OA only. |

---

## 13. Template sharing between organizations (folder 14)

| # | Who | Request | Endpoint |
|---|---|---|---|
| 1 | OA of org A | Find the target org by an admin's email | `GET /api/sharing/target-org?email=` |
| 2 | OA of org A | Share | `POST /api/sharing` `{ templateId, templateType: TEMPLATE\|EMAIL_TEMPLATE, targetOrgId, permission: VIEW\|USE\|EDIT }` — `EDIT` gives the target org its own editable copy |
| 3 | Anyone in org B | See what was shared | `GET /api/sharing/received` |
| – | OA of org A | Review and revoke | `GET /api/sharing/sent`, `GET /api/sharing/template/{templateId}`, `DELETE /api/sharing/{id}` |

---

## 14. Dashboard, search, notifications, audit (folder 15)

| Goal | Endpoint |
|---|---|
| Dashboard numbers and trends | `GET /api/dashboard`, `GET /api/dashboard/analytics?days=` |
| Global search | `GET /api/search?q=` |
| Notifications | `GET /api/notifications?unreadOnly=&limit=`, `GET …/unread-count`, `POST …/{id}/read`, `POST …/read-all` |
| Audit trail | `GET /api/audit-logs` (filters: `resourceType`, `action`, `performedBy`, `from`, `to`, `orgId`), `…/resource/{resourceId}`, `…/stats`, `…/export` |
| Check the audit chain | `GET /api/audit-logs/verify` (PA) |

---

## 15. External API with an API key (folder 18)

For server-to-server use. No login, no cookies.

1. As PA / OA / ADMIN: **07 → API keys → Create** — `POST /api/organizations/{orgId}/api-keys` `{ name, allowedFeatures[], expiresAt? }`. The reply contains `plainKey` (`brfy_…`) once only; the collection stores it in `apiKey`.
2. Send it on every call: `X-API-Key: brfy_…`.

| Feature on the key | Endpoints |
|---|---|
| `PDF_TEMPLATES` | `GET /api/external/pdf/templates`, `POST /api/external/pdf/generate` `{ templateId, data }` |
| `EMAIL_TEMPLATES` | `GET /api/external/email/templates`, `POST /api/external/email/send` `{ templateId, to, subject?, data }` |
| `E_SIGN` | `GET /api/external/esign/documents` |
| `FILE_STORAGE` | `POST /api/external/files/{orgId}/upload`, `GET /api/external/files/{orgId}`, `GET /api/external/files/{orgId}/{fileId}/download` — `orgId` must be the key's own organization |

A key that lacks the feature, is disabled or has expired is refused. Calls count against the org's monthly API-call quota; usage is visible at `GET /api/organizations/{orgId}/api-keys/usage`.

---

## 16. Billing and invoices for an organization (folder 16)

| Goal | Endpoint | Who |
|---|---|---|
| What my plan allows | `GET /api/billing/entitlements` | Any user |
| Billing overview | `GET /api/billing` | PA / OA |
| Start a paid plan | `POST /api/billing/checkout` `{ plan: STARTER\|TEAM\|BUSINESS, interval: MONTH\|YEAR }` → `{ url }` (Stripe checkout) | OA |
| Manage card / cancel | `POST /api/billing/portal` → Stripe portal URL | OA |
| Billing details | `GET`, `PUT /api/billing-profile` | OA |
| My invoices and credit notes | `GET /api/my-invoices`, `…/{id}/pdf`, `…/{id}/usage.xlsx`, `GET /api/my-invoices/credit-notes`, `…/credit-notes/{id}/pdf` | OA |

Checkout and portal only work when Stripe is configured on the server.

---

## 17. Platform admin (folder 17) — PA only

| Area | Endpoints |
|---|---|
| Platform settings (password policy, lockout, sessions, sign-up) | `GET`, `PUT /api/platform/settings` |
| Platform default cloud / email / SMS config | `GET`, `PUT /api/platform/cloud-config`, `/email-config` (+ `/test`), `/sms-config` (+ `/test`) |
| Usage across organizations | `GET /api/admin/usage`, `GET /api/admin/api-keys`, `GET /api/admin/files` |
| Traffic report | `GET /api/platform/traffic/summary`, `/events`, `/export`; `POST /api/platform/traffic/import-history`, `/geoip/refresh` |
| Support tickets (auto-created from 5xx errors) | `GET /api/support-tickets`, `/summary`, `/assignees`, `/lookup?reference=ERR-…`, `/{id}`, `/{id}/occurrences`; `PATCH /{id}/status`, `/{id}/assignee`; `POST /{id}/notes` |
| Invoicing — setup | `GET`, `PUT /api/invoicing/settings`, `GET …/settings/preview.pdf`; rate cards `GET`, `POST`, `PUT`, `DELETE /api/invoicing/rate-cards`; per-org `GET`, `PUT /api/invoicing/orgs/{orgId}/profile`, `GET`, `PUT`, `DELETE …/rate-card`, `GET …/usage` |
| Invoicing — invoice lifecycle | Generate `POST /api/invoicing/invoices` `{ orgId, from, to }` → edit draft `PUT /{id}` / `POST /{id}/recalculate` → `POST /{id}/issue` → `POST /{id}/send` → record payments `POST /{id}/payments` (undo with `DELETE /{id}/payments/{paymentId}`) → or `POST /{id}/void`. Reminders: `POST /{id}/reminders`. Files: `GET /{id}/pdf`, `/{id}/usage.xlsx`. Lists: `GET /api/invoicing/invoices`, `/summary`, `/coverage`, `GET /api/invoicing/metrics` |
| Credit notes | `GET /api/invoicing/credit-notes`, `/{id}`, `/{id}/pdf`, `POST /{id}/send` |
| One-off maintenance | `GET`, `POST /api/admin/storage/migrate-legacy` (`?dryRun=`), `GET /api/bulk-email/migration/status`, `POST /api/bulk-email/migration/run` |

---

## 18. Endpoints called by third parties (folder 19)

Not for API consumers; listed so the collection covers every route.

| Endpoint | Caller |
|---|---|
| `POST /api/billing/webhook` | Stripe. Verified by the `Stripe-Signature` header; a hand-made request is rejected. |
| `POST /api/public/sms/inbound?key=` | SMS provider, for STOP / START replies. Disabled (404) until `SMS_INBOUND_KEY` is set. |

---

## Suggested first run in Postman

1. **Sign-up step 1 → step 2** (or **Login** with an existing account).
2. **09 → Templates → Create**, then **Generate**.
3. **10 → Templates → Create**, then **Send**.
4. **07 → API keys → Create**, then **18 → PDF generate**.
5. For e-sign: make sure storage is available for the org (**07 → Cloud storage config**), then **12 → Documents → Create → Place fields → Send**.
