package com.labelling.labeller;

import java.time.OffsetDateTime;
import java.util.UUID;

public record Labeller(UUID id, String name, OffsetDateTime createdAt) {}
