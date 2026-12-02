package com.anindra.path.repo;

import com.anindra.path.domain.IpObservation;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface IpObservationRepository extends JpaRepository<IpObservation, String> {

    List<IpObservation> findAllByOrderByLastSeenDesc(Pageable pageable);
}
