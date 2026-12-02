package com.anindra.path.repo;

import com.anindra.path.domain.BlockedEndUser;
import org.springframework.data.jpa.repository.JpaRepository;

public interface BlockedEndUserRepository extends JpaRepository<BlockedEndUser, String> {
}
