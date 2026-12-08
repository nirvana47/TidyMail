package com.tidymail.rules;

import com.fasterxml.jackson.databind.JsonNode;
import com.tidymail.entity.UserAccount;
import java.util.*;
import org.springframework.web.server.ResponseStatusException;

public interface RuleProvider {
    record NativeRule(String id, String name, boolean enabled, boolean readOnly, JsonNode raw,
                      RuleDefinition compatible, String explanation) {
        public List<String> senderSearchEntries() {
            if (compatible != null) return compatible.senders();

            var entries = new LinkedHashSet<String>();
            if (raw.has("criteria")) {
                String from = raw.path("criteria").path("from").asText("").strip();
                if (from.startsWith("{") && from.endsWith("}")) {
                    String list = from.substring(1, from.length() - 1).strip();
                    for (String token : list.replaceAll("\\s+OR\\s+", " ").split("\\s+")) {
                        String entry = searchEntry(token);
                        if (entry == null) return List.of();
                        entries.add(entry);
                    }
                } else {
                    String entry = searchEntry(from);
                    if (entry != null) entries.add(entry);
                }
            } else {
                var conditions = raw.path("conditions");
                var addresses = conditions.path("fromAddresses");
                if (addresses.isArray()) {
                    for (var from : addresses) {
                        String entry = searchEntry(from.path("emailAddress").path("address").asText(""));
                        if (entry != null && !entry.startsWith("@")) entries.add(entry);
                    }
                }
                var senderText = conditions.path("senderContains");
                if (senderText.isArray()) {
                    for (var sender : senderText) {
                        String entry = searchEntry(sender.asText(""));
                        if (entry != null) entries.add(entry);
                    }
                }
            }
            return List.copyOf(entries);
        }

        private static String searchEntry(String value) {
            try {
                return RuleDefinition.senderEntry(value);
            } catch (ResponseStatusException invalid) {
                return null;
            }
        }
    }
    String provider();
    String scope();
    String settingsUrl();
    List<NativeRule> list(UserAccount account);
    JsonNode compile(UserAccount account, RuleDefinition definition, List<NativeRule> inventory);
    // Destination creation happens only after durable CREATE intent is stored, never during preview.
    default JsonNode prepare(UserAccount account, JsonNode payload) { return payload; }
    default JsonNode useDestination(JsonNode payload,String id) { return payload; }
    default String destinationId(JsonNode payload) { return null; }
    default long destinationCount(UserAccount account,String id) { throw new UnsupportedOperationException(); }
    default JsonNode withSenders(JsonNode raw,List<String> senders){throw new UnsupportedOperationException();}
    default void updateSenders(UserAccount account,String id,JsonNode payload){throw new UnsupportedOperationException();}
    String create(UserAccount account, JsonNode payload);
    void pause(UserAccount account, String id);
    void resume(UserAccount account, String id);
    // Fingerprints omit mutable provider identity but retain every behavioral field.
    JsonNode behavior(JsonNode raw);
    default boolean creationMatches(JsonNode requested,JsonNode actual){return behavior(requested).equals(behavior(actual));}
}
