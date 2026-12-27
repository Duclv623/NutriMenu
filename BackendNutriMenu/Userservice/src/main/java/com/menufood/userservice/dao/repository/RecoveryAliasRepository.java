package com.menufood.userservice.dao.repository;

import com.menufood.userservice.entity.RecoveryAlias;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import java.time.Instant;

public interface RecoveryAliasRepository extends JpaRepository<RecoveryAlias, String> {
    @Modifying
    @Query("delete from RecoveryAlias a where a.expiresAt <= ?1")
    void deleteExpired(Instant now);
}
