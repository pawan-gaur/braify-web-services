package com.braify.feature.emaildomain.repository;

import com.braify.feature.emaildomain.model.OrgSendingDomain;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.Optional;

public interface OrgSendingDomainRepository extends MongoRepository<OrgSendingDomain, String> {
    Optional<OrgSendingDomain> findByOrgId(String orgId);
    Optional<OrgSendingDomain> findByDomain(String domain);
}
