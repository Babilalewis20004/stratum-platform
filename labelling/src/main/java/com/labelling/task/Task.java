package com.labelling.task;

import com.labelling.project.Project;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * An item leased to a labeller. Submit or release it with {@code leaseToken}. After
 * {@code leasedUntil} its slot may go to someone else, and then a late submission is refused.
 */
public record Task(UUID assignmentId, UUID leaseToken, OffsetDateTime leasedUntil, UUID itemId, String externalId,
                   String text, Project project) {}
