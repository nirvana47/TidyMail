package com.tidymail;

import com.google.api.services.gmail.model.Message;
import com.google.api.services.gmail.model.MessagePart;
import com.google.api.services.gmail.model.MessagePartHeader;
import com.tidymail.mail.gmail.GmailMailService;
import com.tidymail.repository.MessageMetadataSyncRepository;
import com.tidymail.service.MessageMetadataMapper;
import java.time.Instant;
import java.util.List;

/** Synthetic Gmail metadata, entering at the SDK response boundary. */
class SimilarGmailMessages {
    static void index(MessageMetadataSyncRepository store, long owner, long other) {
        insert(store, owner, "18c123abc456def0", "Indexed statement", "2026-10-27T12:00:00Z");
        insert(store, owner, "18c123abc456def1", "Indexed statement", "2026-10-28T12:00:00Z");
        insert(store, other, "18c123abc456def0", "Indexed statement", "2026-10-27T12:00:00Z");
    }

    private static void insert(MessageMetadataSyncRepository store, long account, String id, String subject, String date) {
        var message = new Message().setId(id).setThreadId("shared-thread")
            .setInternalDate(Instant.parse(date).toEpochMilli()).setLabelIds(List.of("INBOX", "UNREAD"))
            .setPayload(new MessagePart().setHeaders(List.of(
                new MessagePartHeader().setName("From").setValue("Statements <billing@example.test>"),
                new MessagePartHeader().setName("Subject").setValue(subject))));
        var mail = GmailMailService.toMailMessage("google", message);
        store.upsertMetadata(new MessageMetadataMapper().apply(account, mail, null, Instant.now()));
    }
}
