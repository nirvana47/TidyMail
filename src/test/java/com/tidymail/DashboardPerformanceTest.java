package com.tidymail;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.tidymail.dto.DashboardFilter;
import com.tidymail.mail.MailMessage;
import com.tidymail.repository.MailboxSyncStateRepository;
import com.tidymail.repository.MailboxSyncStateRepository.Lane;
import com.tidymail.service.MailboxSyncCommitService;
import java.time.Instant;
import com.tidymail.service.DashboardPreviewService;
import com.tidymail.service.DashboardService;
import com.tidymail.support.PostgresJourneyTest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;

@Tag("performance")
class DashboardPerformanceTest extends PostgresJourneyTest {
    @Autowired DashboardService dashboard;
    @Autowired MailboxSyncStateRepository states;
    @Autowired MailboxSyncCommitService commits;
    @Autowired com.tidymail.service.CorrespondentHistory relationships;
    @Autowired com.tidymail.service.LocalLabelService localLabels;
    @Autowired DashboardPreviewService previews;
    @Autowired com.tidymail.service.DashboardJobService jobs;
    @Autowired com.tidymail.job.DashboardCleanupWorker cleanup;
    @Autowired com.zaxxer.hikari.HikariDataSource dataSource;
    @Test void realDashboardPathsMeetPhaseTwoBudgetsDuringMetadataWrites() throws Exception {
        int priorPool=dataSource.getMaximumPoolSize();
        dataSource.setMaximumPoolSize(20); // Match the application's default, rather than the two-connection shared harness.
        try {
        String owner="dashboard-perf@example.test";long account=userAccounts.createAccount(owner);
        for(int size:new int[]{10000,Integer.getInteger("dashboard.performance.large-size",50000)}) {
            jdbc.update("DELETE FROM message_metadata WHERE account_id=?",account);
            // Match bounded sync commits instead of one giant trigger-heavy transaction.
            for(int first=1;first<=size;first+=1000) jdbc.update("""
              INSERT INTO message_metadata(account_id,provider,provider_message_id,from_address,from_display_name,subject_header,
                received_at,unread,labels,label_evidence_known,dashboard_from_address,dashboard_unit_kind,dashboard_unit_key,dashboard_identity_reason)
              SELECT ?,'google','synthetic-'||i,'sender'||(i%500)||'@example.test','Sender '||(i%500),
                'Synthetic subject '||i,TIMESTAMPTZ '2026-10-28 12:00:00+00'-(i%100)*interval '1 hour',i%2=0,
                CASE WHEN i%4=0 THEN ARRAY[]::text[] ELSE ARRAY['INBOX'] END,true,
                'sender'||(i%500)||'@example.test','ADDRESS','sender'||(i%500)||'@example.test','Exact sender address'
              FROM generate_series(?,?) i
              """,account,first,Math.min(size,first+999));
            jdbc.execute("ANALYZE");
            var all=new DashboardFilter("all","","","","UTC",0);
            var filtered=new DashboardFilter("all","sender1","2026-10-22","2026-10-28","UTC",0);
            var later=new DashboardFilter("all","","","","UTC",9);
            var group=dashboard.page(account,all).groups().getFirst();
            assertThat(dashboard.page(account,all).summary().get("messages")).isEqualTo((long)size);
            var labelIds=jdbc.queryForList("SELECT dashboard_message_id FROM message_metadata WHERE account_id=? ORDER BY id LIMIT 200",UUID.class,account);
            localLabels.recompute(account,labelIds);
            for(boolean concurrent:new boolean[]{false,true}) {
                var stop=new AtomicBoolean();var writes=new AtomicInteger();
                var marked=ConcurrentHashMap.<String>newKeySet();
                var dispatched=new CountDownLatch(1);
                var releaseCleanup=new CountDownLatch(1);
                when(gmailProvider.getCleanupMetadata(any(),anyList())).thenAnswer(call->{
                    List<String> ids=call.getArgument(1);
                    return ids.stream().map(id->{
                        int index=Integer.parseInt(id.substring("synthetic-".length()));
                        var labels=new HashSet<String>();if(index%4!=0)labels.add("INBOX");
                        if(index%2==0&&!marked.contains(id))labels.add("UNREAD");
                        return new com.tidymail.mail.MailMessage(id,"synthetic-thread","google",java.time.Instant.now(),Map.of(),labels);
                    }).toList();
                });
                doAnswer(call->{dispatched.countDown();assertThat(releaseCleanup.await(2,TimeUnit.MINUTES)).isTrue();marked.addAll(call.getArgument(1));return null;})
                    .when(gmailProvider).markReadOnce(any(),anyList());
                UUID job=concurrent?jobs.confirm(account,previews.create(account,new DashboardPreviewService.Request(all,
                    jdbc.queryForList("SELECT dashboard_message_id FROM message_metadata WHERE account_id=? ORDER BY id LIMIT 5000",UUID.class,account),"MARK_READ",0)).id()).id():null;
                try(var executor=Executors.newFixedThreadPool(4)) {
                    var worker = executor.submit(() -> {
                        if (concurrent) commitDuringBrowsing(account, size, stop, writes);
                        return null;
                    });
                    var cleaner=executor.submit(()->{while(concurrent&&!stop.get()){jdbc.update("UPDATE cleanup_jobs SET next_attempt_at=now() WHERE public_id=?",job);cleanup.runOnce();}});
                    var indexed=new AtomicInteger();
                    var indexer=executor.submit(()->{while(concurrent&&!stop.get())indexed.addAndGet(relationships.processBatch(200));});
                    var composed=new AtomicInteger();
                    var labelWorker=executor.submit(()->{while(concurrent&&!stop.get()){
                        composed.addAndGet(localLabels.processBatch(account,200));
                        try{Thread.sleep(25);}catch(InterruptedException error){Thread.currentThread().interrupt();throw new RuntimeException(error);}
                    }});
                    try {
                        if(concurrent)assertThat(dispatched.await(10,TimeUnit.SECONDS)).isTrue();
                        double pageBudget=size==10000?500:2000, detailBudget=size==10000?250:500;
                        measure(size,concurrent,"summary_page",pageBudget,()->dashboard.page(account,all));
                        measure(size,concurrent,"search_date",pageBudget,()->dashboard.page(account,filtered));
                        measure(size,concurrent,"sender_page_10",pageBudget,()->dashboard.page(account,later));
                        measure(size,concurrent,"message_address_expansion",detailBudget,()->dashboard.addresses(account,all,group.id()));
                        measure(size,concurrent,"authenticated_html_and_api",size==10000?2000:3000,()->{try{mockMvc.perform(get("/dashboard").with(authenticatedAs(owner))).andExpect(status().isOk());mockMvc.perform(get("/dashboard/api/page").param("scope","all").with(authenticatedAs(owner))).andExpect(status().isOk());}catch(Exception e){throw new RuntimeException(e);}});
                        for(int count:new int[]{501,5000}) {
                            var ids=jdbc.queryForList("SELECT dashboard_message_id FROM message_metadata WHERE account_id=? ORDER BY id LIMIT ?",UUID.class,account,count);
                            long start=System.nanoTime();var preview=previews.create(account,new DashboardPreviewService.Request(all,ids,"MARK_READ",0));
                            assertThat(preview.selected()).isEqualTo(count);
                            System.out.printf(Locale.ROOT,"DASHBOARD_PERFORMANCE rows=%d concurrent=%s preview_ids=%d elapsed_ms=%.2f%n",size,concurrent,count,(System.nanoTime()-start)/1e6);
                        }
                        if(concurrent)assertThat(jobs.get(account,job).remaining()).as("Cleanup still active during measurements").isPositive();
                    } finally {stop.set(true);if(concurrent)jobs.cancel(account,job);releaseCleanup.countDown();worker.get(30,TimeUnit.SECONDS);cleaner.get(30,TimeUnit.SECONDS);indexer.get(30,TimeUnit.SECONDS);labelWorker.get(30,TimeUnit.SECONDS);}
                    if(concurrent)assertThat(writes.get()).isPositive();
                    if(concurrent)assertThat(indexed.get()).isPositive();
                    if(concurrent)assertThat(composed.get()).isPositive();
                    System.out.printf("LOCAL_LABEL_PERFORMANCE rows=%d concurrent=%s composed_during_browsing=%d%n",size,concurrent,composed.get());
                    System.out.printf("CORRESPONDENCE_PERFORMANCE rows=%d concurrent=%s indexed_during_browsing=%d%n",size,concurrent,indexed.get());
                    if(concurrent){var result=jobs.get(account,job);assertThat(result.changed()).isPositive();assertThat(result.remaining()+result.failed()+result.unresolved()).isZero();assertThat(result.changed()+result.skipped()+result.cancelled()).isEqualTo(5000);System.out.printf("DASHBOARD_PERFORMANCE rows=%d cleanup_changed=%d cleanup_skipped=%d cleanup_cancelled=%d%n",size,result.changed(),result.skipped(),result.cancelled());}
                    System.out.printf("DASHBOARD_PERFORMANCE rows=%d concurrent=%s write_batches=%d%n",size,concurrent,writes.get());
                }
            }

        }
        verifyNoInteractions(outlookProvider);
        } finally {dataSource.setMaximumPoolSize(priorPool);}
    }
    private void commitDuringBrowsing(long account, int size, AtomicBoolean stop, AtomicInteger writes) throws InterruptedException {
        states.ensureState(account, "google");
        long version = states.findByAccountId(account).orElseThrow().version();
        Instant now = Instant.now();
        String owner = "browsing-workload";
        assertThat(states.acquireLaneLease(account, Lane.FRESHNESS, owner, now.plusSeconds(120), now, version)).isTrue();
        version = states.findByAccountId(account).orElseThrow().version();
        var batch = new ArrayList<MailMessage>();
        for (int i = 1; i <= 200; i++) {
            var labels = new HashSet<String>();
            if (i % 4 != 0) labels.add("INBOX");
            if (i % 2 == 0) labels.add("UNREAD");
            batch.add(new MailMessage("synthetic-" + i, "thread-" + i, "google",
                Instant.parse("2026-10-28T12:00:00Z").minusSeconds(i % 100 * 3600L),
                Map.of("From", List.of("sender" + i + "@example.test"), "Subject", List.of("Synthetic subject " + i)), labels));
        }
        try {
            while (!stop.get()) {
                var committed = commits.commitFreshnessUnit(new MailboxSyncCommitService.SyncUnit(account, owner,
                    version, batch, List.of(), "GMAIL_HISTORY_ID", Long.toString(version + 1), Instant.now(),
                    batch.size(), (long) size, null, null, false));
                assertThat(committed.upserted()).isEqualTo(batch.size());
                version = committed.committedVersion();
                writes.incrementAndGet();
                Thread.sleep(100);
            }
        } finally {
            states.releaseLaneLease(account, Lane.FRESHNESS, owner, version);
        }
    }

    static void measure(int size,boolean concurrent,String operation,double budget,Runnable work) {
        work.run();double[] values=new double[10];
        for(int i=0;i<10;i++){long started=System.nanoTime();work.run();values[i]=(System.nanoTime()-started)/1e6;}
        Arrays.sort(values);
        System.out.printf(Locale.ROOT,"DASHBOARD_PERFORMANCE rows=%d concurrent=%s operation=%s samples=10 p50_ms=%.2f p95_ms=%.2f target_ms=%.0f%n",size,concurrent,operation,(values[4]+values[5])/2,values[9],budget);
        assertThat(values[9]).as("%s rows=%d concurrent=%s",operation,size,concurrent).isLessThanOrEqualTo(budget);
    }
}
