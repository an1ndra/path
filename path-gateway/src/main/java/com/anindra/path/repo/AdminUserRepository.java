package com.anindra.path.repo;

import com.anindra.path.domain.AdminUser;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface AdminUserRepository extends JpaRepository<AdminUser, Long> {

    Optional<AdminUser> findByUsernameIgnoreCase(String username);

    Optional<AdminUser> findByGithubLoginIgnoreCase(String githubLogin);

    Optional<AdminUser> findByGithubId(String githubId);

    List<AdminUser> findAllByOrderByUsernameAsc();

    long countByRoleAndEnabledTrue(String role);
}
