package com.tidymail.rules;

import com.fasterxml.jackson.databind.*;
import com.tidymail.entity.UserAccount;
import com.tidymail.repository.UserAccountRepository;
import com.tidymail.service.ProviderDeepLinkService;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@Service
public class AutomationRuleService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AutomationRuleService.class);
    private final RuleResults results;
    private final RuleStore store;
    private final UserAccountRepository accounts;
    private final ProviderDeepLinkService links;
    private final Map<String, RuleProvider> providers = new HashMap<>();
    private final ConcurrentHashMap<Long, Object> locks = new ConcurrentHashMap<>();

    public AutomationRuleService(RuleStore store, UserAccountRepository accounts, ProviderDeepLinkService links,
            List<RuleProvider> providers, RuleResults results) {
        this.results = results;
        this.store = store;
        this.accounts = accounts;
        this.links = links;
        providers.forEach(p -> this.providers.put(p.provider(), p));
    }

    private UserAccount account(long id) {
        return accounts.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Mailbox not found."));
    }

    private RuleProvider provider(UserAccount a) {
        var p = providers.get(a.getProvider());
        if (p == null)
            throw new IllegalStateException("Rules are unavailable for this provider.");
        return p;
    }

    public boolean permitted(UserAccount a) {
        var scope = provider(a).scope();
        return a.getScopes() != null && a.getScopes().stream()
                .anyMatch(s -> s.equals(scope) || s.equals("https://graph.microsoft.com/" + scope));
    }

    private void requirePermission(UserAccount a) {
        if (!permitted(a))
            RuleStore.conflict("Connect rule permissions first. Drafts and local previews remain available.");
    }

    private String inventoryFailure(RuleProvider provider, RuntimeException failure) {
        log.warn("Rule inventory read failed provider={} diagnostic={}", provider.provider(),
                com.tidymail.util.FailureDiagnostics.failureDiagnostic(failure));
        String mailbox = provider.provider().equals("google") ? "Gmail" : "Outlook";
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof com.tidymail.mail.CleanupProviderException rejected && rejected.status() == 429)
                return mailbox + " requests are temporarily rate limited. Wait a minute, then retry.";
            if (cause instanceof com.google.api.client.googleapis.json.GoogleJsonResponseException google) {
                String reason = com.tidymail.util.FailureDiagnostics.gmailReason(google.getDetails());
                if (google.getStatusCode() == 429 || reason.contains("LimitExceeded")
                        || reason.contains("quotaExceeded"))
                    return "Gmail requests are temporarily rate limited. Wait a minute, then retry.";
                if (google.getStatusCode() == 401 || reason.contains("insufficientPermissions")
                        || reason.contains("authError"))
                    return "Gmail could not authorize reading filters. Reconnect rule permissions, then retry.";
                if (google.getStatusCode() >= 500)
                    return "Gmail is temporarily unavailable. Retry shortly to check the current filters.";
            }
        }
        return mailbox + " rules could not be read. Retry to check the current rules.";
    }

    private <T> T serial(long account, Supplier<T> work) {
        synchronized (locks.computeIfAbsent(account, k -> new Object())) {
            return work.get();
        }
    }

    public Map<String, Object> page(long id, boolean refresh) {
        return serial(id, () -> {
            var a = account(id);
            var p = provider(a);
            List<RuleProvider.NativeRule> nativeRules = List.of();
            String error = "";
            if (permitted(a))
                try {
                    nativeRules = p.list(a);
                    if (refresh)
                        reconcile(a, p, nativeRules);
                } catch (RuntimeException e) {
                    error = inventoryFailure(p, e);
                }
            var result = new LinkedHashMap<String, Object>();
            result.put("rules", store.list(id));
            result.put("nativeRules", nativeRules);
            result.put("permission", permitted(a));
            result.put("provider", a.getProvider());
            result.put("settingsUrl", p.settingsUrl());
            result.put("error", error);
            result.put("account", id);
            result.put("email", a.getEmail());
            result.put("events", store.jdbc().queryForList(
                    "SELECT e.event,e.occurred_at,r.definition->>'name' name FROM automation_rule_events e JOIN automation_rules r ON r.id=e.rule_id WHERE e.account_id=:account ORDER BY e.id DESC LIMIT 20",
                    Map.of("account", id)));
            var bound = new HashSet<String>();
            store.list(id).forEach(r -> {
                if (r.remoteId() != null)
                    bound.add(r.remoteId());
            });
            result.put("bound", bound);
            return result;
        });
    }

    public UUID save(long account, UUID id, long version, RuleDefinition d) {
        return serial(account, () -> {
            if (id != null) {
                var r = store.get(account, id);
                if (r.version() != version)
                    RuleStore.conflict("The rule changed. Reload before saving.");
                if (r.state().equals("PAUSED") && r.remoteId() != null && r.pending() == null) {
                    if (r.definition().equals(d))
                        return id; // Review/resume an unchanged rule without replacing it.
                    manage(account, id, "remove");
                    if (!store.get(account, id).state().equals("REMOVED"))
                        RuleStore.conflict(
                                "Removing the paused native rule needs verification. Refresh before saving the replacement.");
                    UUID replacement = store.save(account, null, 0, d);
                    // Retain the original Outlook slot so editing does not silently append the rule
                    // after unrelated rules.
                    store.jdbc().update(
                            "UPDATE automation_rules SET remote_snapshot=CAST(:snapshot AS jsonb) WHERE id=:id AND account_id=:account",
                            Map.of("snapshot", store.encode(r.remoteSnapshot()), "id", replacement, "account",
                                    account));
                    return replacement;
                }
            }
            return store.save(account, id, version, d);
        });
    }

    public RuleStore.Saved get(long account, UUID id) {
        return store.get(account, id);
    }

    public Map<String, Object> results(long account, UUID id) {
        return serial(account, () -> {
            var r = store.get(account, id);
            var a = account(account);
            if (r.definition().organize())
                results.observe(a, provider(a), r, false);
            return results.summary(r);
        });
    }

    public void refreshResults(long account, UUID id) {
        serial(account, () -> {
            var a = account(account);
            requirePermission(a);
            var r = store.get(account, id);
            results.observe(a, provider(a), r, true);
            return null;
        });
    }

    private List<String> protectedSenders(long account, RuleDefinition d) {
        String provider = account(account).getProvider();
        return store.jdbc().queryForList(
                "SELECT sender_address FROM protected_senders WHERE account_id=:account ORDER BY sender_address",
                Map.of("account", account), String.class)
                .stream().filter(sender -> d.matchesSender(sender, provider)).toList();
    }

    private String senderPredicate(UserAccount a, RuleDefinition d, List<String> entries, Map<String, Object> params,
            String prefix) {
        String address = "lower(COALESCE(dashboard_from_address,from_address,''))";
        var exact = new ArrayList<String>();
        var clauses = new ArrayList<String>();
        boolean contains = d.hasDomains() && "microsoft".equals(a.getProvider());
        for (String entry : entries) {
            if (entry.startsWith("@") || contains) {
                String key = prefix + clauses.size();
                params.put(key, entry);
                clauses.add("position(:" + key + " in " + address + ")>0");
            } else
                exact.add(entry);
        }
        if (!exact.isEmpty()) {
            params.put(prefix + "Exact", exact);
            clauses.add(address + " IN (:" + prefix + "Exact)");
        }
        return clauses.isEmpty() ? "false" : "(" + String.join(" OR ", clauses) + ")";
    }

    private String localPhrasePredicate(List<String> phrases, String prefix, Map<String, Object> params) {
        var clauses = new ArrayList<String>();
        for (int i = 0; i < phrases.size(); i++) {
            String key = prefix + i;
            params.put(key, phrases.get(i).toLowerCase(Locale.ROOT));
            clauses.add("position(:" + key + " in lower(COALESCE(subject_header,'')))>0");
        }
        return clauses.isEmpty() ? "true" : "(" + String.join(" OR ", clauses) + ")";
    }

    public record Matching(String bucket, String senderPredicate, Map<String, Object> params, boolean deployable,
            String note) {
    }

    public Matching matching(long account, UUID ruleId) {
        var a = account(account);
        return matching(a, store.get(account, ruleId).definition());
    }

    public Matching matching(long account, UUID ruleId, List<String> entries) {
        var a = account(account);
        var d = store.get(account, ruleId).definition();
        var m = matching(a, d);
        if (entries.isEmpty())
            return m;
        if (!d.senders().containsAll(entries))
            RuleDefinition.fail("Choose sender entries already included in this rule.");
        return new Matching(
                m.bucket(), "(" + m.senderPredicate() + ") AND ("
                        + senderPredicate(a, d, entries, m.params(), "selectedSender") + ")",
                m.params(), m.deployable(), m.note());
    }

    private Matching matching(UserAccount a, RuleDefinition d) {
        var p = provider(a);
        var params = new HashMap<String, Object>();
        params.put("account", a.getId());
        params.put("senders", d.senders());
        params.put("subject", d.subject().toLowerCase(Locale.ROOT));
        params.put("except", d.exceptSubject().toLowerCase(Locale.ROOT));
        String senderPredicate = senderPredicate(a, d, d.senders(), params, "sender");
        boolean deployable = true;
        String matchingNote = "";
        String include = localPhrasePredicate(d.subjects(), "include", params),
                exclude = localPhrasePredicate(d.exceptions(), "exclude", params);
        String bucket = "CASE WHEN NOT (" + include + ") THEN 'other' WHEN "
                + (d.exceptions().isEmpty() ? "false" : exclude) + " THEN 'excluded' ELSE 'match' END";
        if (p instanceof GmailRuleProvider gmail
                && (d.hasDomains() || !d.subject().isEmpty() || !d.exceptSubject().isEmpty())) {
            try {
                var matches = gmail.matching(a, d);
                params.put("included", matches.included().isEmpty() ? List.of("__no_matches__") : matches.included());
                params.put("before",
                        matches.beforeException().isEmpty() ? List.of("__no_matches__") : matches.beforeException());
                bucket = "CASE WHEN provider_message_id IN (:included) THEN 'match' WHEN provider_message_id IN (:before) THEN 'excluded' ELSE 'other' END";
                if (d.hasDomains())
                    senderPredicate = "(" + senderPredicate + " OR provider_message_id IN (:before))";
                matchingNote = "Sender/domain and subject matches were checked with Gmail search. Only examples retained in TidyMail are shown.";
            } catch (RuntimeException unavailable) {
                deployable = false;
                matchingNote = "Gmail sender/domain or subject matching could not be verified. These are approximate local examples; native activation is unavailable until a fresh preview succeeds.";
            }
        } else if (!d.subject().isEmpty() || !d.exceptSubject().isEmpty())
            matchingNote = "Outlook subject conditions match text within the subject, ignoring case.";
        if ("microsoft".equals(a.getProvider()) && d.hasDomains())
            matchingNote = "Outlook uses sender address includes for all entries in a domain rule. Entries are alternatives; matching is text-based rather than a strict domain boundary. "
                    + matchingNote;
        return new Matching(bucket, senderPredicate, params, deployable, matchingNote);
    }

    public String destination(long account, UUID ruleId) {
        return results.destination(store.get(account, ruleId));
    }

    public record Interaction(String name, String action, List<RuleOverlap.Sender> senders, String reason,
            boolean uncertain,
            List<RuleOverlap.Condition> conditions, String remote, String fingerprint, String settingsUrl,
            String manageUrl,
            boolean checkable, boolean actionConflict, List<String> movableSenders, boolean lastSourceSender,
            boolean unrestrictedFrom,
            String outcome, List<RuleOverlap.Sender> confirmed, String moveRestriction) {
    }

    public record ConflictRow(String sender, List<Interaction> rules, boolean movable, String signature) {
    }

    private record SelectedMessage(String id, String sender, String subject) {
    }

    private List<SelectedMessage> selectedMessages(long account, List<UUID> selection, boolean validate) {
        if (selection.isEmpty())
            return List.of();
        if (selection.size() > 10000)
            RuleDefinition.fail("Review up to 10,000 individual emails at a time.");
        var distinct = selection.stream().distinct().toList();
        var messages = store.jdbc().query(
                """
                        SELECT provider_message_id,COALESCE(dashboard_from_address,from_address,'') sender,COALESCE(subject_header,'') subject
                        FROM message_metadata WHERE account_id=:account AND dashboard_message_id IN (:selection)
                        """,
                Map.of("account", account, "selection", distinct),
                (row, index) -> new SelectedMessage(row.getString(1), row.getString(2), row.getString(3)));
        if (validate && messages.size() != distinct.size())
            RuleStore.conflict(
                    "Some selected emails are no longer available in this mailbox. Return to the Inbox and select them again.");
        return messages;
    }

    public List<UUID> reviewSelection(long account, UUID id) {
        return store.reviewSelection(account, id);
    }

    public UUID save(long account, UUID id, long version, RuleDefinition d, List<UUID> selection) {
        return serial(account, () -> {
            var context = id == null ? selection : store.reviewSelection(account, id);
            if (id == null)
                selectedMessages(account, context, true);
            UUID saved = save(account, id, version, d);
            if (id == null || !saved.equals(id))
                store.reviewSelection(account, saved, context);
            return saved;
        });
    }

    private List<RuleProvider.NativeRule> interacting(RuleDefinition d, List<RuleProvider.NativeRule> inventory) {
        return inventory.stream().filter(RuleProvider.NativeRule::enabled)
                .filter(n -> RuleOverlap.assess(d, n).possible()).toList();
    }

    private List<String> movableSenders(RuleDefinition draft, RuleProvider.NativeRule existing) {
        var source = existing.compatible();
        if (source == null || !existing.raw().has("criteria") || existing.readOnly() || source.hasDomains())
            return List.of();
        return draft.senders().stream().filter(source.senders()::contains).toList();
    }

    private boolean editableSource(RuleProvider p, RuleStore.Saved saved, RuleProvider.NativeRule existing) {
        return saved == null || saved.pending() == null && saved.state().equals("ACTIVE")
                && saved.remoteSnapshot() != null && saved.remoteSnapshot().isObject()
                && p.behavior(existing.raw()).equals(p.behavior(saved.remoteSnapshot()))
                && saved.definition().senders().equals(existing.compatible().senders());
    }

    private List<Interaction> interactionSummaries(UserAccount a, RuleDefinition d, RuleStore.Saved draft,
            List<RuleProvider.NativeRule> inventory, List<SelectedMessage> messages,
            boolean coverageOnly, boolean checkSelected) {
        var p = provider(a);
        var managed = new HashMap<String, RuleStore.Saved>();
        for (var r : store.list(a.getId()))
            if (r.remoteId() != null)
                managed.put(r.remoteId(), r);
        String settings = links.accountPage(a.getProvider(), a.getEmail()).map(url -> url + "#settings/filters")
                .orElse(p.settingsUrl());
        int sequence = draft == null ? Integer.MAX_VALUE
                : draft.remoteSnapshot() == null ? Integer.MAX_VALUE
                        : draft.remoteSnapshot().path("sequence").asInt(Integer.MAX_VALUE);
        String destinationId = d.destinationId();
        if (d.organize() && destinationId.isBlank() && draft != null && d.destinationMode().equals("LEGACY"))
            destinationId = Objects.toString(results.destination(draft), "");
        final String resolvedDestination = destinationId;
        return interacting(d, inventory).stream().filter(n -> draft == null || !n.id().equals(draft.remoteId()))
                .map(n -> {
                    var saved = managed.get(n.id());
                    var overlap = RuleOverlap.assess(d, n);
                    String name = saved != null ? saved.definition().name()
                            : n.raw().has("criteria") ? "Gmail filter " + n.id() : n.name();
                    var decision = coverageOnly
                            ? new RuleOverlap.Decision(RuleOverlap.Outcome.POSSIBLE, overlap.reason())
                            : RuleOverlap.decide(d, n, a.getProvider(), sequence, resolvedDestination, false);
                    var evidence = checkSelected && decision.outcome() == RuleOverlap.Outcome.POSSIBLE
                            ? matchingSelection(a, d, n, messages)
                            : List.<SelectedMessage>of();
                    boolean confirmed = decision.outcome() == RuleOverlap.Outcome.CONFLICT;
                    if (!evidence.isEmpty())
                        decision = RuleOverlap.decide(d, n, a.getProvider(), sequence, resolvedDestination, true);
                    var confirmedSenders = confirmed ? overlap.senders()
                            : decision.outcome() == RuleOverlap.Outcome.CONFLICT
                                    ? d.senders().stream().filter(entry -> evidence.stream()
                                            .anyMatch(message -> RuleDefinition.matchesEntry(entry, message.sender(),
                                                    d.hasDomains() && p.provider().equals("microsoft"))))
                                            .map(entry -> overlap.senders().stream()
                                                    .filter(sender -> sender.address().equals(entry)).findFirst()
                                                    .orElse(new RuleOverlap.Sender(entry,
                                                            "Selected mail from this sender matches the existing rule’s conditions.")))
                                            .toList()
                                    : List.<RuleOverlap.Sender>of();
                    boolean conflict = decision.outcome() == RuleOverlap.Outcome.CONFLICT;
                    var movable = conflict && n.compatible() != null && editableSource(p, saved, n)
                            ? movableSenders(d, n)
                            : List.<String>of();
                    String restriction = !p.provider().equals("google")
                            ? "Open this Outlook rule to edit its sender conditions."
                            : n.readOnly() ? "This filter is read-only."
                                    : n.compatible() == null
                                            ? "This filter has conditions or actions that need editing in Gmail."
                                            : n.compatible().hasDomains()
                                                    ? "This filter uses a domain. Moving an address would require editing the domain in Gmail."
                                                    : "This filter needs a status check or uses a sender condition that cannot be removed individually.";
                    String action = saved != null && saved.remoteSnapshot() != null
                            && p.behavior(n.raw()).equals(p.behavior(saved.remoteSnapshot()))
                                    ? saved.definition().reviewAction(a.getProvider())
                                    : RuleOverlap.action(n, a.getProvider());
                    return new Interaction(name, action, overlap.senders(), decision.reason(), overlap.uncertain(),
                            RuleOverlap.conditions(n.raw()), n.id(), fingerprint(n.raw()), settings,
                            saved == null ? "" : "/rules/" + saved.id(),
                            p instanceof GmailRuleProvider, conflict, movable,
                            n.compatible() != null && n.compatible().senders().size() == 1,
                            n.raw().has("criteria") && n.raw().path("criteria").path("from").asText("").isBlank(),
                            decision.outcome().name(), confirmedSenders, restriction);
                }).toList();
    }

    private List<SelectedMessage> matchingSelection(UserAccount a, RuleDefinition draft, RuleProvider.NativeRule n,
            List<SelectedMessage> selected) {
        if (selected.isEmpty())
            return List.of();
        if (provider(a) instanceof GmailRuleProvider gmail) {
            try {
                var ids = gmail.matchingSelection(a, n.raw(), draft);
                return selected.stream().filter(message -> ids.contains(message.id())).toList();
            } catch (IllegalStateException unavailable) {
                return List.of();
            }
        }
        return selected.stream()
                .filter(message -> draft.matchesSender(message.sender(), a.getProvider())
                        && matchesSubject(draft, message.subject())
                        && RuleOverlap.matchesOutlook(n.raw(), message.sender(), message.subject()))
                .toList();
    }

    private boolean matchesSubject(RuleDefinition rule, String subject) {
        String value = subject.toLowerCase(Locale.ROOT);
        return (rule.subjects().isEmpty()
                || rule.subjects().stream().anyMatch(phrase -> value.contains(phrase.toLowerCase(Locale.ROOT))))
                && rule.exceptions().stream().noneMatch(phrase -> value.contains(phrase.toLowerCase(Locale.ROOT)));
    }

    private List<ConflictRow> conflictRows(RuleDefinition d, List<Interaction> interactions) {
        return d.senders().stream().map(sender -> {
            var rules = interactions.stream()
                    .filter(n -> n.confirmed().stream().anyMatch(s -> s.address().equals(sender)))
                    .sorted(Comparator.comparing(Interaction::remote)).toList();
            boolean movable = rules.stream().allMatch(n -> n.movableSenders().contains(sender));
            var effects = interactions.stream()
                    .filter(n -> n.uncertain() || n.senders().stream().anyMatch(match -> match.address().equals(sender))
                            || n.confirmed().stream().anyMatch(match -> match.address().equals(sender)))
                    .sorted(Comparator.comparing(Interaction::remote))
                    .map(n -> List.of(n.remote(), n.fingerprint(), n.manageUrl(), n.action(), n.outcome(),
                            n.movableSenders().contains(sender)))
                    .toList();
            return new ConflictRow(sender, rules, movable, fingerprint(List.of(d, effects)));
        }).filter(row -> !row.rules().isEmpty()).toList();
    }

    public Map<String, Object> coverage(long account, UUID id, RuleDefinition d, List<UUID> selection,
            boolean coverageOnly) {
        return serial(account, () -> {
            var a = account(account);
            var p = provider(a);
            var saved = id == null ? null : store.get(account, id);
            var messages = selectedMessages(account, saved == null ? selection : store.reviewSelection(account, id),
                    saved == null);
            String error = "";
            List<Interaction> interactions = List.of();
            if (permitted(a))
                try {
                    interactions = interactionSummaries(a, d, saved, p.list(a), messages, coverageOnly, true);
                } catch (RuntimeException unavailable) {
                    error = inventoryFailure(p, unavailable);
                }
            return Map.of("interactions", interactions, "rows", conflictRows(d, interactions), "permission",
                    permitted(a), "inventoryError", error);
        });
    }

    public Map<String, Object> preview(long id, UUID ruleId) {
        return serial(id, () -> {
            var r = store.get(id, ruleId);
            return previewDefinition(id, r, r.definition(), r.definition().senders(), true);
        });
    }

    private Map<String, Object> previewDefinition(long id, RuleStore.Saved r, RuleDefinition d,
            List<String> sampleSenders, boolean creation) {
        UUID ruleId = r.id();
        var a = account(id);
        var p = provider(a);
        var selection = creation ? store.reviewSelection(id, ruleId) : List.<UUID>of();
        var messages = selectedMessages(id, selection, false);
        var matching = matching(a, d);
        var params = matching.params();
        boolean deployable = matching.deployable();
        String matchingNote = matching.note(), bucket = matching.bucket();
        String samplePredicate = sampleSenders.equals(d.senders()) ? matching.senderPredicate()
                : senderPredicate(a, d, sampleSenders, params, "sample");
        if (!selection.isEmpty()) {
            params.put("selection", selection);
            samplePredicate = "(" + samplePredicate + ") AND dashboard_message_id IN (:selection)";
        }
        String source = """
                WITH evidence AS (
                  SELECT m.*,%s AS bucket
                  FROM message_metadata m WHERE m.account_id=:account
                  AND %s
                )
                """.formatted(bucket, samplePredicate);
        var counts = store.jdbc().queryForMap(source
                + "SELECT count(*) FILTER(WHERE bucket='match') matched,count(*) FILTER(WHERE bucket='excluded') excluded,count(*) FILTER(WHERE bucket='other') other,min(received_at) oldest,max(received_at) newest,max(last_synced_at) synced FROM evidence",
                params);
        var examples = store.jdbc().queryForList(source
                + "SELECT * FROM (SELECT provider_message_id,provider_thread_id,subject_header,received_at,outlook_web_link,bucket,COALESCE(dashboard_from_address,from_address) sender,row_number() OVER(PARTITION BY bucket ORDER BY received_at DESC NULLS LAST,id DESC) rn FROM evidence) sample WHERE rn<=10 ORDER BY bucket,rn",
                params);
        for (var e : examples) {
            String url = "";
            if ("google".equals(a.getProvider()))
                url = links.gmail(a.getProvider(), a.getEmail(), (String) e.get("provider_thread_id"),
                        (String) e.get("provider_message_id")).orElse("");
            else {
                String candidate = Objects.toString(e.get("outlook_web_link"), "");
                try {
                    var u = java.net.URI.create(candidate);
                    if ("https".equals(u.getScheme()) && Set
                            .of("outlook.live.com", "outlook.office.com", "outlook.office365.com").contains(u.getHost())
                            && u.getUserInfo() == null)
                        url = candidate;
                } catch (Exception ignored) {
                }
            }
            e.put("url", url);
        }
        List<RuleProvider.NativeRule> inventory = List.of();
        String inventoryHash = null, inventoryError = "";
        if (permitted(a))
            try {
                inventory = p.list(a);
                inventoryHash = inventoryFingerprint(p, inventory);
            } catch (RuntimeException e) {
                inventoryError = inventoryFailure(p, e) + " Retry the preview before creating this rule.";
            }
        var protectedAddresses = protectedSenders(id, d);
        var snapshot = new LinkedHashMap<String, Object>();
        snapshot.put("protected", protectedAddresses);
        snapshot.put("counts", counts);
        snapshot.put("definition", d);
        snapshot.put("originalState", r.state());
        // The preview records whether provider-specific subject matching was
        // successfully checked.
        snapshot.put("deployable", deployable);
        snapshot.put("creation", creation);
        snapshot.put("selection", selection);
        var interactions = interactionSummaries(a, d, r, inventory, messages, false, creation);
        var conflictRows = conflictRows(d, interactions);
        snapshot.put("conflictRows", conflictRows.stream().map(row -> List.of(row.sender(), row.signature())).toList());
        store.jdbc().update(
                "DELETE FROM automation_rule_previews WHERE account_id=:account AND expires_at<now()-interval '1 day'",
                Map.of("account", id));
        UUID preview = UUID.randomUUID();
        var sql = new HashMap<String, Object>();
        sql.put("id", preview);
        sql.put("rule", ruleId);
        sql.put("account", id);
        sql.put("version", r.version());
        sql.put("snapshot", store.encode(snapshot));
        sql.put("inventory", inventoryHash);
        store.jdbc().update(
                "INSERT INTO automation_rule_previews(id,rule_id,account_id,version,snapshot,inventory_hash) VALUES(:id,:rule,:account,:version,CAST(:snapshot AS jsonb),:inventory)",
                sql);
        var out = new LinkedHashMap<String, Object>();
        out.put("id", preview);
        out.put("rule", r);
        out.put("counts", counts);
        out.put("examples", examples);
        out.put("protected", protectedAddresses);
        out.put("interactions", interactions);
        out.put("permission", permitted(a));
        out.put("inventoryError", inventoryError);
        out.put("inventory", inventory);
        out.put("deployable", deployable);
        out.put("matchingNote", matchingNote);
        out.put("conflicts", interactions.stream().filter(Interaction::actionConflict).toList());
        out.put("rows", conflictRows);
        out.put("selectedScope", !selection.isEmpty());
        return out;
    }

    public record NativeInspection(String name, String action, List<RuleOverlap.Condition> conditions, String remote,
            String settingsUrl) {
    }

    public NativeInspection inspectNative(long account, String remote) {
        return serial(account, () -> {
            var a = account(account);
            requirePermission(a);
            var p = provider(a);
            var nativeRule = find(p.list(a), remote);
            if (nativeRule == null)
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "This rule is no longer in the mailbox.");
            String name = nativeRule.raw().has("criteria") ? "Gmail filter " + nativeRule.id() : nativeRule.name();
            String settings = links.accountPage(a.getProvider(), a.getEmail()).map(url -> url + "#settings/filters")
                    .orElse(p.settingsUrl());
            return new NativeInspection(name, RuleOverlap.action(nativeRule, a.getProvider()),
                    RuleOverlap.conditions(nativeRule.raw()), remote, settings);
        });
    }

    public Map<String, Object> checkInteraction(long account, UUID id, UUID preview, String remote,
            String expectedFingerprint) {
        return serial(account, () -> {
            var a = account(account);
            requirePermission(a);
            var current = store.get(account, id);
            if (!(provider(a) instanceof GmailRuleProvider))
                RuleStore.conflict(
                        "Full-condition checking is currently available for Gmail filters. Review this rule in Outlook settings.");
            var gmail = (GmailRuleProvider) provider(a);
            var rows = store.jdbc().queryForList(
                    "SELECT snapshot FROM automation_rule_previews WHERE id=:preview AND rule_id=:id AND account_id=:account AND version=:version AND expires_at>now()",
                    Map.of("preview", preview, "id", id, "account", account, "version", current.version()));
            if (rows.isEmpty())
                RuleStore.conflict(
                        "This review expired or the rule changed. Review the rule again before checking overlaps.");
            var snapshot = store.decode(rows.getFirst().get("snapshot").toString(), JsonNode.class);
            var d = store.decode(snapshot.path("definition").toString(), RuleDefinition.class);
            var existing = find(gmail.list(a), remote);
            if (existing == null || !existing.enabled() || !fingerprint(existing.raw()).equals(expectedFingerprint))
                RuleStore.conflict(
                        "The existing filter changed or is missing. Refresh the rule review before checking it.");
            var selection = snapshot.has("selection")
                    ? List.of(store.decode(snapshot.path("selection").toString(), UUID[].class))
                    : List.<UUID>of();
            boolean selectedScope = !selection.isEmpty();
            Set<String> matches;
            try {
                if (selectedScope) {
                    var nativeMatches = gmail.matchingSelection(a, existing.raw(), d);
                    matches = selectedMessages(account, selection, false).stream().map(SelectedMessage::id)
                            .filter(nativeMatches::contains).collect(java.util.stream.Collectors.toSet());
                } else
                    matches = gmail.matchingInbox(a, existing.raw(), d.senders());
            } catch (IllegalStateException unavailable) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "The full Gmail conditions could not be checked. No partial result is treated as verified. Review this filter in Gmail or try again.");
            }
            var params = new HashMap<String, Object>();
            params.put("account", account);
            String checkSenders = senderPredicate(a, d, d.senders(), params, "checkSender");
            params.put("ids", matches.isEmpty() ? Set.of("__no_matches__") : matches);
            var indexed = store.jdbc().queryForList(
                    "SELECT provider_message_id,COALESCE(dashboard_from_address,from_address) sender,subject_header,received_at,provider_thread_id FROM message_metadata WHERE account_id=:account AND provider_message_id IN (:ids) AND "
                            + checkSenders + " ORDER BY received_at DESC NULLS LAST,id DESC",
                    params);
            var senderRows = new ArrayList<Map<String, Object>>();
            for (String sender : d.senders()) {
                long count = indexed.stream()
                        .filter(m -> RuleDefinition.matchesEntry(sender, Objects.toString(m.get("sender"), ""), false))
                        .count();
                senderRows.add(Map.of("address", sender, "matches", count));
            }
            senderRows.sort(Comparator.<Map<String, Object>>comparingLong(m -> ((Number) m.get("matches")).longValue())
                    .reversed());
            var examples = new ArrayList<Map<String, Object>>();
            for (var m : indexed.stream().limit(5).toList())
                examples.add(Map.of("sender", m.get("sender"), "subject",
                        Objects.toString(m.get("subject_header"), "(no subject)"),
                        "url", links.gmail(a.getProvider(), a.getEmail(), (String) m.get("provider_thread_id"),
                                (String) m.get("provider_message_id")).orElse("")));
            String explanation = selectedScope
                    ? (matches.isEmpty()
                            ? "No selected emails matched both rules. The rules could still overlap on future mail."
                            : "These selected emails satisfy both sets of conditions.")
                    : matches.isEmpty()
                            ? "Gmail found no current Inbox messages from these addresses satisfying this filter’s full conditions. Sharing a sender condition alone does not establish a message match."
                            : "Gmail currently finds Inbox messages satisfying this filter’s conditions. That confirms a current match, not that this filter ran when they arrived. Gmail does not provide filter creation time or a per-message execution history here; the emails may predate the filter or have been restored to Inbox. The cause is not established.";
            return Map.ofEntries(Map.entry("checkedAt", Instant.now().toString()),
                    Map.entry("selectedAddresses", d.senders().size()),
                    Map.entry("hasDomains", d.hasDomains()), Map.entry("currentInboxMatches", matches.size()),
                    Map.entry("indexedMatches", indexed.size()),
                    Map.entry("unindexedMatches", Math.max(0, matches.size() - indexed.size())),
                    Map.entry("senders", senderRows), Map.entry("examples", examples),
                    Map.entry("explanation", explanation), Map.entry("selectedScope", selectedScope),
                    Map.entry("selectionCount", selection.size()));
        });
    }

    public record SourceChange(String remote, String fingerprint, String name, List<String> removed,
            List<String> remaining) {
    }

    public record ConflictPlan(RuleDefinition definition, List<SourceChange> sources, boolean reviewedInventory) {
    }

    private record Review(RuleStore.Saved draft, UserAccount account, RuleProvider provider, JsonNode snapshot,
            String inventoryHash, List<RuleProvider.NativeRule> inventory, List<SelectedMessage> messages) {
    }

    private Review loadReview(long account, UUID id, UUID preview) {
        var a = account(account);
        requirePermission(a);
        var r = store.get(account, id);
        var p = provider(a);
        if (!Set.of("DRAFT", "PAUSED").contains(r.state()) || r.pending() != null)
            RuleStore.conflict("Reload this rule before enabling it.");
        var rows = store.jdbc().queryForList("""
                SELECT snapshot,inventory_hash FROM automation_rule_previews
                WHERE id=:preview AND rule_id=:id AND account_id=:account AND version=:version AND expires_at>now()
                """, Map.of("preview", preview, "id", id, "account", account, "version", r.version()));
        if (rows.isEmpty())
            RuleStore.conflict("Preview expired or the rule changed. Preview it again.");
        var row = rows.getFirst();
        var snapshot = store.decode(row.get("snapshot").toString(), JsonNode.class);
        if (!snapshot.path("creation").asBoolean() || !snapshot.path("originalState").asText().equals(r.state())
                || !store.json().valueToTree(r.definition()).equals(snapshot.path("definition")))
            RuleStore.conflict("The draft changed. Review it again.");
        var selection = store.reviewSelection(account, id);
        if (!store.json().valueToTree(selection).equals(snapshot.path("selection")))
            RuleStore.conflict("The message selection changed. Review again.");
        var inventory = p.list(a);
        String hash = inventoryFingerprint(p, inventory);
        if (!Objects.equals(row.get("inventory_hash"), hash))
            RuleStore.conflict("Mailbox rules changed or were not checked. Preview again.");
        return new Review(r, a, p, snapshot, hash, inventory, selectedMessages(account, selection, false));
    }

    private List<Interaction> reviewInteractions(Review review, RuleDefinition definition) {
        return interactionSummaries(review.account(), definition, review.draft(), review.inventory(), review.messages(),
                false, true);
    }

    private void checkDeployable(Review review, RuleDefinition definition, boolean verified) {
        if (!verified)
            RuleStore.conflict(
                    "Sender or subject matching was not verified. Create a fresh preview before enabling this rule.");
        if (!protectedSenders(review.account().getId(), definition).isEmpty())
            RuleStore.conflict("This rule includes a protected sender. Resolve the protection before enabling it.");
    }

    private void verifyConflictRows(Review review, List<ConflictRow> rows) {
        var signatures = rows.stream().map(row -> List.of(row.sender(), row.signature())).toList();
        if (!store.json().valueToTree(signatures).equals(review.snapshot().path("conflictRows")))
            RuleStore.conflict("Sender coverage changed. Review the current conflicts again.");
    }

    private ConflictPlan buildConflictPlan(Review review, List<String> decisions, boolean acknowledged) {
        var draft = review.draft();
        var original = draft.definition();
        var a = review.account();
        var interactions = reviewInteractions(review, original);
        var rows = conflictRows(original, interactions);
        verifyConflictRows(review, rows);
        var choices = new HashMap<String, String>();
        for (String decision : decisions) {
            String[] parts = decision.split("\\|", 2);
            if (parts.length != 2 || !Set.of("MOVE", "LEAVE").contains(parts[0])
                    || choices.putIfAbsent(parts[1], parts[0]) != null)
                RuleDefinition.fail("Choose one action per conflicting sender.");
        }
        if (rows.isEmpty() || !choices.keySet().equals(new HashSet<>(rows.stream().map(ConflictRow::sender).toList())))
            RuleDefinition.fail("Choose an action for every conflicting sender.");
        var keep = original.senders().stream().filter(sender -> !"LEAVE".equals(choices.get(sender))).toList();
        if (keep.isEmpty())
            RuleDefinition.fail("No senders remain. Edit the draft or cancel setup.");
        var effective = withSenders(original, keep);
        if (draft.remoteId() != null && !effective.equals(original))
            RuleStore.conflict("Edit the saved paused rule before resuming with a different sender list.");
        var changes = new LinkedHashMap<String, Set<String>>();
        var names = new HashMap<String, String>();
        for (var row : rows)
            if ("MOVE".equals(choices.get(row.sender()))) {
                if (!row.movable())
                    RuleStore.conflict(
                            "Open the existing rule to edit the sender conditions before moving this address.");
                for (var source : row.rules()) {
                    changes.computeIfAbsent(source.remote(), remote -> new TreeSet<>()).add(row.sender());
                    names.put(source.remote(), source.name());
                }
            }
        var remainingInteractions = effective.equals(original) ? interactions : reviewInteractions(review, effective);
        for (var n : remainingInteractions)
            if (n.actionConflict()) {
                var covered = changes.getOrDefault(n.remote(), Set.of());
                if (n.confirmed().isEmpty()
                        || n.confirmed().stream().anyMatch(sender -> !covered.contains(sender.address()))
                        || n.senders().stream().anyMatch(sender -> !covered.contains(sender.address())))
                    RuleStore.conflict(
                            "A conflict still applies to the remaining sender entries. Check whether an address is also covered by a draft domain.");
            }
        if (remainingInteractions.stream().anyMatch(n -> !n.actionConflict()) && !acknowledged)
            RuleDefinition.fail("Review the other mailbox rules before enabling this rule.");
        var sources = new ArrayList<SourceChange>();
        var replacementBehaviors = new HashSet<JsonNode>();
        for (var entry : changes.entrySet()) {
            String remote = entry.getKey();
            var source = find(review.inventory(), remote);
            var remaining = source.compatible().senders().stream().filter(sender -> !entry.getValue().contains(sender))
                    .toList();
            if (!remaining.isEmpty()) {
                if (!protectedSenders(a.getId(), withSenders(source.compatible(), remaining)).isEmpty())
                    RuleStore.conflict("A remaining sender on " + names.get(remote)
                            + " is protected. Review that filter before continuing.");
                var behavior = review.provider().behavior(review.provider().withSenders(source.raw(), remaining));
                if (!replacementBehaviors.add(behavior) || review.inventory().stream()
                        .anyMatch(n -> !remote.equals(n.id()) && review.provider().behavior(n.raw()).equals(behavior)))
                    RuleStore.conflict(
                            "Another Gmail filter already has the proposed settings. Edit the source filters in Gmail.");
            }
            sources.add(new SourceChange(remote, fingerprint(source.raw()), names.get(remote),
                    List.copyOf(entry.getValue()), remaining));
        }
        return new ConflictPlan(effective, sources, acknowledged);
    }

    public UUID stageConflictPlan(long account, UUID id, UUID preview, List<String> decisions, boolean acknowledged) {
        return serial(account, () -> {
            var review = loadReview(account, id, preview);
            var plan = buildConflictPlan(review, decisions, acknowledged);
            boolean verified = matching(review.account(), plan.definition()).deployable();
            checkDeployable(review, plan.definition(), verified);
            var snapshot = (com.fasterxml.jackson.databind.node.ObjectNode) review.snapshot().deepCopy();
            snapshot.set("plan", store.json().valueToTree(plan));
            snapshot.set("decisions", store.json().valueToTree(decisions));
            snapshot.put("effectiveVerified", verified);
            UUID confirmation = UUID.randomUUID();
            store.jdbc().update("""
                    INSERT INTO automation_rule_previews(id,rule_id,account_id,version,snapshot,inventory_hash)
                    VALUES(:id,:rule,:account,:version,CAST(:snapshot AS jsonb),:inventory)
                    """, Map.of("id", confirmation, "rule", id, "account", account, "version", review.draft().version(),
                    "snapshot", store.encode(snapshot), "inventory", review.inventoryHash()));
            return confirmation;
        });
    }

    public ConflictPlan confirmation(long account, UUID id, UUID preview) {
        return serial(account, () -> {
            var review = loadReview(account, id, preview);
            if (!review.snapshot().has("plan"))
                RuleDefinition.fail("Review the sender choices first.");
            return store.decode(review.snapshot().path("plan").toString(), ConflictPlan.class);
        });
    }

    public void enable(long account, UUID id, UUID preview, boolean reviewedInventory) {
        enable(account, id, preview, reviewedInventory, false);
    }

    public void enable(long account, UUID id, UUID preview, boolean reviewedInventory, boolean confirmed) {
        serial(account, () -> {
            var existing = store.conflictOperation(account, id);
            if (existing != null && existing.preview().equals(preview))
                return null;
            if (existing != null && !existing.complete())
                RuleStore.conflict("A sender transfer already exists for this rule. Check its status.");
            var review = loadReview(account, id, preview);
            var r = review.draft();
            var a = review.account();
            var p = review.provider();
            var inventory = review.inventory();
            var snapshot = review.snapshot();
            ConflictPlan plan = null;
            if (snapshot.has("plan")) {
                if (!confirmed)
                    RuleDefinition.fail("Confirm the destination and sender changes first.");
                var decisions = List.of(store.decode(snapshot.path("decisions").toString(), String[].class));
                var reviewed = store.decode(snapshot.path("plan").toString(), ConflictPlan.class);
                plan = buildConflictPlan(review, decisions, reviewed.reviewedInventory());
                if (!plan.equals(reviewed))
                    RuleStore.conflict("The sender transfer plan changed. Review it again.");
                checkDeployable(review, plan.definition(), snapshot.path("effectiveVerified").asBoolean());
            } else {
                checkDeployable(review, r.definition(), snapshot.path("deployable").asBoolean());
                var interactions = reviewInteractions(review, r.definition());
                verifyConflictRows(review, conflictRows(r.definition(), interactions));
                if (interactions.stream().anyMatch(Interaction::actionConflict))
                    RuleStore.conflict(
                            "Review the sender conflicts and confirm your choices before creating this rule.");
                if (!interactions.isEmpty() && !reviewedInventory)
                    RuleStore.conflict("Review the existing mailbox rules before enabling this rule.");
            }
            var effective = plan == null ? r.definition() : plan.definition();
            JsonNode payload = p.compile(a, effective, inventory);
            String destination = results.destination(r);
            if (effective.organize() && destination != null)
                payload = p.useDestination(payload, destination);
            if (p.provider().equals("microsoft") && r.remoteId() == null && r.remoteSnapshot() != null
                    && r.remoteSnapshot().has("sequence"))
                ((com.fasterxml.jackson.databind.node.ObjectNode) payload).set("sequence",
                        r.remoteSnapshot().get("sequence"));
            if (r.remoteId() != null) {
                var nativeRule = find(inventory, r.remoteId());
                if (nativeRule == null || !p.behavior(nativeRule.raw()).equals(p.behavior(r.remoteSnapshot())))
                    RuleStore.conflict("The native rule changed. Refresh before resuming.");
                store.claim(r, "RESUME", nativeRule.raw());
                try {
                    p.resume(a, r.remoteId());
                    confirm(a, p, r, "RESUME");
                } catch (RuntimeException e) {
                    store.attention(r, "Resume needs verification. Check the rule status.");
                }
                return null;
            }
            final JsonNode candidate = payload;
            final var beforeWrite = plan == null ? inventory : p.list(a);
            if (plan != null && !inventoryFingerprint(p, beforeWrite).equals(review.inventoryHash()))
                RuleStore.conflict("Mailbox rules changed. Preview again.");
            if (beforeWrite.stream().anyMatch(n -> p.behavior(n.raw()).equals(p.behavior(candidate))
                    || sameDefinition(n.compatible(), effective)))
                RuleStore.conflict(
                        "An equivalent rule already exists. Manage that rule instead of creating a duplicate.");
            final var confirmedPlan = plan;
            var creation = store.inTransaction(() -> {
                var target = r;
                if (confirmedPlan != null) {
                    var operation = store.json().createObjectNode();
                    operation.set("reviewed", store.json().valueToTree(confirmedPlan));
                    operation.putObject("progress");
                    if (!effective.equals(r.definition())) {
                        store.updateSenders(r, effective, r.state(), null, r.remoteSnapshot());
                        target = store.get(account, id);
                    }
                    store.startConflictOperation(target, preview, operation);
                }
                store.claim(target, "CREATE", candidate);
                return target;
            });
            if (createNative(a, p, creation, candidate, beforeWrite, confirmedPlan != null) && confirmedPlan != null)
                continueConflictOperation(account, id);
            return null;
        });
    }

    private boolean createNative(UserAccount a, RuleProvider p, RuleStore.Saved r, JsonNode payload,
            List<RuleProvider.NativeRule> inventory, boolean transfer) {
        try {
            final JsonNode ready = p.prepare(a, payload);
            var current = ready.equals(payload) ? inventory : p.list(a);
            if (transfer && !inventoryFingerprint(p, current).equals(inventoryFingerprint(p, inventory)))
                throw new IllegalStateException("Mailbox rules changed while preparing the destination.");
            if (current.stream().anyMatch(n -> p.behavior(n.raw()).equals(p.behavior(ready))))
                throw new IllegalStateException("An equivalent native rule already exists. Inspect mailbox settings.");
            store.prepared(r, ready);
            results.baseline(a, p, r, ready);
            String created = p.create(a, ready);
            store.recordCreated(r, created);
            confirm(a, p, r, "CREATE");
            return store.get(r.account(), r.id()).state().equals("ACTIVE");
        } catch (RuntimeException e) {
            log.warn("Rule creation failed provider={} diagnostic={}", p.provider(),
                    com.tidymail.util.FailureDiagnostics.failureDiagnostic(e));
            store.attention(r, "Creation needs verification. Check mailbox rule status.");
            return false;
        }
    }

    public record TransferSourceStatus(String name, String state, List<String> removed, List<String> remaining,
            String detail) {
    }

    public record TransferStatus(boolean complete, String destination, List<TransferSourceStatus> sources) {
    }

    public TransferStatus transferStatus(long account, UUID id) {
        var operation = store.conflictOperation(account, id);
        if (operation == null)
            return null;
        var reviewed = store.decode(operation.plan().path("reviewed").toString(), ConflictPlan.class);
        var progress = operation.plan().path("progress");
        var statuses = reviewed.sources().stream().map(change -> {
            var step = progress.path(change.remote());
            String state = step.path("state").asText("Pending");
            String detail = step.path("detail").asText("");
            if (state.equals("Awaiting verification") && step.hasNonNull("source"))
                detail = Objects.toString(store.get(account, UUID.fromString(step.path("source").asText())).detail(),
                        detail);
            return new TransferSourceStatus(change.name(), state, change.removed(), change.remaining(), detail);
        }).toList();
        var destination = store.get(account, id);
        String state = operation.complete() || destination.state().equals("ACTIVE") && destination.pending() == null
                ? "Activated"
                : destination.pending() != null ? "Awaiting verification" : "Needs attention";
        return new TransferStatus(operation.complete(), state, statuses);
    }

    private boolean verifiedDestination(UserAccount a, RuleProvider p, UUID destination,
            List<RuleProvider.NativeRule> inventory) {
        var saved = store.get(a.getId(), destination);
        var nativeRule = find(inventory, saved.remoteId());
        return saved.state().equals("ACTIVE") && saved.pending() == null && nativeRule != null && nativeRule.enabled()
                && !nativeRule.readOnly()
                && !nativeRule.raw().path("hasError").asBoolean()
                && p.behavior(nativeRule.raw()).equals(p.behavior(saved.remoteSnapshot()))
                && protectedSenders(a.getId(), saved.definition()).isEmpty();
    }

    private void continueConflictOperation(long account, UUID destination) {
        var operation = store.conflictOperation(account, destination);
        if (operation == null || operation.complete())
            return;
        var a = account(account);
        requirePermission(a);
        var p = provider(a);
        var plan = (com.fasterxml.jackson.databind.node.ObjectNode) operation.plan();
        var reviewed = store.decode(plan.path("reviewed").toString(), ConflictPlan.class);
        var progress = (com.fasterxml.jackson.databind.node.ObjectNode) plan.path("progress");
        var destinationRule = store.get(account, destination);
        if (destinationRule.pending() != null) {
            reconcileOne(a, p, destinationRule, p.list(a));
            destinationRule = store.get(account, destination);
        }
        if (!destinationRule.state().equals("ACTIVE") || destinationRule.pending() != null)
            return;
        for (var change : reviewed.sources()) {
            var step = progress.withObjectProperty(change.remote());
            if (step.path("state").asText().equals("Applied"))
                continue;
            var inventory = p.list(a);
            if (!verifiedDestination(a, p, destination, inventory)) {
                store.attention(destinationRule,
                        "The destination changed or is unavailable. Source filters have not been changed further.");
                return;
            }
            RuleStore.Saved source;
            if (step.hasNonNull("source")) {
                source = store.get(account, UUID.fromString(step.path("source").asText()));
                if (source.pending() != null)
                    reconcileOne(a, p, source, inventory);
                var afterReadback = store.get(account, source.id());
                if ("REMOVE".equals(afterReadback.pending())) {
                    var current = find(inventory, change.remote());
                    if (current != null && current.enabled() && !current.readOnly()
                            && change.fingerprint().equals(fingerprint(current.raw()))
                            && store.markSourceRemovalRetry(afterReadback)) {
                        try {
                            p.pause(a, current.id());
                            confirm(a, p, afterReadback, "REMOVE");
                        } catch (RuntimeException unavailable) {
                            store.attention(afterReadback, "Removal of the source filter needs verification.");
                        }
                    }
                }
            } else {
                var current = find(inventory, change.remote());
                var managed = store.list(account).stream().filter(r -> change.remote().equals(r.remoteId())).findFirst()
                        .orElse(null);
                if (current == null || !current.enabled() || current.readOnly() || current.compatible() == null
                        || !change.fingerprint().equals(fingerprint(current.raw()))
                        || !editableSource(p, managed, current)) {
                    step.put("detail", "The source filter changed or is missing. Inspect it in Gmail.");
                    store.updateConflictOperation(account, destination, plan, false);
                    return;
                }
                var remaining = change.remaining();
                if (!remaining.isEmpty()
                        && !protectedSenders(account, withSenders(current.compatible(), remaining)).isEmpty()) {
                    step.put("detail", "A remaining sender is now protected. Inspect this filter before continuing.");
                    store.updateConflictOperation(account, destination, plan, false);
                    return;
                }
                JsonNode payload = remaining.isEmpty() ? current.raw() : p.withSenders(current.raw(), remaining);
                if (!remaining.isEmpty() && inventory.stream().anyMatch(
                        n -> !n.id().equals(current.id()) && p.behavior(n.raw()).equals(p.behavior(payload)))) {
                    step.put("detail",
                            "Another Gmail filter has the proposed remaining settings. Inspect the filters in Gmail.");
                    store.updateConflictOperation(account, destination, plan, false);
                    return;
                }
                source = store.inTransaction(() -> {
                    var claimed = managed == null ? store.get(account, adopt(account, current)) : managed;
                    var snapshot = remaining.isEmpty() ? current.raw()
                            : senderUpdateOperation(claimed, withSenders(claimed.definition(), remaining), payload);
                    if (!remaining.isEmpty())
                        ((com.fasterxml.jackson.databind.node.ObjectNode) snapshot).put("transferDestination",
                                destination.toString());
                    store.claim(claimed, remaining.isEmpty() ? "REMOVE" : "UPDATE_SENDERS", snapshot);
                    step.put("state", "Awaiting verification");
                    step.put("source", claimed.id().toString());
                    step.remove("detail");
                    store.updateConflictOperation(account, destination, plan, false);
                    return claimed;
                });
                try {
                    if (remaining.isEmpty())
                        p.pause(a, current.id());
                    else
                        p.create(a, payload);
                    confirm(a, p, source, remaining.isEmpty() ? "REMOVE" : "UPDATE_SENDERS");
                } catch (RuntimeException unavailable) {
                    store.attention(source, "The source change needs verification. Check transfer status.");
                    return;
                }
            }
            var updated = store.get(account, source.id());
            boolean applied = updated.pending() == null
                    && (change.remaining().isEmpty() ? updated.state().equals("REMOVED")
                            : updated.state().equals("ACTIVE") && !change.remote().equals(updated.remoteId())
                                    && updated.definition().senders().equals(change.remaining()));
            if (!applied)
                return;
            step.put("state", "Applied");
            store.updateConflictOperation(account, destination, plan, false);
        }
        store.updateConflictOperation(account, destination, plan, true);
    }

    /** Review a proposed definition without changing the saved or native rule. */
    public Map<String, Object> reviewSenders(long account, UUID id, List<String> senders) {
        return serial(account, () -> {
            var saved = store.get(account, id);
            if (saved.pending() == null && saved.state().equals("ATTENTION") && saved.remoteId() != null
                    && "microsoft".equals(account(account).getProvider()))
                checkPending(account, id);
            var r = store.get(account, id);
            requireSenderEditable(r);
            var union = new LinkedHashSet<>(r.definition().senders());
            union.addAll(senders);
            var d = withSenders(r.definition(), new ArrayList<>(union));
            if (d.senders().equals(r.definition().senders()))
                RuleStore.conflict("These addresses are already included in this rule.");
            var added = d.senders().stream().filter(v -> !r.definition().senders().contains(v)).toList();
            var out = previewDefinition(account, r, d, added, false);
            out.put("proposed", d);
            out.put("added", added);
            return out;
        });
    }

    private RuleDefinition withSenders(RuleDefinition d, List<String> senders) {
        return new RuleDefinition(d.name(), senders, d.subject(), d.exceptSubject(), d.action(), d.destination(),
                d.skipInbox(), d.destinationId(), d.destinationMode());
    }

    private void requireSenderEditable(RuleStore.Saved r) {
        if (r.pending() != null || !Set.of("ACTIVE", "PAUSED", "DRAFT").contains(r.state()))
            RuleStore.conflict("This rule needs attention. Review its status in Rules first.");
    }

    public void addSenders(long account, UUID id, UUID preview, boolean reviewedInventory) {
        serial(account, () -> {
            var a = account(account);
            var r = store.get(account, id);
            requireSenderEditable(r);
            var rows = store.jdbc().queryForList(
                    "SELECT * FROM automation_rule_previews WHERE id=:preview AND rule_id=:id AND account_id=:account AND version=:version AND expires_at>now()",
                    Map.of("preview", preview, "id", id, "account", account, "version", r.version()));
            if (rows.isEmpty())
                RuleStore.conflict("The rule changed or this review expired. Choose the rule and review again.");
            var snapshot = store.decode(rows.getFirst().get("snapshot").toString(), JsonNode.class);
            var d = store.decode(snapshot.path("definition").toString(), RuleDefinition.class);
            if (!snapshot.path("originalState").asText().equals(r.state()))
                RuleStore.conflict("The rule status changed. Review the addition again.");
            if (!withSenders(r.definition(), d.senders()).equals(d)
                    || !d.senders().containsAll(r.definition().senders())
                    || d.senders().equals(r.definition().senders()))
                RuleStore.conflict("Review the sender addition again.");
            if (!snapshot.path("deployable").asBoolean() || !protectedSenders(account, d).isEmpty())
                RuleStore.conflict("Matching could not be verified or a sender is protected. Review the rule again.");
            if (r.remoteId() == null) {
                store.updateSenders(r, d, r.state(), null, r.remoteSnapshot());
                return null;
            }
            requirePermission(a);
            var p = provider(a);
            var inventory = p.list(a);
            if (!Objects.equals(rows.getFirst().get("inventory_hash"), inventoryFingerprint(p, inventory)))
                RuleStore.conflict("Mailbox rules changed. Review the addition again.");
            var n = find(inventory, r.remoteId());
            if (n == null || n.readOnly() || n.enabled() != r.state().equals("ACTIVE")
                    || !p.behavior(n.raw()).equals(p.behavior(r.remoteSnapshot())))
                RuleStore.conflict("The native rule changed. Refresh it in Rules before editing.");
            var others = inventory.stream().filter(v -> !v.id().equals(r.remoteId())).toList();
            if (!interacting(d, others).isEmpty() && !reviewedInventory)
                RuleStore.conflict("Review the other rules that may act on this mail.");
            JsonNode payload = p.withSenders(n.raw(), d.senders());
            if (p.provider().equals("google")
                    && others.stream().anyMatch(v -> p.behavior(v.raw()).equals(p.behavior(payload))))
                RuleStore.conflict("An equivalent rule already exists. Manage it in Rules.");
            applySenderUpdate(a, p, r, d, payload);
            return null;
        });
    }

    private com.fasterxml.jackson.databind.node.ObjectNode senderUpdateOperation(RuleStore.Saved r, RuleDefinition d,
            JsonNode payload) {
        var operation = store.json().createObjectNode();
        operation.set("payload", payload);
        operation.set("definition", store.json().valueToTree(d));
        operation.put("state", r.state());
        return operation;
    }

    private void applySenderUpdate(UserAccount a, RuleProvider p, RuleStore.Saved r, RuleDefinition d,
            JsonNode payload) {
        long account = a.getId();
        store.claim(r, "UPDATE_SENDERS", senderUpdateOperation(r, d, payload));
        boolean mutationAcknowledged = false;
        try {
            if (p.provider().equals("google"))
                p.create(a, payload);
            else
                p.updateSenders(a, r.remoteId(), payload);
            mutationAcknowledged = true;
            confirm(a, p, r, "UPDATE_SENDERS");
        } catch (RuntimeException failure) {
            log.warn("Rule sender update failed provider={} diagnostic={}", p.provider(),
                    com.tidymail.util.FailureDiagnostics.failureDiagnostic(failure));
            if (!p.provider().equals("microsoft")) {
                store.attention(r,
                        "Sender update needs verification. Refresh Rules before retrying; the original or replacement rule may still be running.");
                return;
            }
            // A lost response does not mean the update failed. Read back before showing an
            // error.
            try {
                var fresh = p.list(a);
                var pending = store.get(account, r.id());
                reconcileOne(a, p, pending, fresh);
                if (store.get(account, r.id()).pending() == null)
                    return;
                if (!mutationAcknowledged && failure instanceof com.tidymail.mail.CleanupProviderException rejection
                        && rejection.rejected()) {
                    var original = find(fresh, r.remoteId());
                    if (original != null && !original.readOnly() && original.enabled() == r.state().equals("ACTIVE")
                            && p.behavior(original.raw()).equals(p.behavior(r.remoteSnapshot()))) {
                        store.settle(pending, r.state(), original.id(), original.raw(),
                                "Outlook did not accept the sender update (HTTP " + rejection.status()
                                        + "). The original rule is unchanged. Review the addition and try again.");
                        return;
                    }
                }
            } catch (RuntimeException verificationFailure) {
                log.warn("Rule sender update read-back failed provider={} diagnostic={}", p.provider(),
                        com.tidymail.util.FailureDiagnostics.failureDiagnostic(verificationFailure));
            }
            store.attention(r,
                    "The sender update could not be confirmed. Check rule status before retrying; the mailbox rule may already have changed.");
        }
    }

    private void reconcileSenderUpdate(UserAccount a, RuleProvider p, RuleStore.Saved r,
            List<RuleProvider.NativeRule> inventory) {
        var payload = r.operation().path("payload");
        var matches = inventory.stream().filter(n -> !n.readOnly() && p.behavior(n.raw()).equals(p.behavior(payload))
                && (p.provider().equals("google") || n.id().equals(r.remoteId()))).toList();
        if (matches.size() != 1) {
            store.attention(r,
                    "Sender update not confirmed. Inspect mailbox rules, then refresh or resolve; do not create another rule.");
            return;
        }
        var replacement = matches.getFirst();
        if (replacement.enabled() != r.operation().path("state").asText().equals("ACTIVE")) {
            store.attention(r, "The updated rule status changed. Inspect mailbox settings.");
            return;
        }
        if (p.provider().equals("google")) {
            var old = find(inventory, r.remoteId());
            if (old != null) {
                if (old.readOnly() || !p.behavior(old.raw()).equals(p.behavior(r.remoteSnapshot()))) {
                    store.attention(r,
                            "The original filter changed during replacement. Review both filters in mailbox settings.");
                    return;
                }
                if (r.operation().hasNonNull("transferDestination")) {
                    UUID destination = UUID.fromString(r.operation().path("transferDestination").asText());
                    var fresh = p.list(a);
                    if (!verifiedDestination(a, p, destination, fresh)) {
                        store.attention(r, "The destination needs verification before narrowing this filter.");
                        return;
                    }
                    old = find(fresh, r.remoteId());
                    replacement = find(fresh, replacement.id());
                    if (replacement == null || !replacement.enabled() || replacement.readOnly()
                            || !p.behavior(replacement.raw()).equals(p.behavior(payload))) {
                        store.attention(r, "The replacement filter changed during verification.");
                        return;
                    }
                    if (old == null) {
                        var definition = store.decode(r.operation().path("definition").toString(),
                                RuleDefinition.class);
                        store.updateSenders(r, definition, "ACTIVE", replacement.id(), replacement.raw());
                        return;
                    }
                    if (old.readOnly() || !old.enabled()
                            || !p.behavior(old.raw()).equals(p.behavior(r.remoteSnapshot()))) {
                        store.attention(r, "The original filter changed during replacement.");
                        return;
                    }
                    if (!store.markReplacementRemoval(r) && !store.markRemovalRetry(r)) {
                        store.attention(r,
                                "Checking removal of the original filter. Check transfer status again after two minutes.");
                        return;
                    }
                }
                p.pause(a, old.id());
                var fresh = p.list(a);
                if (find(fresh, old.id()) != null) {
                    store.attention(r, "The replacement exists; removal of the original filter needs verification.");
                    return;
                }
                replacement = find(fresh, replacement.id());
                if (replacement == null || !p.behavior(replacement.raw()).equals(p.behavior(payload))) {
                    store.attention(r, "The replacement filter changed during verification.");
                    return;
                }
            }
        }
        var d = store.decode(r.operation().path("definition").toString(), RuleDefinition.class);
        store.updateSenders(r, d, replacement.enabled() ? "ACTIVE" : "PAUSED", replacement.id(), replacement.raw());
    }

    public record DraftTarget(UUID id, long version) {
    }

    public record DraftDeletion(int deleted, int skipped) {
    }

    public List<DraftTarget> draftDeletionTargets(long account, UUID id) {
        return serial(account, () -> store.list(account).stream()
                .filter(RuleStore::deletableDraft).filter(r -> id == null || r.id().equals(id))
                .map(r -> new DraftTarget(r.id(), r.version())).toList());
    }

    public DraftDeletion deleteDrafts(long account, List<DraftTarget> confirmed) {
        return serial(account, () -> {
            int deleted = 0;
            var current = new HashMap<UUID, RuleStore.Saved>();
            store.list(account).forEach(r -> current.put(r.id(), r));
            for (var target : confirmed) {
                var r = current.get(target.id());
                if (r != null && r.version() == target.version() && RuleStore.deletableDraft(r)
                        && store.removeLocal(r, true))
                    deleted++;
            }
            return new DraftDeletion(deleted, confirmed.size() - deleted);
        });
    }

    public void manage(long account, UUID id, String action) {
        serial(account, () -> {
            var r = store.get(account, id);
            if (action.equals("remove") && r.remoteId() == null && r.pending() == null) {
                if (!store.removeLocal(r, false))
                    RuleStore.conflict("The rule changed. Reload before removing it.");
                return null;
            }
            var a = account(account);
            requirePermission(a);
            var p = provider(a);
            if (r.pending() != null)
                RuleStore.conflict("Refresh the pending provider operation first.");
            if (!Set.of("pause", "remove").contains(action))
                RuleDefinition.fail("Unknown rule operation.");
            if (r.remoteId() == null)
                RuleStore.conflict("No native rule is attached.");
            var nativeRule = find(p.list(a), r.remoteId());
            if (nativeRule == null || !p.behavior(nativeRule.raw()).equals(p.behavior(r.remoteSnapshot())))
                RuleStore.conflict("The native rule changed or is missing. Refresh and review it in mailbox settings.");
            if (nativeRule.readOnly())
                RuleStore.conflict("This rule is read-only at the provider.");
            manageNative(a, p, r, nativeRule, action);
            return null;
        });
    }

    private void manageNative(UserAccount a, RuleProvider p, RuleStore.Saved r, RuleProvider.NativeRule nativeRule,
            String action) {
        String op = action.equals("remove") ? "REMOVE" : "PAUSE";
        store.claim(r, op, nativeRule.raw());
        try {
            if (p instanceof OutlookRuleProvider outlook && op.equals("REMOVE"))
                outlook.remove(a, r.remoteId());
            else
                p.pause(a, r.remoteId());
            confirm(a, p, r, op);
        } catch (RuntimeException e) {
            store.attention(r, "Provider operation needs verification. Refresh rules before retrying.");
        }
    }

    public UUID adopt(long account, String remoteId, String expectedHash) {
        return serial(account, () -> {
            var a = account(account);
            requirePermission(a);
            var p = provider(a);
            var inventory = p.list(a);
            var n = find(inventory, remoteId);
            if (n == null || n.compatible() == null || n.readOnly())
                RuleStore.conflict("This rule cannot be safely edited in the shared editor. Use mailbox settings.");
            if (!fingerprint(n.raw()).equals(expectedHash))
                RuleStore.conflict("This rule changed. Refresh and review it again.");
            if (store.list(account).stream().anyMatch(r -> remoteId.equals(r.remoteId())))
                RuleStore.conflict("This rule is already managed.");
            return adopt(account, n);
        });
    }

    private UUID adopt(long account, RuleProvider.NativeRule n) {
        var d = n.compatible();
        UUID id = store.save(account, null, 0, d);
        var r = store.get(account, id);
        store.settle(r, n.enabled() ? "ACTIVE" : "PAUSED", n.id(), n.raw(),
                "Existing mailbox rule brought under management; native definition preserved");
        return id;
    }

    public record RuleInspection(String status, String message, String remoteId, String fingerprint,
            boolean enabled, boolean recoverable, String differences, String mailboxSummary, Instant checkedAt) {
    }

    /**
     * A read-only provider inspection: never infer absence from an unavailable
     * provider.
     */
    public RuleInspection inspect(long account, UUID id) {
        return serial(account, () -> {
            var a = account(account);
            requirePermission(a);
            var p = provider(a);
            var r = store.get(account, id);
            var inventory = p.list(a);
            var nativeRule = find(inventory, r.remoteId());
            if (nativeRule == null && r.remoteId() == null) {
                var expected = r.operation() != null ? r.operation() : r.remoteSnapshot();
                var candidates = inventory.stream()
                        .filter(n -> expected != null && p.behavior(n.raw()).equals(p.behavior(expected))
                                || n.name().equals(r.definition().name()))
                        .toList();
                if (!candidates.isEmpty())
                    return new RuleInspection("UNKNOWN",
                            "Similar rules exist, but TidyMail cannot identify which belongs to this saved rule. No mailbox rule was changed.",
                            "", "", false, false, "", "", Instant.now());
            }
            boolean recoverable = "CREATE".equals(r.pending()) || r.pending() == null && r.state().equals("ATTENTION");
            if (nativeRule == null)
                return new RuleInspection("MISSING", "This rule was not found in your mailbox.", "", "", false,
                        recoverable, "", "", Instant.now());
            var expected = r.operation() != null ? r.operation() : r.remoteSnapshot();
            var actual = p.behavior(nativeRule.raw());
            var changes = new ArrayList<String>();
            if (expected != null) {
                var wanted = p.behavior(expected);
                for (String field : List.of("displayName", "conditions", "exceptions", "actions", "sequence",
                        "criteria", "action"))
                    if (!Objects.equals(wanted.get(field), actual.get(field)))
                        changes.add(switch (field) {
                            case "displayName" -> "name";
                            case "conditions", "criteria" -> "sender or subject conditions";
                            case "exceptions" -> "exceptions";
                            case "sequence" -> "rule order";
                            default -> "actions";
                        });
            }
            return new RuleInspection("FOUND",
                    "The rule exists in your mailbox and is " + (nativeRule.enabled() ? "enabled." : "disabled."),
                    nativeRule.id(), fingerprint(nativeRule.raw()), nativeRule.enabled(),
                    recoverable && !nativeRule.readOnly(), String.join(", ", changes),
                    nativeRule.compatible() != null ? nativeRule.compatible().sentence(p.provider())
                            : nativeRule.name() + " — includes settings outside the shared editor.",
                    Instant.now());
        });
    }

    /**
     * Recover only the receipted native identity reviewed by the user, after a
     * fresh check.
     */
    public void recover(long account, UUID id, String action, String remote, String expectedFingerprint) {
        serial(account, () -> {
            if (!Set.of("edit", "remove").contains(action))
                RuleDefinition.fail("Unknown recovery action.");
            var r = store.get(account, id);
            var inspection = inspect(account, id);
            if (!inspection.recoverable() || !inspection.remoteId().equals(remote)
                    || !inspection.fingerprint().equals(expectedFingerprint))
                RuleStore.conflict("The mailbox result changed. Check rule status again before continuing.");
            if (inspection.status().equals("MISSING")) {
                boolean old = Boolean.TRUE.equals(store.jdbc().queryForObject(
                        "SELECT updated_at<now()-interval '2 minutes' FROM automation_rules WHERE id=:id AND account_id=:account",
                        Map.of("id", id, "account", account), Boolean.class));
                if (!old)
                    RuleStore.conflict(
                            "The creation request is still recent. Wait two minutes, then check rule status again.");
                store.settle(r, action.equals("edit") ? "DRAFT" : "REMOVED", null, null, "Mailbox rule absent; "
                        + (action.equals("edit") ? "draft recovered for editing" : "local rule removed"));
                store.jdbc().update("DELETE FROM automation_rule_results WHERE rule_id=:rule AND account_id=:account",
                        Map.of("rule", id, "account", account));
                return null;
            }
            var a = account(account);
            var p = provider(a);
            var n = find(p.list(a), remote);
            if (n == null || n.readOnly() || !fingerprint(n.raw()).equals(expectedFingerprint))
                RuleStore.conflict("The mailbox rule changed. Check rule status again.");
            // Preserve the inspected definition as the removal/pause snapshot; do not adopt
            // its behavior.
            store.settle(r, "ATTENTION", n.id(), n.raw(), "Mailbox rule inspected for recovery");
            manage(account, id, action.equals("edit") ? "pause" : "remove");
            return null;
        });
    }

    public void resolve(long account, UUID id) {
        serial(account, () -> {
            var a = account(account);
            requirePermission(a);
            var p = provider(a);
            var r = store.get(account, id);
            if (r.pending() == null && r.state().equals("ATTENTION")) {
                var n = find(p.list(a), r.remoteId());
                if (n == null) {
                    store.settle(r, "PAUSED", null, null, "Missing native rule acknowledged; definition retained");
                    return null;
                }
                if (n.compatible() == null)
                    RuleStore.conflict("This changed rule has unsupported settings. Manage it in mailbox settings.");
                // Do not accept changed definitions under a previously reviewed local
                // definition.
                RuleStore.conflict(
                        "Remove or restore the changed rule in mailbox settings, then refresh. Its altered behavior will not be silently adopted.");
            }
            if (r.pending() == null)
                RuleStore.conflict("No pending operation to resolve.");
            boolean old = Boolean.TRUE.equals(store.jdbc().queryForObject(
                    "SELECT updated_at<now()-interval '2 minutes' FROM automation_rules WHERE id=:id AND account_id=:account",
                    Map.of("id", id, "account", account), Boolean.class));
            if (!old)
                RuleStore.conflict(
                        "Wait two minutes after the request, then refresh before resolving an uncertain operation.");
            var inventory = p.list(a);
            reconcileOne(a, p, r, inventory);
            r = store.get(account, id);
            if (r.pending() == null)
                return null;
            if (r.pending().equals("UPDATE_SENDERS")) {
                var current = r;
                var payload = r.operation().path("payload");
                if (inventory.stream().anyMatch(n -> p.behavior(n.raw()).equals(p.behavior(payload))))
                    RuleStore.conflict("An updated rule exists. Review mailbox settings and refresh before resolving.");
                var original = find(inventory, r.remoteId());
                if (original != null && p.behavior(original.raw()).equals(p.behavior(current.remoteSnapshot())))
                    store.settle(r, original.enabled() ? "ACTIVE" : "PAUSED", original.id(), original.raw(),
                            "Sender update not applied; original rule retained. Review the addition again.");
                else
                    RuleStore.conflict("Restore the original rule in mailbox settings before resolving this update.");
            } else if (r.pending().equals("CREATE")) {
                if (find(inventory, r.remoteId()) != null)
                    RuleStore.conflict(
                            "The created rule exists with different settings. Check rule status to review and recover it.");
                final var pending = r;
                long matches = inventory.stream()
                        .filter(n -> p.behavior(n.raw()).equals(p.behavior(pending.operation()))).count();
                if (matches != 0 || inventory.stream().anyMatch(n -> n.name().equals(pending.definition().name())))
                    RuleStore.conflict(
                            "Possible matching mailbox rules exist. Check rule status before resolving this operation.");
                store.settle(r, "DRAFT", null, null, "No native rule found; uncertain creation explicitly cleared");
                store.jdbc().update("DELETE FROM automation_rule_results WHERE rule_id=:rule AND account_id=:account",
                        Map.of("rule", id, "account", account));
            } else {
                var n = find(inventory, r.remoteId());
                if (n == null)
                    store.settle(r, "PAUSED", null, null, "Native rule absence acknowledged");
                else if (p.behavior(n.raw()).equals(p.behavior(r.operation())))
                    store.settle(r, n.enabled() ? "ACTIVE" : "PAUSED", n.id(), n.raw(),
                            "Current provider state explicitly accepted");
                else
                    RuleStore.conflict(
                            "The native definition changed. Restore or remove it in mailbox settings before resolving.");
            }
            return null;
        });
    }

    public void refresh(long account) {
        refresh(account, true);
    }

    public void checkPending(long account, UUID id) {
        serial(account, () -> {
            var transfer = store.conflictOperation(account, id);
            if (transfer != null && !transfer.complete()) {
                continueConflictOperation(account, id);
                return null;
            }
            var a = account(account);
            var r = store.get(account, id);
            if (r.state().equals("REMOVED"))
                return null;
            requirePermission(a);
            var p = provider(a);
            // Inspect this operation only; do not refresh or alter unrelated mailbox rules.
            var inventory = p.list(a);
            reconcileOne(a, p, r, inventory);
            var pending = store.get(account, id);
            if (p.provider().equals("microsoft") && "UPDATE_SENDERS".equals(pending.pending())) {
                boolean old = Boolean.TRUE.equals(store.jdbc().queryForObject(
                        "SELECT updated_at<now()-interval '2 minutes' FROM automation_rules WHERE id=:id AND account_id=:account",
                        Map.of("id", id, "account", account), Boolean.class));
                var original = find(inventory, r.remoteId());
                if (old && original != null && !original.readOnly() && !original.raw().path("hasError").asBoolean()
                        && original.enabled() == r.operation().path("state").asText().equals("ACTIVE")
                        && p.behavior(original.raw()).equals(p.behavior(r.remoteSnapshot())))
                    store.settle(pending, original.enabled() ? "ACTIVE" : "PAUSED", original.id(), original.raw(),
                            "The sender update was not applied. The original rule is unchanged. Review the addition again.");
            }
            return null;
        });
    }

    private void refresh(long account, boolean manual) {
        serial(account, () -> {
            var a = account(account);
            requirePermission(a);
            var p = provider(a);
            reconcile(a, p, p.list(a));
            for (var r : store.list(account))
                if (r.definition().organize() && r.pending() == null)
                    results.observe(a, p, r, manual || results.countDue(r));
            return null;
        });
    }

    private RuleProvider.NativeRule find(List<RuleProvider.NativeRule> list, String id) {
        return list.stream().filter(n -> n.id().equals(id)).findFirst().orElse(null);
    }

    private void confirm(UserAccount a, RuleProvider p, RuleStore.Saved r, String op) {
        reconcileOne(a, p, store.get(a.getId(), r.id()), p.list(a));
    }

    private void reconcile(UserAccount a, RuleProvider p, List<RuleProvider.NativeRule> inventory) {
        for (var r : store.list(a.getId()))
            reconcileOne(a, p, r, inventory);
    }

    private void reconcileOne(UserAccount a, RuleProvider p, RuleStore.Saved r,
            List<RuleProvider.NativeRule> inventory) {
        if (r.pending() != null) {
            if (r.pending().equals("UPDATE_SENDERS")) {
                reconcileSenderUpdate(a, p, r, inventory);
                return;
            }
            if (r.pending().equals("CREATE")) {
                var matches = inventory.stream().filter(n -> (r.remoteId() == null || r.remoteId().equals(n.id()))
                        && p.creationMatches(r.operation(), n.raw())).toList();
                if (matches.size() == 1 && !matches.getFirst().readOnly()
                        && !matches.getFirst().raw().path("hasError").asBoolean())
                    store.settle(r, matches.getFirst().enabled() ? "ACTIVE" : "PAUSED", matches.getFirst().id(),
                            matches.getFirst().raw(), "Native rule creation confirmed");
                else if (find(inventory, r.remoteId()) != null)
                    store.attention(r,
                            "The mailbox rule exists, but its settings or provider status need review. Check mailbox rule status to recover editing or deletion.");
                else
                    store.attention(r, matches.isEmpty()
                            ? "Rule creation has not been confirmed. Check mailbox rule status to inspect the result."
                            : "Multiple matching native rules found. Resolve duplicates in mailbox settings.");
            } else {
                var n = find(inventory, r.remoteId());
                if (r.pending().equals("REMOVE") && n == null)
                    store.settle(r, "REMOVED", null, null, "Native rule removed");
                else if (r.pending().equals("PAUSE") && n == null && p.provider().equals("google"))
                    store.settle(r, "PAUSED", null, null, "Gmail filter removed; definition retained for resume");
                else if (r.pending().equals("REMOVE"))
                    store.attention(r, "Native rule removal has not been confirmed. Check mailbox settings.");
                else if (n != null && p.behavior(n.raw()).equals(p.behavior(r.operation()))) {
                    boolean resume = r.pending().equals("RESUME");
                    if (n.enabled() == resume)
                        store.settle(r, resume ? "ACTIVE" : "PAUSED", n.id(), n.raw(),
                                resume ? "Native rule enabled" : "Native rule disabled");
                    else
                        store.attention(r, "Provider has not confirmed the requested state. Inspect mailbox settings.");
                } else
                    store.attention(r, "Native rule differs from the pending operation. Inspect mailbox settings.");
            }
            return;
        }
        if (r.remoteId() == null)
            return;
        var n = find(inventory, r.remoteId());
        if (n != null && (n.readOnly() || n.raw().path("hasError").asBoolean())) {
            store.attention(r, "Provider reports this rule as read-only or in error. Inspect mailbox settings.");
            return;
        }
        if (n == null) {
            store.attention(r, "Native rule is missing. It will not be recreated automatically.");
            return;
        }
        if (!p.behavior(n.raw()).equals(p.behavior(r.remoteSnapshot()))) {
            store.attention(r, "Changed outside TidyMail. Use mailbox settings to review the full rule.");
            return;
        }
        if (n.enabled() && !protectedSenders(a.getId(), r.definition()).isEmpty()) {
            store.claim(r, "PAUSE", n.raw());
            try {
                p.pause(a, n.id());
                confirm(a, p, r, "PAUSE");
            } catch (RuntimeException e) {
                store.attention(r,
                        "Protected sender still may be affected by native rules. Pause could not be confirmed; use mailbox settings.");
            }
            return;
        }
        String state = n.enabled() ? "ACTIVE" : "PAUSED";
        if (!state.equals(r.state()))
            store.settle(r, state, n.id(), n.raw(), "Provider state refreshed");
        else
            store.jdbc().update("UPDATE automation_rules SET checked_at=now() WHERE id=:id AND account_id=:account",
                    Map.of("id", r.id(), "account", a.getId()));
    }

    public void reconcileDue() {
        var due = store.jdbc().queryForList(
                "SELECT DISTINCT account_id FROM automation_rules WHERE state<>'REMOVED' AND (remote_id IS NOT NULL OR pending_operation IS NOT NULL) AND (checked_at IS NULL OR checked_at<now()-interval '5 minutes')",
                Map.of(), Long.class);
        for (long id : due)
            try {
                var a = account(id);
                if (permitted(a))
                    refresh(id, false);
            } catch (RuntimeException unavailable) {
                for (var r : store.list(id))
                    if (r.remoteId() != null || r.pending() != null)
                        store.attention(r,
                                "Provider state could not be checked. Native rules may still be running; refresh or inspect mailbox settings.");
            }
    }

    private boolean sameDefinition(RuleDefinition a, RuleDefinition b) {
        return a != null && a.senders().equals(b.senders()) && a.subject().equalsIgnoreCase(b.subject())
                && a.exceptSubject().equalsIgnoreCase(b.exceptSubject()) && a.action().equals(b.action())
                && a.destination().equalsIgnoreCase(b.destination()) && a.destinationId().equals(b.destinationId())
                && a.skipInbox() == b.skipInbox();
    }

    private String inventoryFingerprint(RuleProvider p, List<RuleProvider.NativeRule> inventory) {
        return fingerprint(inventory.stream().sorted(Comparator.comparing(RuleProvider.NativeRule::id))
                .map(n -> Map.of("id", n.id(), "content", p.behavior(n.raw()), "enabled", n.enabled(), "readOnly",
                        n.readOnly(), "hasError", n.raw().path("hasError").asBoolean()))
                .toList());
    }

    public String fingerprint(Object value) {
        try {
            var bytes = store.json().writeValueAsBytes(canonical(store.json().valueToTree(value)));
            return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Object canonical(JsonNode n) {
        if (n.isObject()) {
            var out = new TreeMap<String, Object>();
            n.fields().forEachRemaining(f -> out.put(f.getKey(), canonical(f.getValue())));
            return out;
        }
        if (n.isArray()) {
            var out = new ArrayList<Object>();
            n.forEach(v -> out.add(canonical(v)));
            return out;
        }
        return n;
    }
}
