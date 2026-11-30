package com.tidymail.journey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tidymail.support.PostgresJourneyTest;
import java.sql.Timestamp;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MailboxActivityJourneyTest extends PostgresJourneyTest {
    @org.springframework.beans.factory.annotation.Autowired
    com.tidymail.mail.gmail.GmailRateLimiter gmailLimiter;

    @Test
    void syncDetailsShowsLiveBatchRetryWaitAndAccountScopedProgress() throws Exception {
        String email = "batch-feedback@example.test";
        long account = userAccounts.createAccount(email);
        long other = userAccounts.createAccount("other-batch-feedback@example.test");
        gmailLimiter.beginSyncRead(account,500);
        gmailLimiter.updateSyncRead(account,75,true);
        gmailLimiter.beginSyncRead(other,200);
        gmailLimiter.updateSyncRead(other,25,false);
        gmailLimiter.recordSyncThrottle(account,null);
        try {
            String html = mockMvc.perform(get("/activity/status").param("account",Long.toString(account))
                    .with(authenticatedAs(email))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertThat(html).contains("75 of 500 messages read", "Waiting for Gmail", "retries automatically",
                "hx-trigger=\"every 5s\"").doesNotContain("25 of 200");
        } finally {
            gmailLimiter.finishSyncRead(account);
            gmailLimiter.finishSyncRead(other);
            // Fixture cleanup reuses database account IDs between journeys.
            ((java.util.Map<?,?>) org.springframework.test.util.ReflectionTestUtils.getField(gmailLimiter,"budgets")).remove(account);
        }
        assertThat(gmailLimiter.readProgress().snapshot(account)).isNull();
    }

    @org.springframework.boot.test.mock.mockito.MockBean
    com.tidymail.job.IncrementalSyncJob syncJob;


    @Test
    void activityShowsOnlyTheActiveMailboxDespiteLegacyAccountParameters() throws Exception {
        String email = "activity@example.test";
        long accountId = userAccounts.createAccount(email);
        long foreignId = userAccounts.createAccount("foreign@example.test");
        Instant checkedAt = Instant.now().minusSeconds(90);
        jdbc.update("""
            INSERT INTO mailbox_sync_state(
                account_id, provider, lifecycle, incremental_cursor_kind,
                incremental_cursor_value, mailbox_checked_at,
                backfill_status, initial_batch_completed_at
            ) VALUES (?, 'google', 'ACTIVE', 'GMAIL_HISTORY_ID', 'hidden-cursor', ?,
                'COMPLETE', ?)
            """, accountId, Timestamp.from(checkedAt), Timestamp.from(checkedAt));

        String page = mockMvc.perform(get("/activity/sync")
                .param("account", Long.toString(accountId))
                .with(authenticatedAs(email)))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();

        assertThat(page).contains("datetime=\"" + checkedAt)
            .doesNotContain("hidden-cursor", "GMAIL_HISTORY_ID", "foreign@example.test");

        String ignoredForeignSelection = mockMvc.perform(get("/activity/status")
                .param("account", Long.toString(foreignId))
                .with(authenticatedAs(email)))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        assertThat(ignoredForeignSelection)
            .contains("datetime=\"" + checkedAt)
            .doesNotContain("foreign@example.test", "hidden-cursor");
    }

    @Test
    void gmailProgressUsesTheScopedEstimateAndNeverClaimsPrematureCompletion() throws Exception {
        String email = "large-activity@example.test";
        long account = userAccounts.createAccount(email);
        jdbc.update("""
            INSERT INTO mailbox_sync_state(account_id, provider, initial_batch_completed_at,
                backfill_status, gmail_backfill_phase, provider_total, provider_total_observed_at)
            VALUES (?, 'google', now(), 'RUNNING', 'ALL_MAIL', 8123, now())
            """, account);
        jdbc.update("""
            INSERT INTO message_metadata(account_id, provider, provider_message_id, labels)
            VALUES (?, 'google', 'one', ARRAY['INBOX']), (?, 'google', 'two', ARRAY[]::text[]),
                   (?, 'google', 'hidden', ARRAY['TRASH'])
            """, account, account, account);
        assertIndeterminateProgress(email);
        jdbc.update("UPDATE mailbox_sync_state SET gmail_scope_total=4 WHERE account_id=?", account);
        assertThat(activityStatus(email)).contains("2 of ~4", "value=\"50.0\"");
        jdbc.update("UPDATE mailbox_sync_state SET gmail_scope_total=8 WHERE account_id=?", account);
        assertThat(activityStatus(email)).contains("2 of ~8", "value=\"25.0\"");
        jdbc.update("UPDATE mailbox_sync_state SET gmail_scope_total=2 WHERE account_id=?", account);
        assertIndeterminateProgress(email);
    }

    private void assertIndeterminateProgress(String email) throws Exception {
        String html = activityStatus(email);
        assertThat(html).contains("2 indexed").doesNotContain("8,123", "100%");
        var bar = java.util.regex.Pattern.compile("<progress\\b[^>]*>").matcher(html);
        assertThat(bar.find()).isTrue();
        assertThat(bar.group()).doesNotContain("value=");
    }

    private String activityStatus(String email) throws Exception {
        return activityStatus(email, "google");
    }

    private static org.springframework.test.web.servlet.request.RequestPostProcessor providerAuthentication(String email, String provider) {
        var base = oauth2Authentication(email);
        var attributes = new java.util.LinkedHashMap<String, Object>(base.getPrincipal().getAttributes());
        attributes.put("sub", "synthetic-" + provider + "-" + email);
        var principal = new org.springframework.security.oauth2.core.user.DefaultOAuth2User(base.getAuthorities(), attributes, "sub");
        return org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication(
            new org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken(
                principal, base.getAuthorities(), provider));
    }

    private String activityStatus(String email, String provider) throws Exception {
        return mockMvc.perform(get("/activity/status").with(providerAuthentication(email, provider)))
            .andExpect(status().isOk()).andReturn().getResponse()
            .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }

    @ParameterizedTest
    @ValueSource(strings = {"google", "microsoft"})
    void failedFirstImportShowsRetryAndKeepsPollingUntilRecovery(String provider) throws Exception {
        String email = "failed-import@example.test";
        long account = userAccounts.createAccount(email, provider);
        jdbc.update("INSERT INTO mailbox_sync_state(account_id,provider) VALUES(?,?)", account, provider);
        jdbc.update("INSERT INTO sync_progress(account_id,job_type,lane,phase,status) VALUES(?,'MAILBOX_SYNC','BACKFILL','FAILED','FAILED')", account);
        assertThat(activityStatus(email, provider)).contains("Sync paused after a recoverable error", "Retry sync",
                "Initial import", "Not completed yet", "Sync interrupted", "every 30s", "value=\"/activity/sync\"")
            .doesNotContain("Historical mail completed", "No message changes recorded");
        mockMvc.perform(post("/api/metadata-sync").param("account", Long.toString(account))
                .param("returnTo", "/activity/sync").with(providerAuthentication(email, provider)).with(csrf()))
                .andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/activity/sync"));
        org.mockito.Mockito.verify(syncJob).requestSync(account);
        jdbc.update("INSERT INTO sync_progress(account_id,job_type,lane,phase,status) VALUES(?,'MAILBOX_SYNC','BACKFILL','PROVIDER','RUNNING')", account);
        assertThat(activityStatus(email, provider)).contains("Preparing your cleanup workspace", "every 5s")
                .doesNotContain("Sync paused after a recoverable error");
        jdbc.update("UPDATE mailbox_sync_state SET lifecycle='REAUTH_REQUIRED' WHERE account_id=?", account);
        assertThat(activityStatus(email, provider)).contains("Reconnect required", "/oauth2/authorization/" + provider)
            .doesNotContain("/oauth2/authorization/" + (provider.equals("google") ? "microsoft" : "google"));
    }

    @Test
    void retrySyncRequiresCsrfAndReturnsToActivity() throws Exception {
        String email = "retry-activity@example.test";
        long accountId = userAccounts.createAccount(email);

        mockMvc.perform(post("/api/metadata-sync")
                .param("account", Long.toString(accountId))
                .param("returnTo", "/activity")
                .with(authenticatedAs(email)))
            .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/metadata-sync")
                .param("account", Long.toString(accountId))
                .param("returnTo", "/activity")
                .with(authenticatedAs(email))
                .with(csrf()))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/activity"));
    }

    @Test
    void pollingSlowsAtCompletionAndKeepsDetectingNewWorkWithoutExposingCursor() throws Exception {
        String email = "polling-activity@example.test";
        long accountId = userAccounts.createAccount(email);

        String active = mockMvc.perform(get("/activity/status")
                .param("account", Long.toString(accountId))
                .with(authenticatedAs(email)))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        assertThat(active).contains("hx-trigger=\"every 5s\"", "hx-target=\"#activity-status\"");

        Instant checkedAt = Instant.now().minusSeconds(30);
        jdbc.update("""
            INSERT INTO mailbox_sync_state(
                account_id, provider, lifecycle, incremental_cursor_kind,
                incremental_cursor_value, mailbox_checked_at,
                backfill_status, backfill_completed_at, initial_batch_completed_at
            ) VALUES (?, 'google', 'ACTIVE', 'GMAIL_HISTORY_ID', 'server-only', ?,
                'COMPLETE', ?, ?)
            """, accountId, Timestamp.from(checkedAt), Timestamp.from(checkedAt),
            Timestamp.from(checkedAt));
        String terminal = mockMvc.perform(get("/activity/status")
                .param("account", Long.toString(accountId))
                .with(authenticatedAs(email)))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        assertThat(terminal)
            .contains("datetime=\"" + checkedAt, "hx-trigger=\"every 30s\"")
            .doesNotContain("server-only", "GMAIL_HISTORY_ID");

    }
}
