# Braify Web Services — endpoint catalogue

Generated from the controllers in `src/main/java` (324 endpoints, 64 controllers). Folder names match the Postman collection `Braify-API.postman_collection.json`.

Access: **Public** = no auth · **JWT** = any signed-in user · **PA** platform admin · **OA** org admin · **A** admin · **U** user · **S** signer-portal session · **API key** = `X-API-Key: brfy_…`.
Role checks come from `@PreAuthorize`; services add org-level checks (`assertOrgAccess`) on top, so a role listed here still only sees its own organization (PA sees all).

## 01 · Health & Public Assets

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/public/branding/{orgId}/logo` | Public | Get an organisation's logo image |
| GET | `/api/health` | Public | Liveness probe — 200 if the backend is up |
| GET | `/api/s/{code}` | Public | Resolve a short link |
| GET | `/api/public/files/{fileId}` | Public | Open a public file |
| POST | `/api/public/analytics/visit` | Public | Public website page view (beacon from braify.com pages) |

## 02 · Registration (Sign-up & Onboarding)

### Instant self-serve sign-up

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/auth/signup/status` | Public | Sign-up · is it open? |
| POST | `/api/auth/signup/start` | Public | Sign-up · step 1 (email me a code) |
| POST | `/api/auth/signup/complete` | Public | Sign-up · step 2 (verify code, create org) |

### Onboarding request (sales-assisted)

| Method | Path | Access | What it does |
|---|---|---|---|
| POST | `/api/onboarding` | Public | Submit onboarding request (public) |
| GET | `/api/onboarding` | JWT: PA | Get all |
| GET | `/api/onboarding/count/pending` | JWT: PA | Pending count |
| GET | `/api/onboarding/{id}` | JWT: PA | Get by id |
| PUT | `/api/onboarding/{id}/review` | JWT: PA | Review request (approve / reject / info required) |

## 03 · Authentication

### Login, refresh, logout

| Method | Path | Access | What it does |
|---|---|---|---|
| POST | `/api/auth/login` | Public | Login |
| POST | `/api/auth/login/mfa` | Public | Login · step 2 (MFA code) |
| GET | `/api/auth/me` | JWT | Current user (me) |
| POST | `/api/auth/refresh` | Public | Refresh access token |
| POST | `/api/auth/logout` | Public | Logout |

### MFA (TOTP) management

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/auth/mfa/status` | JWT | MFA · status |
| POST | `/api/auth/mfa/setup` | JWT | MFA · start setup (QR + secret) |
| POST | `/api/auth/mfa/enable` | JWT | MFA · enable (confirm code) |
| POST | `/api/auth/mfa/disable` | JWT | MFA · disable |
| POST | `/api/auth/mfa/recovery-codes/regenerate` | JWT | MFA · regenerate recovery codes |

### Email-code (OTP) sign-in

| Method | Path | Access | What it does |
|---|---|---|---|
| POST | `/api/auth/otp/request` | Public | Email code · request |
| POST | `/api/auth/otp/verify` | Public | Email code · verify and sign in |

### Invite & password reset

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/auth/validate-token` | Public | Validate invite / reset token |
| POST | `/api/auth/accept-invite` | Public | Accept invite (set password) |
| POST | `/api/auth/forgot-password` | Public | Forgot password (email reset link) |
| POST | `/api/auth/reset-password` | Public | Reset password |

## 04 · Profile & Sessions

### Sessions

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/sessions` | JWT | List · sessions |
| DELETE | `/api/sessions/{id}` | JWT | Revoke · sessions |
| DELETE | `/api/sessions/me/others` | JWT | Revoke others |

### My profile

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/profile/me` | JWT | Get profile |
| PUT | `/api/profile/me` | JWT | Update profile |
| PUT | `/api/profile/me/password` | JWT | Change password |
| POST | `/api/profile/me/avatar` | JWT | Upload avatar |
| GET | `/api/profile/me/summary` | JWT | My summary |
| GET | `/api/profile/me/audit` | JWT | My audit log |

## 05 · Users

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/users` | JWT: PA/OA/A | Get all |
| GET | `/api/users/search` | JWT: PA/OA/A | Search · users search |
| GET | `/api/users/{id}` | JWT: PA/OA/A | Get by id |
| GET | `/api/users/{id}/summary` | JWT: PA/OA/A | Summary · users summary |
| POST | `/api/users` | JWT: PA/OA/A | Create · users |
| PUT | `/api/users/{id}` | JWT: PA/OA/A | Update · users |
| DELETE | `/api/users/{id}` | JWT: PA/OA/A | Deactivate · users |
| PUT | `/api/users/{id}/enable` | JWT: PA/OA/A | Enable · users enable |
| PUT | `/api/users/{id}/disable` | JWT: PA/OA/A | Disable · users disable |
| POST | `/api/users/{id}/mfa/reset` | JWT: PA/OA/A | Reset mfa |
| POST | `/api/users/{id}/unlock` | JWT: PA/OA/A | Unlock · users unlock |
| POST | `/api/users/{id}/sessions/revoke` | JWT: PA/OA/A | Sign out everywhere |
| POST | `/api/users/{id}/transfer-esign` | JWT: PA/OA | Transfer esign |
| POST | `/api/users/{id}/resend-invite` | JWT: PA/OA/A | Resend invite |

## 06 · Organizations

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/organizations` | JWT: PA | List all organisations |
| GET | `/api/organizations/search` | JWT: PA | Search organisations |
| GET | `/api/organizations/{id}` | JWT: PA | Get organisation by ID |
| POST | `/api/organizations` | JWT: PA | Create organisation |
| PUT | `/api/organizations/{id}` | JWT: PA | Update organisation |
| DELETE | `/api/organizations/{id}` | JWT: PA | Soft-delete organisation |
| GET | `/api/organizations/{id}/features` | JWT: PA | Get enabled features |
| PUT | `/api/organizations/{id}/features` | JWT: PA | Replace enabled features |
| PUT | `/api/organizations/{id}/mfa-policy` | JWT: PA | Set organisation MFA policy |
| GET | `/api/organizations/{id}/subscription` | JWT: PA | Get subscription plan |
| PUT | `/api/organizations/{id}/subscription` | JWT: PA | Assign subscription plan |

## 07 · Organization Settings

### API keys

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/organizations/{orgId}/api-keys` | JWT: PA/OA/A | List API keys |
| POST | `/api/organizations/{orgId}/api-keys` | JWT: PA/OA/A | Create API key |
| DELETE | `/api/organizations/{orgId}/api-keys/{keyId}` | JWT: PA/OA/A | Revoke API key |
| PATCH | `/api/organizations/{orgId}/api-keys/{keyId}/toggle` | JWT: PA/OA/A | Toggle API key |
| GET | `/api/organizations/{orgId}/api-keys/usage` | JWT: PA/OA/A | Get API key usage |

### Branding

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/organizations/{orgId}/branding` | JWT: PA/OA | Get organisation settings |
| PUT | `/api/organizations/{orgId}/branding` | JWT: PA/OA | Update organisation settings |

### Cloud storage config

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/organizations/{orgId}/cloud-config` | JWT: PA/OA | Get cloud storage configuration |
| PUT | `/api/organizations/{orgId}/cloud-config` | JWT: PA/OA | Update cloud storage configuration |
| POST | `/api/organizations/{orgId}/cloud-config/test` | JWT: PA/OA | Test cloud storage connectivity |

### Email provider config

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/organizations/{orgId}/email-config` | JWT: PA/OA | Get email provider config for an organisation (secrets masked) |
| PUT | `/api/organizations/{orgId}/email-config` | JWT: PA/OA | Create or update the email provider config for an organisation |
| POST | `/api/organizations/{orgId}/email-config/test` | JWT: PA/OA | Send a test email using the org's effective (resolved) email config |

### Sending domain

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/organizations/{orgId}/email-domain` | JWT: PA/OA | The organisation's sending domain, its DNS records and whether it is in use |
| POST | `/api/organizations/{orgId}/email-domain` | JWT: PA/OA | Add a sending domain (returns the DNS records to publish) |
| PUT | `/api/organizations/{orgId}/email-domain` | JWT: PA/OA | Change the sender address / name / reply-to, or turn the domain on or off |
| POST | `/api/organizations/{orgId}/email-domain/verify` | JWT: PA/OA | Ask Resend to check the DNS records now |
| POST | `/api/organizations/{orgId}/email-domain/refresh` | JWT: PA/OA | Read the latest status from Resend |
| POST | `/api/organizations/{orgId}/email-domain/test` | JWT: PA/OA | Send a test email from the domain |
| DELETE | `/api/organizations/{orgId}/email-domain` | JWT: PA/OA | Remove the domain (emails go back to the Braify sender) |

### E-sign reminder policy

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/organizations/{orgId}/esign-reminder-policy` | JWT: PA/OA | Get the organisation's reminder policy |
| PUT | `/api/organizations/{orgId}/esign-reminder-policy` | JWT: PA/OA | Update the organisation's reminder policy |

### Quota & usage

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/organizations/{orgId}/quota/config` | JWT: PA/OA | Get quota configuration |
| PUT | `/api/organizations/{orgId}/quota/config` | JWT: PA | Override quota limits |
| GET | `/api/organizations/{orgId}/quota/usage` | JWT: PA/OA | Get usage history |

### SMS config

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/organizations/{orgId}/sms-config` | JWT: PA/OA | Get SMS provider config for an organisation (secrets masked) |
| PUT | `/api/organizations/{orgId}/sms-config` | JWT: PA/OA | Create or update the SMS provider config for an organisation |
| POST | `/api/organizations/{orgId}/sms-config/test` | JWT: PA/OA | Send a test SMS using the org's effective (resolved) SMS config |

### Webhooks

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/organizations/{orgId}/webhooks/event-types` | JWT: PA/OA | Subscribable event types |
| GET | `/api/organizations/{orgId}/webhooks` | JWT: PA/OA | List · organizations webhooks |
| POST | `/api/organizations/{orgId}/webhooks` | JWT: PA/OA | Create endpoint |
| PUT | `/api/organizations/{orgId}/webhooks/{id}` | JWT: PA/OA | Update · organizations webhooks |
| DELETE | `/api/organizations/{orgId}/webhooks/{id}` | JWT: PA/OA | Delete · organizations webhooks |
| POST | `/api/organizations/{orgId}/webhooks/{id}/rotate-secret` | JWT: PA/OA | Rotate the signing secret (returned once) |
| POST | `/api/organizations/{orgId}/webhooks/{id}/test` | JWT: PA/OA | Send a test (ping) event |
| GET | `/api/organizations/{orgId}/webhooks/{id}/deliveries` | JWT: PA/OA | Deliveries · webhooks deliveries |
| POST | `/api/organizations/{orgId}/webhooks/deliveries/{deliveryId}/retry` | JWT: PA/OA | Retry · deliveries retry |

## 08 · Storage (uploads)

| Method | Path | Access | What it does |
|---|---|---|---|
| POST | `/api/storage/upload` | JWT: PA/OA/A/U | Upload a file |
| GET | `/api/storage/{fileId}` | JWT: PA/OA/A/U | Get file metadata |
| GET | `/api/storage/{fileId}/url` | JWT: PA/OA/A/U | Get a pre-signed download URL |

## 09 · PDF Templates & Generation

### AI assist

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/ai/status` | JWT | Whether AI assist is configured and available |
| POST | `/api/ai/template-assist` | JWT | Apply a natural-language change to a PDF or email template |
| POST | `/api/ai/template-from-document` | JWT | Draft a PDF or email template from an uploaded document |

### Generate / preview

| Method | Path | Access | What it does |
|---|---|---|---|
| POST | `/api/generate-pdf` | JWT | Generate and download PDF |
| POST | `/api/preview-pdf` | JWT | Preview PDF (no quota charge, watermarked) |

### Templates

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/templates` | JWT | List all PDF templates |
| GET | `/api/templates/{id}` | JWT | Get PDF template by ID |
| POST | `/api/templates` | JWT | Create PDF template |
| PUT | `/api/templates/{id}` | JWT | Update PDF template |
| POST | `/api/templates/{id}/clone` | JWT | Clone a PDF template |
| DELETE | `/api/templates/{id}` | JWT | Soft-delete PDF template |
| GET | `/api/templates/{id}/versions` | JWT | List version history |
| GET | `/api/templates/{id}/versions/{version}` | JWT | Get a specific version snapshot |
| POST | `/api/templates/{id}/versions/{version}/restore` | JWT | Restore template to a previous version |

### Bulk PDF jobs

| Method | Path | Access | What it does |
|---|---|---|---|
| POST | `/api/pdf/bulk-jobs` | JWT | Start a bulk PDF job |
| GET | `/api/pdf/bulk-jobs` | JWT | List · pdf bulk-jobs |
| GET | `/api/pdf/bulk-jobs/{id}` | JWT | Get · pdf bulk-jobs |
| GET | `/api/pdf/bulk-jobs/{id}/download` | JWT | Download link |
| GET | `/api/pdf/bulk-jobs/{id}/zip` | JWT | ZIP (temporary copy — when it couldn't be saved to Files) |

### Global placeholders

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/global-placeholders` | JWT: PA/OA/A | List global placeholders for the caller's organisation |
| POST | `/api/global-placeholders` | JWT: PA/OA/A | Create a global placeholder |
| PUT | `/api/global-placeholders/{id}` | JWT: PA/OA/A | Update a global placeholder |
| DELETE | `/api/global-placeholders/{id}` | JWT: PA/OA/A | Delete a global placeholder |

## 10 · Email Templates

### Templates

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/email-templates` | JWT | List all email templates |
| GET | `/api/email-templates/internal` | JWT | List INTERNAL system templates |
| GET | `/api/email-templates/{id}` | JWT | Get email template by ID |
| POST | `/api/email-templates` | JWT | Create email template |
| PUT | `/api/email-templates/{id}` | JWT | Update email template |
| POST | `/api/email-templates/{id}/clone` | JWT | Clone an email template |
| POST | `/api/email-templates/{id}/reset-default` | JWT | Reset a system email template to its built-in default (Platform Admin) |
| DELETE | `/api/email-templates/{id}` | JWT | Soft-delete email template |
| POST | `/api/email-templates/{id}/send` | JWT | Send email using template |
| GET | `/api/email-templates/{id}/versions` | JWT | List email template version history |
| GET | `/api/email-templates/{id}/versions/{version}` | JWT | Get a specific email template version |
| POST | `/api/email-templates/{id}/versions/{version}/restore` | JWT | Restore email template to a previous version |

### Email logs

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/email-logs` | JWT: PA/OA | List email activity |

## 11 · Bulk Email Campaigns

### Jobs

| Method | Path | Access | What it does |
|---|---|---|---|
| POST | `/api/bulk-email/jobs` | JWT | Create and start bulk email job |
| GET | `/api/bulk-email/jobs` | JWT | List bulk email jobs (paginated) |
| GET | `/api/bulk-email/jobs/{id}` | JWT | Get job details |
| GET | `/api/bulk-email/jobs/{id}/recipients` | JWT | List a job's recipients (paginated) |
| POST | `/api/bulk-email/jobs/{id}/resend` | JWT | Resend failed rows |
| POST | `/api/bulk-email/jobs/{id}/retry-pending` | JWT | Retry pending rows from a cancelled job |
| POST | `/api/bulk-email/jobs/{id}/cancel` | JWT | Cancel a running job |
| GET | `/api/bulk-email/jobs/{id}/audit` | JWT | Get audit trail for a job |
| GET | `/api/bulk-email/jobs/{id}/status` | JWT | Get job summary counters |
| POST | `/api/bulk-email/jobs/{id}/resend-segment` | JWT | Send a follow-up to non-openers / non-clickers |
| GET | `/api/bulk-email/jobs/{id}/analytics` | JWT | Get campaign engagement analytics |

### Suppressions

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/bulk-email/suppressions` | JWT | List suppressed addresses for the caller's organisation |
| POST | `/api/bulk-email/suppressions` | JWT | Manually add an address to the suppression list (idempotent) |
| DELETE | `/api/bulk-email/suppressions/{id}` | JWT | Remove an address from the suppression list (re-allows emailing it) |

### Tracking (public, hit by mail clients)

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/track/o/{token}` | Public | Open · track o |
| GET | `/api/track/c/{token}` | Public | Click · track c |
| GET | `/api/track/u/{token}` | Public | Unsubscribe · track u |

## 12 · E-Sign

### Bulk batches

| Method | Path | Access | What it does |
|---|---|---|---|
| POST | `/api/esign/batches/init` | JWT | Initialise a bulk batch |
| PATCH | `/api/esign/batches/{batchId}/finalize` | JWT | Finalize a bulk batch |
| GET | `/api/esign/batches` | JWT | List my bulk batches (paginated) |
| GET | `/api/esign/batches/{batchId}` | JWT | Get bulk batch detail |
| GET | `/api/esign/batches/{batchId}/documents` | JWT | List documents in a batch (paginated) |

### Signing link (public, token)

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/esign/sign/{token}` | Public | Open document for signing |
| GET | `/api/esign/sign/{token}/source-pdf` | Public | Get source PDF for signing |
| PUT | `/api/esign/sign/{token}/fields/{fieldId}` | Public | Sign a single field |
| POST | `/api/esign/sign/{token}/submit` | Public | Submit completed document |
| POST | `/api/esign/sign/{token}/consent` | Public | Record consent to use electronic records & signatures |
| POST | `/api/esign/sign/{token}/unsubscribe` | Public | Unsubscribe from reminder emails for this document |
| POST | `/api/esign/sign/{token}/resubscribe` | Public | Re-enable reminder emails for this document |
| POST | `/api/esign/sign/{token}/attachments` | Public | Upload supporting document after signing |
| GET | `/api/esign/sign/{token}/attachments/{attachmentId}` | Public | Download a client-uploaded attachment |

### Contacts

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/esign/contacts` | JWT | List recipient suggestions for the caller's organisation |

### Documents (creator)

| Method | Path | Access | What it does |
|---|---|---|---|
| POST | `/api/esign/documents` | JWT | Create e-sign document |
| POST | `/api/esign/documents/render-source` | JWT | Render a PDF template into an e-sign source file |
| POST | `/api/esign/documents/bulk` | JWT | Bulk create and send e-sign documents |
| GET | `/api/esign/documents` | JWT | List my e-sign documents (paginated) |
| GET | `/api/esign/documents/{id}` | JWT | Get e-sign document detail |
| PUT | `/api/esign/documents/{id}/fields` | JWT | Save field placements |
| POST | `/api/esign/documents/{id}/send` | JWT | Send signing invitation |
| POST | `/api/esign/documents/{id}/finalize` | JWT | Finalize a signed document |
| POST | `/api/esign/documents/{id}/resend` | JWT | Resend signing invitation |
| POST | `/api/esign/documents/{id}/reactivate` | JWT | Reactivate an expired document |
| POST | `/api/esign/documents/{id}/signatories/{signatoryId}/resend` | JWT | Resend invitation to one signatory |
| POST | `/api/esign/documents/{id}/signatories/{signatoryId}/remove` | JWT | Remove a signatory who hasn't signed |
| POST | `/api/esign/documents/{id}/signatories/{signatoryId}/restore` | JWT | Restore a removed signatory (sends them a fresh signing link) |
| POST | `/api/esign/documents/{id}/remind` | JWT | Send a signing reminder now |
| PUT | `/api/esign/documents/{id}/reminders` | JWT | Toggle automatic reminders for a document |
| POST | `/api/esign/documents/{id}/resend-copy` | JWT | Resend the final signed copy |
| POST | `/api/esign/documents/{id}/resend-copy/recipient` | JWT | Resend the final signed copy to one recipient |
| POST | `/api/esign/documents/{id}/revoke-view-links` | JWT | Revoke view-only links |
| POST | `/api/esign/documents/{id}/cancel` | JWT | Cancel document |
| GET | `/api/esign/documents/{id}/audit` | JWT | Get e-sign audit trail |
| GET | `/api/esign/documents/{id}/source-pdf` | JWT | Get source PDF |
| GET | `/api/esign/documents/{id}/signed-pdf` | JWT | Download signed PDF |
| GET | `/api/esign/documents/{id}/attachments` | JWT | List client-uploaded attachments |
| GET | `/api/esign/documents/{id}/attachments/{attachmentId}` | JWT | Download a client-uploaded attachment |

### Reusable e-sign templates

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/esign/templates` | JWT | List the organisation's e-sign templates |
| GET | `/api/esign/templates/{id}` | JWT | Get a template (with its field layout) |
| GET | `/api/esign/templates/{id}/pdf` | JWT | Template PDF (for preview) |
| POST | `/api/esign/templates/from-document/{docId}` | JWT | Save a document as a template |
| PUT | `/api/esign/templates/{id}` | JWT | Update a template |
| DELETE | `/api/esign/templates/{id}` | JWT | Delete · esign templates |
| POST | `/api/esign/templates/{id}/use` | JWT | Create a DRAFT document from a template |

### Verify (public)

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/esign/verify/{id}` | Public | Verify signed document |

### View link (public, CC token)

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/esign/view/{token}` | Public | Open document for viewing |
| GET | `/api/esign/view/{token}/pdf` | Public | Get PDF for viewing |

### Signer portal / inbox

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/signer/me` | Signer / JWT | Current signer profile (signer-portal sessions) |
| POST | `/api/signer/verify-email/request` | Signer / JWT | Email a code to confirm the mailbox (Braify user sessions) |
| POST | `/api/signer/verify-email/confirm` | Signer / JWT | Confirm the mailbox with the emailed code |
| PUT | `/api/signer/me/password` | Signer / JWT | Set or change the signer-portal password |
| GET | `/api/signer/documents` | Signer / JWT | List inbox documents |
| GET | `/api/signer/documents/counts` | Signer / JWT | Per-tab document counts |
| POST | `/api/signer/documents/{id}/sign-session` | Signer / JWT | Start signing a document |
| POST | `/api/signer/documents/{id}/view-session` | Signer / JWT | View a document read-only |
| GET | `/api/signer/documents/{id}/signed-pdf` | Signer / JWT | Download the final signed PDF (completed documents only) |

## 13 · File Library

| Method | Path | Access | What it does |
|---|---|---|---|
| POST | `/api/organizations/{orgId}/files/upload` | JWT: PA/OA/A/U | Upload file |
| GET | `/api/organizations/{orgId}/files/{fileId}/download` | JWT: PA/OA/A/U | Get download URL |
| GET | `/api/organizations/{orgId}/files` | JWT: PA/OA/A/U | List files |
| GET | `/api/organizations/{orgId}/files/{fileId}` | JWT: PA/OA/A/U | Get file metadata |
| DELETE | `/api/organizations/{orgId}/files/{fileId}` | JWT: PA/OA | Delete file |

## 14 · Template Sharing

| Method | Path | Access | What it does |
|---|---|---|---|
| POST | `/api/sharing` | JWT: PA/OA | Share a template |
| GET | `/api/sharing/target-org` | JWT: PA/OA | Find the organisation to share with |
| DELETE | `/api/sharing/{id}` | JWT: PA/OA | Revoke a share |
| GET | `/api/sharing/received` | JWT | Templates shared with my org |
| GET | `/api/sharing/sent` | JWT: PA/OA | Templates my org has shared out |
| GET | `/api/sharing/template/{templateId}` | JWT: PA/OA | Active shares for a specific template |

## 15 · Dashboard, Search, Notifications & Audit

### Audit logs

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/audit-logs` | JWT | Get all |
| GET | `/api/audit-logs/resource/{resourceId}` | JWT | Get for resource |
| GET | `/api/audit-logs/stats` | JWT | Get stats |
| GET | `/api/audit-logs/verify` | JWT: PA | Verify integrity |
| GET | `/api/audit-logs/export` | JWT | Export csv |

### Dashboard

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/dashboard` | JWT | Get dashboard |
| GET | `/api/dashboard/analytics` | JWT | Get analytics |

### Notifications

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/notifications` | JWT: PA/OA/A/U | List · notifications |
| GET | `/api/notifications/unread-count` | JWT: PA/OA/A/U | Unread count |
| POST | `/api/notifications/{id}/read` | JWT: PA/OA/A/U | Read · notifications read |
| POST | `/api/notifications/read-all` | JWT: PA/OA/A/U | Read all |

### Search

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/search` | JWT: PA/OA/A/U | Search templates, email templates, e-sign documents, files and users |

## 16 · Billing & Invoices (organization)

### Subscription billing (Stripe)

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/billing/entitlements` | JWT: PA/OA/A/U | What the caller's plan allows (any signed-in Braify user) |
| GET | `/api/billing` | JWT: PA/OA | Billing summary for an organisation (ORG_ADMIN: own org; PLATFORM_ADMIN: ?orgId=) |
| POST | `/api/billing/checkout` | JWT: OA | Start Stripe Checkout for a plan |
| POST | `/api/billing/portal` | JWT: OA | Open the Stripe Customer Portal |

### Billing profile

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/billing-profile` | JWT: OA | Get your organisation's billing details |
| PUT | `/api/billing-profile` | JWT: OA | Update your organisation's bill-to details and billing emails |

### My invoices

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/my-invoices` | JWT: OA | Your organisation's issued invoices |
| GET | `/api/my-invoices/credit-notes` | JWT: OA | Your organisation's credit notes |
| GET | `/api/my-invoices/{id}/pdf` | JWT: OA | Download one of your invoices (PDF) |
| GET | `/api/my-invoices/{id}/usage.xlsx` | JWT: OA | Download the usage breakdown of one of your invoices (Excel) |
| GET | `/api/my-invoices/credit-notes/{id}/pdf` | JWT: OA | Download one of your credit notes (PDF) |

## 17 · Platform Admin

### API keys (all orgs)

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/admin/api-keys` | JWT: PA | List all API keys (all orgs) |

### Bulk-email migration

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/bulk-email/migration/status` | JWT: PA | Migration status |
| POST | `/api/bulk-email/migration/run` | JWT: PA | Re-run migration |

### Files (all orgs)

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/admin/files` | JWT: PA | List all files (admin) |

### Invoicing · credit notes

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/invoicing/credit-notes` | JWT: PA | List credit notes (optionally for one organisation) |
| GET | `/api/invoicing/credit-notes/{id}` | JWT: PA | Get a credit note |
| GET | `/api/invoicing/credit-notes/{id}/pdf` | JWT: PA | Download a credit note PDF |
| POST | `/api/invoicing/credit-notes/{id}/send` | JWT: PA | Email a credit note to the organisation's billing contacts again |

### Invoicing · invoices

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/invoicing/invoices` | JWT: PA | List invoices |
| GET | `/api/invoicing/invoices/summary` | JWT: PA | Outstanding and overdue balances per currency, drafts to review |
| GET | `/api/invoicing/invoices/coverage` | JWT: PA | Periods already invoiced for an organisation |
| POST | `/api/invoicing/invoices` | JWT: PA | Generate a draft invoice for a period (inclusive dates, UTC) |
| GET | `/api/invoicing/invoices/{id}` | JWT: PA | Get an invoice |
| POST | `/api/invoicing/invoices/{id}/recalculate` | JWT: PA | Recalculate a draft with current usage, prices and billing details |
| PUT | `/api/invoicing/invoices/{id}` | JWT: PA | Edit a draft: note, internal note and extra lines (fees, discounts, credits) |
| DELETE | `/api/invoicing/invoices/{id}` | JWT: PA | Delete a draft |
| POST | `/api/invoicing/invoices/{id}/issue` | JWT: PA | Issue a draft: assigns the number, locks it and (by default) emails it |
| POST | `/api/invoicing/invoices/{id}/send` | JWT: PA | Email an issued invoice to the organisation's billing contacts again |
| POST | `/api/invoicing/invoices/{id}/payments` | JWT: PA | Record a payment (partial allowed; never more than the balance) |
| DELETE | `/api/invoicing/invoices/{id}/payments/{paymentId}` | JWT: PA | Remove a payment recorded by mistake |
| POST | `/api/invoicing/invoices/{id}/reminders` | JWT: PA | Pause or resume automatic payment reminders for this invoice |
| POST | `/api/invoicing/invoices/{id}/void` | JWT: PA | Void an issued, unpaid invoice with a credit note (the period can then be invoiced again) |
| GET | `/api/invoicing/invoices/{id}/pdf` | JWT: PA | Download the invoice PDF (drafts are marked DRAFT) |
| GET | `/api/invoicing/invoices/{id}/usage.xlsx` | JWT: PA | Download the daily usage breakdown (Excel) |

### Invoicing · rate cards, orgs, settings

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/invoicing/metrics` | JWT: PA | Billable usage metrics |
| GET | `/api/invoicing/rate-cards` | JWT: PA | List default price lists (per plan and currency) |
| POST | `/api/invoicing/rate-cards` | JWT: PA | Create a default price list |
| PUT | `/api/invoicing/rate-cards/{id}` | JWT: PA | Update a default price list |
| DELETE | `/api/invoicing/rate-cards/{id}` | JWT: PA | Delete a default price list |
| GET | `/api/invoicing/orgs` | JWT: PA | Organisations with invoice billing on |
| GET | `/api/invoicing/orgs/{orgId}/profile` | JWT: PA | Get an organisation's billing settings |
| PUT | `/api/invoicing/orgs/{orgId}/profile` | JWT: PA | Update an organisation's billing settings (turn invoice billing on / off) |
| GET | `/api/invoicing/orgs/{orgId}/rate-card` | JWT: PA | The organisation's prices: its own, or the plan default in its currency |
| PUT | `/api/invoicing/orgs/{orgId}/rate-card` | JWT: PA | Set the organisation's own prices |
| DELETE | `/api/invoicing/orgs/{orgId}/rate-card` | JWT: PA | Remove the organisation's own prices (use the plan default again) |
| GET | `/api/invoicing/orgs/{orgId}/usage` | JWT: PA | Billable usage for a period (inclusive dates, UTC) |
| GET | `/api/invoicing/settings` | JWT: PA | Braify's seller details printed on invoices |
| GET | `/api/invoicing/settings/preview.pdf` | JWT: PA | A sample invoice with the current seller details and design |
| PUT | `/api/invoicing/settings` | JWT: PA | Update the seller details printed on invoices |

### Platform cloud config

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/platform/cloud-config` | JWT: PA | Get the platform default cloud storage config (credentials masked) |
| PUT | `/api/platform/cloud-config` | JWT: PA | Create or update the platform default cloud storage config |

### Platform email config

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/platform/email-config` | JWT: PA | Get the platform default email provider config (secrets masked) |
| PUT | `/api/platform/email-config` | JWT: PA | Create or update the platform default email provider config |
| POST | `/api/platform/email-config/test` | JWT: PA | Send a test email using the platform default email config |

### Platform settings

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/platform/settings` | JWT: PA | Get platform settings |
| PUT | `/api/platform/settings` | JWT: PA | Update platform settings |

### Platform SMS config

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/platform/sms-config` | JWT: PA | Get the platform default SMS provider config (secrets masked) |
| PUT | `/api/platform/sms-config` | JWT: PA | Create or update the platform default SMS provider config |
| POST | `/api/platform/sms-config/test` | JWT: PA | Send a test SMS using the platform default SMS config |

### Usage

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/admin/usage` | JWT: PA | Get usage for all organisations |

### Storage migration

| Method | Path | Access | What it does |
|---|---|---|---|
| POST | `/api/admin/storage/migrate-legacy` | JWT: PA | Start the legacy file migration |
| GET | `/api/admin/storage/migrate-legacy` | JWT: PA | Report of the current / last migration run |

### Support tickets

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/support-tickets` | JWT: PA | List support tickets |
| GET | `/api/support-tickets/summary` | JWT: PA | Ticket counts per status and functional areas |
| GET | `/api/support-tickets/assignees` | JWT: PA | Platform Admins a ticket can be assigned to |
| GET | `/api/support-tickets/lookup` | JWT: PA | Find the ticket for a reference code (ERR-XXXXXX) |
| GET | `/api/support-tickets/{id}` | JWT: PA | Get a support ticket |
| GET | `/api/support-tickets/{id}/occurrences` | JWT: PA | Occurrences of a ticket's error (last 90 days) |
| PATCH | `/api/support-tickets/{id}/status` | JWT: PA | Change a ticket's status |
| PATCH | `/api/support-tickets/{id}/assignee` | JWT: PA | Assign a ticket to a Platform Admin (null to unassign) |
| POST | `/api/support-tickets/{id}/notes` | JWT: PA | Add an internal note to a ticket |

### Traffic report

| Method | Path | Access | What it does |
|---|---|---|---|
| GET | `/api/platform/traffic/summary` | JWT: PA | Traffic summary: totals, per day, countries, regions, cities, devices, pages, referrers, orgs |
| GET | `/api/platform/traffic/events` | JWT: PA | Access events, newest first (paged) |
| GET | `/api/platform/traffic/export` | JWT: PA | Access events as CSV (newest first, up to 50,000 rows) |
| POST | `/api/platform/traffic/import-history` | JWT: PA | Import past sign-ins and signer actions (runs in the background; safe to repeat) |
| POST | `/api/platform/traffic/geoip/refresh` | JWT: PA | Download the latest GeoIP database now |

## 18 · External API (X-API-Key)

### PDF, email, e-sign

| Method | Path | Access | What it does |
|---|---|---|---|
| POST | `/api/external/pdf/generate` | API key | Generate PDF |
| GET | `/api/external/pdf/templates` | API key | List PDF templates |
| POST | `/api/external/email/send` | API key | Send email |
| GET | `/api/external/email/templates` | API key | List email templates |
| GET | `/api/external/esign/documents` | API key | List e-sign documents |

### Files

| Method | Path | Access | What it does |
|---|---|---|---|
| POST | `/api/external/files/{orgId}/upload` | API key | Upload file (API key) |
| GET | `/api/external/files/{orgId}/{fileId}/download` | API key | Get download URL (API key) |
| GET | `/api/external/files/{orgId}` | API key | List files (API key) |

## 19 · Inbound hooks (third-party callers)

| Method | Path | Access | What it does |
|---|---|---|---|
| POST | `/api/billing/webhook` | Public | Stripe webhook (public; verified by the Stripe-Signature header) |
| POST | `/api/public/sms/inbound` | Public | Inbound SMS (provider webhook) |
