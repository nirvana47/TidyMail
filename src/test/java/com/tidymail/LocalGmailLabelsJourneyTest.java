package com.tidymail;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.tidymail.dto.DashboardFilter;
import com.tidymail.mail.MailFolderOrLabel;
import com.tidymail.repository.DashboardRepository;
import com.tidymail.service.*;
import com.tidymail.support.PostgresJourneyTest;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;

class LocalGmailLabelsJourneyTest extends PostgresJourneyTest {
    private static final String OWNER = "local-labels@example.test";
    @Autowired LocalLabelService localLabels;
    @Autowired DashboardRepository dashboard;
    long account;

    @BeforeEach void account() { account = userAccounts.createAccount(OWNER); }

    @Test void existingOrganizerInvitesAreRelabeledWithoutMimeReads() {
        UUID invite=mail("invite","organizer@example.test","Organizer",
            "Invitation: Planning @ Mon Nov 9, 2026 2pm - 3pm (organizer@example.test)","{INBOX}");
        UUID update=mail("update","organizer@example.test","Organizer",
            "Updated invitation: Planning @ Tuesday, Nov 10, 2026 (organizer@example.test)","{INBOX}");
        UUID canceled=mail("canceled","organizer@example.test","Organizer",
            "Canceled event: Planning @ 2026-11-10 (organizer@example.test)","{INBOX}");
        UUID recurring=mail("recurring","organizer@example.test","Organizer",
            "Invitation: Planning @ Weekly from 2pm to 3pm on Monday (PST) (organizer@example.test)","{INBOX}");
        UUID newsletter=mail("newsletter","news@example.test","News","Invitation: Subscribe to our newsletter","{INBOX}");
        UUID forwarded=mail("forwarded","organizer@example.test","Organizer",
            "Fwd: Invitation: Planning @ Mon Nov 9, 2026 (organizer@example.test)","{INBOX}");
        drain();
        jdbc.update("UPDATE message_local_labels SET version='old-header-rules',reasons='{}'");
        jdbc.update("INSERT INTO local_label_dirty SELECT account_id,dashboard_message_id FROM message_metadata ON CONFLICT DO NOTHING");
        assertThat(count("all","CALENDAR_INVITE","all",false)).isZero();

        drain();
        assertThat(count("all","CALENDAR_INVITE","all",false)).isEqualTo(4);
        for (UUID event : List.of(invite, update, canceled, recurring))
            assertThat(view(event).labelReasons()).containsKey("CALENDAR_INVITE").doesNotContainKey("PAST_EVENT");
        for (UUID ordinary : List.of(newsletter, forwarded))
            assertThat(view(ordinary).labelReasons()).doesNotContainKey("CALENDAR_INVITE");
        verifyNoInteractions(gmailProvider,outlookProvider);
    }

    @Test void gmailLabelNamesAreAccountScopedAndFetchedOnceForAnOpenDashboard() throws Exception {
        long other=userAccounts.createAccount("other-labels@example.test");
        when(gmailProvider.listFoldersOrLabels(any())).thenAnswer(call -> {
            com.tidymail.entity.UserAccount owner=call.getArgument(0);
            return List.of(new MailFolderOrLabel("Label_12",owner.getId()==other?"Other label":"Local label","user-label",0,0),
                    new MailFolderOrLabel("INBOX","Inbox","system-label",0,0));
        });
        for(int i=0;i<2;i++)
            mockMvc.perform(get("/dashboard/api/gmail-labels").with(authenticatedAs(OWNER)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.Label_12").value("Local label")).andExpect(jsonPath("$.INBOX").doesNotExist());
        mockMvc.perform(get("/dashboard/api/gmail-labels").with(authenticatedAs("other-labels@example.test")))
            .andExpect(status().isOk()).andExpect(jsonPath("$.Label_12").value("Other label"));
        verify(gmailProvider,times(2)).listFoldersOrLabels(any());
    }

    private UUID mail(String id,String address,String name,String subject,String labels) {
        return jdbc.queryForObject("""
            INSERT INTO message_metadata(account_id,provider,provider_message_id,from_address,dashboard_from_address,
                dashboard_unit_kind,dashboard_unit_key,from_display_name,subject_header,labels,label_evidence_known,received_at)
            VALUES(?,'google',?,?,?,'ADDRESS',?,?,?,?::text[],true,now()) RETURNING dashboard_message_id
            """,UUID.class,account,id,address,address,address,name,subject,labels);
    }

    private record LocalView(Map<String,String> labelReasons) {}
    private LocalView view(UUID message) { return new LocalView(localLabels.labels(account,message)); }
    private DashboardFilter filter(String scope,String labels,String match,boolean exclusions) {
        return DashboardFilter.from(Map.of("scope",scope,"labels",labels,"match",match,"excludeProtectedShopping",String.valueOf(exclusions)));
    }
    private long count(String scope,String labels,String match,boolean exclusions) {
        return ((Number) dashboard.page(account,filter(scope,labels,match,exclusions)).summary().get("messages")).longValue();
    }
    private void drain() {
        for(int batch=0;batch<20;batch++) {
            if(localLabels.processBatch(account,200)==0) return;
        }
        fail("Local processing did not settle");
    }
}
