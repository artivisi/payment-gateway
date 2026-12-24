package com.artivisi.paymentgateway.repository;

import com.artivisi.paymentgateway.entity.Operator;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface OperatorRepository extends JpaRepository<Operator, String> {

    Optional<Operator> findByUsername(String username);

    /**
     * The operator, row-locked. For the second-factor check: its failure counter is read, compared
     * and written, and guesses sent in parallel must queue behind one another, not all read zero.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from Operator o where o.username = :username")
    Optional<Operator> lockByUsername(@Param("username") String username);

    boolean existsByUsername(String username);

    long count();

    long countByRoleId(String roleId);

    List<Operator> findAllByOrderByUsernameAsc();
}
