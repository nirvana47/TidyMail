package com.tidymail;

import static org.assertj.core.api.Assertions.*;
import com.tidymail.mail.MailMessage;
import com.tidymail.repository.MessageMetadataSyncRepository;
import com.tidymail.service.*;
import java.time.Instant;
import com.tidymail.support.PostgresJourneyTest;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class CorrespondentHistoryTest extends PostgresJourneyTest {
    @Autowired CorrespondentHistory history;
    @Autowired MessageMetadataSyncRepository store;
    @Autowired com.tidymail.repository.DashboardRepository dashboard;
    private long message(long account,String id,String from,String labels,String to,boolean reply) {
        return jdbc.queryForObject("""
            INSERT INTO message_metadata(account_id,provider,provider_message_id,from_address,dashboard_from_address,
                dashboard_unit_kind,dashboard_unit_key,labels,label_evidence_known,to_values,in_reply_to_values,received_at)
            VALUES(?,'google',?,?,?,'ADDRESS',?,?::text[],true,ARRAY[?],?::text[],TIMESTAMPTZ '2026-11-01 12:00:00Z') RETURNING id
            """,Long.class,account,id,from,from,from,labels,to,reply?"{<parent@example.test>}":"{}");
    }
    private void drain() { for(int i=0;i<2000;i++)if(history.processBatch(500)==0)return; fail("Backfill did not finish"); }
    private List<String> contacts(long account) {
        var filter = com.tidymail.dto.DashboardFilter.from(Map.of("scope", "inbox", "labels", "CONTACT"));
        return dashboard.page(account, filter).groups().stream()
                .flatMap(group -> dashboard.details(account, filter, group.id(), 0).messages().stream())
                .map(mail -> {
                    assertThat(mail.contact()).isTrue();
                    return mail.address();
                }).toList();
    }

    @Test void contactFilterFollowsSentRecipientsWithoutLeakingAcrossAccounts() {
        long owner = userAccounts.createAccount("me@example.test");
        long other = userAccounts.createAccount("other@example.test");
        for (long account : List.of(owner, other)) {
            message(account, "received", "support@example.test", "{INBOX}", "me@example.test", false);
            message(account, "news", "news@example.test", "{INBOX}", "me@example.test", false);
        }
        Instant received = Instant.parse("2026-11-01T12:00:00Z");
        var sent = new MailMessage("sent", "thread", "google", received,
                Map.of("From", List.of("me@example.test"), "To", List.of(
                        "\"Support, Team\" <support@example.test>, me@example.test, support@example.test")),
                Set.of("SENT"));
        store.upsertMetadata(new MessageMetadataMapper().apply(owner, sent, null, received));
        message(owner, "draft", "me@example.test", "{SENT,DRAFT}", "news@example.test", false);
        drain();
        assertThat(contacts(owner)).containsExactly("support@example.test");
        assertThat(contacts(other)).isEmpty();
        jdbc.update("UPDATE message_metadata SET to_values=ARRAY['news@example.test'] WHERE account_id=? AND provider_message_id='sent'", owner);
        drain();
        assertThat(contacts(owner)).containsExactly("news@example.test");
        jdbc.update("DELETE FROM message_metadata WHERE account_id=? AND provider_message_id='sent'", owner);
        drain();
        assertThat(contacts(owner)).isEmpty();
    }

    @Test void lockedSentMessageRemainsQueuedAndAppearsAsAContactAfterCommit() throws Exception {
        long account = userAccounts.createAccount("me@example.test");
        message(account, "received", "friend@example.test", "{INBOX}", "me@example.test", false);
        long sent = message(account, "sent", "me@example.test", "{SENT}", "friend@example.test", true);
        try (var connection = jdbc.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            try (var lock = connection.prepareStatement("SELECT id FROM message_metadata WHERE id=? FOR UPDATE")) {
                lock.setLong(1, sent);
                lock.executeQuery().close();
                history.processBatch(10);
                assertThat(contacts(account)).isEmpty();
                connection.commit();
            }
        }
        drain();
        assertThat(contacts(account)).containsExactly("friend@example.test");
    }

    @Test void verifiedSelfAliasStopsQualifyingAsACorrespondent() {
        long account = userAccounts.createAccount("me@example.test");
        message(account, "received", "alias@example.test", "{INBOX}", "me@example.test", false);
        message(account, "sent", "me@example.test", "{SENT}", "alias@example.test", true);
        drain();
        assertThat(contacts(account)).containsExactly("alias@example.test");
        jdbc.update("INSERT INTO dashboard_verified_aliases(account_id,address,verification_source,verified_at) VALUES(?,'alias@example.test','TEST',now())", account);
        drain();
        assertThat(contacts(account)).isEmpty();
    }
}
