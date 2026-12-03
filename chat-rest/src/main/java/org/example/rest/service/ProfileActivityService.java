package org.example.rest.service;

import org.example.rest.client.ActivityResult;
import org.example.rest.client.AuditClient;
import org.springframework.stereotype.Service;

import java.util.UUID;

@Service
public class ProfileActivityService {

    private final ProfileService profileService;
    private final AuditClient auditClient;

    public ProfileActivityService(ProfileService profileService, AuditClient auditClient) {
        this.profileService = profileService;
        this.auditClient = auditClient;
    }

    public ActivityResult activityOf(UUID profileId) {
        profileService.findById(profileId);
        return auditClient.activityOf(profileId);
    }
}
