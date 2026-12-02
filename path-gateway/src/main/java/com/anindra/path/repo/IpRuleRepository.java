package com.anindra.path.repo;

import com.anindra.path.domain.IpRule;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface IpRuleRepository extends JpaRepository<IpRule, Long> {

    List<IpRule> findAllByOrderByCreatedAtDesc();

    List<IpRule> findByEnabledTrue();
}
