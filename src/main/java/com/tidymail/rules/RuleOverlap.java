package com.tidymail.rules;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/**
 * Sender candidates are deliberately distinct from a verified whole-rule match.
 */
public final class RuleOverlap {
    private RuleOverlap() {
    }

    public record Sender(String address, String condition) {
    }

    public record Condition(String name, String value) {
    }

    public record Assessment(List<Sender> senders, String reason, boolean uncertain) {
        public boolean possible() {
            return uncertain || !senders.isEmpty();
        }
    }

    public static Assessment assess(RuleDefinition draft, RuleProvider.NativeRule rule) {
        if (rule.compatible() != null) {
            boolean contains = !rule.raw().has("criteria") && rule.compatible().hasDomains();
            var senders = senderCandidates(draft, rule.compatible().senders(), contains);
            return new Assessment(senders, "These sender entries can overlap. Other conditions still need to match.",
                    false);
        }
        var raw = rule.raw();
        if (raw.has("criteria")) {
            String from = raw.path("criteria").path("from").asText("").strip().toLowerCase(Locale.ROOT);
            if (from.isBlank())
                return new Assessment(
                        draft.senders().stream().map(s -> new Sender(s, "No separate From restriction")).toList(),
                        "This filter has no separate From restriction. Its search or other conditions may narrow which senders qualify.",
                        false);
            // Only positive OR lists are safe to narrow locally. Names, AND, negation and
            // search operators need provider evaluation.
            boolean simple = from.matches("[a-z0-9@._%+\\-]+")
                    || from.matches("\\{[a-z0-9@._%+\\-]+(?:\\s+[a-z0-9@._%+\\-]+)*}");
            var terms = simple ? Arrays.stream(from.replace("{", "").replace("}", "").split("\\s+")).toList()
                    : List.<String>of();
            if (terms.isEmpty() || terms.stream()
                    .anyMatch(t -> !t.matches("[@a-z0-9][a-z0-9._%+@\\-]*\\.[a-z]{2,63}") || t.startsWith("-")))
                return new Assessment(List.of(),
                        "This filter uses a complex From condition. Check its full criteria to identify which addresses can match.",
                        true);
            var senders = new ArrayList<Sender>();
            for (String entry : draft.senders()) {
                var matches = terms.stream()
                        .filter(t -> t.startsWith("@") || entry.startsWith("@")
                                ? RuleDefinition.entriesOverlap(entry, t, false)
                                : t.contains("@") ? entry.equals(t) : entry.contains(t))
                        .toList();
                if (!matches.isEmpty())
                    senders.add(new Sender(entry, String.join(" OR ", matches)));
            }
            if (senders.isEmpty() && draft.hasDomains() && terms.stream().anyMatch(t -> !t.contains("@")))
                return new Assessment(List.of(),
                        "This From condition may match changing sender names or prefixes within the selected domain. Check the full filter below.",
                        true);
            return new Assessment(senders,
                    "These addresses contain a term from the filter’s From condition. This is a possible sender overlap, not a full-rule match.",
                    false);
        }
        var contains = raw.path("conditions").path("senderContains");
        if (!contains.isEmpty()) {
            if (!raw.path("conditions").path("fromAddresses").isEmpty())
                return new Assessment(List.of(),
                        "This Outlook rule combines sender conditions with AND. Review both conditions below.", true);
            var terms = new ArrayList<String>();
            contains.forEach(v -> terms.add(v.asText().toLowerCase(Locale.ROOT)));
            var senders = senderCandidates(draft, terms, true);
            boolean unknownDomain = draft.senders().stream().anyMatch(entry -> entry.startsWith("@")
                    && senders.stream().noneMatch(sender -> sender.address().equals(entry)));
            return new Assessment(senders,
                    "Outlook uses sender address text. Review which addresses and other conditions can match.",
                    unknownDomain);
        }
        var from = raw.path("conditions").path("fromAddresses");
        if (from.isEmpty())
            return new Assessment(draft.senders().stream().map(s -> new Sender(s, "No sender restriction")).toList(),
                    "This rule has no sender restriction. Its other conditions and exceptions still need to match.",
                    false);
        var addresses = new HashSet<String>();
        for (var sender : from)
            addresses.add(sender.path("emailAddress").path("address").asText().toLowerCase(Locale.ROOT));
        return new Assessment(senderCandidates(draft, new ArrayList<>(addresses), false),
                "These addresses are listed in both rules. Other conditions and exceptions still need to match.",
                false);
    }

    public enum Outcome {
        CONFLICT, POSSIBLE, COMPATIBLE
    }

    public record Decision(Outcome outcome, String reason) {
    }

    static Decision decide(RuleDefinition draft, RuleProvider.NativeRule existing, String provider,
            int destinationSequence,
            String destinationId, boolean selectedMatch) {
        var source = existing.compatible();
        boolean gmail = provider.equals("google");
        var subjects = source == null ? knownSubjects(existing, draft, gmail)
                : new SubjectConditions(source.subjects(), source.exceptions());
        if (subjects != null && separateSubjects(draft, subjects, gmail))
            return new Decision(Outcome.COMPATIBLE, "The subject conditions and exceptions separate these rules.");
        if (compatibleActions(draft, existing, gmail, destinationSequence, destinationId))
            return new Decision(Outcome.COMPATIBLE, "The actions can run together.");
        if (!differentActions(draft, existing, gmail, destinationSequence, destinationId))
            return new Decision(Outcome.POSSIBLE,
                    "Review the provider actions and conditions to see how these rules interact.");
        if (selectedMatch)
            return new Decision(Outcome.CONFLICT,
                    "At least one selected email matches both rules and their actions conflict.");
        if (subjects != null && sharesSubject(draft, subjects, gmail) && !existing.raw().path("hasError").asBoolean()
                && !assess(draft, existing).uncertain())
            return new Decision(Outcome.CONFLICT,
                    "The sender and subject conditions allow both rules to act on the same mail.");
        return new Decision(Outcome.POSSIBLE,
                "The actions may conflict if the same mail satisfies both rules' conditions.");
    }

    private record SubjectConditions(List<String> includes, List<String> exceptions) {
    }

    private static SubjectConditions knownSubjects(RuleProvider.NativeRule rule, RuleDefinition draft, boolean gmail) {
        var raw = rule.raw();
        if (gmail) {
            var criteria = raw.path("criteria");
            if (!criteria.isObject())
                return null;
            var fields = criteria.fieldNames();
            while (fields.hasNext())
                if (!Set.of("from", "subject", "query", "negatedQuery").contains(fields.next()))
                    return null;
            var from = criteria.path("from").asText("");
            if (!from.isBlank()
                    && !from.matches("[a-zA-Z0-9@._%+\\-]+|\\{[a-zA-Z0-9@._%+\\-]+(?:\\s+[a-zA-Z0-9@._%+\\-]+)*}"))
                return null;
            var included = gmailSubjectGroup(criteria.path("query").asText(""));
            var excluded = gmailSubjectGroup(criteria.path("negatedQuery").asText(""));
            if (included == null || excluded == null)
                return null;
            String subject = criteria.path("subject").asText("");
            if (!subject.isBlank()) {
                if (!included.isEmpty() || !subject.matches("\"?[\\p{L}\\p{N} ]+\"?"))
                    return null;
                included = List.of(subject.replace("\"", ""));
            }
            return new SubjectConditions(included, excluded);
        }
        var conditions = raw.path("conditions");
        var exceptions = raw.path("exceptions");
        if (!only(conditions, Set.of("fromAddresses", "subjectContains"))
                || !exceptions.isMissingNode() && !exceptions.isNull() && !only(exceptions, Set.of("subjectContains")))
            return null;
        if (draft.hasDomains() && !conditions.path("fromAddresses").isEmpty())
            return null;
        return new SubjectConditions(List.copyOf(values(conditions.path("subjectContains"))),
                List.copyOf(values(exceptions.path("subjectContains"))));
    }

    private static List<String> gmailSubjectGroup(String value) {
        if (value.isBlank())
            return List.of();
        var group = java.util.regex.Pattern.compile("subject:\"([\\p{L}\\p{N} ]+)\"");
        if (!value.matches("\\{" + group + "(?: " + group + ")*}"))
            return null;
        var matcher = group.matcher(value);
        var phrases = new ArrayList<String>();
        while (matcher.find())
            phrases.add(matcher.group(1));
        return phrases;
    }

    private static boolean separateSubjects(RuleDefinition draft, SubjectConditions source, boolean gmail) {
        var exceptions = new ArrayList<>(draft.exceptions());
        exceptions.addAll(source.exceptions());
        return excluded(draft.subjects(), exceptions, gmail) || excluded(source.includes(), exceptions, gmail);
    }

    private static boolean excluded(List<String> includes, List<String> exceptions, boolean gmail) {
        return !includes.isEmpty()
                && includes.stream()
                        .allMatch(include -> exceptions.stream().anyMatch(excluded -> gmail
                                ? include.equalsIgnoreCase(excluded)
                                : include.toLowerCase(Locale.ROOT).contains(excluded.toLowerCase(Locale.ROOT))));
    }

    private static boolean sharesSubject(RuleDefinition draft, SubjectConditions source, boolean gmail) {
        if (separateSubjects(draft, source, gmail))
            return false;
        if (draft.exceptions().isEmpty() && source.exceptions().isEmpty())
            return true;
        return !gmail || draft.subjects().stream().map(s -> s.toLowerCase(Locale.ROOT)).toList()
                .equals(source.includes().stream().map(s -> s.toLowerCase(Locale.ROOT)).toList())
                || source.includes().isEmpty() && source.exceptions().isEmpty();
    }

    private static boolean compatibleActions(RuleDefinition d, RuleProvider.NativeRule existing, boolean gmail,
            int sequence, String destinationId) {
        var source = existing.compatible();
        var raw = existing.raw();
        if (gmail) {
            var a = raw.path("action");
            if (!only(a, Set.of("addLabelIds", "removeLabelIds")))
                return false;
            var add = values(a.path("addLabelIds"));
            var remove = values(a.path("removeLabelIds"));
            if (!Set.of("INBOX", "UNREAD").containsAll(remove))
                return false;
            if (add.isEmpty() && remove.equals(Set.of("UNREAD")))
                return true;
            if (d.action().equals("READ"))
                return !add.contains("UNREAD");
            if (d.organize())
                return !destinationId.isBlank() && add.equals(Set.of(destinationId))
                        && remove.contains("INBOX") == d.skipInbox();
            return source != null && d.trash() == source.trash() && d.archive() == source.archive();
        }
        var a = raw.path("actions");
        if (!only(a, Set.of("markAsRead", "delete", "moveToFolder", "stopProcessingRules")))
            return false;
        if (stopsBefore(existing, sequence)) {
            boolean sameFiling = d.trash() ? a.path("delete").asBoolean()
                    : d.archive() || d.organize() ? sameFolder(d, source, a, destinationId) : true;
            return sameFiling && (!d.read() || a.path("markAsRead").asBoolean());
        }
        if (d.organize() && destinationId.isBlank() && !d.destinationMode().equals("NEW")
                && a.hasNonNull("moveToFolder"))
            return false;
        return !differentActions(d, existing, false, sequence, destinationId);
    }

    private static boolean differentActions(RuleDefinition d, RuleProvider.NativeRule existing, boolean gmail,
            int sequence, String destinationId) {
        var raw = existing.raw();
        var source = existing.compatible();
        if (gmail) {
            var a = raw.path("action");
            var add = values(a.path("addLabelIds"));
            var remove = values(a.path("removeLabelIds"));
            if (d.action().equals("READ"))
                return add.contains("UNREAD");
            if (d.trash())
                return !add.contains("TRASH") && (remove.contains("INBOX") || !add.isEmpty());
            if (add.contains("TRASH"))
                return true;
            if (d.organize())
                return !add.isEmpty() && (!destinationId.isBlank() || d.destinationMode().equals("NEW"))
                        && !add.contains(destinationId)
                        || remove.contains("INBOX") != d.skipInbox() && (!add.isEmpty() || remove.contains("INBOX"));
            return d.archive() && !add.isEmpty() && !remove.contains("INBOX");
        }
        var a = raw.path("actions");
        boolean filing = d.organize() || d.archive();
        boolean deletes = a.path("delete").asBoolean();
        boolean folder = !a.path("moveToFolder").asText("").isBlank();
        if (stopsBefore(existing, sequence))
            return d.read() && !a.path("markAsRead").asBoolean() || d.trash() && !deletes
                    || filing && !sameFolder(d, source, a, destinationId);
        if (d.trash() && raw.path("sequence").asInt() > sequence && a.path("markAsRead").asBoolean() && !d.read())
            return true;
        if (d.trash() && folder || deletes && filing)
            return true;
        return filing && folder && (!d.organize() || !destinationId.isBlank() || d.destinationMode().equals("NEW"))
                && !sameFolder(d, source, a, destinationId);
    }

    private static boolean stopsBefore(RuleProvider.NativeRule rule, int sequence) {
        return rule.raw().path("actions").path("stopProcessingRules").asBoolean()
                && rule.raw().path("sequence").asInt() < sequence;
    }

    private static boolean sameFolder(RuleDefinition d, RuleDefinition source, JsonNode actions, String destinationId) {
        return d.organize() ? (!destinationId.isBlank() && destinationId.equals(actions.path("moveToFolder").asText()))
                : d.archive() && source != null && source.archive();
    }

    private static boolean only(JsonNode object, Set<String> fields) {
        var it = object.fields();
        while (it.hasNext()) {
            var entry = it.next();
            var value = entry.getValue();
            if (!fields.contains(entry.getKey()) && !entry.getKey().startsWith("@odata.") && !value.isNull()
                    && !(value.isArray() && value.isEmpty()) && !(value.isBoolean() && !value.asBoolean()))
                return false;
        }
        return object.isObject();
    }

    private static Set<String> values(JsonNode array) {
        var values = new HashSet<String>();
        array.forEach(value -> values.add(value.asText()));
        return values;
    }

    static boolean matchesOutlook(JsonNode raw, String sender, String subject) {
        var conditions = raw.path("conditions");
        var exceptions = raw.path("exceptions");
        if (!only(conditions, Set.of("fromAddresses", "senderContains", "subjectContains"))
                || !exceptions.isMissingNode() && !exceptions.isNull()
                        && !only(exceptions, Set.of("fromAddresses", "senderContains", "subjectContains")))
            return false;
        return outlookPredicates(conditions, sender, subject)
                && (!outlookException(exceptions, sender, subject));
    }

    private static boolean outlookException(JsonNode predicates, String sender, String subject) {
        var from = predicates.path("fromAddresses");
        return !from.isEmpty() && java.util.stream.StreamSupport.stream(from.spliterator(), false)
                .anyMatch(node -> sender.equalsIgnoreCase(node.path("emailAddress").path("address").asText()))
                || !predicates.path("senderContains").isEmpty() && includes(predicates.path("senderContains"), sender)
                || !predicates.path("subjectContains").isEmpty()
                        && includes(predicates.path("subjectContains"), subject);
    }

    private static boolean outlookPredicates(JsonNode predicates, String sender, String subject) {
        var from = predicates.path("fromAddresses");
        boolean address = from.isEmpty() || java.util.stream.StreamSupport.stream(from.spliterator(), false)
                .anyMatch(node -> sender.equalsIgnoreCase(node.path("emailAddress").path("address").asText()));
        return address && includes(predicates.path("senderContains"), sender)
                && includes(predicates.path("subjectContains"), subject);
    }

    private static boolean includes(JsonNode phrases, String value) {
        String lowercase = value.toLowerCase(Locale.ROOT);
        return phrases.isEmpty()
                || values(phrases).stream().anyMatch(phrase -> lowercase.contains(phrase.toLowerCase(Locale.ROOT)));
    }

    private static List<Sender> senderCandidates(RuleDefinition draft, List<String> terms, boolean contains) {
        return draft.senders().stream().map(entry -> new Sender(entry,
                String.join(" OR ",
                        terms.stream().filter(t -> RuleDefinition.entriesOverlap(entry, t, contains)).toList())))
                .filter(sender -> !sender.condition().isEmpty()).toList();
    }

    public static List<Condition> conditions(JsonNode raw) {
        var out = new ArrayList<Condition>();
        if (raw.has("criteria")) {
            var names = Map.of("from", "From", "to", "Recipient (To, Cc or Bcc)", "subject", "Subject phrase", "query",
                    "Also must match this search", "negatedQuery", "Must not match this search", "hasAttachment",
                    "Has attachment", "excludeChats", "Exclude chats", "size", "Message size (bytes)", "sizeComparison",
                    "Size comparison");
            raw.path("criteria").fields().forEachRemaining(f -> {
                if (!f.getValue().isNull())
                    out.add(new Condition(names.getOrDefault(f.getKey(), "Additional condition: " + f.getKey()),
                            display(f.getValue())));
            });
        } else {
            for (String section : List.of("conditions", "exceptions"))
                raw.path(section).fields().forEachRemaining(f -> {
                    var v = f.getValue();
                    if (v.isNull() || v.isArray() && v.isEmpty() || v.isBoolean() && !v.asBoolean())
                        return;
                    String name = switch (f.getKey()) {
                        case "fromAddresses" -> "From";
                        case "senderContains" -> "Sender address includes any";
                        case "subjectContains" -> "Subject contains any";
                        case "bodyContains" -> "Body contains any";
                        case "bodyOrSubjectContains" -> "Body or subject contains any";
                        case "hasAttachments" -> "Has attachments";
                        default -> f.getKey();
                    };
                    out.add(new Condition((section.equals("exceptions") ? "Except: " : "") + name, display(v)));
                });
        }
        if (out.isEmpty())
            out.add(new Condition("Conditions", "No conditions supplied by the mailbox provider"));
        return out;
    }

    private static String display(JsonNode value) {
        if (value.isTextual())
            return value.asText();
        if (value.isArray()) {
            var values = new ArrayList<String>();
            for (var v : value)
                values.add(v.has("emailAddress") ? v.path("emailAddress").path("address").asText() : display(v));
            return String.join(", ", values);
        }
        return value.toString();
    }

    public static String action(RuleProvider.NativeRule rule, String provider) {
        if (rule.compatible() != null)
            return rule.compatible().reviewAction(provider);
        var raw = rule.raw();
        var actions = new ArrayList<String>();
        if (raw.has("action")) {
            var add = new HashSet<String>();
            raw.path("action").path("addLabelIds").forEach(v -> add.add(v.asText()));
            var remove = new HashSet<String>();
            raw.path("action").path("removeLabelIds").forEach(v -> remove.add(v.asText()));
            if (add.contains("TRASH"))
                actions.add("Move matching mail to Trash");
            if (remove.contains("INBOX"))
                actions.add("Skip the Inbox");
            if (remove.contains("UNREAD"))
                actions.add("Mark as read");
            var labels = add.stream().filter(v -> !v.equals("TRASH")).sorted().toList();
            if (!labels.isEmpty())
                actions.add("Apply Gmail label " + String.join(", ", labels));
            if (raw.path("action").hasNonNull("forward"))
                actions.add("Forward matching mail");
        } else {
            var a = raw.path("actions");
            if (a.path("delete").asBoolean())
                actions.add("Move matching mail to Deleted Items");
            if (a.hasNonNull("moveToFolder"))
                actions.add("Move matching mail to Outlook folder " + a.path("moveToFolder").asText());
            if (a.path("markAsRead").asBoolean())
                actions.add("Mark as read");
            if (a.path("stopProcessingRules").asBoolean())
                actions.add("Stop processing later rules");
        }
        return actions.isEmpty() ? "Additional mailbox actions (see full rule below)" : String.join("; ", actions);
    }
}
