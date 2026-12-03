package com.tidymail.service;

import com.tidymail.entity.SenderStat;
import com.tidymail.repository.SenderStatRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Persists per-sender statistics snapshots for an account. */
@Service
public class SenderStatsPersistService {

    private final SenderStatRepository senderStatRepository;

    public SenderStatsPersistService(SenderStatRepository senderStatRepository) {
        this.senderStatRepository = senderStatRepository;
    }

    /** A per-sender delta to upsert into the stats snapshot. */
    public record SenderStatDelta(
            String fromAddress,
            String fromDisplayName,
            String fromDomain,
            int totalCount,
            int unreadCount,
            boolean hasListUnsubscribe,
            boolean hasPrecedenceBulk,
            Instant oldestMessageAt,
            Instant newestMessageAt,
            int replyCount) {
    }

    /** Upserts a snapshot of sender stats for an account. */
    @Transactional
    public List<SenderStat> upsertSnapshot(Long accountId, List<SenderStatDelta> deltas) {
        Map<String, SenderStat> existingByAddress = new HashMap<>();
        for (SenderStat existing : senderStatRepository.findByAccountId(accountId)) {
            existingByAddress.put(existing.getFromAddress(), existing);
        }

        List<SenderStat> toSave = new ArrayList<>(deltas.size());
        for (SenderStatDelta delta : deltas) {
            SenderStat entity = existingByAddress.getOrDefault(delta.fromAddress(), new SenderStat());
            if (entity.getId() == null) {
                entity.setAccountId(accountId);
                entity.setFromAddress(delta.fromAddress());
                entity.setFromDomain(delta.fromDomain());
            }
            entity.setFromDisplayName(delta.fromDisplayName());
            entity.setTotalCount(delta.totalCount());
            entity.setUnreadCount(delta.unreadCount());
            entity.setHasListUnsubscribe(delta.hasListUnsubscribe());
            entity.setHasPrecedenceBulk(delta.hasPrecedenceBulk());
            entity.setOldestMessageAt(delta.oldestMessageAt());
            entity.setNewestMessageAt(delta.newestMessageAt());
            entity.setReplyCount(delta.replyCount());
            entity.setLastSyncedAt(Instant.now());
            toSave.add(entity);
        }
        return List.copyOf(senderStatRepository.saveAll(toSave));
    }
}
