package com.braify.shared;

/**
 * Subscription plan tiers and their default allowances; -1 means unlimited.
 * Platform Admins assign a plan via PUT /api/organizations/{id}/subscription; self-serve orgs get
 * one from Stripe. QuotaService copies these defaults into OrgQuotaConfig when a plan is assigned,
 * where a Platform Admin can override them. Prices live in {@code PlanPriceList}; the frontend
 * mirror is {@code src/utils/plans.js} — keep all three in sync (architecture/PRICING_PLAN.md).
 *
 * <p>Allowances are separate for PDFs and e-sign documents. {@link #PROFESSIONAL} (the old $29 Pro,
 * kept for existing customers) still uses one shared "documents" pool: its {@code defaultMaxEsignPerMonth}
 * is {@code null}.
 *
 * <p>Plans with {@code overage} never block at the allowance: usage continues up to
 * {@code allowance × OVERAGE_CAP_FACTOR} (a safety cap) and the extra is billed from the price list.
 */
public enum SubscriptionPlan {

    //            label            tier users incl  pdfs    esign   storageMb  api       sms    emails   overage selfServe
    FREE         ("Free",           0,   2,    2,   25,     5,      500L,      200,      0,     300,     false,  true),
    STARTER      ("Starter",        1,   2,    2,   200,    30,     5_120L,    2_000,    0,     3_000,   false,  true),
    TEAM         ("Team",           2,   -1,   5,   1_500,  150,    25_600L,   20_000,   500,   15_000,  true,   true),
    BUSINESS     ("Business",       3,   -1,   15,  7_500,  750,    102_400L,  150_000,  2_000, 75_000,  true,   true),
    /** Invoice-billed: no monthly fee, every unit charged (assigned by a Platform Admin). */
    PAY_AS_YOU_GO("Pay as you go",  2,   -1,   2,   0,      0,      0L,        0,        1_000, 0,       true,   false),
    ENTERPRISE   ("Enterprise",     4,   -1,   -1,  -1,     -1,     -1L,       -1,       -1,    -1,      false,  false),
    /** The original $29 Pro plan — kept for existing customers; not sold any more. */
    PROFESSIONAL ("Pro (legacy)",   2,   25,   25,  500,    null,   5_120L,    10_000,   500,   -1,      false,  false);

    /** Usage on an overage plan stops at this multiple of the allowance (protects against runaway API use). */
    public static final int OVERAGE_CAP_FACTOR = 5;

    /** Human-readable display label. */
    public final String label;

    /**
     * Feature tier: 0 Free, 1 Starter, 2 Team-level features (bulk, webhooks, SMS, sending domains),
     * 3 Business, 4 Enterprise.
     */
    public final int tier;

    /** Hard limit on active users (-1 = unlimited; extra users above {@link #includedUsers} are billed). */
    public final int defaultMaxUsers;

    /** Users included in the price (-1 = unlimited). */
    public final int includedUsers;

    /** PDFs generated per calendar month (on PROFESSIONAL: PDFs + e-sign documents together). */
    public final int defaultMaxDocsPerMonth;

    /** E-sign documents sent per calendar month; {@code null} = shares the documents pool (legacy). */
    public final Integer defaultMaxEsignPerMonth;

    /** Maximum storage in MB (-1 = unlimited). */
    public final long defaultMaxStorageMb;

    /** Maximum API calls per calendar month (-1 = unlimited). */
    public final int defaultMaxApiCallsPerMonth;

    /** Maximum outbound SMS per calendar month (-1 = unlimited). Always a hard cap; SMS needs tier ≥ 2. */
    public final int defaultMaxSmsPerMonth;

    /** Emails per calendar month included in the price (-1 = unlimited). Tracked, never blocks sending. */
    public final int defaultMaxEmailsPerMonth;

    /** Usage above the allowance continues and is billed (up to the safety cap). */
    public final boolean overage;

    /** Can be bought online (Stripe Checkout) / started as a trial. */
    public final boolean selfServe;

    SubscriptionPlan(String label, int tier, int defaultMaxUsers, int includedUsers,
                     int defaultMaxDocsPerMonth, Integer defaultMaxEsignPerMonth, long defaultMaxStorageMb,
                     int defaultMaxApiCallsPerMonth, int defaultMaxSmsPerMonth, int defaultMaxEmailsPerMonth,
                     boolean overage, boolean selfServe) {
        this.label                      = label;
        this.tier                       = tier;
        this.defaultMaxUsers            = defaultMaxUsers;
        this.includedUsers              = includedUsers;
        this.defaultMaxDocsPerMonth     = defaultMaxDocsPerMonth;
        this.defaultMaxEsignPerMonth    = defaultMaxEsignPerMonth;
        this.defaultMaxStorageMb        = defaultMaxStorageMb;
        this.defaultMaxApiCallsPerMonth = defaultMaxApiCallsPerMonth;
        this.defaultMaxSmsPerMonth      = defaultMaxSmsPerMonth;
        this.defaultMaxEmailsPerMonth   = defaultMaxEmailsPerMonth;
        this.overage                    = overage;
        this.selfServe                  = selfServe;
    }

    /** Bulk sending, webhooks, SMS reminders and own sending domains. */
    public boolean hasTeamFeatures() {
        return tier >= 2;
    }

    /** Emails carry a small "Try Braify free" line (Free plan only). */
    public boolean showsBraifyPromotion() {
        return this == FREE;
    }

    /** Returns true when the given usage value is within the limit for this plan. */
    public static boolean withinLimit(int limit, long current) {
        return limit == -1 || current < limit;
    }
}
