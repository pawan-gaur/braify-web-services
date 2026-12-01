package com.braify.feature.invoicing.service;

import com.braify.feature.audit.model.AuditLog;
import com.braify.feature.audit.service.AuditLogService;
import com.braify.feature.invoicing.model.OrgBillingProfile;
import com.braify.feature.invoicing.model.RateCard;
import com.braify.feature.organization.model.Organization;
import com.braify.feature.user.model.AppUser;
import com.braify.shared.SubscriptionPlan;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Default price lists per plan + currency, and per-organisation price lists. */
@Service
@RequiredArgsConstructor
public class RateCardService {

    private final MongoTemplate mongo;
    private final AuditLogService audit;

    /** The price list an org is billed with, and where it came from. */
    public record Effective(RateCard card, String source) {
        public static final String ORG = "ORG", PLAN_DEFAULT = "PLAN_DEFAULT", NONE = "NONE";
    }

    // ── Defaults ─────────────────────────────────────────────────────────────

    public List<RateCard> listDefaults() {
        return mongo.find(Query.query(Criteria.where("scope").is(RateCard.Scope.PLAN_DEFAULT))
                .with(Sort.by("plan", "currency")), RateCard.class);
    }

    public RateCard createDefault(RateCard in, AppUser by) {
        if (in.getPlan() == null) throw new IllegalArgumentException("Plan is required");
        RateCard c = copyPrices(in, new RateCard());
        c.setScope(RateCard.Scope.PLAN_DEFAULT);
        c.setPlan(in.getPlan());
        c.setOrgId(null);
        stamp(c, by, true);
        try {
            c = mongo.insert(c);
        } catch (DuplicateKeyException dup) {
            throw new IllegalStateException("A default price list for " + c.getPlan() + " in " + c.getCurrency() + " already exists");
        }
        log(c.getId(), "Default price list " + c.getPlan() + " " + c.getCurrency(), AuditLog.Action.CREATED, summary(c), by, null);
        return c;
    }

    public RateCard updateDefault(String id, RateCard in, AppUser by) {
        RateCard c = requireDefault(id);
        String oldCurrency = c.getCurrency();
        copyPrices(in, c);
        if (!c.getCurrency().equals(oldCurrency)) {
            assertNotOnlyCardFor(c.getPlan(), oldCurrency);
        }
        stamp(c, by, false);
        try {
            c = mongo.save(c);
        } catch (DuplicateKeyException dup) {
            throw new IllegalStateException("A default price list for " + c.getPlan() + " in " + c.getCurrency() + " already exists");
        }
        log(c.getId(), "Default price list " + c.getPlan() + " " + c.getCurrency(), AuditLog.Action.UPDATED, summary(c), by, null);
        return c;
    }

    public void deleteDefault(String id, AppUser by) {
        RateCard c = requireDefault(id);
        assertNotOnlyCardFor(c.getPlan(), c.getCurrency());
        mongo.remove(c);
        log(c.getId(), "Default price list " + c.getPlan() + " " + c.getCurrency(), AuditLog.Action.DELETED, Map.of(), by, null);
    }

    /** Refuse to remove the price list an invoice-billed org depends on. */
    private void assertNotOnlyCardFor(SubscriptionPlan plan, String currency) {
        for (OrgBillingProfile p : mongo.find(Query.query(Criteria.where("invoiceBilling").is(true).and("currency").is(currency)),
                OrgBillingProfile.class)) {
            if (orgCard(p.getOrgId()).isPresent()) continue;
            Organization org = mongo.findById(p.getOrgId(), Organization.class);
            if (org != null && org.getSubscriptionPlan() == plan) {
                throw new IllegalStateException("\"" + org.getName() + "\" is invoiced with this price list. "
                        + "Give it its own prices or turn off its invoice billing first.");
            }
        }
    }

    private RateCard requireDefault(String id) {
        RateCard c = mongo.findById(id, RateCard.class);
        if (c == null || c.getScope() != RateCard.Scope.PLAN_DEFAULT) throw new RuntimeException("Price list not found");
        return c;
    }

    public Optional<RateCard> defaultFor(SubscriptionPlan plan, String currency) {
        if (plan == null || currency == null) return Optional.empty();
        return Optional.ofNullable(mongo.findOne(Query.query(Criteria.where("scope").is(RateCard.Scope.PLAN_DEFAULT)
                .and("plan").is(plan).and("currency").is(currency)), RateCard.class));
    }

    // ── Per organisation ─────────────────────────────────────────────────────

    public Optional<RateCard> orgCard(String orgId) {
        return Optional.ofNullable(mongo.findOne(Query.query(Criteria.where("scope").is(RateCard.Scope.ORG)
                .and("orgId").is(orgId)), RateCard.class));
    }

    /** Org's own prices if it has them, else the default for its plan in its billing currency. */
    public Effective effective(String orgId, String currency) {
        Optional<RateCard> own = orgCard(orgId);
        if (own.isPresent()) return new Effective(own.get(), Effective.ORG);
        Organization org = mongo.findById(orgId, Organization.class);
        SubscriptionPlan plan = org != null && org.getSubscriptionPlan() != null ? org.getSubscriptionPlan() : SubscriptionPlan.FREE;
        return defaultFor(plan, currency).map(c -> new Effective(c, Effective.PLAN_DEFAULT))
                .orElse(new Effective(null, Effective.NONE));
    }

    public RateCard saveOrgCard(String orgId, RateCard in, String profileCurrency, AppUser by) {
        RateCard c = orgCard(orgId).orElseGet(RateCard::new);
        boolean created = c.getId() == null;
        copyPrices(in, c);
        if (profileCurrency != null && !profileCurrency.equals(c.getCurrency())) {
            throw new IllegalArgumentException("Prices must be in the organisation's billing currency (" + profileCurrency + ")");
        }
        c.setScope(RateCard.Scope.ORG);
        c.setOrgId(orgId);
        c.setPlan(null);
        stamp(c, by, created);
        c = mongo.save(c);
        log(orgId, "Organisation price list", created ? AuditLog.Action.CREATED : AuditLog.Action.UPDATED, summary(c), by, orgId);
        return c;
    }

    public void deleteOrgCard(String orgId, OrgBillingProfile profile, AppUser by) {
        RateCard c = orgCard(orgId).orElseThrow(() -> new RuntimeException("Organisation price list not found"));
        if (profile != null && profile.isInvoiceBilling()) {
            Organization org = mongo.findById(orgId, Organization.class);
            SubscriptionPlan plan = org != null ? org.getSubscriptionPlan() : null;
            if (defaultFor(plan, profile.getCurrency()).isEmpty()) {
                throw new IllegalStateException("There is no default price list for " + plan + " in " + profile.getCurrency()
                        + ", so this organisation would have no prices. Add one first, or turn off invoice billing.");
            }
        }
        mongo.remove(c);
        log(orgId, "Organisation price list", AuditLog.Action.DELETED, Map.of(), by, orgId);
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private static RateCard copyPrices(RateCard from, RateCard to) {
        RateCard v = RateCard.builder().currency(from.getCurrency()).monthlyFee(from.getMonthlyFee())
                .minimumMonthly(from.getMinimumMonthly()).metrics(from.getMetrics()).build();
        BillingValidation.rateCard(v);
        to.setCurrency(v.getCurrency());
        to.setMonthlyFee(v.getMonthlyFee());
        to.setMinimumMonthly(v.getMinimumMonthly());
        to.setMetrics(v.getMetrics());
        return to;
    }

    private static void stamp(RateCard c, AppUser by, boolean created) {
        LocalDateTime now = LocalDateTime.now();
        if (created || c.getCreatedAt() == null) c.setCreatedAt(now);
        c.setUpdatedAt(now);
        c.setUpdatedBy(by != null ? by.getEmail() : null);
    }

    private static Map<String, Object> summary(RateCard c) {
        return Map.of("currency", c.getCurrency(), "monthlyFee", c.getMonthlyFee().toPlainString(),
                "minimumMonthly", c.getMinimumMonthly() != null ? c.getMinimumMonthly().toPlainString() : "0",
                "metrics", c.getMetrics().keySet().toString());
    }

    private void log(String id, String name, AuditLog.Action action, Map<String, Object> changes, AppUser by, String orgId) {
        try {
            audit.log(id, name, action, AuditLog.ResourceType.ORGANIZATION, 0, changes, by != null ? by.getEmail() : "system", orgId);
        } catch (Exception ignored) { /* auditing never blocks a billing change */ }
    }
}
