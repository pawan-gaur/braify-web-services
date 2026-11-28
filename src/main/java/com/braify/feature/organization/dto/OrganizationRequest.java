package com.braify.feature.organization.dto;

import lombok.Data;

import java.util.List;

@Data
public class OrganizationRequest {
    private String name;
    private String code;
    private String description;
    /** Platform Admin: false suspends the org (no sign-in, no API keys, sessions ended). Null = unchanged. */
    private Boolean active;

    /**
     * Feature keys to assign on create or update. Null (omitted) = leave unchanged on update;
     * none on create. Unknown keys are silently ignored (sanitised by Feature.sanitise()).
     * Must not default to an empty list: the org Overview form saves name/description/active
     * without features, and an empty default wiped every feature of the org.
     */
    private List<String> features;
}
