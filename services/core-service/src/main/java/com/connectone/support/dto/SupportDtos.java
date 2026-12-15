package com.connectone.support.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public final class SupportDtos {

    private SupportDtos() {
    }

    public record CreateTicketRequest(
            @NotBlank @Size(max = 160) String subject,
            @NotBlank @Size(max = 2000) String description,
            @NotBlank @Size(max = 40) String category,
            @NotBlank String priority) {
    }

    public record CommentRequest(@NotBlank @Size(max = 2000) String body, boolean internal) {
    }

    /**
     * expectedVersion is optional. When sent (the "version" the client read from GET /tickets/{id}), the change is
     * rejected with 409 if someone else changed the ticket in between (optimistic locking, prevents lost updates).
     */
    public record TransitionRequest(@NotBlank String status, Long expectedVersion) {
    }

    /** expectedVersion: optional optimistic-locking check, same meaning as in TransitionRequest. */
    public record AssignmentRequest(long agentUserId, Long expectedVersion) {
    }
}
