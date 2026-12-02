package com.btctech.mailapp.service;

import com.btctech.mailapp.entity.Organization;
import com.btctech.mailapp.exception.MailException;
import com.btctech.mailapp.repository.OrganizationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class OrganizationService {

    private final OrganizationRepository organizationRepository;

    @Transactional
    public Organization createOrganization(String name, String domain) {
        String normalizedDomain = domain != null ? domain.trim().toLowerCase(java.util.Locale.ROOT) : "";
        if (organizationRepository.existsByDomain(normalizedDomain)
                || organizationRepository.existsByDomainIgnoreCase(normalizedDomain)) {
            throw new MailException("Organization with domain " + normalizedDomain + " already exists");
        }

        Organization organization = new Organization();
        organization.setName(name);
        organization.setDomain(normalizedDomain);
        organization.setVerified(false);

        organization = organizationRepository.save(organization);
        log.info("Created organization: {} for domain: {}", name, normalizedDomain);
        
        return organization;
    }

    public Organization getByDomain(String domain) {
        String normalizedDomain = domain != null ? domain.trim().toLowerCase(java.util.Locale.ROOT) : "";
        return organizationRepository.findByDomain(normalizedDomain)
                .or(() -> organizationRepository.findFirstByDomainIgnoreCase(normalizedDomain))
                .orElseThrow(() -> new MailException("Organization not found for domain: " + normalizedDomain));
    }
}
