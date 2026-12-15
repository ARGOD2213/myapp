package com.connectone.telecom.service;

import java.math.BigDecimal;
import java.util.List;

import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.connectone.common.cache.CacheConfiguration;
import com.connectone.telecom.entity.RechargePlan;
import com.connectone.telecom.repository.RechargePlanRepository;

@Service
@Transactional(readOnly = true)
public class RechargePlanService {

    private final RechargePlanRepository rechargePlanRepository;

    public RechargePlanService(RechargePlanRepository rechargePlanRepository) {
        this.rechargePlanRepository = rechargePlanRepository;
    }

    /**
     * Read-mostly catalogue, so it is cached (Redis when spring.cache.type=redis). The cache key is Spring's default
     * key: all four filter values together, nulls included. Admin plan edits evict the whole cache after their
     * transaction commits (see PlanCatalogueCache), so the next read loads the new values from PostgreSQL.
     */
    @Cacheable(cacheNames = CacheConfiguration.RECHARGE_PLANS)
    public List<RechargePlan> searchAvailable(
            String query,
            BigDecimal maxPrice,
            Integer maxValidityDays,
            Long minDataAllowanceMb) {
        return rechargePlanRepository.searchAvailable(
                query == null || query.isBlank() ? null : query.strip(),
                maxPrice,
                maxValidityDays,
                minDataAllowanceMb);
    }
}
